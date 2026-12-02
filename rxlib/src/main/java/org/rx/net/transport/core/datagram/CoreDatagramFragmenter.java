package org.rx.net.transport.core.datagram;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.udp.UdpSequenceWindow;

import java.util.concurrent.TimeUnit;

/**
 * Business-agnostic, event-loop-confined best-effort datagram fragmentation &amp; reassembly engine
 * wired directly into {@link RecoveryMemoryBudget.Slice} (T05).
 *
 * <p>Decoupled from RSS header sizes so it supports both UDP MTU fragmentation (up to 65507B over 64 fragments)
 * and bounded TCP fallback datagram frames (&lt;= 16 KiB units).</p>
 *
 * <p>Wire format:
 * <ul>
 *   <li>Single unit: {@code [0x00|0x01 ...]} (direct output from {@link CoreDatagramCodec})</li>
 *   <li>Fragment unit: {@code [0x02][version:1=1][msgId:4][fragIndex:1][fragCount:1][totalLen:2][slice]} (10B header)</li>
 * </ul>
 * </p>
 */
public final class CoreDatagramFragmenter implements AutoCloseable {
    public static final int MAX_DATAGRAM_BYTES = CoreDatagramCodec.MAX_DATAGRAM_BYTES + CoreDatagramCodec.RAW_HEADER_BYTES;
    public static final byte TAG_FRAG = 0x02;
    public static final byte FRAG_VERSION = 0x01;
    public static final int FRAG_HEADER_BYTES = 10; // tag(1) + ver(1) + msgId(4) + index(1) + count(1) + totalLen(2)
    public static final int MAX_FRAGMENTS = 64;
    public static final int MAX_CONCURRENT_ASSEMBLIES = 16;
    public static final int DEFAULT_MAX_FLOW_BYTES = 256 * 1024;
    public static final long DEFAULT_TIMEOUT_MILLIS = Math.max(100L,
            Long.getLong("rx.transport.core.datagramReassemblyTimeoutMillis", 750L));

    private static final int SLOT_OVERHEAD_BYTES = 64;
    private static final int ASSEMBLY_BASE_OVERHEAD_BYTES = 128;
    private static final int COMPACT_SLACK_BYTES = 128;

    @FunctionalInterface
    public interface FrameEmitter {
        void emit(ByteBuf frame, boolean last);
    }

    private final RecoveryMemoryBudget.Slice memorySlice;
    private final int maxFlowBytes;
    private final long timeoutNanos;
    private final UdpSequenceWindow completedMessages = new UdpSequenceWindow(UdpSequenceWindow.FEC_SIZE);
    private final Assembly[] assemblies = new Assembly[MAX_CONCURRENT_ASSEMBLIES];

    private long nextMsgId;
    private int flowBufferedBytes;
    private boolean closed;

    private long txDatagrams;
    private long txFragments;
    private long rxReassembled;
    private long rxTimeouts;
    private long rxDuplicates;
    private long rxInvalid;
    private long rxBudgetRejected;

    public CoreDatagramFragmenter(RecoveryMemoryBudget.Slice memorySlice) {
        this(memorySlice, DEFAULT_MAX_FLOW_BYTES, TimeUnit.MILLISECONDS.toNanos(DEFAULT_TIMEOUT_MILLIS));
    }

