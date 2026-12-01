package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.internal.vendor.kcp.KcpOutput;

import java.util.function.LongSupplier;

/**
 * Single-EventLoop KCP reliable stream engine combining {@link KcpCore}, {@link StreamResumeBuffer},
 * {@link StreamFrameCodec}, and {@link RecoveryMemoryBudget}.
 *
 * <p>Provides strict backpressure, exact recovery memory accounting, separation of KCP ACK from
 * application delivery ACK, and clean epoch reset for UDP &lt;-&gt; TCP handoff.</p>
 */
public final class KcpEngine implements AutoCloseable {
    public interface Listener {
        void onData(ByteBuf data);

        default void onRemoteFin() {
        }

        default void onReset(int reasonCode) {
        }

        default void onWritabilityChanged(boolean writable) {
        }
    }

    private final ByteBufAllocator alloc;
    private final int conv;
    private final KcpProfileParams params;
    private final KcpOutput wireOutput;
    private final Listener listener;
    private final LongSupplier clockMillis;
    private final RecoveryMemoryBudget.Slice memorySlice;
    private final StreamResumeBuffer resumeBuffer;
    private final StreamFrameCodec.Decoder frameDecoder;

    private KcpCore kcp;
    private int mtu;
    private int wireHeadroom;
    private KcpCongestionControl customCc;
    private boolean needExplicitOffset = true;
    private boolean writable = true;
    private boolean closed;

    private long lastAckedDeliveredOffset;
    private boolean lastAckedRemoteFin;
    private long deliveryAckDueMillis = -1L;
    private long kcpAckDueMillis = -1L;
    private boolean receivedAnyPacket;
    private long activeNowMillis;

    private final StreamFrameCodec.FrameListener frameListener = new StreamFrameCodec.FrameListener() {
        @Override
        public void onData(long offset, ByteBuf payload) {
            ByteBuf delivered = resumeBuffer.acceptInbound(offset, payload);
            if (delivered != null) {
                listener.onData(delivered);
            }
            if (resumeBuffer.checkRemoteFinReady()) {
                listener.onRemoteFin();
                sendDeliveryAckNow(activeNowMillis);
            } else {
                maybeScheduleDeliveryAck(activeNowMillis);
            }
        }

        @Override
        public void onDeliveryAck(long deliveredOffset, boolean finAck) {
            resumeBuffer.confirmDelivered(deliveredOffset);
            if (finAck) {
                resumeBuffer.confirmLocalFin();
            }
        }

        @Override
        public void onFin(long finOffset) {
            if (resumeBuffer.recordRemoteFin(finOffset)) {
                listener.onRemoteFin();
            }
            sendDeliveryAckNow(activeNowMillis);
        }

        @Override
        public void onReset(int reasonCode) {
            resumeBuffer.markReset(reasonCode);
            listener.onReset(reasonCode);
        }
    };

    private long zeroWindowBackpressureCount;
    private long writeBlockedCount;

    public KcpEngine(int conv, int mtu, KcpProfileParams params,
                     KcpOutput wireOutput, Listener listener,
                     ByteBufAllocator alloc, RecoveryMemoryBudget globalBudget,
                     LongSupplier clockMillis) {
        if (params == null || wireOutput == null || listener == null) {
            throw new NullPointerException("params, wireOutput, and listener are required");
        }
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.conv = conv;
        this.mtu = Math.max(KcpCore.IKCP_OVERHEAD + 64, mtu);
        this.params = params;
        this.wireOutput = wireOutput;
        this.listener = listener;
        this.clockMillis = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        long sessionCap = Math.max((long) params.maxResumeBufferBytes + (long) params.maxInflightBytes * 2L,
                256L * 1024L);
        this.memorySlice = new RecoveryMemoryBudget.Slice(globalBudget, sessionCap);
        this.resumeBuffer = new StreamResumeBuffer(this.alloc, params.maxResumeBufferBytes);
        this.frameDecoder = new StreamFrameCodec.Decoder(this.alloc);
        initKcpInstance(this.clockMillis.getAsLong());
    }

