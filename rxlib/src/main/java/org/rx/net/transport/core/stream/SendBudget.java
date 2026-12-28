package org.rx.net.transport.core.stream;

/**
 * Shared line-rate pacing budget per session accounting for ALL actual sealed outer wire bytes
 * (KCP data, retransmits, FEC parity, replication copies, interactive datagrams, and control/ACK frames).
 *
 * <p>Features (Item 07):
 * <ul>
 *   <li>Matched dual-bucket rolling window for {@link #wireOverheadMultiplier()} so FEC parity and
 *       replication overhead never trigger an EMA collapse / pacing death spiral.</li>
 *   <li>Dedicated rate-bounded control allowance so ACK / probe / switch control frames are never
 *       starved behind bulk data while still debiting bulk tokens cleanly.</li>
 *   <li>Exact {@link #millisUntilBytesAvailable(int, long)} calculation so KCP and the carrier pacing
 *       scheduler never spin at {@code 0ms} when tokens are exhausted.</li>
 * </ul>
 * </p>
 */
public final class SendBudget {
    public static final long MIN_RATE_BYTES_PER_SEC = 64L * 1024L;                // 64 KiB/s floor
    public static final long DEFAULT_INITIAL_RATE_BYTES_PER_SEC = 512L * 1024L;   // 512 KiB/s start
    public static final long DEFAULT_MAX_RATE_BYTES_PER_SEC = 50L * 1024L * 1024L; // 50 MiB/s hard cap

    private static final long BUCKET_ROTATE_MILLIS = 500L;
    private static final long MIN_CONTROL_RATE_BYTES_PER_SEC = 32L * 1024L;

    private final long minRateBytesPerSec;
    private long maxRateBytesPerSec;
    private final int maxBurstMillis;
    private final double maxBurstBytesCap;

    private long rateBytesPerSec;
    private double tokensBytes;
    private double controlTokensBytes;
    private long lastRefillMillis = -1L;

    private long totalBulkChargedBytes;
    private long totalControlChargedBytes;
    private long totalParityChargedBytes;
    private long totalInteractiveChargedBytes;
    private long pacingThrottledEvents;

    // Matched dual-bucket rolling window for wire-to-bulk and wire-to-delivered multipliers (zero asymmetric decay).
    private long bucketStartMillis = -1L;
    private long prevBulkWindowBytes;
    private long prevWireWindowBytes;
    private long prevDeliveredWindowBytes;
    private long curBulkWindowBytes;
    private long curWireWindowBytes;
    private long curDeliveredWindowBytes;

    public SendBudget(long initialRateBytesPerSec, long minRateBytesPerSec, long maxRateBytesPerSec, int maxBurstMillis) {
        this(initialRateBytesPerSec, minRateBytesPerSec, maxRateBytesPerSec, maxBurstMillis, 0L);
    }

    public SendBudget(long initialRateBytesPerSec, long minRateBytesPerSec, long maxRateBytesPerSec,
                      int maxBurstMillis, long maxBurstBytesCap) {
        this.minRateBytesPerSec = Math.max(8192L, minRateBytesPerSec);
        this.maxRateBytesPerSec = Math.max(this.minRateBytesPerSec, maxRateBytesPerSec);
        this.maxBurstMillis = Math.max(2, Math.min(100, maxBurstMillis));
        this.maxBurstBytesCap = maxBurstBytesCap > 0L ? Math.max(8192.0, maxBurstBytesCap) : 0.0;
        this.rateBytesPerSec = clampRate(initialRateBytesPerSec);
        this.tokensBytes = maxBurstBytes();
        this.controlTokensBytes = maxControlBurstBytes();
    }

    public SendBudget() {
        this(DEFAULT_INITIAL_RATE_BYTES_PER_SEC, MIN_RATE_BYTES_PER_SEC, DEFAULT_MAX_RATE_BYTES_PER_SEC, 25, 0L);
    }

    private long clampRate(long rate) {
        return Math.max(minRateBytesPerSec, Math.min(maxRateBytesPerSec, rate));
    }

    public double maxBurstBytes() {
        double computed = Math.max(8192.0, (rateBytesPerSec * (double) maxBurstMillis) / 1000.0);
        return maxBurstBytesCap > 0.0 ? Math.min(maxBurstBytesCap, computed) : computed;
    }

    private long controlRateBytesPerSec() {
        return Math.max(MIN_CONTROL_RATE_BYTES_PER_SEC, rateBytesPerSec / 4L);
    }

    private double maxControlBurstBytes() {
        return Math.max(8192.0, (controlRateBytesPerSec() * 50.0) / 1000.0);
    }

    public long rateBytesPerSec() {
        return rateBytesPerSec;
    }

    public long maxRateBytesPerSec() {
        return maxRateBytesPerSec;
    }

