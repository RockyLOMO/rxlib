package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.rss.udp.AdaptiveUdpReplication;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * {@code game-replication} profile adapter around {@link AdaptiveUdpReplication} (1-3 adaptive copies,
 * immediate first-copy delivery, deduplication, per-session and global extra-copy rate budgets,
 * and optional inter-copy spacing 0/1/2ms to survive short micro-bursts; never stacked with RS or XOR).
 */
public final class ReplicationFecEngine implements FecEngine {
    private static final int BYPASS_COPY_TAG = 0xFE;
    private static final int MAX_DELAYED_COPIES = 64;

    private static final class DelayedCopy {
        final long dueMillis;
        final long order;
        final ByteBuf packet;

        DelayedCopy(long dueMillis, long order, ByteBuf packet) {
            this.dueMillis = dueMillis;
            this.order = order;
            this.packet = packet;
        }
    }

    private static final Comparator<DelayedCopy> DELAYED_COPY_ORDER = (a, b) -> {
        int cmp = Long.compare(a.dueMillis, b.dueMillis);
        return cmp != 0 ? cmp : Long.compare(a.order, b.order);
    };

    private final ByteBufAllocator alloc;
    private final LongSupplier clockMillis;
    private final LongSupplier clockNanos;
    private final int wireOverheadBytes;
    private final int copySpacingMillis;
    private final AtomicLong globalBudget;
    private final FecStats stats = new FecStats();
    private final PriorityQueue<DelayedCopy> delayedCopies = new PriorityQueue<>(16, DELAYED_COPY_ORDER);
    private long delayedOrderSeq;

    private AdaptiveUdpReplication replication;
    private boolean writable = true;
    private boolean closed;

