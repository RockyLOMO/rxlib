package org.rx.net.transport.core.stream;

/** EventLoop-confined peak over the last eight accepted delivery rounds. */
final class DeliveryRateWindow {
    private final double[] samples = new double[8];
    private int cursor;
    private double peak;

    double peak() {
        return peak;
    }

    static boolean isBulkFlight(int inflight, int cwnd, int ackedBytes, int mss) {
        return inflight >= Math.max(4, cwnd >>> 1) || ackedBytes >= minimumBytes(mss);
    }

    private static long minimumBytes(int mss) {
        return 4L * mss;
    }

    /** Returns whether this round is app-limited for startup stall accounting. */
    boolean recordRound(long bytes, long elapsedMillis, int mss, boolean appLimited) {
        boolean small = bytes < minimumBytes(mss);
        if (small && peak == 0.0) {
            // Reverse DELIVERY_ACK traffic alone cannot establish path capacity.
            return true;
        }
        boolean limited = appLimited || small;
        double rate = bytes * 1000.0 / elapsedMillis;
        if (!limited || rate >= peak) {
            samples[cursor] = rate;
            cursor = (cursor + 1) % samples.length;
            peak = rate;
            for (double sample : samples) {
                peak = Math.max(peak, sample);
            }
        }
        return limited;
    }

    /**
     * Pulls down stale pre-congestion peaks when a full round completes under standing queue or heavy loss,
     * allowing pacing to converge onto the bottleneck's true sustainable delivery rate within 2-3 RTTs.
     */
    void capPeakOnCongestion(double sustainableRate) {
        if (sustainableRate <= 0.0 || sustainableRate >= peak) {
            return;
        }
        double ceiling = Math.max(sustainableRate * 1.05, peak * 0.85);
        if (ceiling >= peak) {
            return;
        }
        double nextPeak = 0.0;
        for (int i = 0; i < samples.length; i++) {
            if (samples[i] > ceiling) {
                samples[i] = ceiling;
            }
            if (samples[i] > nextPeak) {
                nextPeak = samples[i];
            }
        }
        peak = nextPeak;
    }
}