    /**
     * Dynamically updates the upper rate cap (e.g., operator bandwidth cap or test shaping limit).
     */
    public void setMaxRateCapBytesPerSec(long capBytesPerSec) {
        this.maxRateBytesPerSec = Math.max(this.minRateBytesPerSec, capBytesPerSec);
        setRateBytesPerSec(this.rateBytesPerSec);
    }

    // A timeout must respect a live rate already below the model target or pacing floor.
    void backoffRateBytesPerSec(long targetRate) {
        if (targetRate < rateBytesPerSec) {
            setRateBytesPerSec(targetRate);
        }
    }

    public void setRateBytesPerSec(long newRateBytesPerSec) {
        this.rateBytesPerSec = clampRate(newRateBytesPerSec);
        double cap = maxBurstBytes();
        if (tokensBytes > cap) {
            tokensBytes = cap;
        }
        double ctrlCap = maxControlBurstBytes();
        if (controlTokensBytes > ctrlCap) {
            controlTokensBytes = ctrlCap;
        }
    }

    public void refill(long nowMillis) {
        if (lastRefillMillis < 0) {
            lastRefillMillis = nowMillis;
            bucketStartMillis = nowMillis;
            tokensBytes = maxBurstBytes();
            controlTokensBytes = maxControlBurstBytes();
            return;
        }
        long dt = nowMillis - lastRefillMillis;
        if (dt <= 0) {
            return;
        }
        lastRefillMillis = nowMillis;
        long clampedDt = Math.min(dt, 1000L);
        double added = (rateBytesPerSec * (double) clampedDt) / 1000.0;
        tokensBytes = Math.min(maxBurstBytes(), tokensBytes + added);

        double ctrlAdded = (controlRateBytesPerSec() * (double) clampedDt) / 1000.0;
        controlTokensBytes = Math.min(maxControlBurstBytes(), controlTokensBytes + ctrlAdded);

        maybeRotateWindow(nowMillis);
    }

    private void maybeRotateWindow(long nowMillis) {
        if (bucketStartMillis < 0) {
            bucketStartMillis = nowMillis;
            return;
        }
        if ((nowMillis - bucketStartMillis) >= BUCKET_ROTATE_MILLIS) {
            if (curWireWindowBytes > 0L || curDeliveredWindowBytes > 0L) {
                prevBulkWindowBytes = curBulkWindowBytes;
                prevWireWindowBytes = curWireWindowBytes;
                prevDeliveredWindowBytes = curDeliveredWindowBytes;
                curBulkWindowBytes = 0L;
                curWireWindowBytes = 0L;
                curDeliveredWindowBytes = 0L;
            }
            bucketStartMillis = nowMillis;
        }
    }

    /**
     * Returns available byte budget for bulk segments/packets during the current flush.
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
     * Returns whether the separate rate-bounded control allowance can transmit {@code wireBytes} immediately.
     */
    public boolean canSendControl(int wireBytes, long nowMillis) {
        return hasControlTokens(wireBytes, nowMillis) || controlTokensBytes > 0.0;
    }

    /** Optional copies must fit in the control allowance without borrowing from the next refill. */
    public boolean hasControlTokens(int wireBytes, long nowMillis) {
        refill(nowMillis);
        return controlTokensBytes >= wireBytes;
    }

    /**
     * Computes exact milliseconds until at least {@code requiredBytes} of bulk token budget will be available.
     * Returns {@code 0} if already available now.
     */
    public long millisUntilBytesAvailable(int requiredBytes, long nowMillis) {
        return millisUntilBytesAvailable(requiredBytes, nowMillis, 0);
    }

    /** First-copy datagrams can borrow up to one path MTU from the existing bulk bucket. */
    public long millisUntilBytesAvailable(int requiredBytes, long nowMillis, int overdraftBytes) {
        refill(nowMillis);
        double need = Math.max(1.0, requiredBytes);
        if (overdraftBytes > 0) {
            need -= Math.min(overdraftBytes, maxBurstBytes());
        }
        if (tokensBytes >= need) {
            return 0L;
        }
        double deficit = need - tokensBytes;
        return Math.max(1L, (long) Math.ceil((deficit * 1000.0) / Math.max(1L, rateBytesPerSec)));
    }

    /**
     * Computes milliseconds until control allowance can accept {@code wireBytes}.
     */
    public long millisUntilControlAvailable(int wireBytes, long nowMillis) {
        refill(nowMillis);
        if (controlTokensBytes > 0.0) {
            return 0L;
        }
        double deficit = Math.max(1.0, -controlTokensBytes + Math.min(wireBytes, 256));
        return Math.max(1L, (long) Math.ceil((deficit * 1000.0) / Math.max(1L, controlRateBytesPerSec())));
    }

