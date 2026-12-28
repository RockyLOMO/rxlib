package org.rx.net.transport.core.stream;

/**
 * Shared EventLoop-confined RTT, standing-queue, and rolling KCP retransmit-loss signal tracker
 * used by both {@link SharedSessionCongestionControl} and {@link BdpPacingCongestionControl}.
 *
 * <p>Combines two complementary congestion signals without penalizing random WAN loss:
 * <ul>
 *   <li>2-slot recent-min RTT vs min-RTT baseline (isolates standing queue buildup from RS FEC
 *       recovery tail spikes and resists baseline drift while congested).</li>
 *   <li>Matched 2-bucket rolling KCP retransmit ratio from {@code onPacketSent(..., xmit)} so
 *       shallow/CPU-limited receiver drops or Karn-masked timeout storms still exit Startup and
 *       back off pacing before self-congestion explodes.</li>
 * </ul>
 * </p>
 */
final class PathCongestionSignals {
    private static final long MIN_RTT_WINDOW_MILLIS = 10_000L;
    private static final long MAX_CONGESTED_MIN_RTT_HOLD_MILLIS = 30_000L;
    private static final double QUEUE_BACKED_RETX_RATIO = 0.22;
    private static final double SUSTAINED_OVERFLOW_RETX_RATIO = 0.28;
    private static final double EXTREME_OVERFLOW_RETX_RATIO = 0.36;
    private static final double ELEVATED_LOSS_RETX_RATIO = 0.25;

    private final boolean lowLatencyMode;
    private final boolean sharedMode;

    private int minRttMillis = Integer.MAX_VALUE;
    private long minRttObservedMillis = -1L;
    private int latestSrttMillis;
    private int latestQueueDelayMillis;
    private int curWindowMinRtt = Integer.MAX_VALUE;
    private int prevWindowMinRtt = Integer.MAX_VALUE;
    private long curWindowStartMillis = -1L;

    private long lossWindowStartMillis = -1L;
    private long prevInitialBytes;
    private long prevRetxBytes;
    private long curInitialBytes;
    private long curRetxBytes;

    PathCongestionSignals(boolean lowLatencyMode, boolean sharedMode) {
        this.lowLatencyMode = lowLatencyMode;
        this.sharedMode = sharedMode;
    }

