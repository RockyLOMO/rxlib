package org.rx.net.transport.core.stream;

import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;

import java.util.function.LongSupplier;

/**
 * Delivery-rate / minRTT / queue-delay pacing congestion controller implementing {@link KcpCongestionControl}
 * ({@code IKCPOPS}, §6 &amp; R4 Items 07/08).
 *
 * <p>Key properties:
 * <ul>
 *   <li>Uses 64-bit {@code clockMillis} uniformly when calling {@link SendBudget} (zero 32-bit truncation).</li>
 *   <li>Supports external outer-wire accounting ({@code UdpPacingScheduler}) so wire bytes are never
 *       double-charged across KCP and the final UDP carrier exit.</li>
 *   <li>Computes target window from {@code BDP = deliveryRate * minRtt * gain}, bounded by dynamic
 *       {@code [minCwnd, maxCwnd]} (synchronized with BDP window growth) and {@code rmt_wnd}.</li>
 *   <li>Preserves {@code initialInflightBytes} on {@link #init(KcpCore)} instead of crushing {@code cwnd} down to 32.</li>
 *   <li>Reports exact {@link #nextPacingDelayMillis(KcpCore)} so {@link KcpCore#check(int)} never busy-spins at 0ms.</li>
 * </ul>
 * </p>
 */
public final class BdpPacingCongestionControl implements KcpCongestionControl {
    private static final double[] PROBE_GAINS = {1.35, 0.85, 1.05, 1.02, 1.00, 0.98};

    private final SendBudget sendBudget;
    private final double bdpGain;
    private final int minCwnd;
    private int maxCwnd;
    private final boolean lowLatencyMode;
    private final LongSupplier clockMillis;
    private boolean externalWireAccounting;

    private final DeliveryRateWindow deliveryRate = new DeliveryRateWindow();
    private final PathCongestionSignals signals;

    private long roundDeliveredBytes;
    private int roundStartMillis;
    private boolean hasSeenFirstAck;
    private boolean roundAppLimited;
    private boolean roundHadFullFlight;
    private boolean initialized;
    private int lastKnownMss = 1100;

    private int probeCycleIndex;
    private int lastCycleAdvanceMillis;
    private boolean inStartup = true;
    private int startupStallRounds;
    private double startupBestRate;

    public BdpPacingCongestionControl(SendBudget sendBudget, double bdpGain,
                                      int minCwnd, int maxCwnd, boolean lowLatencyMode) {
        this(sendBudget, bdpGain, minCwnd, maxCwnd, lowLatencyMode, null);
    }

    public BdpPacingCongestionControl(SendBudget sendBudget, double bdpGain,
                                      int minCwnd, int maxCwnd, boolean lowLatencyMode,
                                      LongSupplier clockMillis) {
        this.sendBudget = sendBudget == null ? new SendBudget() : sendBudget;
        this.bdpGain = Math.max(1.1, Math.min(3.0, bdpGain));
        this.minCwnd = Math.max(4, minCwnd);
        this.maxCwnd = Math.max(this.minCwnd, maxCwnd);
        this.lowLatencyMode = lowLatencyMode;
        this.clockMillis = clockMillis;
        this.signals = new PathCongestionSignals(lowLatencyMode, false);
    }

    /**
     * When {@code true}, final outer wire bytes are charged exclusively by the carrier pacing scheduler
     * at UDP exit (preventing double-charging between KCP and carrier FEC/framing).
     */
    public void setExternalWireAccounting(boolean externalWireAccounting) {
        this.externalWireAccounting = externalWireAccounting;
    }