    private void initKcpInstance(long nowMillis) {
        if (kcp != null) {
            kcp.release();
        }
        KcpCore core = new KcpCore(conv, wireOutput, alloc);
        core.setStream(true);
        core.setStrictRttSampling(true);
        core.setMtu(mtu);
        core.setWireHeadroom(wireHeadroom);
        core.nodelay(params.nodelay, params.intervalMillis, params.fastResend, 0);
        core.setMinRto(params.minRtoMillis);
        core.wndSize(params.sndWnd, params.rcvWnd);
        int initSegs = Math.max(4, Math.min(params.sndWnd, params.initialInflightBytes / Math.max(1, core.mss())));
        core.setCwnd(initSegs);
        core.setIncr(initSegs * core.mss());
        if (customCc != null) {
            core.setCongestionControl(customCc);
        }
        core.update((int) nowMillis);
        this.kcp = core;
        this.needExplicitOffset = true;
        this.kcpAckDueMillis = -1L;
        this.receivedAnyPacket = false;
        syncMemoryAccounting();
    }

    public void setWireHeadroom(int wireHeadroom) {
        this.wireHeadroom = wireHeadroom;
        if (kcp != null) {
            kcp.setWireHeadroom(wireHeadroom);
        }
    }

    public void setCongestionControl(KcpCongestionControl cc) {
        this.customCc = cc;
        if (kcp != null) {
            kcp.setCongestionControl(cc);
        }
    }

    public void updateMtu(int newMtu) {
        int safeMtu = Math.max(KcpCore.IKCP_OVERHEAD + 64, newMtu);
        this.mtu = safeMtu;
        if (kcp != null) {
            kcp.setMtu(safeMtu);
        }
    }

    public KcpCore kcp() {
        return kcp;
    }

    public StreamResumeBuffer resumeBuffer() {
        return resumeBuffer;
    }

    public KcpProfileParams params() {
        return params;
    }

    public long chargedMemoryBytes() {
        return memorySlice.usedBytes();
    }

    public long zeroWindowBackpressureCount() {
        return zeroWindowBackpressureCount;
    }

    public long writeBlockedCount() {
        return writeBlockedCount;
    }

    public boolean isWritable() {
        return !closed && writable;
    }

    public boolean canAcceptBytes(int bytes) {
        if (closed || resumeBuffer.isLocalFin() || resumeBuffer.isReset()) {
            return false;
        }
        if (bytes <= 0) {
            return true;
        }
        if (resumeBuffer.bufferedBytes() + bytes > resumeBuffer.maxBufferedBytes()) {
            return false;
        }
        int kcpQueued = kcp.sndQueueBytes() + kcp.sndBufBytes();
        if (kcpQueued + bytes > params.maxInflightBytes) {
            return false;
        }
        if (kcp.waitSnd() >= params.sndWnd * 2) {
            return false;
        }
        return memorySlice.canReserve(bytes * 2L);
    }

    /**
     * Writes application bytes into the reliable stream. Consumes as many bytes from {@code src}
     * as currently permitted by backpressure & memory budget (does not release {@code src}).
     *
     * @return number of bytes accepted (>= 0), or {@code 0} if backpressured.
     */
    public int write(ByteBuf src) {
        if (closed || src == null || !src.isReadable() || resumeBuffer.isLocalFin() || resumeBuffer.isReset()) {
            return 0;
        }
        int totalAccepted = 0;
        int maxChunk = Math.min(StreamFrameCodec.MAX_CHUNK_BYTES, Math.max(256, kcp.mss() * 4));
        while (src.isReadable()) {
            int remainingResume = (int) Math.min(Integer.MAX_VALUE, resumeBuffer.remainingCapacity());
            int remainingKcp = params.maxInflightBytes - (kcp.sndQueueBytes() + kcp.sndBufBytes());
            int allowed = Math.min(src.readableBytes(), Math.min(remainingResume, remainingKcp));
            if (allowed <= 0 || kcp.waitSnd() >= params.sndWnd * 2) {
                writeBlockedCount++;
                if (kcp.rmtWnd() == 0) {
                    zeroWindowBackpressureCount++;
                }
                break;
            }
            int chunkLen = Math.min(allowed, maxChunk);
            if (!memorySlice.canReserve(chunkLen * 2L)) {
                writeBlockedCount++;
                break;
            }
            ByteBuf view = src.readSlice(chunkLen);
            long offset = resumeBuffer.appendOutbound(view);
            if (offset < 0) {
                // Should not happen given remainingResume check; rewind safely.
                src.readerIndex(src.readerIndex() - chunkLen);
                break;
            }
            if (totalAccepted == 0 && deliveryAckDueMillis >= 0) {
                enqueueDeliveryAckNoFlush();
            }
            enqueueDataFrameToKcp(offset, view, view.readerIndex(), chunkLen);
            totalAccepted += chunkLen;
        }

        if (totalAccepted > 0 && params.immediateFlushOnWrite) {
            kcp.flushNow((int) clockMillis.getAsLong());
        }
        syncMemoryAccounting();
        updateWritability();
        return totalAccepted;
    }

