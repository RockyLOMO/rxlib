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
    private static final int MIN_RTT_WINDOW_MILLIS = 10_000;
    private static final int RATE_WINDOW_SLOTS = 8;
    private static final double[] PROBE_GAINS = {1.50, 1.25, 0.90, 1.0, 1.0, 1.0};

    private final SendBudget sendBudget;
    private final double bdpGain;
    private final int minCwnd;
    private int maxCwnd;
    private final boolean lowLatencyMode;
    private final LongSupplier clockMillis;
    private boolean externalWireAccounting;

    private final double[] rateSamples = new double[RATE_WINDOW_SLOTS];
    private int rateSampleCursor;
    private int rateSampleCount;

    private int minRttMillis = Integer.MAX_VALUE;
    private int minRttObservedAt;
    private int latestSrttMillis;
    private int latestQueueDelayMillis;
    // R4.12: 2-slot sliding recent-min RTT window isolates standing queue delay from random-loss RS tail RTTs.
    private int curWindowMinRtt = Integer.MAX_VALUE;
    private int prevWindowMinRtt = Integer.MAX_VALUE;
    private int curWindowStartMillis;
    private boolean hasCurWindow;

    private long roundDeliveredBytes;
    private int roundStartMillis;
    private boolean hasSeenFirstAck;
    private boolean roundAppLimited;
    private boolean roundHadFullFlight;
    private boolean initialized;

    private double maxDeliveryRateBytesPerSec;
    private int probeCycleIndex;
    private int lastCycleAdvanceMillis;
    private boolean inStartup = true;
    private int startupStallRounds;
    private double startupBestRate;
    private int consecutiveCongestedTimeouts;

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
        return maxDeliveryRateBytesPerSec;
    }

    public int minRttMillis() {
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    public int effectiveSrttMillis() {
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    public int queueDelayMillis() {
        return latestQueueDelayMillis;
    }

    public long pacingRateBytesPerSec() {
        return sendBudget.rateBytesPerSec();
    }

    public int maxCwnd() {
        return maxCwnd;
    }

    public long bdpBytes() {
        int rtt = effectiveMinRtt();
        return Math.round((maxDeliveryRateBytesPerSec * rtt) / 1000.0);
    }

    @Override
    public String name() {
        return lowLatencyMode ? "bdp-pacing-lowlat" : "bdp-pacing";
    }

    @Override
    public void setMaxCwnd(int newMaxCwnd) {
        int next = Math.max(this.minCwnd, newMaxCwnd);
        if (next > this.maxCwnd && !isQueueCongested()) {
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
        this.consecutiveCongestedTimeouts = 0;
        this.startupStallRounds = 0;
        this.initialized = false;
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
        this.minRttObservedAt = kcp.current();
        this.initialized = true;
        return true;
    }

    @Override
    public void onRtt(KcpCore kcp, int rtt) {
        if (rtt <= 0) {
            return;
        }
        int now = kcp.current();
        latestSrttMillis = kcp.srtt() > 0 ? kcp.srtt() : rtt;
        boolean expired = KcpCore.itimediff(now, minRttObservedAt) >= MIN_RTT_WINDOW_MILLIS;
        if (expired || rtt <= minRttMillis) {
            minRttMillis = rtt;
            minRttObservedAt = now;
        }
        int winMs = Math.max(200, Math.min(500, effectiveMinRtt()));
        if (!hasCurWindow) {
            hasCurWindow = true;
            curWindowStartMillis = now;
            curWindowMinRtt = rtt;
            prevWindowMinRtt = Integer.MAX_VALUE;
        } else {
            int winElapsed = KcpCore.itimediff(now, curWindowStartMillis);
            if (winElapsed >= winMs * 2 || winElapsed < 0) {
                curWindowStartMillis = now;
                prevWindowMinRtt = Integer.MAX_VALUE;
                curWindowMinRtt = rtt;
            } else if (winElapsed >= winMs) {
                prevWindowMinRtt = curWindowMinRtt;
                curWindowMinRtt = rtt;
                curWindowStartMillis = now;
            } else if (rtt < curWindowMinRtt) {
                curWindowMinRtt = rtt;
            }
        }
        int recentMin = Math.min(curWindowMinRtt, prevWindowMinRtt);
        latestQueueDelayMillis = recentMin == Integer.MAX_VALUE ? 0 : Math.max(0, recentMin - minRttMillis);
    }

    @Override
    public void onAppLimited(KcpCore kcp, int inflight) {
        roundAppLimited = true;
    }

    @Override
    public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
        if (!externalWireAccounting) {
            sendBudget.chargeBulk(len + KcpCore.IKCP_OVERHEAD, nowMillis(kcp));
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
        sendBudget.recordDeliveredBytes(ackedBytes, nowMillis(kcp));
        int mss = Math.max(1, kcp.mss());
        boolean bulkFlight = priorInFlight >= Math.max(4, kcp.cwnd() >>> 1) || ackedBytes >= mss * 4;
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

        int rtt = effectiveMinRtt();
        int elapsed = KcpCore.itimediff(now, roundStartMillis);
        int sampleWindow = Math.max(40, Math.min(Math.max(rtt, 50), 500));

        if (elapsed >= sampleWindow) {
            double measuredRate = (roundDeliveredBytes * 1000.0) / Math.max(1, elapsed);
            // R4.8: Ignore underestimated rates collected during app-limited / reverse-direction DELIVERY_ACK trickle.
            boolean effectiveAppLimited = roundAppLimited || !roundHadFullFlight
                    || roundDeliveredBytes < (long) mss * 4L;
            if (!effectiveAppLimited || measuredRate >= maxDeliveryRateBytesPerSec) {
                recordRateSample(measuredRate);
            }
            if (inStartup) {
                if (maxDeliveryRateBytesPerSec >= startupBestRate * 1.15) {
                    startupBestRate = maxDeliveryRateBytesPerSec;
                    startupStallRounds = 0;
                } else if (!effectiveAppLimited) {
                    startupStallRounds++;
                    if (startupStallRounds >= 3) {
                        inStartup = false;
                    }
                }
            }
            roundDeliveredBytes = 0;
            roundStartMillis = now;
            roundAppLimited = false;
            roundHadFullFlight = false;
            consecutiveCongestedTimeouts = 0;
        }

        advanceCycleIfDue(now, rtt);
        updateWindowAndPacing(kcp, ackedSegs);
    }

    @Override
    public void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {
        // Under pure random loss (low queue delay), DO NOT halve cwnd!
        // Only trim mildly if queue delay confirms real bottleneck congestion.
        if (isQueueCongested()) {
            int trimmed = Math.max(minCwnd, (priorCwnd * 7) / 8);
            kcp.setCwnd(trimmed);
            kcp.setIncr(trimmed * Math.max(1, kcp.mss()));
            inStartup = false;
            probeCycleIndex = 1; // enter drain phase
        } else {
            updateWindowAndPacing(kcp, 0);
        }
    }

    @Override
    public void onTimeout(KcpCore kcp, int priorCwnd) {
        if (isQueueCongested()) {
            consecutiveCongestedTimeouts++;
            inStartup = false;
            probeCycleIndex = 1;
            int backedOff = Math.max(minCwnd, priorCwnd / 2);
            kcp.setCwnd(backedOff);
            kcp.setIncr(backedOff * Math.max(1, kcp.mss()));
            if (maxDeliveryRateBytesPerSec > 0) {
                sendBudget.backoffRateBytesPerSec(Math.round(maxDeliveryRateBytesPerSec * sendBudget.wireOverheadMultiplier() * 0.70));
            }
        } else {
            // Random-loss timeout without standing queue: trim gently, never collapse to 1!
            int gentle = Math.max(minCwnd, (priorCwnd * 7) / 8);
            kcp.setCwnd(gentle);
            kcp.setIncr(gentle * Math.max(1, kcp.mss()));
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

    private void recordRateSample(double rateBytesPerSec) {
        rateSamples[rateSampleCursor] = rateBytesPerSec;
        rateSampleCursor = (rateSampleCursor + 1) % RATE_WINDOW_SLOTS;
        if (rateSampleCount < RATE_WINDOW_SLOTS) {
            rateSampleCount++;
        }
        double max = 0.0;
        for (int i = 0; i < rateSampleCount; i++) {
            if (rateSamples[i] > max) {
                max = rateSamples[i];
            }
        }
        maxDeliveryRateBytesPerSec = max;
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

    private boolean isQueueCongested() {
        int rtt = effectiveMinRtt();
        int threshold = lowLatencyMode
                ? Math.max(12, rtt / 5)
                : Math.max(25, rtt / 3);
        return latestQueueDelayMillis > threshold;
    }

    private int effectiveMinRtt() {
        if (minRttMillis != Integer.MAX_VALUE && minRttMillis > 0) {
            return minRttMillis;
        }
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return 50;
    }

    private void updateWindowAndPacing(KcpCore kcp, int ackedSegs) {
        int mss = Math.max(1, kcp.mss());
        int startupGrow = Math.max(2, ackedSegs);
        if (maxDeliveryRateBytesPerSec <= 0.0) {
            int startupCwnd = Math.min(maxCwnd, Math.max(minCwnd, kcp.cwnd() + startupGrow));
            kcp.setCwnd(Math.min(startupCwnd, kcp.rmtWnd()));
            kcp.setIncr(kcp.cwnd() * mss);
            return;
        }

        double pacingGain;
        double cwndGain;
        if (isQueueCongested()) {
            pacingGain = lowLatencyMode ? 0.70 : 0.80;
            cwndGain = 1.0;
        } else if (inStartup) {
            pacingGain = Math.min(2.0, bdpGain);
            cwndGain = Math.min(2.75, bdpGain * 1.25);
        } else {
            pacingGain = PROBE_GAINS[probeCycleIndex];
            cwndGain = probeCycleIndex == 0 ? Math.min(2.75, bdpGain * 1.25) : bdpGain;
        }

        long targetRate = Math.round(maxDeliveryRateBytesPerSec * sendBudget.wireOverheadMultiplier() * pacingGain);
        if (inStartup && !isQueueCongested()) {
            targetRate = Math.max(targetRate, SendBudget.DEFAULT_INITIAL_RATE_BYTES_PER_SEC);
        }
        sendBudget.setRateBytesPerSec(targetRate);

        int rtt = Math.max(20, effectiveMinRtt());
        double bdpBytes = (maxDeliveryRateBytesPerSec * rtt) / 1000.0;
        int targetCwnd = (int) Math.ceil((bdpBytes * cwndGain) / mss) + 4;
        if (inStartup && !isQueueCongested()) {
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
