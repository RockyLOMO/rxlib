package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.function.BooleanSupplier;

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
        private final RecoveryMemoryBudget.Slice memorySlice;
        private ByteBuf acc;
        private int chargedAccBytes;
        private long rxCursor;
        private boolean rxCursorInitialized;
        private boolean closed;

        public Decoder(ByteBufAllocator alloc) {
            this(alloc, null);
        }

        public Decoder(ByteBufAllocator alloc, RecoveryMemoryBudget.Slice memorySlice) {
            this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
            this.memorySlice = memorySlice;
        }

        public void resetEpoch(long expectedStartOffset) {
            releaseAcc();
            rxCursor = expectedStartOffset;
            rxCursorInitialized = false;
        }

        public int bufferedBytes() {
            return acc == null ? 0 : acc.readableBytes();
        }

        public boolean hasBufferedData() {
            return acc != null && acc.isReadable();
        }

        /**
         * Appends newly received reliable stream bytes and dispatches all complete frames to {@code listener}.
         * Does not release {@code chunk}.
         */
        public void feed(ByteBuf chunk, FrameListener listener) {
            feed(chunk, listener, null);
        }

        /**
         * Appends newly received reliable stream bytes and dispatches complete frames while {@code canDeliverData}
         * permits inbound data delivery. Any remaining bytes stay buffered in {@code acc} (charged to budget)
         * until {@link #drainBuffered(FrameListener, BooleanSupplier)} is called.
         */
        public void feed(ByteBuf chunk, FrameListener listener, BooleanSupplier canDeliverData) {
            if (closed || chunk == null || !chunk.isReadable()) {
                return;
            }
            ByteBuf buf;
            if (acc == null || !acc.isReadable()) {
                releaseAcc();
                buf = chunk;
            } else {
                int add = chunk.readableBytes();
                reserveAccBytes(add);
                if (acc.refCnt() > 1) {
                    int oldRem = acc.readableBytes();
                    ByteBuf fresh = alloc.ioBuffer(oldRem + add);
                    fresh.writeBytes(acc, acc.readerIndex(), oldRem);
                    fresh.writeBytes(chunk, chunk.readerIndex(), add);
                    acc.release();
                    acc = fresh;
                } else {
                    acc.writeBytes(chunk, chunk.readerIndex(), add);
                }
                buf = acc;
            }

            int startReader = buf.readerIndex();
            try {
                decodeAvailable(buf, listener, canDeliverData);
            } finally {
                if (buf == chunk) {
                    int leftover = buf.readableBytes();
                    if (leftover > 0 && !closed) {
                        reserveAccBytes(leftover);
                        acc = alloc.ioBuffer(Math.max(256, leftover));
                        acc.writeBytes(buf, buf.readerIndex(), leftover);
                    }
                    buf.readerIndex(startReader + (buf.writerIndex() - startReader));
                } else {
                    compactOrReleaseAcc();
                }
            }
        }

        /**
         * Drains frames previously paused inside {@code acc} once the consumer resumes reading.
         */
        public void drainBuffered(FrameListener listener, BooleanSupplier canDeliverData) {
            if (closed || acc == null || !acc.isReadable()) {
                return;
            }
            try {
                decodeAvailable(acc, listener, canDeliverData);
            } finally {
                compactOrReleaseAcc();
            }
        }

        private void reserveAccBytes(int delta) {
            if (memorySlice == null || delta <= 0) {
                return;
            }
            if (memorySlice.tryReserve(delta) || memorySlice.tryReserveControl(delta)) {
                chargedAccBytes += delta;
            }
        }

        private void compactOrReleaseAcc() {
            if (acc == null) {
                return;
            }
            if (!acc.isReadable()) {
                releaseAcc();
                return;
            }
            if (acc.readerIndex() > 4096) {
                if (acc.refCnt() == 1) {
                    acc.discardSomeReadBytes();
                } else {
                    int rem = acc.readableBytes();
                    ByteBuf fresh = alloc.ioBuffer(Math.max(256, rem));
                    fresh.writeBytes(acc, acc.readerIndex(), rem);
                    acc.release();
                    acc = fresh;
                }
            }
            int cur = acc.readableBytes();
            if (memorySlice != null && chargedAccBytes > cur) {
                int diff = chargedAccBytes - cur;
                chargedAccBytes = cur;
                memorySlice.release(diff);
            }
        }

        private void releaseAcc() {
            if (acc != null) {
                acc.release();
                acc = null;
            }
            if (memorySlice != null && chargedAccBytes > 0) {
                int toRelease = chargedAccBytes;
                chargedAccBytes = 0;
                memorySlice.release(toRelease);
            }
        }

        private void decodeAvailable(ByteBuf buf, FrameListener listener, BooleanSupplier canDeliverData) {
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
                    if (canDeliverData != null && !canDeliverData.getAsBoolean()) {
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
                    if (canDeliverData != null && !canDeliverData.getAsBoolean()) {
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
            releaseAcc();
        }
    }
}