    public CoreDatagramFragmenter(RecoveryMemoryBudget.Slice memorySlice, int maxFlowBytes, long timeoutNanos) {
        this.memorySlice = memorySlice;
        this.maxFlowBytes = Math.max(32 * 1024, maxFlowBytes);
        this.timeoutNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(50L), timeoutNanos);
    }

    public static boolean isFragment(ByteBuf frame) {
        return frame != null && frame.readableBytes() >= 2
                && frame.getByte(frame.readerIndex()) == TAG_FRAG
                && frame.getByte(frame.readerIndex() + 1) == FRAG_VERSION;
    }

    public int maxSliceBytes(int maxUnitPayload) {
        return maxUnitPayload - FRAG_HEADER_BYTES;
    }

    public int fragmentCount(int totalLen, int maxUnitPayload) {
        if (totalLen <= 0 || totalLen > MAX_DATAGRAM_BYTES) {
            return 0;
        }
        int maxSlice = maxSliceBytes(maxUnitPayload);
        if (maxSlice <= 0) {
            return 0;
        }
        int count = (totalLen + maxSlice - 1) / maxSlice;
        return count >= 1 && count <= MAX_FRAGMENTS ? count : 0;
    }

    public boolean canFragment(int totalLen, int maxUnitPayload) {
        return fragmentCount(totalLen, maxUnitPayload) > 0;
    }

    /**
     * Fragments {@code data} into units of at most {@code maxUnitPayload} bytes.
     * Borrows {@code data} (caller retains ownership). Ownership of each emitted {@link ByteBuf} transfers to {@code emitter}.
     */
    public boolean fragment(ByteBufAllocator alloc, ByteBuf data, int maxUnitPayload, FrameEmitter emitter) {
        if (closed || data == null || !data.isReadable()) {
            return false;
        }
        int totalLen = data.readableBytes();
        int maxSlice = maxSliceBytes(maxUnitPayload);
        int count = fragmentCount(totalLen, maxUnitPayload);
        if (maxSlice <= 0 || count <= 0) {
            return false;
        }
        long msgSeq = ++nextMsgId;
        if (msgSeq <= 0L) {
            msgSeq = nextMsgId = 1L;
        }
        int msgId = (int) msgSeq;
        int offset = data.readerIndex();
        int remaining = totalLen;
        txDatagrams++;
        txFragments += count;
        for (int idx = 0; idx < count; idx++) {
            int sliceLen = Math.min(maxSlice, remaining);
            int frameLen = FRAG_HEADER_BYTES + sliceLen;
            ByteBuf frag = alloc.ioBuffer(frameLen, frameLen);
            boolean handedOff = false;
            try {
                frag.writeByte(TAG_FRAG)
                        .writeByte(FRAG_VERSION)
                        .writeInt(msgId)
                        .writeByte(idx)
                        .writeByte(count)
                        .writeShort(totalLen)
                        .writeBytes(data, offset, sliceLen);
                offset += sliceLen;
                remaining -= sliceLen;
                handedOff = true;
                emitter.emit(frag, idx == count - 1);
            } finally {
                if (!handedOff) {
                    frag.release();
                }
            }
        }
        return true;
    }

    /**
     * Accepts a fragment frame and attempts reassembly.
     * Always takes ownership of {@code frame} (released even on drop/error).
     * Returns an owned reassembled {@link ByteBuf} when all fragments arrive, else {@code null}.
     */
    public ByteBuf accept(ByteBuf frame, ByteBufAllocator alloc, long nowNanos) {
        try {
            if (closed || frame == null) {
                return null;
            }
            expire(nowNanos);
            int pos = frame.readerIndex();
            int readable = frame.readableBytes();
            if (readable <= FRAG_HEADER_BYTES
                    || frame.getByte(pos) != TAG_FRAG
                    || frame.getByte(pos + 1) != FRAG_VERSION) {
                rxInvalid++;
                return null;
            }
            long msgId = frame.getUnsignedInt(pos + 2);
            int fragIndex = frame.getUnsignedByte(pos + 6);
            int fragCount = frame.getUnsignedByte(pos + 7);
            int totalLen = frame.getUnsignedShort(pos + 8);
            int sliceStart = pos + FRAG_HEADER_BYTES;
            int sliceLen = readable - FRAG_HEADER_BYTES;

            if (msgId == 0L || fragCount < 1 || fragCount > MAX_FRAGMENTS || fragIndex >= fragCount
                    || sliceLen <= 0 || totalLen < sliceLen || totalLen > MAX_DATAGRAM_BYTES
                    || (fragCount == 1 && totalLen != sliceLen)
                    || (fragCount > 1 && totalLen <= sliceLen)) {
                rxInvalid++;
                return null;
            }
            if (completedMessages.isDuplicate(msgId)) {
                rxDuplicates++;
                return null;
            }
            if (fragCount == 1) {
                completedMessages.mark(msgId);
                rxReassembled++;
                return frame.retainedSlice(sliceStart, sliceLen);
            }

            Assembly slot = null;
            int freeIdx = -1;
            for (int i = 0; i < assemblies.length; i++) {
                Assembly a = assemblies[i];
                if (a != null && a.active && a.msgId == msgId) {
                    slot = a;
                    break;
                }
                if (freeIdx < 0 && (a == null || !a.active)) {
                    freeIdx = i;
                }
            }
            long bit = 1L << fragIndex;
            if (slot != null) {
                if (slot.fragCount != fragCount || slot.totalLen != totalLen) {
                    rxInvalid++;
                    return null;
                }
                if ((slot.receivedMask & bit) != 0L) {
                    rxDuplicates++;
                    return null;
                }
                if (slot.receivedBytes + sliceLen > totalLen) {
                    releaseSlot(slot);
                    rxInvalid++;
                    return null;
                }
            } else if (freeIdx < 0) {
                rxBudgetRejected++;
                return null;
            }

            // Detach slices from oversized backing buffers (e.g. 64 KiB recv buffers) so pending fragments
            // never pin ~50x more direct memory than budgeted.
            int rootCap = backingCapacity(frame);
            boolean compact = rootCap > sliceLen + COMPACT_SLACK_BYTES;
            int heldBytes = compact ? sliceLen : Math.max(sliceLen, rootCap);
            int charge = (slot == null ? assemblyOverhead(fragCount) : 0) + SLOT_OVERHEAD_BYTES + heldBytes;
            if (!reserveBytes(charge)) {
                rxBudgetRejected++;
                return null;
            }

            ByteBuf stored = null;
            try {
                if (compact) {
                    stored = alloc.ioBuffer(sliceLen, sliceLen);
                    stored.writeBytes(frame, sliceStart, sliceLen);
                } else {
                    stored = frame.retainedSlice(sliceStart, sliceLen);
                }
            } catch (Throwable t) {
                if (stored != null) {
                    stored.release();
                }
                releaseBytes(charge);
                throw t;
            }

            if (slot == null) {
                slot = assemblies[freeIdx];
                if (slot == null) {
                    assemblies[freeIdx] = slot = new Assembly();
                }
                slot.begin(msgId, fragCount, totalLen, nowNanos);
            }
            slot.parts[fragIndex] = stored;
            slot.receivedMask |= bit;
            slot.receivedBytes += sliceLen;
            slot.chargedBytes += charge;

            long expectedMask = fragCount == 64 ? -1L : (1L << fragCount) - 1L;
            if (slot.receivedMask != expectedMask) {
                return null;
            }
            if (slot.receivedBytes != totalLen) {
                releaseSlot(slot);
                rxInvalid++;
                return null;
            }

            ByteBuf assembled = null;
            boolean ok = false;
            try {
                assembled = alloc.ioBuffer(totalLen, totalLen);
                for (int i = 0; i < fragCount; i++) {
                    ByteBuf part = slot.parts[i];
                    assembled.writeBytes(part, part.readerIndex(), part.readableBytes());
                }
                completedMessages.mark(msgId);
                rxReassembled++;
                ok = true;
                return assembled;
            } finally {
                releaseSlot(slot);
                if (!ok && assembled != null) {
                    assembled.release();
                }
            }
        } finally {
            if (frame != null) {
                frame.release();
            }
        }
    }

    public long nextDelayMillis(long nowNanos) {
        long earliest = Long.MAX_VALUE;
        for (Assembly slot : assemblies) {
            if (slot != null && slot.active) {
                long remaining = timeoutNanos - (nowNanos - slot.startedNano);
                if (remaining < earliest) {
                    earliest = remaining;
                }
            }
        }
        return earliest == Long.MAX_VALUE ? -1L : Math.max(0L, (earliest + 999_999L) / 1_000_000L);
    }

    public void expire(long nowNanos) {
        for (Assembly slot : assemblies) {
            if (slot != null && slot.active && (nowNanos - slot.startedNano) >= timeoutNanos) {
                releaseSlot(slot);
                rxTimeouts++;
            }
        }
    }

    public int bufferedBytes() {
        return flowBufferedBytes;
    }

    public int activeAssemblies() {
        int count = 0;
        for (Assembly slot : assemblies) {
            if (slot != null && slot.active) {
                count++;
            }
        }
        return count;
    }

    public long txDatagrams() {
        return txDatagrams;
    }

    public long txFragments() {
        return txFragments;
    }

    public long rxReassembled() {
        return rxReassembled;
    }

    public long rxTimeouts() {
        return rxTimeouts;
    }

    public long rxDuplicates() {
        return rxDuplicates;
    }

    public long rxInvalid() {
        return rxInvalid;
    }

    public long rxBudgetRejected() {
        return rxBudgetRejected;
    }

    @Override
    public void close() {
        closed = true;
        for (Assembly slot : assemblies) {
            if (slot != null && slot.active) {
                releaseSlot(slot);
            }
        }
    }

    private boolean reserveBytes(int bytes) {
        if (bytes <= 0) {
            return true;
        }
        if (flowBufferedBytes + bytes > maxFlowBytes) {
            return false;
        }
        if (memorySlice != null && !memorySlice.tryReserve(bytes)) {
            return false;
        }
        flowBufferedBytes += bytes;
        return true;
    }

    private void releaseBytes(int bytes) {
        if (bytes <= 0) {
            return;
        }
        int rel = Math.min(flowBufferedBytes, bytes);
        flowBufferedBytes -= rel;
        if (memorySlice != null && rel > 0) {
            memorySlice.release(rel);
        }
    }

    private void releaseSlot(Assembly slot) {
        if (!slot.active) {
            return;
        }
        slot.active = false;
        if (slot.parts != null) {
            for (int i = 0; i < slot.fragCount; i++) {
                ByteBuf p = slot.parts[i];
                if (p != null) {
                    slot.parts[i] = null;
                    p.release();
                }
            }
        }
        int charged = slot.chargedBytes;
        slot.chargedBytes = 0;
        slot.receivedBytes = 0;
        slot.receivedMask = 0L;
        releaseBytes(charged);
    }

    private static int assemblyOverhead(int fragCount) {
        return ASSEMBLY_BASE_OVERHEAD_BYTES + (fragCount << 3);
    }

    private static int backingCapacity(ByteBuf buf) {
        if (buf instanceof CompositeByteBuf) {
            return Integer.MAX_VALUE;
        }
        ByteBuf root = buf;
        while (root.unwrap() != null) {
            root = root.unwrap();
            if (root instanceof CompositeByteBuf) {
                return Integer.MAX_VALUE;
            }
        }
        return root.capacity();
    }

    private static final class Assembly {
        long msgId;
        long startedNano;
        long receivedMask;
        int fragCount;
        int totalLen;
        int receivedBytes;
        int chargedBytes;
        ByteBuf[] parts;
        boolean active;

        void begin(long msgId, int fragCount, int totalLen, long now) {
            this.msgId = msgId;
            this.fragCount = fragCount;
            this.totalLen = totalLen;
            this.startedNano = now;
            this.receivedMask = 0L;
            this.receivedBytes = 0;
            this.chargedBytes = 0;
            if (parts == null || parts.length < fragCount) {
                parts = new ByteBuf[fragCount];
            }
            this.active = true;
        }
    }
}