    private boolean chargeWire(int wireBytes, long nowMillis) {
        if (wireBytes <= 0) {
            return false;
        }
        refill(nowMillis);
        curWireWindowBytes += wireBytes;
        tokensBytes = Math.max(-maxBurstBytes(), tokensBytes - wireBytes);
        return true;
    }

    /**
     * Debits control / ACK wire bytes. Always permitted up to control allowance (zero ACK starvation)
     * and debits bulk tokens so bulk traffic yields cleanly on the next tick.
     */
    public void chargeControl(int wireBytes, long nowMillis) {
        if (chargeWire(wireBytes, nowMillis)) {
            totalControlChargedBytes += wireBytes;
            controlTokensBytes = Math.max(-maxControlBurstBytes(), controlTokensBytes - wireBytes);
        }
    }

    /**
     * Debits interactive / game first-copy wire bytes. Permitted ahead of bulk (with bounded overdraft)
     * so interactive traffic does not queue behind bulk bursts while bulk smoothly yields.
     */
    public void chargeInteractive(int wireBytes, long nowMillis) {
        if (chargeWire(wireBytes, nowMillis)) {
            totalInteractiveChargedBytes += wireBytes;
        }
    }

    /**
     * Debits FEC parity or replication extra-copy wire bytes.
     */
    public void chargeParityOrCopy(int wireBytes, long nowMillis) {
        if (chargeWire(wireBytes, nowMillis)) {
            totalParityChargedBytes += wireBytes;
        }
    }

    /**
     * Debits bulk data / retransmit wire bytes.
     */
    public void chargeBulk(int wireBytes, long nowMillis) {
        if (chargeWire(wireBytes, nowMillis)) {
            totalBulkChargedBytes += wireBytes;
            curBulkWindowBytes += wireBytes;
        }
    }

    /**
     * Records uniquely delivered (ACKed) inner KCP payload bytes in the matched dual-bucket window so
     * {@link #wireOverheadMultiplier()} accurately accounts for outer headers, RS parity, control ACKs,
     * AND loss-induced KCP retransmissions when translating delivered goodput rate to outer wire pacing rate.
     */
    public void recordDeliveredBytes(long deliveredBytes, long nowMillis) {
        if (deliveredBytes <= 0L) {
            return;
        }
        curDeliveredWindowBytes += deliveredBytes;
        maybeRotateWindow(nowMillis);
    }

    /**
     * Rolling ratio of total outer wire bytes (bulk + retransmits + FEC parity/copies + interactive + control)
     * to uniquely delivered inner payload bytes (or KCP bulk bytes when delivered tracking is unused)
     * across matched dual buckets.
     *
     * <p>Caps the {@code bulk/delivered} component at {@code 1.30x} above structural {@code wire/bulk} overhead
     * so normal framing + modest random-loss retransmits stay funded without turning heavy receiver-overflow
     * retransmissions into a self-reinforcing pacing rate multiplier.</p>
     */
    public double wireOverheadMultiplier() {
        long bulk = prevBulkWindowBytes + curBulkWindowBytes;
        long wire = prevWireWindowBytes + curWireWindowBytes;
        long delivered = prevDeliveredWindowBytes + curDeliveredWindowBytes;
        if (wire <= 0L || (bulk <= 0L && delivered <= 0L)) {
            return 1.15;
        }
        double bulkRatio = bulk > 0L ? ((double) wire / (double) bulk) : 1.15;
        double effective = bulkRatio;
        if (delivered >= 16L * 1024L) {
            double deliveredRatio = (double) wire / (double) delivered;
            double lossBounded = bulk > 0L ? Math.min(deliveredRatio, bulkRatio * 1.30) : deliveredRatio;
            if (lossBounded > effective) {
                effective = Math.min(3.0, lossBounded);
            }
        }
        return Math.max(1.05, Math.min(4.0, effective));
    }

    /**
     * Structural outer-wire overhead ({@code wire / bulk}, covering FEC parity/copies, interactive, and control)
     * excluding retransmit inflation — used when backing off under queue or loss congestion.
     */
    double structuralWireOverheadMultiplier() {
        long bulk = prevBulkWindowBytes + curBulkWindowBytes;
        long wire = prevWireWindowBytes + curWireWindowBytes;
        if (wire <= 0L || bulk <= 0L) {
            return 1.15;
        }
        return Math.max(1.05, Math.min(4.0, (double) wire / (double) bulk));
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

    public long totalInteractiveChargedBytes() {
        return totalInteractiveChargedBytes;
    }

    public long totalWireChargedBytes() {
        return totalBulkChargedBytes + totalParityChargedBytes + totalInteractiveChargedBytes + totalControlChargedBytes;
    }

    public long pacingThrottledEvents() {
        return pacingThrottledEvents;
    }
}
