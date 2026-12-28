/*
 * Mode-1 systematic FEC grouping adapted from wangyu-/UDPspeeder (fec_manager.cpp / fec_manager.h)
 * Upstream commit: 2e39fbc94ec1f54f899801e60d5196c41bc6fa98
 * Upstream license: MIT License
 * Copyright (c) 2017 Yu Wang (wangyucn at gmail.com)
 *
 * Modifications for rxlib:
 * - Java 8 systematic encoder backed by vendored Backblaze ReedSolomon (GF(256)).
 * - Original data packets are transmitted immediately with zero padding on the wire.
 * - Unfilled groups flushed by timeout use exact actualK and fine-grained actualM.
 * - Optional padding guard splits mixed tiny/large packet groups to control padding overhead.
 */
package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.internal.ReusableHeapScratch;
import org.rx.net.transport.core.internal.vendor.rs.ReedSolomon;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * Systematic mode-1 Reed-Solomon group encoder.
 *
 * <p>Wire header (10 bytes):
 * {@code [verFlags:1B][groupId:4B][k:1B][m:1B][shardIdx:1B][len:2B]}
 * <ul>
 *   <li>Data shard: {@code verFlags = 0x10}, {@code k = 0, m = 0, shardIdx = 0..k-1, len = origPayloadLen},
 *       followed by exact unpadded payload bytes.</li>
 *   <li>Parity shard: {@code verFlags = 0x11}, {@code k = actualK, m = actualM, shardIdx = k..k+m-1, len = shardLen},
 *       followed by {@code shardLen} parity bytes computed over {@code [origLen:2B][payload][0-padding]}.</li>
 *   <li>Bypass frame: {@code verFlags = 0x12}, {@code groupId = 0, k = 0, m = 0, shardIdx = 0, len = origLen}.</li>
 * </ul>
 * </p>
 */
public final class FecGroupEncoder {
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 10;
    public static final int FLAG_PARITY = 1;
    public static final int FLAG_BYPASS = 1 << 1;
    public static final int FLAG_FEEDBACK = 1 << 2;
    public static final int VER_DATA = (VERSION << 4);
    public static final int VER_PARITY = (VERSION << 4) | FLAG_PARITY;
    public static final int VER_BYPASS = (VERSION << 4) | FLAG_BYPASS;
    public static final int VER_FEEDBACK = (VERSION << 4) | FLAG_FEEDBACK;

    private final ByteBufAllocator alloc;
    private final ReusableHeapScratch wireScratch = new ReusableHeapScratch();
    private final RsFecProfile profile;
    private final LongSupplier clockMillis;
    private final FecStats stats;
    private final RecoveryMemoryBudget.Slice memorySlice;

    private final byte[][] dataSlots;
    private final int[] dataSlotLens;
    private final byte[][] paritySlots;
    private long chargedSlotBytes;

    private int groupId = 1;
    private int bypassProbeSeq = 1;
    private int count;
    private int maxShardLen;
    private int minShardLen = Integer.MAX_VALUE;
    private long firstPacketMillis = -1L;
    private int maxPayloadBytes = 1400;
    private int wireHeadroom;
    private IntPredicate parityAcceptGate;

    public FecGroupEncoder(ByteBufAllocator alloc, RsFecProfile profile, LongSupplier clockMillis, FecStats stats) {
        this(alloc, profile, clockMillis, stats, null);
    }