    private void enqueueDataFrameToKcp(long offset, ByteBuf payload, int readerIndex, int len) {
        int headerBytes = needExplicitOffset ? 11 : 3;
        ByteBuf frame = alloc.ioBuffer(headerBytes + len);
        try {
            if (needExplicitOffset) {
                StreamFrameCodec.writeDataAt(frame, offset, payload, readerIndex, len);
                needExplicitOffset = false;
            } else {
                StreamFrameCodec.writeDataCont(frame, payload, readerIndex, len);
            }
            sendFullyToKcp(frame);
        } finally {
            frame.release();
        }
    }

    private void sendFullyToKcp(ByteBuf buf) {
        int maxCall = Math.max(1, (KcpCore.IKCP_WND_RCV - 2) * kcp.mss());
        while (buf.isReadable()) {
            int step = Math.min(buf.readableBytes(), maxCall);
            int res = kcp.send(buf, step);
            if (res < 0) {
                throw new IllegalStateException("kcp.send failed: " + res);
            }
        }
    }

    /**
     * Sends graceful half-close FIN on this stream.
     */
    public void shutdownOutput() {
        if (closed || resumeBuffer.isLocalFin() || resumeBuffer.isReset()) {
            return;
        }
        long finOffset = resumeBuffer.markLocalFin();
        if (finOffset >= 0) {
            enqueueDeliveryAckNoFlush();
            ByteBuf frame = alloc.ioBuffer(9);
            try {
                StreamFrameCodec.writeFin(frame, finOffset);
                sendFullyToKcp(frame);
            } finally {
                frame.release();
            }
            kcp.flushNow((int) clockMillis.getAsLong());
            syncMemoryAccounting();
            updateWritability();
        }
    }

    /**
     * Sends an abrupt stream RESET.
     */
    public void reset(int reasonCode) {
        if (closed || resumeBuffer.isReset()) {
            return;
        }
        resumeBuffer.markReset(reasonCode);
        ByteBuf frame = alloc.ioBuffer(5);
        try {
            StreamFrameCodec.writeReset(frame, reasonCode);
            sendFullyToKcp(frame);
        } finally {
            frame.release();
        }
        kcp.flushNow((int) clockMillis.getAsLong());
        syncMemoryAccounting();
        updateWritability();
    }

    /**
     * Resets KCP state for a brand-new UDP epoch (after switching back from TCP fallback)
     * and replays all unconfirmed bytes + FIN from {@code peerDeliveredOffset}.
     */
    public void resetForNewUdpEpoch(long peerDeliveredOffset, long nowMillis) {
        if (closed) {
            return;
        }
        frameDecoder.resetEpoch(resumeBuffer.rxDeliveredOffset());
        initKcpInstance(nowMillis);
        resumeBuffer.confirmDelivered(peerDeliveredOffset);
        resumeBuffer.replayFrom(peerDeliveredOffset, new StreamResumeBuffer.ReplayConsumer() {
            @Override
            public void onChunk(long offset, ByteBuf buf, int readerIndex, int length) {
                enqueueDataFrameToKcp(offset, buf, readerIndex, length);
            }
        });
        if (resumeBuffer.isLocalFin() && !resumeBuffer.isLocalFinConfirmed()) {
            ByteBuf frame = alloc.ioBuffer(9);
            try {
                StreamFrameCodec.writeFin(frame, resumeBuffer.localFinOffset());
                sendFullyToKcp(frame);
            } finally {
                frame.release();
            }
        }
        sendDeliveryAckNow(nowMillis);
        kcp.flushNow((int) nowMillis);
        syncMemoryAccounting();
        updateWritability();
    }

    /**
     * Feeds an incoming authenticated UDP KCP wire datagram into the engine.
     * Does not release {@code wirePacket}.
     */
    public int inputWire(ByteBuf wirePacket) {
        if (closed || wirePacket == null) {
            return -1;
        }
        long now = clockMillis.getAsLong();
        boolean firstPacket = !receivedAnyPacket;
        receivedAnyPacket = true;
        int rc = kcp.input(wirePacket);
        if (rc < 0) {
            return rc;
        }

        drainKcpRecv(now);

        if (kcp.ackCount() > 0) {
            if (params.immediateAckOnFirstOrGap && (firstPacket || kcp.hasOutOfOrderGap())) {
                kcp.flushAcksNow();
                kcpAckDueMillis = -1L;
            } else if (kcpAckDueMillis < 0) {
                kcpAckDueMillis = now + params.ackCoalesceMillis;
            }
        }

        syncMemoryAccounting();
        updateWritability();
        return 0;
    }