    public ReplicationFecEngine(ByteBufAllocator alloc, LongSupplier clockMillis,
                                int wireOverheadBytes, int copySpacingMillis, AtomicLong globalBudget) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        if (clockMillis == null) {
            this.clockNanos = System::nanoTime;
            this.clockMillis = () -> System.nanoTime() / 1_000_000L;
            this.globalBudget = globalBudget == null ? AdaptiveUdpReplication.GLOBAL_EXTRAS : globalBudget;
        } else {
            this.clockMillis = clockMillis;
            this.clockNanos = () -> TimeUnit.MILLISECONDS.toNanos(clockMillis.getAsLong());
            this.globalBudget = globalBudget == null
                    ? new AtomicLong(TimeUnit.MILLISECONDS.toNanos(clockMillis.getAsLong()))
                    : globalBudget;
        }
        this.wireOverheadBytes = Math.max(0, wireOverheadBytes);
        this.copySpacingMillis = Math.max(0, Math.min(5, copySpacingMillis));
        this.replication = new AdaptiveUdpReplication(this.globalBudget);
    }

    public ReplicationFecEngine(ByteBufAllocator alloc, LongSupplier clockMillis, int wireOverheadBytes) {
        this(alloc, clockMillis, wireOverheadBytes, 0, null);
    }

    public void setWritable(boolean writable) {
        this.writable = writable;
    }

    public int currentCopies() {
        return replication.copies;
    }

    public void setInitialCopiesForTest(int copies) {
        replication.copies = Math.max(1, Math.min(3, copies));
    }

    public int copySpacingMillis() {
        return copySpacingMillis;
    }

    @Override
    public int maxOverheadBytes() {
        return AdaptiveUdpReplication.DATA_HEADER;
    }

    @Override
    public boolean isParityOrExtraCopy(ByteBuf wirePayload) {
        if (wirePayload == null || !wirePayload.isReadable()) {
            return false;
        }
        int copyIdx = wirePayload.getUnsignedByte(wirePayload.readerIndex());
        return copyIdx > 0 && copyIdx < BYPASS_COPY_TAG;
    }

    @Override
    public void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        if (closed || payload == null) {
            return;
        }
        int len = payload.readableBytes();
        stats.rawPackets++;
        stats.rawBytes += len;
        if (bypassFec) {
            ByteBuf out = alloc.ioBuffer(1 + len);
            out.writeByte(BYPASS_COPY_TAG);
            out.writeBytes(payload, payload.readerIndex(), len);
            wireOut.accept(out);
            return;
        }

        long nowMillis = clockMillis.getAsLong();
        long nowNanos = clockNanos.getAsLong();
        int seq = replication.begin(nowNanos);
        int wireBytes = wireOverheadBytes + AdaptiveUdpReplication.DATA_HEADER + len;

        // Always send copy 0 immediately!
        wireOut.accept(buildCopy(0, seq, payload, len));

        int copies = replication.copies;
        for (int copy = 1; copy < copies; copy++) {
            if (!replication.extra(seq, wireBytes, writable, nowNanos)) {
                break;
            }
            ByteBuf dup = buildCopy(copy, seq, payload, len);
            stats.parityPackets++;
            stats.parityBytes += dup.readableBytes();
            if (copySpacingMillis <= 0 || delayedCopies.size() >= MAX_DELAYED_COPIES) {
                wireOut.accept(dup);
            } else {
                delayedCopies.offer(new DelayedCopy(nowMillis + (long) copy * copySpacingMillis, ++delayedOrderSeq, dup));
            }
        }
    }

    private ByteBuf buildCopy(int copyIdx, int seq, ByteBuf payload, int len) {
        ByteBuf out = alloc.ioBuffer(AdaptiveUdpReplication.DATA_HEADER + len);
        out.writeByte(copyIdx);
        out.writeInt(seq);
        if (len > 0) {
            out.writeBytes(payload, payload.readerIndex(), len);
        }
        return out;
    }

    @Override
    public void decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        if (closed || wirePacket == null || !wirePacket.isReadable()) {
            return;
        }
        int pos = wirePacket.readerIndex();
        int first = wirePacket.getUnsignedByte(pos);
        if (first == BYPASS_COPY_TAG) {
            int len = wirePacket.readableBytes() - 1;
            ByteBuf out = alloc.ioBuffer(len);
            if (len > 0) {
                out.writeBytes(wirePacket, pos + 1, len);
            }
            appOut.accept(out);
            return;
        }

        long prevUnique = replication.receivedUnique;
        long nowNanos = clockNanos.getAsLong();
        int payloadLen = Math.max(0, wirePacket.readableBytes() - AdaptiveUdpReplication.DATA_HEADER);
        replication.read(wirePacket, alloc, nowNanos, writable, appOut, controlOut);
        if (first > 0 && first < AdaptiveUdpReplication.REPORT && replication.receivedUnique > prevUnique) {
            // A redundant copy won the race (original copy 0 was lost or late)!
            stats.replicationHits++;
            stats.recoveredPackets++;
            stats.recoveredBytes += payloadLen;
        }
    }

    @Override
    public void tick(long nowMillis, Consumer<ByteBuf> wireOut) {
        if (closed) {
            return;
        }
        while (!delayedCopies.isEmpty() && delayedCopies.peek().dueMillis <= nowMillis) {
            DelayedCopy dc = delayedCopies.poll();
            wireOut.accept(dc.packet);
        }
    }

    @Override
    public long nextDelayMillis(long nowMillis) {
        if (closed || delayedCopies.isEmpty()) {
            return -1L;
        }
        return Math.max(0L, delayedCopies.peek().dueMillis - nowMillis);
    }

    @Override
    public void resetEpoch() {
        clearDelayedCopies();
        replication.close();
        replication = new AdaptiveUdpReplication(globalBudget);
    }

    private void clearDelayedCopies() {
        while (!delayedCopies.isEmpty()) {
            delayedCopies.poll().packet.release();
        }
    }

    @Override
    public long bufferedBytes() {
        long bytes = 0L;
        for (DelayedCopy dc : delayedCopies) {
            bytes += dc.packet.readableBytes();
        }
        return bytes;
    }

    @Override
    public FecStats stats() {
        return stats;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        clearDelayedCopies();
        replication.close();
    }
}
