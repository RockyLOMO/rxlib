package org.rx.net.transport.core;

import org.rx.diagnostic.DiagnosticMetrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free atomic process-wide frame memory accounting per direction (outbound / inbound)
 * for Transport Core reliable streams. Includes the 5-byte frame header ({@code 4B length + 1B type}).
 */
public final class FrameMemoryBudget {
    public static final long FRAME_HEADER_BYTES = 5L;
    public static final long DEFAULT_LIMIT_BYTES = TransportConfig.DEFAULT_MAX_FRAME_BYTES + FRAME_HEADER_BYTES;

    public static final FrameMemoryBudget GLOBAL_OUTBOUND = new FrameMemoryBudget(DEFAULT_LIMIT_BYTES, "outbound");
    public static final FrameMemoryBudget GLOBAL_INBOUND = new FrameMemoryBudget(DEFAULT_LIMIT_BYTES, "inbound");

    private final long limitBytes;
    private final String directionTag;
    private final AtomicLong usedBytes = new AtomicLong();
    private final AtomicLong peakBytes = new AtomicLong();
    private final AtomicLong rejections = new AtomicLong();

    public FrameMemoryBudget(long limitBytes) {
        this(limitBytes, "custom");
    }

    public FrameMemoryBudget(long limitBytes, String direction) {
        if (limitBytes <= 0L) {
            throw new IllegalArgumentException("limitBytes must be > 0: " + limitBytes);
        }
        this.limitBytes = limitBytes;
        this.directionTag = "dir=" + normalizeDirection(direction);
    }

    private static String normalizeDirection(String direction) {
        if ("outbound".equals(direction) || "inbound".equals(direction)) {
            return direction;
        }
        return "custom";
    }

    public long limitBytes() {
        return limitBytes;
    }

    public long usedBytes() {
        return usedBytes.get();
    }

    public long peakBytes() {
        return peakBytes.get();
    }

    public long rejections() {
        return rejections.get();
    }

    public boolean tryReserve(long bytes) {
        if (bytes <= 0L) {
            return true;
        }
        for (;;) {
            long cur = usedBytes.get();
            long next = cur + bytes;
            if (next < cur || next > limitBytes) {
                rejections.incrementAndGet();
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("rx.core.frame_budget.reject.count", 1D, directionTag);
                }
                return false;
            }
            if (usedBytes.compareAndSet(cur, next)) {
                updatePeak(next);
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("rx.core.frame_budget.used_bytes", (double) next, directionTag);
                }
                return true;
            }
        }
    }

    public void release(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        for (;;) {
            long cur = usedBytes.get();
            if (cur <= 0L) {
                return;
            }
            long actual = Math.min(cur, bytes);
            long next = cur - actual;
            if (usedBytes.compareAndSet(cur, next)) {
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("rx.core.frame_budget.used_bytes", (double) next, directionTag);
                }
                return;
            }
        }
    }

    private void updatePeak(long value) {
        long p = peakBytes.get();
        while (value > p && !peakBytes.compareAndSet(p, value)) {
            p = peakBytes.get();
        }
    }
}