    public FecGroupEncoder(ByteBufAllocator alloc, RsFecProfile profile, LongSupplier clockMillis,
                           FecStats stats, RecoveryMemoryBudget.Slice memorySlice) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.profile = profile;
        this.clockMillis = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        this.stats = stats == null ? new FecStats() : stats;
        this.memorySlice = memorySlice;
        this.dataSlots = new byte[profile.maxK()][];
        this.dataSlotLens = new int[profile.maxK()];
        this.paritySlots = new byte[Math.max(1, profile.maxM())][];
    }

    public void setWireHeadroom(int wireHeadroom) {
        this.wireHeadroom = Math.max(0, wireHeadroom);
    }

    public void setParityAcceptGate(IntPredicate gate) {
        this.parityAcceptGate = gate;
    }

    int kcpHeadroomBytes() {
        return wireHeadroom + HEADER_BYTES;
    }

    private ByteBuf allocWire(int bodyBytes) {
        return wireScratch.borrow(wireHeadroom + bodyBytes, wireHeadroom);
    }

    public void updateMaxPayloadBytes(int maxPayloadBytes) {
        this.maxPayloadBytes = Math.max(64, maxPayloadBytes);
    }

    public int pendingCount() {
        return count;
    }

    public long bufferedBytes() {
        if (count == 0) {
            return 0L;
        }
        long total = 0L;
        for (int i = 0; i < count; i++) {
            total += dataSlotLens[i];
        }
        return total;
    }

    public void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        encode(payload, bypassFec, wireOut, false);
    }

    void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut, boolean reservedPrefix) {
        int origLen = payload.readableBytes();
        stats.rawPackets++;
        stats.rawBytes += origLen;

        if (bypassFec || origLen == 0 || origLen > maxPayloadBytes) {
            wireOut.accept(originalWire(payload, reservedPrefix, VER_BYPASS, 0, 0));
            return;
        }
        if (profile.targetM() == 0) {
            // Clean-link parity bypass: stamp monotonic non-zero probe seq into VER_BYPASS groupId field
            // so decoder still detects loss gaps and emits VER_FEEDBACK to re-enable RS parity immediately.
            int seq = 0;
            if (profile.isAdaptiveThrottling()) {
                seq = bypassProbeSeq++;
                if (bypassProbeSeq == 0) {
                    bypassProbeSeq = 1;
                }
            }
            wireOut.accept(originalWire(payload, reservedPrefix, VER_BYPASS, seq, 0));
            return;
        }

        int encodedShardLen = 2 + origLen;
        // Padding guard for weak mode: avoid grouping tiny packets with MTU-sized packets.
        if (profile.paddingGuard() && count >= 4) {
            int candidateMax = Math.max(maxShardLen, encodedShardLen);
            int candidateMin = Math.min(minShardLen, encodedShardLen);
            if (candidateMax > candidateMin * 2 && candidateMax - candidateMin > 256) {
                flushParity(false, wireOut);
            }
        }

        if (count == 0) {
            firstPacketMillis = clockMillis.getAsLong();
            maxShardLen = 0;
            minShardLen = Integer.MAX_VALUE;
        }

        int idx = count;
        // 1. Emit systematic original packet IMMEDIATELY (zero added latency, zero padding on wire).
        wireOut.accept(originalWire(payload, reservedPrefix, VER_DATA, groupId, idx));

        // 2. Stage [origLen:2B][payload] into reusable slot buffer for RS parity generation.
        byte[] slot = dataSlots[idx];
        int needLen = Math.max(encodedShardLen, maxShardLen);
        if (slot == null || slot.length < encodedShardLen) {
            int delta = slot == null ? needLen : (needLen - slot.length);
            if (memorySlice != null && !memorySlice.tryReserve(delta)) {
                // Global recovery budget exhausted: systematic data packet was already sent;
                // flush already-staged siblings (if any) without allocating more parity slots.
                if (count > 0) {
                    flushParity(false, wireOut);
                }
                return;
            }
            chargedSlotBytes += delta;
            slot = new byte[needLen];
            dataSlots[idx] = slot;
        }
        slot[0] = (byte) ((origLen >>> 8) & 0xFF);
        slot[1] = (byte) (origLen & 0xFF);
        if (payload.hasArray()) {
            System.arraycopy(payload.array(), payload.arrayOffset() + payload.readerIndex(), slot, 2, origLen);
        } else {
            payload.getBytes(payload.readerIndex(), slot, 2, origLen);
        }
        dataSlotLens[idx] = encodedShardLen;
        if (encodedShardLen > maxShardLen) {
            maxShardLen = encodedShardLen;
        }
        if (encodedShardLen < minShardLen) {
            minShardLen = encodedShardLen;
        }
        count++;

        if (count >= profile.targetK() || profile.timeoutMillis() == 0) {
            flushParity(false, wireOut);
        }
    }

    public void tick(long nowMillis, Consumer<ByteBuf> wireOut) {
        if (count > 0 && firstPacketMillis >= 0 && (nowMillis - firstPacketMillis) >= profile.timeoutMillis()) {
            flushParity(true, wireOut);
        }
    }

    public long nextDelayMillis(long nowMillis) {
        if (count == 0 || firstPacketMillis < 0) {
            return -1L;
        }
        long due = firstPacketMillis + profile.timeoutMillis();
        return Math.max(0L, due - nowMillis);
    }

    public void flushParity(boolean fromDeadline, Consumer<ByteBuf> wireOut) {
        if (count == 0) {
            return;
        }
        int actualK = count;
        int actualM = profile.parityForActualK(actualK);
        int shardLen = maxShardLen;
        int gid = groupId;
        groupId++;
        if (groupId == 0) {
            groupId = 1;
        }
        count = 0;
        firstPacketMillis = -1L;
        maxShardLen = 0;
        minShardLen = Integer.MAX_VALUE;

        if (fromDeadline) {
            stats.deadlineFlushes++;
        }
        stats.lastEffectiveK = actualK;
        stats.lastEffectiveM = actualM;
        if (actualM <= 0 || shardLen <= 0) {
            return;
        }
        // Stream-lane pre-flight gate: scale down or skip parity BEFORE spending RS matrix-multiply
        // and AEAD seal CPU if the carrier pacing scheduler would immediately shed it.
        if (parityAcceptGate != null && !profile.isDatagramLane()) {
            int perParityWire = wireHeadroom + HEADER_BYTES + shardLen + 42;
            while (actualM > 0 && !parityAcceptGate.test(actualM * perParityWire)) {
                actualM--;
            }
            stats.lastEffectiveM = actualM;
            if (actualM <= 0) {
                return;
            }
        }

        long startNanos = System.nanoTime();
        // Pre-reserve any slot growth atomically before allocating; skip parity cleanly if global budget is full.
        long neededGrowth = 0L;
        for (int i = 0; i < actualK; i++) {
            byte[] slot = dataSlots[i];
            if (slot.length < shardLen) {
                neededGrowth += (shardLen - slot.length);
            }
        }
        for (int p = 0; p < actualM; p++) {
            byte[] pSlot = paritySlots[p];
            if (pSlot == null) {
                neededGrowth += shardLen;
            } else if (pSlot.length < shardLen) {
                neededGrowth += (shardLen - pSlot.length);
            }
        }
        if (neededGrowth > 0L && memorySlice != null) {
            if (!memorySlice.tryReserve(neededGrowth)) {
                return;
            }
            chargedSlotBytes += neededGrowth;
        }
        // Zero-pad shorter data shards in memory only, ensuring equal backing capacity >= shardLen.
        for (int i = 0; i < actualK; i++) {
            byte[] slot = dataSlots[i];
            int len = dataSlotLens[i];
            if (slot.length < shardLen) {
                slot = Arrays.copyOf(slot, shardLen);
                dataSlots[i] = slot;
            }
            if (len < shardLen) {
                Arrays.fill(slot, len, shardLen, (byte) 0);
                stats.paddingBytes += (shardLen - len);
            }
        }
        for (int p = 0; p < actualM; p++) {
            byte[] pSlot = paritySlots[p];
            if (pSlot == null || pSlot.length < shardLen) {
                paritySlots[p] = new byte[shardLen];
            }
        }

        ReedSolomon rs = ReedSolomon.cached(actualK, actualM);
        rs.encodeParity(dataSlots, paritySlots, 0, shardLen);
        stats.encodeNanos += Math.max(0L, System.nanoTime() - startNanos);

        for (int p = 0; p < actualM; p++) {
            ByteBuf parityWire = allocWire(HEADER_BYTES + shardLen);
            writeHeader(parityWire, VER_PARITY, gid, actualK, actualM, actualK + p, shardLen);
            parityWire.writeBytes(paritySlots[p], 0, shardLen);
            stats.parityPackets++;
            stats.parityBytes += HEADER_BYTES + shardLen;
            wireOut.accept(parityWire);
        }
    }

    private ByteBuf originalWire(ByteBuf payload, boolean reservedPrefix, int flags, int gid, int idx) {
        int len = payload.readableBytes();
        int start = payload.readerIndex() - kcpHeadroomBytes();
        boolean prepend = reservedPrefix && start >= 0 && !payload.isReadOnly()
                && payload.order() == ByteOrder.BIG_ENDIAN && payload.nioBufferCount() == 1;
        ByteBuf wire = prepend
                ? payload.retainedSlice(start, kcpHeadroomBytes() + len).setIndex(wireHeadroom, wireHeadroom)
                : allocWire(HEADER_BYTES + len);
        writeHeader(wire, flags, gid, 0, 0, idx, len);
        if (prepend) {
            wire.writerIndex(wire.writerIndex() + len);
        } else {
            wire.writeBytes(payload, payload.readerIndex(), len);
        }
        return wire;
    }

    private static void writeHeader(ByteBuf wire, int flags, int gid, int k, int m, int idx, int len) {
        wire.writeByte(flags);
        wire.writeInt(gid);
        wire.writeByte(k);
        wire.writeByte(m);
        wire.writeByte(idx);
        wire.writeShort(len);
    }

    public void resetEpoch() {
        count = 0;
        firstPacketMillis = -1L;
        maxShardLen = 0;
        minShardLen = Integer.MAX_VALUE;
        groupId = 1;
        bypassProbeSeq = 1;
    }

    public void close() {
        resetEpoch();
        wireScratch.close();
        Arrays.fill(dataSlots, null);
        Arrays.fill(paritySlots, null);
        if (memorySlice != null && chargedSlotBytes > 0L) {
            long toRelease = chargedSlotBytes;
            chargedSlotBytes = 0L;
            memorySlice.release(toRelease);
        }
    }
}