    private long nowMillis(KcpCore kcp) {
        return clockMillis != null ? clockMillis.getAsLong() : Integer.toUnsignedLong(kcp.current());
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    public double deliveryRateBytesPerSec() {
        return deliveryRate.peak();
    }

    public int minRttMillis() {
        return signals.minRttMillis();
    }

    public int effectiveSrttMillis() {
        return signals.effectiveSrttMillis();
    }

    public int queueDelayMillis() {
        return signals.queueDelayMillis();
    }

    public long pacingRateBytesPerSec() {
        return sendBudget.rateBytesPerSec();
    }

    public int maxCwnd() {
        return maxCwnd;
    }

    public long bdpBytes() {
        int rtt = signals.effectiveMinRtt();
        return Math.round((deliveryRate.peak() * rtt) / 1000.0);
    }

    @Override
    public String name() {
        return lowLatencyMode ? "bdp-pacing-lowlat" : "bdp-pacing";
    }

    @Override
    public void setMaxCwnd(int newMaxCwnd) {
        int next = Math.max(this.minCwnd, newMaxCwnd);
        if (next > this.maxCwnd && !signals.isCongested(lastKnownMss)) {
            this.startupStallRounds = 0;
            this.probeCycleIndex = 0;
        }
        this.maxCwnd = next;
    }

    @Override
    public void resetForNewEpoch() {
        this.roundDeliveredBytes = 0L;
        this.hasSeenFirstAck = false;
        this.roundAppLimited = false;
        this.roundHadFullFlight = false;
        this.startupStallRounds = 0;
        this.initialized = false;
        this.signals.resetLossWindow();
    }

    @Override
    public boolean init(KcpCore kcp) {
        // Preserve profile initialInflightBytes (e.g., weak=128KiB ~100 segs) instead of crushing to 32!
        int desired = Math.max(32, kcp.cwnd());
        int initCwnd = Math.max(minCwnd, Math.min(maxCwnd, Math.min(kcp.sndWnd(), desired)));
        kcp.setCwnd(initCwnd);
        kcp.setIncr(initCwnd * Math.max(1, kcp.mss()));
        this.roundStartMillis = kcp.current();
        this.hasSeenFirstAck = false;
        this.lastCycleAdvanceMillis = kcp.current();
        this.initialized = true;
        return true;
    }

    @Override
    public void onRtt(KcpCore kcp, int rtt) {
        int mss = Math.max(1, kcp.mss());
        lastKnownMss = mss;
        signals.recordRtt(rtt, kcp.srtt(), nowMillis(kcp), mss);
    }

    @Override
    public void onAppLimited(KcpCore kcp, int inflight) {
        roundAppLimited = true;
    }

    @Override
    public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
        long nowMs = nowMillis(kcp);
        signals.recordPacketSent(len, xmit, nowMs);
        if (!externalWireAccounting) {
            sendBudget.chargeBulk(len + KcpCore.IKCP_OVERHEAD, nowMs);
        }
    }

    @Override
    public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
        if (!initialized) {
            init(kcp);
        }
        if (ackedBytes <= 0) {
            return;
        }
        int now = kcp.current();
        long nowMs = nowMillis(kcp);
        sendBudget.recordDeliveredBytes(ackedBytes, nowMs);
        int mss = Math.max(1, kcp.mss());
        lastKnownMss = mss;
        boolean bulkFlight = DeliveryRateWindow.isBulkFlight(priorInFlight, kcp.cwnd(), ackedBytes, mss);
        if (!hasSeenFirstAck) {
            // Anchor delivery-rate measurement on the first returning ACK so initial 1-RTT propagation wait
            // never collapses measured delivery rate to 1 segment / RTT!
            hasSeenFirstAck = true;
            roundStartMillis = now;
            roundDeliveredBytes = ackedBytes;
            roundAppLimited = !bulkFlight;
            roundHadFullFlight = bulkFlight;
            updateWindowAndPacing(kcp, ackedSegs);
            return;
        }
        if (bulkFlight) {
            roundHadFullFlight = true;
        }
        roundDeliveredBytes += ackedBytes;

        int rtt = signals.effectiveMinRtt();
        int elapsed = KcpCore.itimediff(now, roundStartMillis);
        int sampleWindow = Math.max(40, Math.min(Math.max(rtt, 50), 500));

        if (elapsed >= sampleWindow) {
            double roundRate = roundDeliveredBytes * 1000.0 / elapsed;
            boolean effectiveAppLimited = deliveryRate.recordRound(roundDeliveredBytes, elapsed, mss,
                    roundAppLimited || !roundHadFullFlight);
            boolean congestedNow = signals.isCongested(mss);
            if (signals.isLossCongested(mss) && !effectiveAppLimited
                    && sendBudget.rateBytesPerSec() >= 1024L * 1024L) {
                deliveryRate.capPeakOnCongestion(roundRate);
            }
            if (inStartup) {
                boolean rateGrowing = deliveryRate.peak() >= startupBestRate * 1.15;
                if (congestedNow || signals.isStartupLossExit(mss, !rateGrowing && !effectiveAppLimited)) {
                    inStartup = false;
                    probeCycleIndex = 1;
                } else if (rateGrowing) {
                    startupBestRate = deliveryRate.peak();
                    startupStallRounds = 0;
                } else if (!effectiveAppLimited) {
                    startupStallRounds++;
                    if (startupStallRounds >= 3) {
                        inStartup = false;
                        probeCycleIndex = 2;
                        lastCycleAdvanceMillis = now;
                    }
                }
            }
            signals.onDeliveryRoundComplete(nowMs);
            roundDeliveredBytes = 0;
            roundStartMillis = now;
            roundAppLimited = false;
            roundHadFullFlight = false;
        }

