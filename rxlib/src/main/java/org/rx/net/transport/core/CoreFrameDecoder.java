package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.TooLongFrameException;

import java.io.IOException;
import java.util.List;

/**
 * Overflow-safe frame decoder for Transport Core's wire frame format:
 * {@code [bodyLen:4B][frameType:1B][payload:(bodyLen - 1)B]}.
 * <p>
 * Reserves {@code 4L + bodyLen} bytes from the optional inbound {@link FrameMemoryBudget}
 * immediately after reading the length header and guarantees single release on handoff, error,
 * stream close, or handler removal.
 */
final class CoreFrameDecoder extends ByteToMessageDecoder {
    private static final int LENGTH_FIELD_BYTES = 4;

    private final long maxBodyBytes;
    private final FrameMemoryBudget inboundBudget;
    private int pendingBodyBytes = -1;
    private long reservedBytes;

    CoreFrameDecoder(int maxFrameBytes, FrameMemoryBudget inboundBudget) {
        if (maxFrameBytes <= 0) {
            throw new IllegalArgumentException("maxFrameBytes must be positive: " + maxFrameBytes);
        }
        // Payload limit + 1 byte frame type (total wire frame <= maxFrameBytes + 5L).
        this.maxBodyBytes = (long) maxFrameBytes + 1L;
        this.inboundBudget = inboundBudget;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (pendingBodyBytes < 0) {
            if (in.readableBytes() < LENGTH_FIELD_BYTES) {
                return;
            }
            long bodyLen = in.getUnsignedInt(in.readerIndex());
            if (bodyLen < 1L) {
                in.skipBytes(in.readableBytes());
                ctx.close();
                throw new CorruptedFrameException("Invalid Transport Core frame body length: " + bodyLen);
            }
            if (bodyLen > maxBodyBytes) {
                in.skipBytes(in.readableBytes());
                ctx.close();
                throw new TooLongFrameException("Transport Core frame body exceeds limit: " + bodyLen + " > " + maxBodyBytes);
            }
            long frameTotalBytes = LENGTH_FIELD_BYTES + bodyLen;
            if (inboundBudget != null && !inboundBudget.tryReserve(frameTotalBytes)) {
                in.skipBytes(in.readableBytes());
                ctx.close();
                throw new IOException("Inbound frame memory budget exceeded: " + frameTotalBytes);
            }
            in.skipBytes(LENGTH_FIELD_BYTES);
            pendingBodyBytes = (int) bodyLen;
            reservedBytes = inboundBudget != null ? frameTotalBytes : 0L;
        }
        if (in.readableBytes() < pendingBodyBytes) {
            return;
        }
        int bodyLen = pendingBodyBytes;
        pendingBodyBytes = -1;
        ByteBuf frame = in.readRetainedSlice(bodyLen);
        releaseReserved();
        out.add(frame);
    }

    private void releaseReserved() {
        long toRelease = reservedBytes;
        if (toRelease > 0L) {
            reservedBytes = 0L;
            if (inboundBudget != null) {
                inboundBudget.release(toRelease);
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        pendingBodyBytes = -1;
        releaseReserved();
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        pendingBodyBytes = -1;
        releaseReserved();
        super.exceptionCaught(ctx, cause);
    }

    @Override
    protected void handlerRemoved0(ChannelHandlerContext ctx) {
        pendingBodyBytes = -1;
        releaseReserved();
    }
}
