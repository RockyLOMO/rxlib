package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

/**
 * Compact framing protocol carried inside an ordered reliable byte stream (KCP in UDP epochs or
 * TCP in fallback epochs) to carry monotonic stream offsets, application delivery ACKs, FIN, and RESET.
 */
public final class StreamFrameCodec {
    public static final int TYPE_DATA_CONT = 1;
    public static final int TYPE_DATA_AT = 2;
    public static final int TYPE_DELIVERY_ACK = 3;
    public static final int TYPE_FIN = 4;
    public static final int TYPE_RESET = 5;

    public static final int ACK_FLAG_FIN = 1;
    public static final int MAX_CHUNK_BYTES = 16384;

    private StreamFrameCodec() {
    }

    public static void writeDataCont(ByteBuf out, ByteBuf payload, int readerIndex, int len) {
        if (len <= 0 || len > MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Invalid chunk length: " + len);
        }
        out.writeByte(TYPE_DATA_CONT);
        out.writeShort(len);
        out.writeBytes(payload, readerIndex, len);
    }

    public static void writeDataAt(ByteBuf out, long offset, ByteBuf payload, int readerIndex, int len) {
        if (len <= 0 || len > MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Invalid chunk length: " + len);
        }
        out.writeByte(TYPE_DATA_AT);
        out.writeLong(offset);
        out.writeShort(len);
        out.writeBytes(payload, readerIndex, len);
    }

    public static void writeDeliveryAck(ByteBuf out, long deliveredOffset, boolean finAck) {
        out.writeByte(TYPE_DELIVERY_ACK);
        out.writeByte(finAck ? ACK_FLAG_FIN : 0);
        out.writeLong(deliveredOffset);
    }

    public static void writeFin(ByteBuf out, long finOffset) {
        out.writeByte(TYPE_FIN);
        out.writeLong(finOffset);
    }

    public static void writeReset(ByteBuf out, int reasonCode) {
        out.writeByte(TYPE_RESET);
        out.writeInt(reasonCode);
    }

    public interface FrameListener {
        void onData(long offset, ByteBuf payload);

        void onDeliveryAck(long deliveredOffset, boolean finAck);

        void onFin(long finOffset);

        void onReset(int reasonCode);
    }

    /**
     * Stateful incremental byte-stream decoder for {@link StreamFrameCodec} frames.
     * Single-threaded (EventLoop confined).
     */
    public static final class Decoder implements AutoCloseable {
        private final ByteBufAllocator alloc;
        private ByteBuf acc;
        private long rxCursor;
        private boolean rxCursorInitialized;
        private boolean closed;

        public Decoder(ByteBufAllocator alloc) {
            this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        }

        public void resetEpoch(long expectedStartOffset) {
            if (acc != null) {
                acc.clear();
            }
            rxCursor = expectedStartOffset;
            rxCursorInitialized = false;
        }

        public int bufferedBytes() {
            return acc == null ? 0 : acc.readableBytes();
        }

        /**
         * Appends newly received reliable stream bytes and dispatches all complete frames to {@code listener}.
         * Does not release {@code chunk}.
         */
        public void feed(ByteBuf chunk, FrameListener listener) {
            if (closed || chunk == null || !chunk.isReadable()) {
                return;
            }
            ByteBuf buf;
            if (acc == null || !acc.isReadable()) {
                if (acc != null) {
                    acc.release();
                    acc = null;
                }
                buf = chunk;
            } else {
                acc.writeBytes(chunk, chunk.readerIndex(), chunk.readableBytes());
                buf = acc;
            }

            int startReader = buf.readerIndex();
            try {
                decodeAvailable(buf, listener);
            } finally {
                if (buf == chunk) {
                    int leftover = buf.readableBytes();
                    if (leftover > 0 && !closed) {
                        acc = alloc.ioBuffer(Math.max(256, leftover));
                        acc.writeBytes(buf, buf.readerIndex(), leftover);
                    }
                    // Restore caller readerIndex semantics: advance consumed or leave intact?
                    // Advance caller's readerIndex to end so caller sees full consumption.
                    buf.readerIndex(startReader + (buf.writerIndex() - startReader));
                } else {
                    if (!acc.isReadable()) {
                        acc.release();
                        acc = null;
                    } else if (acc.readerIndex() > 4096) {
                        acc.discardSomeReadBytes();
                    }
                }
            }
        }

        private void decodeAvailable(ByteBuf buf, FrameListener listener) {
            while (!closed && buf.isReadable()) {
                int ridx = buf.readerIndex();
                int readable = buf.readableBytes();
                int type = buf.getUnsignedByte(ridx);
                if (type == TYPE_DATA_CONT) {
                    if (readable < 3) {
                        return;
                    }
                    int len = buf.getUnsignedShort(ridx + 1);
                    if (len <= 0 || len > MAX_CHUNK_BYTES) {
                        throw new IllegalStateException("Invalid DATA_CONT length: " + len);
                    }
                    if (readable < 3 + len) {
                        return;
                    }
                    if (!rxCursorInitialized) {
                        rxCursorInitialized = true;
                    }
                    buf.skipBytes(3);
                    ByteBuf slice = buf.readSlice(len);
                    long offset = rxCursor;
                    rxCursor += len;
                    listener.onData(offset, slice);
                } else if (type == TYPE_DATA_AT) {
                    if (readable < 11) {
                        return;
                    }
                    long offset = buf.getLong(ridx + 1);
                    int len = buf.getUnsignedShort(ridx + 9);
                    if (offset < 0 || len <= 0 || len > MAX_CHUNK_BYTES) {
                        throw new IllegalStateException("Invalid DATA_AT header: offset=" + offset + ", len=" + len);
                    }
                    if (readable < 11 + len) {
                        return;
                    }
                    buf.skipBytes(11);
                    ByteBuf slice = buf.readSlice(len);
                    rxCursor = offset + len;
                    rxCursorInitialized = true;
                    listener.onData(offset, slice);
                } else if (type == TYPE_DELIVERY_ACK) {
                    if (readable < 10) {
                        return;
                    }
                    int flags = buf.getUnsignedByte(ridx + 1);
                    long ackedOffset = buf.getLong(ridx + 2);
                    buf.skipBytes(10);
                    listener.onDeliveryAck(ackedOffset, (flags & ACK_FLAG_FIN) != 0);
                } else if (type == TYPE_FIN) {
                    if (readable < 9) {
                        return;
                    }
                    long finOffset = buf.getLong(ridx + 1);
                    buf.skipBytes(9);
                    listener.onFin(finOffset);
                } else if (type == TYPE_RESET) {
                    if (readable < 5) {
                        return;
                    }
                    int code = buf.getInt(ridx + 1);
                    buf.skipBytes(5);
                    listener.onReset(code);
                } else {
                    throw new IllegalStateException("Unknown stream frame type: " + type);
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            if (acc != null) {
                acc.release();
                acc = null;
            }
        }
    }
}
