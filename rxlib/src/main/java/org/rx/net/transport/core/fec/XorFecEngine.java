package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.rss.udp.AdaptiveUdpFec;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * {@code daily} profile adaptive single-parity XOR FEC adapter delegating to {@link AdaptiveUdpFec},
 * decoupled from legacy TCP repair so ARQ handles any residual loss over pure UDP.
 */
public final class XorFecEngine implements FecEngine {
    private static final int BYPASS_TAG = 0xFE;

    private final ByteBufAllocator alloc;
    private final LongSupplier clockNanos;
    private final int wireOverheadBytes;
    private final FecStats stats = new FecStats();

    private AdaptiveUdpFec fec;
    private boolean closed;

    public XorFecEngine(ByteBufAllocator alloc, LongSupplier clockMillis, int wireOverheadBytes) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.clockNanos = clockMillis == null
                ? System::nanoTime
                : () -> TimeUnit.MILLISECONDS.toNanos(clockMillis.getAsLong());
        this.wireOverheadBytes = Math.max(0, wireOverheadBytes);
        this.fec = new AdaptiveUdpFec(this.alloc, this.clockNanos, false, this.wireOverheadBytes);
    }

    @Override
    public int maxOverheadBytes() {
        return AdaptiveUdpFec.MAX_OVERHEAD;
    }

    @Override
    public boolean isParityOrExtraCopy(ByteBuf wirePayload) {
        return wirePayload != null && wirePayload.isReadable()
                && wirePayload.getUnsignedByte(wirePayload.readerIndex()) == 2;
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
            out.writeByte(BYPASS_TAG);
            out.writeBytes(payload, payload.readerIndex(), len);
            wireOut.accept(out);
            return;
        }
        long start = System.nanoTime();
        long prevParity = fec.parityBytes;
        fec.write(payload, wireOut);
        long addedParity = fec.parityBytes - prevParity;
        if (addedParity > 0) {
            stats.parityPackets++;
            stats.parityBytes += addedParity;
        }
        stats.encodeNanos += Math.max(0L, System.nanoTime() - start);
    }

    @Override
    public void decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        if (closed || wirePacket == null || !wirePacket.isReadable()) {
            return;
        }
        int ridx = wirePacket.readerIndex();
        int first = wirePacket.getUnsignedByte(ridx);
        if (first == BYPASS_TAG) {
            int len = wirePacket.readableBytes() - 1;
            ByteBuf out = alloc.ioBuffer(len);
            out.writeBytes(wirePacket, ridx + 1, len);
            appOut.accept(out);
            return;
        }
        long start = System.nanoTime();
        long[] prevRecovered = {fec.recoveredDataCount()};
        fec.read(wirePacket, buf -> {
            long cur = fec.recoveredDataCount();
            if (cur > prevRecovered[0]) {
                stats.recoveredPackets += (cur - prevRecovered[0]);
                stats.recoveredBytes += buf.readableBytes();
                prevRecovered[0] = cur;
            }
            appOut.accept(buf);
        }, controlOut);
        stats.decodeNanos += Math.max(0L, System.nanoTime() - start);
    }

    @Override
    public void onControl(ByteBuf controlPacket, Consumer<ByteBuf> wireOut) {
        if (closed || controlPacket == null || !controlPacket.isReadable()) {
            return;
        }
        fec.read(controlPacket, ByteBuf::release, wireOut);
    }

    @Override
    public void tick(long nowMillis, Consumer<ByteBuf> wireOut) {
        if (closed) {
            return;
        }
        long prevParity = fec.parityBytes;
        fec.tick(wireOut);
        long addedParity = fec.parityBytes - prevParity;
        if (addedParity > 0) {
            stats.parityPackets++;
            stats.parityBytes += addedParity;
            stats.deadlineFlushes++;
        }
    }

    @Override
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        long delay = fec.nextDelayMillis();
        long cleanup = fec.nextIdleCleanupDelayMillis();
        if (delay < 0) {
            return cleanup;
        }
        return cleanup < 0 ? delay : Math.min(delay, cleanup);
    }

    @Override
    public void resetEpoch() {
        if (closed) {
            return;
        }
        fec.close();
        fec = new AdaptiveUdpFec(alloc, clockNanos, false, wireOverheadBytes);
    }

    @Override
    public long bufferedBytes() {
        return closed || fec == null ? 0L : fec.cachedCapacityBytes();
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
        fec.close();
    }
}