    private void drainKcpRecv(long now) {
        this.activeNowMillis = now;
        ByteBuf seg;
        while (!closed && (seg = kcp.pollRecvBuf()) != null) {
            try {
                frameDecoder.feed(seg, frameListener);
            } finally {
                seg.release();
            }
        }
    }

    private void maybeScheduleDeliveryAck(long now) {
        long unacked = resumeBuffer.rxDeliveredOffset() - lastAckedDeliveredOffset;
        long threshold = Math.max(16L * 1024L, params.maxInflightBytes / 8L);
        if (unacked >= threshold) {
            sendDeliveryAckNow(now);
        } else if (unacked > 0 && deliveryAckDueMillis < 0) {
            deliveryAckDueMillis = now + 15L;
        }
    }

    private boolean enqueueDeliveryAckNoFlush() {
        long cur = resumeBuffer.rxDeliveredOffset();
        boolean finDone = resumeBuffer.isRemoteFinDelivered();
        if (cur == lastAckedDeliveredOffset && finDone == lastAckedRemoteFin) {
            deliveryAckDueMillis = -1L;
            return false;
        }
        lastAckedDeliveredOffset = cur;
        lastAckedRemoteFin = finDone;
        deliveryAckDueMillis = -1L;
        ByteBuf frame = alloc.ioBuffer(10);
        try {
            StreamFrameCodec.writeDeliveryAck(frame, cur, finDone);
            sendFullyToKcp(frame);
        } finally {
            frame.release();
        }
        return true;
    }

    private void sendDeliveryAckNow(long now) {
        if (enqueueDeliveryAckNoFlush()) {
            kcp.flushNow((int) now);
        }
    }

    /**
     * Advances timers and flushes KCP / coalesced ACKs / delivery ACKs.
     */
    public void tick(long nowMillis) {
        if (closed) {
            return;
        }
        if (deliveryAckDueMillis >= 0 && nowMillis >= deliveryAckDueMillis) {
            sendDeliveryAckNow(nowMillis);
        }
        if (kcpAckDueMillis >= 0 && nowMillis >= kcpAckDueMillis && kcp.ackCount() > 0) {
            kcp.flushAcksNow();
            kcpAckDueMillis = -1L;
        }
        kcp.update((int) nowMillis);
        syncMemoryAccounting();
        updateWritability();
    }

    /**
     * Computes milliseconds until next required {@link #tick(long)} call, or {@code -1} if completely idle
     * (zero idle timer wakeups).
     */
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        long minDelay = Long.MAX_VALUE;
        if (deliveryAckDueMillis >= 0) {
            minDelay = Math.min(minDelay, Math.max(0L, deliveryAckDueMillis - nowMillis));
        }
        if (kcpAckDueMillis >= 0 && kcp.ackCount() > 0) {
            minDelay = Math.min(minDelay, Math.max(0L, kcpAckDueMillis - nowMillis));
        }
        if (kcp.hasPendingWork()) {
            int nextTs = kcp.check((int) nowMillis);
            int diff = KcpCore.itimediff(nextTs, (int) nowMillis);
            minDelay = Math.min(minDelay, Math.max(0L, diff));
        }
        return minDelay == Long.MAX_VALUE ? -1L : minDelay;
    }

    private void syncMemoryAccounting() {
        long target = resumeBuffer.bufferedBytes() + kcp.totalBufferedBytes() + frameDecoder.bufferedBytes();
        memorySlice.syncTo(target);
    }

    private void updateWritability() {
        boolean nowWritable = !closed && !resumeBuffer.isLocalFin() && !resumeBuffer.isReset()
                && resumeBuffer.remainingCapacity() > (resumeBuffer.maxBufferedBytes() / 4L)
                && (kcp.sndQueueBytes() + kcp.sndBufBytes()) < (params.maxInflightBytes * 3 / 4)
                && kcp.waitSnd() < params.sndWnd * 2;
        if (nowWritable != writable) {
            writable = nowWritable;
            listener.onWritabilityChanged(nowWritable);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (kcp != null) {
            kcp.release();
        }
        resumeBuffer.close();
        frameDecoder.close();
        memorySlice.releaseAll();
        writable = false;
    }
}
