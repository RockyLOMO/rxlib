package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.internal.vendor.kcp.KcpOutput;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Single-EventLoop KCP reliable stream engine combining {@link KcpCore}, {@link StreamResumeBuffer},
 * {@link StreamFrameCodec}, and strictly atomic {@link RecoveryMemoryBudget}.
 *
 * <p>Provides strict send and receive backpressure (advertising KCP zero-window when inbound delivery is paused
 * or recovery memory is saturated), atomic pre-allocation memory reservation (never exceeding the global hard cap),
 * separation of KCP ACK from application/custody delivery ACK, and clean epoch reset for UDP &lt;-&gt; TCP handoff.</p>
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
    private final long maxSessionRecvBytes;

    private final KcpCore.MemoryBudgetHook kcpMemoryHook = new KcpCore.MemoryBudgetHook() {
        @Override
        public boolean tryReserveInbound(int bytes) {
            return memorySlice.tryReserve(bytes);
        }

        @Override
        public void releaseBytes(int bytes) {
            memorySlice.release(bytes);
        }
    };

    private KcpCore kcp;
    private int mtu;
    private int wireHeadroom;
    private KcpCongestionControl customCc;
    private boolean needExplicitOffset = true;
    private boolean writable = true;
    private boolean inboundPaused;
    private boolean closed;

    // Pending replay cursor after switching back to UDP when global memory budget temporarily limits full replay.
    private long pendingReplayCursor = -1L;
    private boolean pendingReplayFin;

    private long lastAckedDeliveredOffset;
    private boolean lastAckedRemoteFin;
    private long deliveryAckDueMillis = -1L;
    private long kcpAckDueMillis = -1L;
    private boolean receivedAnyPacket;
    private long activeNowMillis;

    private final BooleanSupplier canDeliverInbound = () -> !closed && !inboundPaused;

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
            long freed = resumeBuffer.confirmDelivered(deliveredOffset);
            if (freed > 0L) {
                memorySlice.release(freed);
            }
            if (finAck) {
                resumeBuffer.confirmLocalFin();
            }
            if (pendingReplayCursor >= 0L) {
                pumpPendingReplay(activeNowMillis);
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
    private long budgetRejectedWrites;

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
        this.maxSessionRecvBytes = Math.max(256L * 1024L, (long) params.maxInflightBytes);
        this.memorySlice = new RecoveryMemoryBudget.Slice(globalBudget, sessionCap);
        this.resumeBuffer = new StreamResumeBuffer(this.alloc, params.maxResumeBufferBytes);
        this.frameDecoder = new StreamFrameCodec.Decoder(this.alloc, this.memorySlice);
        initKcpInstance(this.clockMillis.getAsLong());
    }

    private void initKcpInstance(long nowMillis) {
        if (kcp != null) {
            kcp.release();
        }
        KcpCore core = new KcpCore(conv, wireOutput, alloc);
        core.setMemoryBudgetHook(kcpMemoryHook);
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
        refreshAdvertisedRecvWindow();
    }

    public RecoveryMemoryBudget.Slice memorySlice() {
        return memorySlice;
    }

    public void setBudgetWakeup(Runnable wakeup) {
        memorySlice.setWakeupCallback(wakeup);
    }

    /**
     * Called when global or peer recovery memory budget frees capacity (woken by {@link #setBudgetWakeup(Runnable)}).
     */
    public void onBudgetAvailable(long nowMillis) {
        if (closed) {
            return;
        }
        if (pendingReplayCursor >= 0L) {
            pumpPendingReplay(nowMillis);
        }
        refreshAdvertisedRecvWindow();
        kcp.flushWindowUpdateNow();
        updateWritability();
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

    public long budgetRejectedWrites() {
        return budgetRejectedWrites;
    }

    public boolean isInboundPaused() {
        return inboundPaused;
    }

    /**
     * Pauses or resumes draining inbound application data from KCP into the upper layer.
     * When paused, KCP stops polling {@code rcvQueue}, advertises a zero receive window to the peer
     * (real remote backpressure), and does NOT advance {@link StreamResumeBuffer#rxDeliveredOffset()}
     * for undrained data; control packets (ACK/WASK/WINS/probes/switch) continue uninterrupted.
     */
    public void setInboundPaused(boolean paused) {
        if (closed || this.inboundPaused == paused) {
            return;
        }
        this.inboundPaused = paused;
        long now = clockMillis.getAsLong();
        if (!paused) {
            drainKcpRecv(now);
        }
        refreshAdvertisedRecvWindow();
        kcp.flushWindowUpdateNow();
    }

    public boolean isWritable() {
        return !closed && writable;
    }

    public boolean hasPendingReplay() {
        return pendingReplayCursor >= 0L || pendingReplayFin;
    }

    public boolean canAcceptBytes(int bytes) {
        if (closed || resumeBuffer.isLocalFin() || resumeBuffer.isReset() || hasPendingReplay()) {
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
        int hdr = needExplicitOffset ? 11 : 3;
        return memorySlice.canReserve((long) bytes + (long) (hdr + bytes));
    }

    /**
     * Writes application bytes into the reliable stream. Atomically pre-reserves memory budget
     * BEFORE allocating into {@link StreamResumeBuffer} and {@link KcpCore}.
     * Consumes as many bytes from {@code src} as permitted by backpressure &amp; budget (does not release {@code src}).
     *
     * @return number of bytes accepted (&gt;= 0), or {@code 0} if backpressured.
     */
    public int write(ByteBuf src) {
        return writeInternal(src, false);
    }

    /**
     * Writes application bytes whose {@code src.readableBytes()} are already reserved in {@link #memorySlice()}
     * (e.g. from {@code AdaptiveTcpHandler.pendingWrites}), avoiding double-reservation and self-deadlock.
     */
    public int writePreReserved(ByteBuf src) {
        return writeInternal(src, true);
    }

    private int writeInternal(ByteBuf src, boolean payloadPreReserved) {
        if (closed || src == null || !src.isReadable() || resumeBuffer.isLocalFin() || resumeBuffer.isReset()) {
            return 0;
        }
        if (hasPendingReplay()) {
            pumpPendingReplay(clockMillis.getAsLong());
            if (hasPendingReplay()) {
                writeBlockedCount++;
                updateWritability();
                return 0;
            }
        }
        int totalAccepted = 0;
        int maxChunk = Math.min(StreamFrameCodec.MAX_CHUNK_BYTES, Math.max(256, kcp.mss() * 4));
        while (src.isReadable()) {
            int remainingResume = (int) Math.min(Integer.MAX_VALUE, resumeBuffer.remainingCapacity());
            int hdr = needExplicitOffset ? 11 : 3;
            int remainingKcp = params.maxInflightBytes - (kcp.sndQueueBytes() + kcp.sndBufBytes()) - hdr;
            int allowed = Math.min(src.readableBytes(), Math.min(remainingResume, remainingKcp));
            if (allowed <= 0 || kcp.waitSnd() >= params.sndWnd * 2) {
                writeBlockedCount++;
                if (kcp.rmtWnd() == 0) {
                    zeroWindowBackpressureCount++;
                }
                break;
            }
            int chunkLen = Math.min(allowed, maxChunk);
            int kcpFrameLen = hdr + chunkLen;
            long extraReserve = payloadPreReserved ? (long) kcpFrameLen : ((long) chunkLen + (long) kcpFrameLen);
            if (!memorySlice.tryReserve(extraReserve)) {
                writeBlockedCount++;
                budgetRejectedWrites++;
                break;
            }
            boolean resumeOwned = false;
            boolean kcpOwned = false;
            try {
                ByteBuf view = src.readSlice(chunkLen);
                long offset = resumeBuffer.appendOutbound(view);
                if (offset < 0) {
                    src.readerIndex(src.readerIndex() - chunkLen);
                    break;
                }
                resumeOwned = true;
                if (totalAccepted == 0 && deliveryAckDueMillis >= 0) {
                    enqueueDeliveryAckNoFlush();
                }
                enqueuePreReservedDataFrameToKcp(offset, view, view.readerIndex(), chunkLen);
                kcpOwned = true;
                totalAccepted += chunkLen;
            } finally {
                if (!resumeOwned && !kcpOwned) {
                    memorySlice.release(extraReserve);
                } else if (resumeOwned && !kcpOwned) {
                    memorySlice.release(kcpFrameLen);
                }
            }
        }

        if (totalAccepted > 0 && params.immediateFlushOnWrite) {
            kcp.flushNow((int) clockMillis.getAsLong());
        }
        updateWritability();
        return totalAccepted;
    }

    /**
     * Atomically appends outbound bytes to {@link StreamResumeBuffer} for non-KCP transport (e.g. TCP fallback)
     * with exact budget pre-reservation. Caller does not release {@code src}.
     *
     * @return assigned start offset (&gt;= 0), or {@code -1} if backpressured or budget exhausted.
     */
    public long appendResumeOnly(ByteBuf src) {
        return appendResumeOnly(src, false);
    }

    public long appendResumeOnly(ByteBuf src, boolean payloadPreReserved) {
        if (closed || src == null || !src.isReadable() || resumeBuffer.isLocalFin() || resumeBuffer.isReset()) {
            return -1L;
        }
        int len = src.readableBytes();
        if (resumeBuffer.bufferedBytes() + len > resumeBuffer.maxBufferedBytes()) {
            writeBlockedCount++;
            return -1L;
        }
        if (!payloadPreReserved && !memorySlice.tryReserve(len)) {
            writeBlockedCount++;
            budgetRejectedWrites++;
            return -1L;
        }
        long offset = -1L;
        try {
            offset = resumeBuffer.appendOutbound(src);
            return offset;
        } finally {
            if (!payloadPreReserved && offset < 0L) {
                memorySlice.release(len);
            }
        }
    }

    /**
     * Confirms peer delivery offset (e.g. from TCP fallback or switch handshake) and releases exact freed budget.
     */
    public long confirmDelivered(long peerDeliveredOffset) {
        long freed = resumeBuffer.confirmDelivered(peerDeliveredOffset);
        if (freed > 0L) {
            memorySlice.release(freed);
            updateWritability();
        }
        return freed;
    }

    private void enqueuePreReservedDataFrameToKcp(long offset, ByteBuf payload, int readerIndex, int len) {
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

    private boolean enqueueControlFrameToKcp(ByteBuf frame) {
        int len = frame.readableBytes();
        if (!memorySlice.tryReserveControl(len)) {
            return false;
        }
        boolean sent = false;
        try {
            sendFullyToKcp(frame);
            sent = true;
            return true;
        } finally {
            if (!sent) {
                memorySlice.release(len);
            }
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
            if (hasPendingReplay()) {
                pendingReplayFin = true;
                updateWritability();
                return;
            }
            enqueueDeliveryAckNoFlush();
            ByteBuf frame = alloc.ioBuffer(9);
            try {
                StreamFrameCodec.writeFin(frame, finOffset);
                enqueueControlFrameToKcp(frame);
            } finally {
                frame.release();
            }
            kcp.flushNow((int) clockMillis.getAsLong());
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
            enqueueControlFrameToKcp(frame);
        } finally {
            frame.release();
        }
        kcp.flushNow((int) clockMillis.getAsLong());
        updateWritability();
    }

    /**
     * Resets KCP state for a brand-new UDP epoch (after switching back from TCP fallback)
     * and replays all unconfirmed bytes + FIN from {@code peerDeliveredOffset} using strict atomic budget reservation.
     */
    public void resetForNewUdpEpoch(long peerDeliveredOffset, long nowMillis) {
        if (closed) {
            return;
        }
        frameDecoder.resetEpoch(resumeBuffer.rxDeliveredOffset());
        initKcpInstance(nowMillis);
        long freed = resumeBuffer.confirmDelivered(peerDeliveredOffset);
        if (freed > 0L) {
            memorySlice.release(freed);
        }
        this.pendingReplayCursor = Math.max(peerDeliveredOffset, resumeBuffer.txConfirmedOffset());
        this.pendingReplayFin = resumeBuffer.isLocalFin() && !resumeBuffer.isLocalFinConfirmed();
        pumpPendingReplay(nowMillis);
        sendDeliveryAckNow(nowMillis);
        kcp.flushNow((int) nowMillis);
        updateWritability();
    }

    private void pumpPendingReplay(long nowMillis) {
        if (closed || pendingReplayCursor < 0L) {
            return;
        }
        final boolean[] blocked = {false};
        final long[] nextCursor = {Math.max(pendingReplayCursor, resumeBuffer.txConfirmedOffset())};
        resumeBuffer.replayFrom(nextCursor[0], new StreamResumeBuffer.ReplayConsumer() {
            @Override
            public void onChunk(long offset, ByteBuf buf, int readerIndex, int length) {
                if (blocked[0]) {
                    return;
                }
                int hdr = needExplicitOffset ? 11 : 3;
                int kcpFrameLen = hdr + length;
                if (kcp.sndQueueBytes() + kcp.sndBufBytes() + kcpFrameLen > params.maxInflightBytes
                        || kcp.waitSnd() >= params.sndWnd * 2) {
                    blocked[0] = true;
                    return;
                }
                if (!memorySlice.tryReserve(kcpFrameLen)) {
                    budgetRejectedWrites++;
                    blocked[0] = true;
                    return;
                }
                boolean sent = false;
                try {
                    enqueuePreReservedDataFrameToKcp(offset, buf, readerIndex, length);
                    sent = true;
                    nextCursor[0] = offset + length;
                } finally {
                    if (!sent) {
                        memorySlice.release(kcpFrameLen);
                    }
                }
            }
        });
        if (blocked[0]) {
            pendingReplayCursor = nextCursor[0];
        } else {
            pendingReplayCursor = -1L;
            if (pendingReplayFin) {
                if (resumeBuffer.isLocalFin() && !resumeBuffer.isLocalFinConfirmed()) {
                    ByteBuf frame = alloc.ioBuffer(9);
                    try {
                        StreamFrameCodec.writeFin(frame, resumeBuffer.localFinOffset());
                        if (enqueueControlFrameToKcp(frame)) {
                            pendingReplayFin = false;
                        }
                    } finally {
                        frame.release();
                    }
                } else {
                    pendingReplayFin = false;
                }
            }
        }
        if (nowMillis >= 0L && kcp.sndQueueBytes() > 0 && params.immediateFlushOnWrite) {
            kcp.flushNow((int) nowMillis);
        }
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
        this.activeNowMillis = now;
        boolean firstPacket = !receivedAnyPacket;
        receivedAnyPacket = true;
        kcp.setCurrent((int) now);
        int rc = kcp.input(wirePacket);
        if (rc < 0) {
            return rc;
        }

        drainKcpRecv(now);
        refreshAdvertisedRecvWindow();

        if (kcp.ackCount() > 0) {
            if (params.immediateAckOnFirstOrGap && (firstPacket || kcp.hasOutOfOrderGap())) {
                kcp.flushAcksNow();
                kcpAckDueMillis = -1L;
            } else if (kcpAckDueMillis < 0) {
                kcpAckDueMillis = now + params.ackCoalesceMillis;
            }
        }
        kcp.flushWindowUpdateNow();

        if (pendingReplayCursor >= 0L) {
            pumpPendingReplay(now);
        }
        updateWritability();
        return 0;
    }

    private void drainKcpRecv(long now) {
        this.activeNowMillis = now;
        if (!closed && !inboundPaused && frameDecoder.hasBufferedData()) {
            frameDecoder.drainBuffered(frameListener, canDeliverInbound);
        }
        ByteBuf seg;
        while (!closed && !inboundPaused && (seg = kcp.pollRecvBuf()) != null) {
            try {
                frameDecoder.feed(seg, frameListener, canDeliverInbound);
            } finally {
                seg.release();
            }
        }
    }

    private void refreshAdvertisedRecvWindow() {
        if (closed || kcp == null) {
            return;
        }
        if (inboundPaused) {
            kcp.setAdvertisedWndCap(0);
            return;
        }
        long localRecvRem = Math.max(0L, maxSessionRecvBytes - kcp.rcvBufBytes() - kcp.rcvQueueBytes());
        long availBytes = Math.min(memorySlice.remainingBytes(), localRecvRem);
        int mss = Math.max(1, kcp.mss());
        int segCap = (int) Math.min(params.rcvWnd, availBytes / mss);
        kcp.setAdvertisedWndCap(segCap);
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
        ByteBuf frame = alloc.ioBuffer(10);
        try {
            StreamFrameCodec.writeDeliveryAck(frame, cur, finDone);
            if (!enqueueControlFrameToKcp(frame)) {
                return false;
            }
        } finally {
            frame.release();
        }
        lastAckedDeliveredOffset = cur;
        lastAckedRemoteFin = finDone;
        deliveryAckDueMillis = -1L;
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
        this.activeNowMillis = nowMillis;
        if (pendingReplayCursor >= 0L) {
            pumpPendingReplay(nowMillis);
        }
        refreshAdvertisedRecvWindow();
        if (deliveryAckDueMillis >= 0 && nowMillis >= deliveryAckDueMillis) {
            sendDeliveryAckNow(nowMillis);
        }
        if (kcpAckDueMillis >= 0 && nowMillis >= kcpAckDueMillis && kcp.ackCount() > 0) {
            kcp.flushAcksNow();
            kcpAckDueMillis = -1L;
        }
        kcp.update((int) nowMillis);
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

    private void updateWritability() {
        boolean nowWritable = !closed && !resumeBuffer.isLocalFin() && !resumeBuffer.isReset()
                && !hasPendingReplay()
                && resumeBuffer.remainingCapacity() > (resumeBuffer.maxBufferedBytes() / 4L)
                && (kcp.sndQueueBytes() + kcp.sndBufBytes()) < (params.maxInflightBytes * 3 / 4)
                && kcp.waitSnd() < params.sndWnd * 2
                && memorySlice.remainingBytes() >= Math.max(4096L, (long) kcp.mss() * 2L);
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
