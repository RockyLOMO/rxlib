package org.rx.net.transport.core.stream;

/**
 * Shared line-rate pacing budget per session accounting for ALL actual wire bytes
 * (KCP data, retransmits, FEC parity, replication copies, and control/ACK frames).
 *
 * <p>Control/ACK frames always debit the budget (preventing ACK starvation while forcing bulk data
 * to yield cleanly when line rate is saturated, §6).</p>
 */
public final class SendBudget {
    public static final long MIN_RATE_BYTES_PER_SEC = 64L * 1024L;          // 64 KiB/s floor
    public static final long DEFAULT_INITIAL_RATE_BYTES_PER_SEC = 512L * 1024L; // 512 KiB/s start
    public static final long DEFAULT_MAX_RATE_BYTES_PER_SEC = 50L * 1024L * 1024L; // 50 MiB/s hard cap

    private final long minRateBytesPerSec;
    private final long maxRateBytesPerSec;
    private final int maxBurstMillis;

    private long rateBytesPerSec;
    private double tokensBytes;
    private long lastRefillMillis = -1L;

    private long totalBulkChargedBytes;
    private long totalControlChargedBytes;
    private long totalParityChargedBytes;
    private long pacingThrottledEvents;
    // Rolling EMA for actual wire-to-bulk multiplier so FEC parity / replication never causes a pacing death spiral.
    private double ewmaBulkBytes = 4096.0;
    private double ewmaWireBytes = 4096.0;

    public SendBudget(long initialRateBytesPerSec, long minRateBytesPerSec, long maxRateBytesPerSec, int maxBurstMillis) {
        this.minRateBytesPerSec = Math.max(8192L, minRateBytesPerSec);
        this.maxRateBytesPerSec = Math.max(this.minRateBytesPerSec, maxRateBytesPerSec);
        this.maxBurstMillis = Math.max(5, Math.min(100, maxBurstMillis));
        this.rateBytesPerSec = clampRate(initialRateBytesPerSec);
        this.tokensBytes = maxBurstBytes();
    }

    public SendBudget() {
        this(DEFAULT_INITIAL_RATE_BYTES_PER_SEC, MIN_RATE_BYTES_PER_SEC, DEFAULT_MAX_RATE_BYTES_PER_SEC, 25);
    }

    private long clampRate(long rate) {
        return Math.max(minRateBytesPerSec, Math.min(maxRateBytesPerSec, rate));
    }

    private double maxBurstBytes() {
        return Math.max(8192.0, (rateBytesPerSec * (double) maxBurstMillis) / 1000.0);
    }

    public long rateBytesPerSec() {
        return rateBytesPerSec;
    }

    public void setRateBytesPerSec(long newRateBytesPerSec) {
        this.rateBytesPerSec = clampRate(newRateBytesPerSec);
        double cap = maxBurstBytes();
        if (tokensBytes > cap) {
            tokensBytes = cap;
        }
    }

    public void refill(long nowMillis) {
        if (lastRefillMillis < 0) {
            lastRefillMillis = nowMillis;
            tokensBytes = maxBurstBytes();
            return;
        }
        long dt = nowMillis - lastRefillMillis;
        if (dt <= 0) {
            return;
        }
        lastRefillMillis = nowMillis;
        double added = (rateBytesPerSec * (double) Math.min(dt, 1000L)) / 1000.0;
        double cap = maxBurstBytes();
        tokensBytes = Math.min(cap, tokensBytes + added);
    }

    /**
     * Returns available byte budget for bulk KCP segments during the current flush.
     */
    public int availableBulkBytes(long nowMillis) {
        refill(nowMillis);
        if (tokensBytes <= 0.0) {
            pacingThrottledEvents++;
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.floor(tokensBytes));
    }

    /**
     * Debits control / ACK wire bytes. Always permitted (zero ACK starvation) and may push
     * tokens slightly negative so bulk traffic yields cleanly on the next tick.
     */
    public void chargeControl(int wireBytes, long nowMillis) {
        if (wireBytes <= 0) {
            return;
        }
        refill(nowMillis);
        totalControlChargedBytes += wireBytes;
        ewmaWireBytes = ewmaWireBytes * 0.995 + wireBytes;
        double floor = -maxBurstBytes();
        tokensBytes = Math.max(floor, tokensBytes - wireBytes);
    }

    /**
     * Debits FEC parity or replication extra-copy wire bytes.
     */
    public void chargeParityOrCopy(int wireBytes, long nowMillis) {
        if (wireBytes <= 0) {
            return;
        }
        refill(nowMillis);
        totalParityChargedBytes += wireBytes;
        ewmaWireBytes = ewmaWireBytes * 0.995 + wireBytes;
        double floor = -maxBurstBytes();
        tokensBytes = Math.max(floor, tokensBytes - wireBytes);
    }

    /**
     * Debits bulk data / retransmit wire bytes.
     */
    public void chargeBulk(int wireBytes, long nowMillis) {
        if (wireBytes <= 0) {
            return;
        }
        refill(nowMillis);
        totalBulkChargedBytes += wireBytes;
        ewmaBulkBytes = ewmaBulkBytes * 0.995 + wireBytes;
        ewmaWireBytes = ewmaWireBytes * 0.995 + wireBytes;
        double floor = -maxBurstBytes();
        tokensBytes = Math.max(floor, tokensBytes - wireBytes);
    }

    /**
     * Rolling ratio of total wire bytes (bulk + FEC parity/copies + control) to KCP bulk bytes.
     * Ensures {@link BdpPacingCongestionControl} translates delivered goodput rate to wire pacing rate
     * without feedback collapse when FEC parity or replication overhead is active.
     */
    public double wireOverheadMultiplier() {
        if (ewmaBulkBytes <= 1.0) {
            return 1.1;
        }
        double ratio = ewmaWireBytes / ewmaBulkBytes;
        return Math.max(1.05, Math.min(4.0, ratio));
    }

    public long totalBulkChargedBytes() {
        return totalBulkChargedBytes;
    }

    public long totalControlChargedBytes() {
        return totalControlChargedBytes;
    }

    public long totalParityChargedBytes() {
        return totalParityChargedBytes;
    }

    public long pacingThrottledEvents() {
        return pacingThrottledEvents;
    }
}
