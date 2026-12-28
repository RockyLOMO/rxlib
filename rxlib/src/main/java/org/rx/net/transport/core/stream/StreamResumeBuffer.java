package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Upper-layer monotonic stream offset & bounded resume buffer sitting above KCP and TCP fallback.
 *
 * <p>KCP ACKs confirm transport reception within a single epoch only; this buffer tracks true
 * application delivery offsets so UDP &lt;-&gt; TCP epoch switches resume without data loss or
 * duplicate delivery, including bidirectional FIN and RESET state.</p>
 */
public final class StreamResumeBuffer implements AutoCloseable {
    public static final class Chunk {
        final long offset;
        final ByteBuf payload;

        Chunk(long offset, ByteBuf payload) {
            this.offset = offset;
            this.payload = payload;
        }

        public long offset() {
            return offset;
        }

        public int length() {
            return payload.readableBytes();
        }

        public ByteBuf payload() {
            return payload;
        }
    }

    private final ByteBufAllocator alloc;
    private final long maxBufferedBytes;
    private final Deque<Chunk> unconfirmed = new ArrayDeque<>();

    private long txConfirmedOffset;
    private long txNextOffset;
    private long bufferedBytes;

    private boolean localFin;
    private long localFinOffset = -1L;
    private boolean localFinConfirmed;

    private long rxDeliveredOffset;
    private boolean remoteFin;
    private long remoteFinOffset = -1L;
    private boolean remoteFinDelivered;

    private boolean reset;
    private int resetCode;
    private boolean closed;

    public StreamResumeBuffer(ByteBufAllocator alloc, long maxBufferedBytes) {
        if (maxBufferedBytes <= 0) {
            throw new IllegalArgumentException("maxBufferedBytes must be > 0");
        }
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.maxBufferedBytes = maxBufferedBytes;
    }

    public long maxBufferedBytes() {
        return maxBufferedBytes;
    }

    public long bufferedBytes() {
        return bufferedBytes;
    }

    public long remainingCapacity() {
        long rem = maxBufferedBytes - bufferedBytes;
        return rem > 0 ? rem : 0;
    }

    public long txConfirmedOffset() {
        return txConfirmedOffset;
    }

    public long txNextOffset() {
        return txNextOffset;
    }

    public long rxDeliveredOffset() {
        return rxDeliveredOffset;
    }

    public boolean isLocalFin() {
        return localFin;
    }

    public long localFinOffset() {
        return localFinOffset;
    }

    public boolean isLocalFinConfirmed() {
        return localFinConfirmed;
    }

    public boolean isRemoteFin() {
        return remoteFin;
    }

    public long remoteFinOffset() {
        return remoteFinOffset;
    }

    public boolean isRemoteFinDelivered() {
        return remoteFinDelivered;
    }

    public boolean isReset() {
        return reset;
    }

    public int resetCode() {
        return resetCode;
    }

    public boolean hasUnconfirmedData() {
        return bufferedBytes > 0 || (localFin && !localFinConfirmed);
    }

    /**
     * Appends outbound application bytes to the resume buffer and returns the assigned start offset.
     * Copies {@code data} into a compact pooled buffer (does not release {@code data}).
     * Returns {@code -1} if closed, FIN/RESET already set, or buffer capacity would be exceeded.
     */
    public long appendOutbound(ByteBuf data) {
        if (closed || localFin || reset || data == null) {
            return -1L;
        }
        if (!data.isReadable()) {
            return txNextOffset;
        }
        Chunk chunk = appendOutboundChunk(data);
        return chunk == null ? -1L : chunk.offset;
    }

    /**
     * Package-private helper returning the newly appended immutable pooled heap {@link Chunk}
     * so {@link KcpEngine} can retain full-MSS zero-copy slices directly into {@code KcpCore}.
     */
    Chunk appendOutboundChunk(ByteBuf data) {
        if (closed || localFin || reset || data == null) {
            return null;
        }
        int len = data.readableBytes();
        if (len == 0 || bufferedBytes + len > maxBufferedBytes) {
            return null;
        }
        ByteBuf copy = alloc.ioBuffer(len);
        copy.writeBytes(data, data.readerIndex(), len);
        long startOffset = txNextOffset;
        Chunk chunk = new Chunk(startOffset, copy);
        unconfirmed.addLast(chunk);
        txNextOffset += len;
        bufferedBytes += len;
        return chunk;
    }

    /**
     * Marks outbound half-close (FIN) at the current {@link #txNextOffset()}.
     */
    public long markLocalFin() {
        if (closed || reset) {
            return -1L;
        }
        if (!localFin) {
            localFin = true;
            localFinOffset = txNextOffset;
            if (txConfirmedOffset >= localFinOffset && unconfirmed.isEmpty()) {
                // Still wait for explicit FIN acknowledgement or confirmed offset >= finOffset?
                // Keep localFinConfirmed false until confirmLocalFin() or confirmDelivered beyond/at FIN.
            }
        }
        return localFinOffset;
    }