        advanceCycleIfDue(now, rtt);
        updateWindowAndPacing(kcp, ackedSegs);
    }

    @Override
    public void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {
        // Under pure random loss (low queue delay and normal retransmit ratio), DO NOT halve cwnd!
        // Only trim mildly if queue delay or sustained retransmit ratio confirms congestion.
        int mss = Math.max(1, kcp.mss());
        boolean lossCongested = signals.isLossCongested(mss) || (inStartup && signals.isStartupLossExit(mss, false));
        if (lossCongested || signals.isQueueCongested()) {
            int trimmed = Math.max(minCwnd, (priorCwnd * 7) / 8);
            kcp.setCwnd(trimmed);
            kcp.setIncr(trimmed * mss);
            inStartup = false;
            probeCycleIndex = lossCongested ? 1 : 2;
            if (lossCongested && deliveryRate.peak() > 0) {
                sendBudget.backoffRateBytesPerSec(Math.round(
                        deliveryRate.peak() * sendBudget.structuralWireOverheadMultiplier() * 0.80));
            }
        } else {
            updateWindowAndPacing(kcp, 0);
        }
    }

    @Override
    public void onTimeout(KcpCore kcp, int priorCwnd) {
        int mss = Math.max(1, kcp.mss());
        if (signals.isCongested(mss) || (inStartup && signals.isStartupLossExit(mss, false))) {
            inStartup = false;
            probeCycleIndex = 1;
            int backedOff = Math.max(minCwnd, priorCwnd / 2);
            kcp.setCwnd(backedOff);
            kcp.setIncr(backedOff * mss);
            if (deliveryRate.peak() > 0) {
                sendBudget.backoffRateBytesPerSec(Math.round(
                        deliveryRate.peak() * sendBudget.structuralWireOverheadMultiplier() * 0.70));
            }
        } else {
            // Random-loss timeout without standing queue or loss storm: trim gently, never collapse to 1!
            int gentle = Math.max(minCwnd, (priorCwnd * 7) / 8);
            kcp.setCwnd(gentle);
            kcp.setIncr(gentle * mss);
        }
    }

    @Override
    public void onTick(KcpCore kcp) {
        if (!initialized) {
            init(kcp);
        }
        sendBudget.refill(nowMillis(kcp));
    }

    @Override
    public int pacingBudget(KcpCore kcp) {
        return sendBudget.availableBulkBytes(nowMillis(kcp));
    }

    @Override
    public int nextPacingDelayMillis(KcpCore kcp) {
        long ms = sendBudget.millisUntilBytesAvailable(kcp.mss() + KcpCore.IKCP_OVERHEAD, nowMillis(kcp));
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, ms));
    }

    private void advanceCycleIfDue(int now, int rtt) {
        int cycleStep = Math.max(40, rtt);
        if (KcpCore.itimediff(now, lastCycleAdvanceMillis) >= cycleStep) {
            lastCycleAdvanceMillis = now;
            if (!inStartup) {
                probeCycleIndex = (probeCycleIndex + 1) % PROBE_GAINS.length;
            }
        }
    }

    private void updateWindowAndPacing(KcpCore kcp, int ackedSegs) {
        int mss = Math.max(1, kcp.mss());
        int startupGrow = Math.max(2, ackedSegs);
        if (deliveryRate.peak() <= 0.0) {
            int startupCwnd = Math.min(maxCwnd, Math.max(minCwnd, kcp.cwnd() + startupGrow));
            kcp.setCwnd(Math.min(startupCwnd, kcp.rmtWnd()));
            kcp.setIncr(kcp.cwnd() * mss);
            return;
        }

        boolean congested = signals.isCongested(mss);
        double pacingGain;
        double cwndGain;
        if (congested) {
            pacingGain = lowLatencyMode ? 0.70 : 0.80;
            cwndGain = 1.0;
        } else if (inStartup) {
            pacingGain = Math.min(2.0, bdpGain);
            cwndGain = Math.min(2.75, bdpGain * 1.25);
        } else {
            pacingGain = PROBE_GAINS[probeCycleIndex];
            if (pacingGain > 1.05 && signals.isElevatedLoss(mss)) {
                pacingGain = 1.05;
            }
            cwndGain = probeCycleIndex == 0 ? Math.min(2.75, bdpGain * 1.25) : bdpGain;
        }

        double wireMult = congested
                ? sendBudget.structuralWireOverheadMultiplier()
                : sendBudget.wireOverheadMultiplier();
        long targetRate = Math.round(deliveryRate.peak() * wireMult * pacingGain);
        if (inStartup && !congested) {
            targetRate = Math.max(targetRate, SendBudget.DEFAULT_INITIAL_RATE_BYTES_PER_SEC);
        }
        sendBudget.setRateBytesPerSec(targetRate);

        int rtt = Math.max(20, signals.effectiveMinRtt());
        double bdpBytes = (deliveryRate.peak() * rtt) / 1000.0;
        int targetCwnd = (int) Math.ceil((bdpBytes * cwndGain) / mss) + 4;
        if (inStartup && !congested) {
            targetCwnd = Math.max(targetCwnd, Math.min(kcp.sndWnd(), kcp.cwnd() + startupGrow));
        }
        int bounded = Math.max(minCwnd, Math.min(maxCwnd, Math.min(kcp.sndWnd(), targetCwnd)));
        if (kcp.rmtWnd() > 0) {
            bounded = Math.min(bounded, kcp.rmtWnd());
        }
        kcp.setCwnd(Math.max(1, bounded));
        kcp.setIncr(kcp.cwnd() * mss);
    }
}
