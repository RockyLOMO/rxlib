package org.rx.net.transport.core.stream;

import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;

/**
 * Delivery-rate / minRTT / queue-delay pacing congestion controller implementing {@link KcpCongestionControl}
 * ({@code IKCPOPS}, §6).
 *
 * <p>Key properties:
 * <ul>
 *   <li>Computes target window from {@code BDP = deliveryRate * minRtt * gain}, bounded by
 *       {@code [minCwnd, maxCwnd]} and {@code rmt_wnd}.</li>
 *   <li>Does NOT collapse {@code cwnd} to 1 on random packet loss when queue delay is low
 *       (solving classic Reno/KCP throughput collapse on 10-30% random-loss VPS links).</li>
 *   <li>Detects standing queue growth ({@code srtt - minRtt}) under real bottleneck congestion and
 *       drains queues smoothly instead of flooding like unconstrained {@code nc=1}.</li>
 *   <li>Coordinates directly with {@link SendBudget} so FEC parity, replication copies, retransmits,
 *       and ACKs all share the actual wire rate budget.</li>
 * </ul>
 * </p>
 */
public final class BdpPacingCongestionControl implements KcpCongestionControl {
    private static final int MIN_RTT_WINDOW_MILLIS = 10_000;
    private static final int RATE_WINDOW_SLOTS = 8;
    private static final double[] PROBE_GAINS = {1.25, 0.75, 1.0, 1.0, 1.0, 1.0};

    private final SendBudget sendBudget;
    private final double bdpGain;
    private final int minCwnd;
    private final int maxCwnd;
    private final boolean lowLatencyMode;

    private final double[] rateSamples = new double[RATE_WINDOW_SLOTS];
    private int rateSampleCursor;
    private int rateSampleCount;

    private int minRttMillis = Integer.MAX_VALUE;
    private int minRttObservedAt;
    private int latestSrttMillis;
    private int latestQueueDelayMillis;

    private long roundDeliveredBytes;
    private int roundStartMillis;
    private boolean roundAppLimited;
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
        this.sendBudget = sendBudget == null ? new SendBudget() : sendBudget;
        this.bdpGain = Math.max(1.1, Math.min(3.0, bdpGain));
        this.minCwnd = Math.max(4, minCwnd);
        this.maxCwnd = Math.max(this.minCwnd, maxCwnd);
        this.lowLatencyMode = lowLatencyMode;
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

    public int queueDelayMillis() {
        return latestQueueDelayMillis;
    }

    public long pacingRateBytesPerSec() {
        return sendBudget.rateBytesPerSec();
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
    public boolean init(KcpCore kcp) {
        int initCwnd = Math.max(minCwnd, Math.min(maxCwnd, Math.min(kcp.sndWnd(), 32)));
        kcp.setCwnd(initCwnd);
        kcp.setIncr(initCwnd * Math.max(1, kcp.mss()));
        this.roundStartMillis = kcp.current();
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
        latestQueueDelayMillis = Math.max(0, latestSrttMillis - minRttMillis);
    }

    @Override
    public void onAppLimited(KcpCore kcp, int inflight) {
        roundAppLimited = true;
    }

    @Override
    public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
        sendBudget.chargeBulk(len + KcpCore.IKCP_OVERHEAD, ts);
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
        roundDeliveredBytes += ackedBytes;

        int rtt = effectiveMinRtt();
        int elapsed = KcpCore.itimediff(now, roundStartMillis);
        int sampleWindow = Math.max(20, Math.min(rtt, 200));

        if (elapsed >= sampleWindow) {
            double measuredRate = (roundDeliveredBytes * 1000.0) / Math.max(1, elapsed);
            // Ignore underestimated rates collected during app-limited periods.
            if (!roundAppLimited || measuredRate >= maxDeliveryRateBytesPerSec) {
                recordRateSample(measuredRate);
            }
            if (inStartup) {
                if (maxDeliveryRateBytesPerSec >= startupBestRate * 1.15) {
                    startupBestRate = maxDeliveryRateBytesPerSec;
                    startupStallRounds = 0;
                } else if (!roundAppLimited) {
                    startupStallRounds++;
                    if (startupStallRounds >= 3) {
                        inStartup = false;
                    }
                }
            }
            roundDeliveredBytes = 0;
            roundStartMillis = now;
            roundAppLimited = false;
            consecutiveCongestedTimeouts = 0;
        }

        advanceCycleIfDue(now, rtt);
        updateWindowAndPacing(kcp);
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
            updateWindowAndPacing(kcp);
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
                sendBudget.setRateBytesPerSec(Math.round(maxDeliveryRateBytesPerSec * sendBudget.wireOverheadMultiplier() * 0.70));
            }
        } else {
            // Random-loss timeout without standing queue: trim gently, never collapse to 1!
            int gentle = Math.max(minCwnd, (priorCwnd * 3) / 4);
            kcp.setCwnd(gentle);
            kcp.setIncr(gentle * Math.max(1, kcp.mss()));
        }
    }

    @Override
    public void onTick(KcpCore kcp) {
        if (!initialized) {
            init(kcp);
        }
        sendBudget.refill(kcp.current());
    }

    @Override
    public int pacingBudget(KcpCore kcp) {
        return sendBudget.availableBulkBytes(kcp.current());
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

    private void updateWindowAndPacing(KcpCore kcp) {
        int mss = Math.max(1, kcp.mss());
        if (maxDeliveryRateBytesPerSec <= 0.0) {
            int startupCwnd = Math.min(maxCwnd, Math.max(minCwnd, kcp.cwnd() + 2));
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
            cwndGain = bdpGain;
        } else {
            pacingGain = PROBE_GAINS[probeCycleIndex];
            cwndGain = bdpGain;
        }

        long targetRate = Math.round(maxDeliveryRateBytesPerSec * sendBudget.wireOverheadMultiplier() * pacingGain);
        sendBudget.setRateBytesPerSec(targetRate);

        int rtt = effectiveMinRtt();
        double bdpBytes = (maxDeliveryRateBytesPerSec * rtt) / 1000.0;
        int targetCwnd = (int) Math.ceil((bdpBytes * cwndGain) / mss) + 2;
        int bounded = Math.max(minCwnd, Math.min(maxCwnd, Math.min(kcp.sndWnd(), targetCwnd)));
        if (kcp.rmtWnd() > 0) {
            bounded = Math.min(bounded, kcp.rmtWnd());
        }
        kcp.setCwnd(Math.max(1, bounded));
        kcp.setIncr(kcp.cwnd() * mss);
    }
}
