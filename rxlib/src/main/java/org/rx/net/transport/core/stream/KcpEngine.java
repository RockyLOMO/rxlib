package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.diagnostic.DiagnosticMetrics;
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
    private KcpCore.SendGate sendGate;
    private boolean needExplicitOffset = true;
    private boolean writable = true;
    private boolean inboundPaused;
    private boolean closed;

    // Pending replay cursor after switching back to UDP when global memory budget temporarily limits full replay.
    private long pendingReplayCursor = -1L;
    private boolean pendingReplayFin;

    private final byte[] dataFrameHeaderScratch = new byte[11];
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

    // Dynamic BDP window coordination state (Item 08: lazy grow + hysteretic shrink)
    private static final long WINDOW_GROW_COOLDOWN_MILLIS = 200L;
    private static final long WINDOW_SHRINK_HYSTERESIS_MILLIS = 2_000L;
    private long lastWindowGrowMillis = -1L;
    private long shrinkCandidateSinceMillis = -1L;
    private int peakSndWnd;
    private int peakRcvWnd;
    private long windowGrowCount;
    private long windowShrinkCount;
    private long rxRateWindowStartMillis = -1L;
    private long rxRateWindowBytes;
    private double rxRateBytesPerSec;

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
        if (!params.immediateAckOnFirstOrGap && params.usePacingCc) {
            // R4.9: Additive RFC 9002-style max_ack_delay + pacing dwell + 1-vCPU jitter headroom (32ms for weak)
            // eliminates spurious full-flight KCP RTO storms while keeping genuine loss recovery at 1 RTT via fastResend.
            core.setRtoHeadroom(Math.max(30, params.ackCoalesceMillis * 4), 0);
        }
        core.wndSize(params.sndWnd, params.rcvWnd);
        if (params.sndWnd > peakSndWnd) {
            peakSndWnd = params.sndWnd;
        }
        if (params.rcvWnd > peakRcvWnd) {
            peakRcvWnd = params.rcvWnd;
        }
        int initSegs = Math.max(4, Math.min(params.sndWnd, params.initialInflightBytes / Math.max(1, core.mss())));
        core.setCwnd(initSegs);
        core.setIncr(initSegs * core.mss());
        if (customCc != null) {
            customCc.setMaxCwnd(core.sndWnd());
            core.setCongestionControl(customCc);
        }
        if (sendGate != null) {
            core.setSendGate(sendGate);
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

    /** Counters for the current UDP epoch. Byte counts exclude KCP and carrier headers. */
    public void recordDiagnostics(String tags) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        DiagnosticMetrics.record("rss.transport.kcp.retransmits", kcp.txRetransmitSegments(), tags);
        DiagnosticMetrics.record("rss.transport.kcp.fastRetransmits", kcp.txFastRetransmitSegments(), tags);
        DiagnosticMetrics.record("rx.core.kcp.initial.bytes",
                kcp.txDataBytes() - kcp.txRetransmitBytes() - kcp.txFastRetransmitBytes(), tags);
        DiagnosticMetrics.record("rx.core.kcp.retransmit.bytes", kcp.txRetransmitBytes(), tags);
        DiagnosticMetrics.record("rx.core.kcp.fast_retransmit.bytes", kcp.txFastRetransmitBytes(), tags);
        DiagnosticMetrics.record("rx.core.kcp.delivered.bytes", kcp.deliveredBytes(), tags);
        DiagnosticMetrics.record("rx.core.kcp.ack.count", kcp.txAckCount(), tags);
        DiagnosticMetrics.record("rx.core.kcp.srtt.ms", kcp.srtt(), tags);
        DiagnosticMetrics.record("rx.core.kcp.cwnd", kcp.cwnd(), tags);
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

    public void setSendGate(KcpCore.SendGate sendGate) {
        this.sendGate = sendGate;
        if (kcp != null) {
            kcp.setSendGate(sendGate);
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

    public int peakSndWnd() {
        return peakSndWnd;
    }

    public int peakRcvWnd() {
        return peakRcvWnd;
    }

    public long windowGrowCount() {
        return windowGrowCount;
    }

    public long windowShrinkCount() {
        return windowShrinkCount;
    }

    /**
     * Dynamically coordinates KCP {@code sndWnd} and {@code rcvWnd} from measured delivery rate and SRTT
     * (Item 08: lazy grow, hysteretic shrink, bounded by session/global {@link RecoveryMemoryBudget},
     * {@code maxInflightBytes}, and KCP 16-bit wire window limit).
     */
    public void coordinateBdpWindow(double deliveryRateBytesPerSec, int srttMillis, long nowMillis) {
        if (closed || kcp == null) {
            return;
        }
        if (params.maxSndWnd <= params.minSndWnd && params.maxRcvWnd <= params.minRcvWnd) {
            return;
        }
        int mss = Math.max(1, kcp.mss());
        int curSnd = kcp.sndWnd();
        int curRcv = kcp.rcvWnd();

        // Hard safety ceilings from session inflight cap, per-session slice, global memory pressure, and wire limit.
        int inflightCapSegs = Math.max(params.minSndWnd, params.maxInflightBytes / mss);
        int sliceCapSegs = (int) Math.max(params.minSndWnd, Math.min(KcpProfileParams.MAX_WIRE_WINDOW,
                memorySlice.maxBytes() / (2L * mss)));
        int hardSndCap = Math.min(params.maxSndWnd, Math.min(inflightCapSegs, Math.min(sliceCapSegs, KcpProfileParams.MAX_WIRE_WINDOW)));
        int hardRcvCap = Math.min(params.maxRcvWnd, Math.min(Math.max(params.minRcvWnd, (int) (maxSessionRecvBytes / mss)),
                Math.min(sliceCapSegs, KcpProfileParams.MAX_WIRE_WINDOW)));

        RecoveryMemoryBudget root = memorySlice.root();
        double globalUtil = root.dataLimitBytes() > 0L
                ? (double) root.dataUsedBytes() / (double) root.dataLimitBytes() : 0.0;
        boolean memoryPressured = globalUtil >= 0.75;
        if (memoryPressured) {
            // Smoothly tighten ceiling under high global recovery memory pressure.
            double scale = Math.max(0.25, 1.0 - (globalUtil - 0.75) * 3.0);
            hardSndCap = Math.max(params.minSndWnd, (int) Math.round(hardSndCap * scale));
            hardRcvCap = Math.max(params.minRcvWnd, (int) Math.round(hardRcvCap * scale));
        }

        double effectiveRate = Math.max(deliveryRateBytesPerSec, rxRateBytesPerSec);
        int desiredSnd = curSnd;
        int desiredRcv = curRcv;
        int effectiveRtt = srttMillis > 0 ? srttMillis : (kcp.srtt() > 0 ? kcp.srtt() : 150);
        if (effectiveRate > 0.0 && effectiveRtt > 0) {
            double bdpBytes = (effectiveRate * (double) effectiveRtt) / 1000.0;
            int bdpSegs = (int) Math.ceil((bdpBytes * params.bdpGain) / mss) + 16;
            desiredSnd = deliveryRateBytesPerSec > 0.0
                    ? Math.max(params.minSndWnd, Math.min(hardSndCap, bdpSegs))
                    : Math.min(curSnd, hardSndCap);
            desiredRcv = Math.max(params.minRcvWnd, Math.min(hardRcvCap, Math.max(desiredSnd, (bdpSegs * 3) / 2)));
        } else {
            desiredSnd = Math.min(curSnd, hardSndCap);
            desiredRcv = Math.min(curRcv, hardRcvCap);
        }

        // Lazy grow (when BDP demand exceeds curSnd/curRcv OR active sender is window-saturated, with cooldown)
        boolean windowSaturated = curSnd < hardSndCap && kcp.waitSnd() >= (curSnd * 3) / 4
                && (deliveryRateBytesPerSec > 0.0 || effectiveRtt >= 100);
        if (windowSaturated && desiredSnd <= curSnd) {
            desiredSnd = Math.min(hardSndCap, Math.max(curSnd + 128, (curSnd * 3) / 2));
            desiredRcv = Math.min(hardRcvCap, Math.max(desiredRcv, desiredSnd));
        }
        boolean wantGrowSnd = desiredSnd > curSnd && (kcp.waitSnd() >= curSnd / 3 || deliveryRateBytesPerSec > 0.0);
        int rxBufferedSegs = (kcp.rcvBufBytes() + kcp.rcvQueueBytes()) / mss;
        boolean wantGrowRcv = desiredRcv > curRcv && (rxBufferedSegs >= curRcv / 4 || rxRateBytesPerSec > 0.0 || wantGrowSnd);
        if ((wantGrowSnd || wantGrowRcv) && !memoryPressured) {
            shrinkCandidateSinceMillis = -1L;
            if (lastWindowGrowMillis < 0L || (nowMillis - lastWindowGrowMillis) >= WINDOW_GROW_COOLDOWN_MILLIS) {
                int nextSnd = wantGrowSnd
                        ? Math.min(hardSndCap, Math.min(desiredSnd, Math.max(curSnd + 128, (curSnd * 3) / 2)))
                        : curSnd;
                int nextRcv = wantGrowRcv
                        ? Math.min(hardRcvCap, Math.min(desiredRcv, Math.max(curRcv + 128, (curRcv * 3) / 2)))
                        : curRcv;
                if (nextSnd != curSnd || nextRcv != curRcv) {
                    applyDynamicWindow(nextSnd, nextRcv, true);
                    lastWindowGrowMillis = nowMillis;
                }
            }
            return;
        }

        // Hysteretic shrink (requires sustained lower target or global memory pressure).
        // Without global memory pressure, never shrink below the profile's baseline sndWnd/rcvWnd
        // (avoids crippling flowWnd during transient low-rate / idle intervals); under memory pressure, shrink to minSndWnd/minRcvWnd.
        int shrinkSndFloor = memoryPressured ? params.minSndWnd : Math.min(hardSndCap, params.sndWnd);
        int shrinkRcvFloor = memoryPressured ? params.minRcvWnd : Math.min(hardRcvCap, params.rcvWnd);
        int effDesiredSnd = Math.max(shrinkSndFloor, desiredSnd);
        int effDesiredRcv = Math.max(shrinkRcvFloor, desiredRcv);
        boolean wantShrink = effDesiredSnd < curSnd - 64 || effDesiredRcv < curRcv - 64
                || curSnd > hardSndCap || curRcv > hardRcvCap;
        if (wantShrink) {
            if (shrinkCandidateSinceMillis < 0L) {
                shrinkCandidateSinceMillis = nowMillis;
            }
            long requiredHold = memoryPressured ? 250L : WINDOW_SHRINK_HYSTERESIS_MILLIS;
            if ((nowMillis - shrinkCandidateSinceMillis) >= requiredHold) {
                int nextSnd = Math.min(hardSndCap, Math.max(shrinkSndFloor, (curSnd + effDesiredSnd) / 2));
                int nextRcv = Math.min(hardRcvCap, Math.max(shrinkRcvFloor, (curRcv + effDesiredRcv) / 2));
                if (nextSnd < curSnd || nextRcv < curRcv) {
                    applyDynamicWindow(Math.min(curSnd, nextSnd), Math.min(curRcv, nextRcv), false);
                    shrinkCandidateSinceMillis = nowMillis;
                }
            }
        } else {
            shrinkCandidateSinceMillis = -1L;
        }
    }

    private void applyDynamicWindow(int nextSnd, int nextRcv, boolean growing) {
        kcp.wndSize(nextSnd, nextRcv);
        if (nextSnd > peakSndWnd) {
            peakSndWnd = nextSnd;
        }
        if (nextRcv > peakRcvWnd) {
            peakRcvWnd = nextRcv;
        }
        if (growing) {
            windowGrowCount++;
        } else {
            windowShrinkCount++;
        }
        if (customCc != null) {
            customCc.setMaxCwnd(nextSnd);
        }
        refreshAdvertisedRecvWindow();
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
        if (kcp.waitSnd() >= kcp.sndWnd() * 2) {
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
            if (allowed <= 0 || kcp.waitSnd() >= kcp.sndWnd() * 2) {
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
                StreamResumeBuffer.Chunk chunk = resumeBuffer.appendOutboundChunk(view);
                if (chunk == null) {
                    src.readerIndex(src.readerIndex() - chunkLen);
                    break;
                }
                resumeOwned = true;
                if (totalAccepted == 0 && deliveryAckDueMillis >= 0) {
                    enqueueDeliveryAckNoFlush();
                }
                ByteBuf stored = chunk.payload();
                enqueuePreReservedDataFrameToKcp(chunk.offset(), stored, stored.readerIndex(), chunkLen, true);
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

    private void enqueuePreReservedDataFrameToKcp(long offset, ByteBuf payload, int readerIndex, int len,
                                                  boolean shareFullMss) {
        if (len <= 0 || len > StreamFrameCodec.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Invalid chunk length: " + len);
        }
        int headerBytes;
        if (needExplicitOffset) {
            dataFrameHeaderScratch[0] = (byte) StreamFrameCodec.TYPE_DATA_AT;
            dataFrameHeaderScratch[1] = (byte) (offset >>> 56);
            dataFrameHeaderScratch[2] = (byte) (offset >>> 48);
            dataFrameHeaderScratch[3] = (byte) (offset >>> 40);
            dataFrameHeaderScratch[4] = (byte) (offset >>> 32);
            dataFrameHeaderScratch[5] = (byte) (offset >>> 24);
            dataFrameHeaderScratch[6] = (byte) (offset >>> 16);
            dataFrameHeaderScratch[7] = (byte) (offset >>> 8);
            dataFrameHeaderScratch[8] = (byte) offset;
            dataFrameHeaderScratch[9] = (byte) (len >>> 8);
            dataFrameHeaderScratch[10] = (byte) len;
            headerBytes = 11;
            needExplicitOffset = false;
        } else {
            dataFrameHeaderScratch[0] = (byte) StreamFrameCodec.TYPE_DATA_CONT;
            dataFrameHeaderScratch[1] = (byte) (len >>> 8);
            dataFrameHeaderScratch[2] = (byte) len;
            headerBytes = 3;
        }
        sendFramedFullyToKcp(dataFrameHeaderScratch, headerBytes, payload, readerIndex, len, shareFullMss);
    }

    private void sendFramedFullyToKcp(byte[] header, int headerLen, ByteBuf payload, int readerIndex, int len,
                                      boolean shareFullMss) {
        int maxCall = Math.max(1, (KcpCore.IKCP_WND_RCV - 2) * kcp.mss());
        if (headerLen + len <= maxCall) {
            int res = kcp.sendFramed(header, headerLen, payload, readerIndex, len, shareFullMss);
            if (res < 0) {
                throw new IllegalStateException("kcp.sendFramed failed: " + res);
            }
            return;
        }
        int firstPayload = Math.max(0, maxCall - headerLen);
        int res = kcp.sendFramed(header, headerLen, payload, readerIndex, firstPayload, shareFullMss);
        if (res < 0) {
            throw new IllegalStateException("kcp.sendFramed failed: " + res);
        }
        int pos = readerIndex + firstPayload;
        int rem = len - firstPayload;
        while (rem > 0) {
            int step = Math.min(rem, maxCall);
            res = kcp.sendFramed(null, 0, payload, pos, step, shareFullMss);
            if (res < 0) {
                throw new IllegalStateException("kcp.sendFramed failed: " + res);
            }
            pos += step;
            rem -= step;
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
        if (customCc != null) {
            customCc.resetForNewEpoch();
        }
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
                        || kcp.waitSnd() >= kcp.sndWnd() * 2) {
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
                    enqueuePreReservedDataFrameToKcp(offset, buf, readerIndex, length, true);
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
        int rc = kcp.inputOwned(wirePacket);
        if (rc < 0) {
            return rc;
        }

        drainKcpRecv(now);
        refreshAdvertisedRecvWindow();

        if (kcp.ackCount() > 0) {
            // T09 + P03: On weak/daily (!immediateAckOnFirstOrGap), batch up to 16 ACKs (or ackCoalesceMillis=8ms)
            // so 20-packet RS groups finish parity recovery before premature KCP fast-retransmit ACKs fire!
            int ackBatchThreshold = params.immediateAckOnFirstOrGap ? 8 : 16;
            boolean burstOrGap = kcp.ackCount() >= ackBatchThreshold
                    || (params.immediateAckOnFirstOrGap && (firstPacket || kcp.hasOutOfOrderGap()));
            if (burstOrGap) {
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
        // Duplicate ACKs must not retry a blocked repair or move its scheduled tick.
        if (kcp.lastInputAckedAny() && (kcp.hasFastRetransmitPending()
                || (!kcp.isPacedOut() && (kcp.nsndQue() > 0 || kcp.hasUnsentInSndBuf())))) {
            kcp.flushNow((int) now);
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
        int drainedBytes = 0;
        while (!closed && !inboundPaused && (seg = kcp.pollRecvBuf()) != null) {
            int firstLen = seg.readableBytes();
            // R4.11: When multiple ordered KCP segments are already queued (e.g., burst or RS recovery),
            // coalesce up to 16 KiB into one buffer to slash downstream TCP writeAndFlush syscalls on 1-vCPU RX.
            int nextSize = kcp.peekSize();
            if (nextSize > 0 && firstLen < 16 * 1024) {
                int cap = Math.min(16 * 1024, firstLen + nextSize + 4096);
                ByteBuf coalesced = alloc.ioBuffer(cap);
                try {
                    coalesced.writeBytes(seg);
                    seg.release();
                    seg = null;
                    while (!closed && !inboundPaused && coalesced.readableBytes() < 16 * 1024) {
                        int peek = kcp.peekSize();
                        if (peek <= 0 || coalesced.readableBytes() + peek > 16 * 1024) {
                            break;
                        }
                        ByteBuf extra = kcp.pollRecvBuf();
                        if (extra == null) {
                            break;
                        }
                        try {
                            coalesced.writeBytes(extra);
                        } finally {
                            extra.release();
                        }
                    }
                    drainedBytes += coalesced.readableBytes();
                    frameDecoder.feed(coalesced, frameListener, canDeliverInbound);
                } finally {
                    if (seg != null) {
                        seg.release();
                    }
                    coalesced.release();
                }
            } else {
                drainedBytes += firstLen;
                try {
                    frameDecoder.feed(seg, frameListener, canDeliverInbound);
                } finally {
                    seg.release();
                }
            }
        }
        if (drainedBytes > 0) {
            if (rxRateWindowStartMillis < 0L) {
                rxRateWindowStartMillis = now;
            }
            rxRateWindowBytes += drainedBytes;
            long dt = now - rxRateWindowStartMillis;
            if (dt >= 250L) {
                double sample = (rxRateWindowBytes * 1000.0) / dt;
                rxRateBytesPerSec = rxRateBytesPerSec <= 0.0 ? sample : (rxRateBytesPerSec * 0.5 + sample * 0.5);
                rxRateWindowStartMillis = now;
                rxRateWindowBytes = 0L;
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
        int segCap = (int) Math.min(kcp.rcvWnd(), Math.min(KcpProfileParams.MAX_WIRE_WINDOW, availBytes / mss));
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
                && kcp.waitSnd() < kcp.sndWnd() * 2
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