    int minRttMillis() {
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    int effectiveMinRtt() {
        if (minRttMillis != Integer.MAX_VALUE && minRttMillis > 0) {
            return minRttMillis;
        }
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return 50;
    }

    int effectiveSrttMillis() {
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    int queueDelayMillis() {
        return latestQueueDelayMillis;
    }

    boolean isQueueCongested() {
        int rtt = effectiveMinRtt();
        int threshold;
        if (lowLatencyMode) {
            threshold = sharedMode ? Math.max(15, rtt / 4) : Math.max(12, rtt / 5);
        } else {
            threshold = sharedMode ? Math.max(30, rtt / 3) : Math.max(25, rtt / 3);
        }
        return latestQueueDelayMillis > threshold;
    }

    /** Mild SRTT inflation above minRTT (distinguishes buffered receiver overload from pure random WAN loss). */
    private boolean hasSrttQueuePressure() {
        if (minRttMillis == Integer.MAX_VALUE || minRttMillis <= 0 || latestSrttMillis <= minRttMillis) {
            return false;
        }
        int srttExcess = latestSrttMillis - minRttMillis;
        return srttExcess > Math.max(20, minRttMillis / 5);
    }

    void recordRtt(int rtt, int kcpSrtt, long nowMillis, int mss) {
        if (rtt <= 0) {
            return;
        }
        if (sharedMode) {
            if (latestSrttMillis <= 0) {
                latestSrttMillis = kcpSrtt > 0 ? kcpSrtt : rtt;
            } else {
                latestSrttMillis = (latestSrttMillis * 7 + rtt) / 8;
            }
        } else {
            latestSrttMillis = kcpSrtt > 0 ? kcpSrtt : rtt;
        }

        long age = minRttObservedMillis < 0L ? Long.MAX_VALUE : (nowMillis - minRttObservedMillis);
        boolean lossCongestedNow = isLossCongested(mss);
        boolean expired = age >= (lossCongestedNow ? MAX_CONGESTED_MIN_RTT_HOLD_MILLIS : MIN_RTT_WINDOW_MILLIS);
        if (minRttObservedMillis < 0L || rtt <= minRttMillis) {
            minRttMillis = rtt;
            minRttObservedMillis = nowMillis;
        } else if (expired) {
            // Step minRtt upward smoothly (+25% max per window) while the path is still bloated (>1.5x minRtt)
            // so transient ISP standing queues cannot jump minRtt 5x in one shot and inflate BDP cwnd.
            int nextMin = rtt;
            if (minRttMillis > 0 && rtt > (minRttMillis * 3) / 2 && latestSrttMillis > (minRttMillis * 3) / 2) {
                nextMin = Math.min(rtt, Math.max(minRttMillis + 25, (minRttMillis * 5) / 4));
            }
            minRttMillis = nextMin;
            minRttObservedMillis = nowMillis;
        }

        long winMs = Math.max(200L, Math.min(500L, effectiveMinRtt()));
        if (curWindowStartMillis < 0L) {
            curWindowStartMillis = nowMillis;
            curWindowMinRtt = rtt;
            prevWindowMinRtt = Integer.MAX_VALUE;
        } else {
            long elapsed = nowMillis - curWindowStartMillis;
            if (elapsed >= winMs * 2L || elapsed < 0L) {
                curWindowStartMillis = nowMillis;
                prevWindowMinRtt = Integer.MAX_VALUE;
                curWindowMinRtt = rtt;
            } else if (elapsed >= winMs) {
                prevWindowMinRtt = curWindowMinRtt;
                curWindowMinRtt = rtt;
                curWindowStartMillis = nowMillis;
            } else if (rtt < curWindowMinRtt) {
                curWindowMinRtt = rtt;
            }
        }
        int recentMin = Math.min(curWindowMinRtt, prevWindowMinRtt);
        latestQueueDelayMillis = recentMin == Integer.MAX_VALUE ? 0 : Math.max(0, recentMin - minRttMillis);
    }

    void recordPacketSent(int segBytes, int xmit, long nowMillis) {
        if (segBytes <= 0) {
            return;
        }
        maybeRotateLossWindow(nowMillis);
        if (xmit <= 1) {
            curInitialBytes += segBytes;
        } else {
            curRetxBytes += segBytes;
        }
    }

    void onDeliveryRoundComplete(long nowMillis) {
        rotateLossWindow(nowMillis);
    }

    private void maybeRotateLossWindow(long nowMillis) {
        if (lossWindowStartMillis < 0L) {
            lossWindowStartMillis = nowMillis;
            return;
        }
        long step = Math.max(200L, Math.min(500L, effectiveMinRtt()));
        long elapsed = nowMillis - lossWindowStartMillis;
        if (elapsed >= step * 2L || elapsed < 0L) {
            prevInitialBytes = 0L;
            prevRetxBytes = 0L;
            curInitialBytes = 0L;
            curRetxBytes = 0L;
            lossWindowStartMillis = nowMillis;
        } else if (elapsed >= step) {
            rotateLossWindow(nowMillis);
        }
    }

    private void rotateLossWindow(long nowMillis) {
        if (curInitialBytes > 0L || curRetxBytes > 0L) {
            prevInitialBytes = curInitialBytes;
            prevRetxBytes = curRetxBytes;
            curInitialBytes = 0L;
            curRetxBytes = 0L;
        }
        lossWindowStartMillis = nowMillis;
    }

    double retransmitRatio(int mss) {
        long total = prevInitialBytes + curInitialBytes + prevRetxBytes + curRetxBytes;
        long minBytes = 16L * Math.max(256, mss);
        if (total < minBytes) {
            return 0.0;
        }
        return (double) (prevRetxBytes + curRetxBytes) / (double) total;
    }

    private boolean isSustainedTwoWindowOverflow(int mss) {
        long minBucket = 8L * Math.max(256, mss);
        long prevTotal = prevInitialBytes + prevRetxBytes;
        long curTotal = curInitialBytes + curRetxBytes;
        if (prevTotal < minBucket || curTotal < minBucket) {
            return false;
        }
        return ((double) prevRetxBytes / (double) prevTotal) >= SUSTAINED_OVERFLOW_RETX_RATIO
                && ((double) curRetxBytes / (double) curTotal) >= SUSTAINED_OVERFLOW_RETX_RATIO;
    }

    boolean isStartupLossExit(int mss, boolean rateStalled) {
        double ratio = retransmitRatio(mss);
        if (ratio >= EXTREME_OVERFLOW_RETX_RATIO) {
            return true;
        }
        if (ratio >= QUEUE_BACKED_RETX_RATIO && (hasSrttQueuePressure() || rateStalled)) {
            return true;
        }
        return isSustainedTwoWindowOverflow(mss);
    }

    boolean isLossCongested(int mss) {
        double ratio = retransmitRatio(mss);
        if (ratio >= EXTREME_OVERFLOW_RETX_RATIO) {
            return true;
        }
        if (ratio >= QUEUE_BACKED_RETX_RATIO && hasSrttQueuePressure()) {
            return true;
        }
        return isSustainedTwoWindowOverflow(mss);
    }

    boolean isElevatedLoss(int mss) {
        return retransmitRatio(mss) >= ELEVATED_LOSS_RETX_RATIO;
    }

    boolean isCongested(int mss) {
        return isQueueCongested() || isLossCongested(mss);
    }

    void resetLossWindow() {
        lossWindowStartMillis = -1L;
        prevInitialBytes = 0L;
        prevRetxBytes = 0L;
        curInitialBytes = 0L;
        curRetxBytes = 0L;
    }
}