    public void markReset(int code) {
        if (!reset) {
            reset = true;
            resetCode = code;
        }
    }

    /**
     * Advances confirmed outbound offset based on peer's cumulative application delivery ACK,
     * releasing all fully confirmed chunks.
     *
     * @return number of bytes released from the resume buffer.
     */
    public long confirmDelivered(long peerDeliveredOffset) {
        if (closed || peerDeliveredOffset <= txConfirmedOffset) {
            return 0L;
        }
        long clamped = Math.min(peerDeliveredOffset, txNextOffset);
        if (clamped <= txConfirmedOffset) {
            return 0L;
        }
        txConfirmedOffset = clamped;
        long freed = 0L;
        while (!unconfirmed.isEmpty()) {
            Chunk head = unconfirmed.peekFirst();
            int len = head.payload.readableBytes();
            long end = head.offset + len;
            if (end <= txConfirmedOffset) {
                unconfirmed.pollFirst();
                head.payload.release();
                bufferedBytes -= len;
                freed += len;
            } else if (head.offset < txConfirmedOffset) {
                int trim = (int) (txConfirmedOffset - head.offset);
                head.payload.skipBytes(trim);
                unconfirmed.pollFirst();
                unconfirmed.addFirst(new Chunk(txConfirmedOffset, head.payload));
                bufferedBytes -= trim;
                freed += trim;
                break;
            } else {
                break;
            }
        }
        return freed;
    }

    public void confirmLocalFin() {
        if (localFin && txConfirmedOffset >= localFinOffset) {
            localFinConfirmed = true;
        }
    }

    /**
     * Iterates over all unconfirmed bytes starting at {@code fromOffset} (used on epoch switch
     * to replay unconfirmed bytes over the new transport path).
     * Consumer receives a temporary read-only slice view (must NOT release the passed ByteBuf).
     */
    public void replayFrom(long fromOffset, ReplayConsumer consumer) {
        if (closed || consumer == null) {
            return;
        }
        confirmDelivered(fromOffset);
        long cursor = Math.max(fromOffset, txConfirmedOffset);
        for (Chunk chunk : unconfirmed) {
            int len = chunk.payload.readableBytes();
            long end = chunk.offset + len;
            if (end <= cursor) {
                continue;
            }
            int skip = chunk.offset < cursor ? (int) (cursor - chunk.offset) : 0;
            int sendLen = len - skip;
            consumer.onChunk(chunk.offset + skip, chunk.payload, chunk.payload.readerIndex() + skip, sendLen);
            cursor = end;
        }
    }

    /**
     * Deduplicates and validates an inbound stream payload slice against {@link #rxDeliveredOffset}.
     *
     * <p>Returns a retained slice (or newly allocated compact copy) containing ONLY undelivered bytes
     * strictly contiguous at {@link #rxDeliveredOffset}, advancing {@link #rxDeliveredOffset}.
     * Returns {@code null} if the entire slice was already delivered (duplicate across switch).</p>
     *
     * @throws IllegalStateException if {@code offset > rxDeliveredOffset} (gap violation inside ordered transport).
     */
    public ByteBuf acceptInbound(long offset, ByteBuf payload) {
        if (closed || reset || payload == null) {
            return null;
        }
        int len = payload.readableBytes();
        if (len == 0) {
            return null;
        }
        if (offset > rxDeliveredOffset) {
            throw new IllegalStateException("Stream gap: offset=" + offset + " > rxDeliveredOffset=" + rxDeliveredOffset);
        }
        long end = offset + len;
        if (end <= rxDeliveredOffset) {
            // Pure duplicate from prior epoch.
            return null;
        }
        int skip = (int) (rxDeliveredOffset - offset);
        int deliverLen = len - skip;
        rxDeliveredOffset += deliverLen;
        return payload.retainedSlice(payload.readerIndex() + skip, deliverLen);
    }

    /**
     * Records remote FIN at {@code finOffset}. Returns {@code true} if remote FIN is now ready to be
     * delivered to the upper application (all bytes up to {@code finOffset} have been delivered and
     * FIN has not yet been delivered).
     */
    public boolean recordRemoteFin(long finOffset) {
        if (closed || reset) {
            return false;
        }
        if (!remoteFin) {
            remoteFin = true;
            remoteFinOffset = finOffset;
        }
        return checkRemoteFinReady();
    }

    public boolean checkRemoteFinReady() {
        if (remoteFin && !remoteFinDelivered && rxDeliveredOffset >= remoteFinOffset) {
            remoteFinDelivered = true;
            return true;
        }
        return false;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        while (!unconfirmed.isEmpty()) {
            Chunk c = unconfirmed.pollFirst();
            c.payload.release();
        }
        bufferedBytes = 0;
    }

    public interface ReplayConsumer {
        void onChunk(long offset, ByteBuf buf, int readerIndex, int length);
    }
}
