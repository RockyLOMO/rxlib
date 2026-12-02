package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.function.Consumer;

/**
 * Pass-through no-op FEC engine (used for pure KCP benchmarking and control bypass).
 */
public final class NoopFecEngine implements FecEngine {
    private final ByteBufAllocator alloc;
    private final FecStats stats = new FecStats();

    public NoopFecEngine(ByteBufAllocator alloc) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
    }

    @Override
    public int maxOverheadBytes() {
        return 0;
    }

    @Override
    public void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        int len = payload.readableBytes();
        ByteBuf out = alloc.ioBuffer(len);
        out.writeBytes(payload, payload.readerIndex(), len);
        stats.rawPackets++;
        stats.rawBytes += len;
        wireOut.accept(out);
    }

    @Override
    public void decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        int len = wirePacket.readableBytes();
        ByteBuf out = alloc.ioBuffer(len);
        out.writeBytes(wirePacket, wirePacket.readerIndex(), len);
        appOut.accept(out);
    }

    @Override
    public void tick(long nowMillis, Consumer<ByteBuf> wireOut) {
    }

    @Override
    public long nextDelayMillis(long nowMillis) {
        return -1L;
    }

    @Override
    public void resetEpoch() {
    }

    @Override
    public FecStats stats() {
        return stats;
    }

    @Override
    public void close() {
    }
}
