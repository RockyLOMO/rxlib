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
}
