package org.rx.net.transport.core.stream;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded global recovery memory budget shared across KCP queues, stream resume buffers,
 * FEC groups, and pending datagram queues (default 32 MiB for 1 vCPU / 768 MiB servers).
 */
public final class RecoveryMemoryBudget {
    public static final long DEFAULT_GLOBAL_LIMIT_BYTES = 32L * 1024L * 1024L;
    public static final RecoveryMemoryBudget GLOBAL = new RecoveryMemoryBudget(DEFAULT_GLOBAL_LIMIT_BYTES);

    private final long limitBytes;
    private final AtomicLong usedBytes = new AtomicLong();
    private final AtomicLong peakBytes = new AtomicLong();
    private final AtomicLong rejections = new AtomicLong();

    public RecoveryMemoryBudget(long limitBytes) {
        if (limitBytes <= 0) {
            throw new IllegalArgumentException("limitBytes must be > 0");
        }
        this.limitBytes = limitBytes;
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

    public long remainingBytes() {
        long rem = limitBytes - usedBytes.get();
        return rem > 0 ? rem : 0;
    }

    /**
     * Attempts to reserve {@code bytes} within the global limit without blocking.
     */
    public boolean tryReserve(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        for (; ; ) {
            long cur = usedBytes.get();
            long next = cur + bytes;
            if (next > limitBytes || next < cur) {
                rejections.incrementAndGet();
                return false;
            }
            if (usedBytes.compareAndSet(cur, next)) {
                updatePeak(next);
                return true;
            }
        }
    }

    /**
     * Forces accounting of already-allocated bytes (e.g., inbound KCP/FEC state), returning whether
     * usage remains within budget.
     */
    public boolean forceReserve(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        long next = usedBytes.addAndGet(bytes);
        updatePeak(next);
        if (next > limitBytes) {
            rejections.incrementAndGet();
            return false;
        }
        return true;
    }

    public void release(long bytes) {
        if (bytes <= 0) {
            return;
        }
        for (; ; ) {
            long cur = usedBytes.get();
            long next = cur - bytes;
            if (next < 0) {
                next = 0;
            }
            if (usedBytes.compareAndSet(cur, next)) {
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

    /**
     * Per-session or per-peer slice tracker backed by a parent {@link RecoveryMemoryBudget},
     * guaranteeing exact delta accounting and leak-free refund on close.
     */
    public static final class Slice {
        private final RecoveryMemoryBudget parent;
        private final long maxBytes;
        private long used;

        public Slice(RecoveryMemoryBudget parent, long maxBytes) {
            this.parent = parent == null ? GLOBAL : parent;
            this.maxBytes = Math.max(0, maxBytes);
        }

        public long usedBytes() {
            return used;
        }

        public long maxBytes() {
            return maxBytes;
        }

        public boolean canReserve(long bytes) {
            if (bytes <= 0) {
                return true;
            }
            return used + bytes <= maxBytes && parent.remainingBytes() >= bytes;
        }

        public boolean tryReserve(long bytes) {
            if (bytes <= 0) {
                return true;
            }
            if (used + bytes > maxBytes) {
                return false;
            }
            if (!parent.tryReserve(bytes)) {
                return false;
            }
            used += bytes;
            return true;
        }

        public void forceReserve(long bytes) {
            if (bytes <= 0) {
                return;
            }
            parent.forceReserve(bytes);
            used += bytes;
        }

        public void release(long bytes) {
            if (bytes <= 0 || used == 0) {
                return;
            }
            long actual = Math.min(used, bytes);
            used -= actual;
            parent.release(actual);
        }

        public void syncTo(long targetBytes) {
            long clamped = Math.max(0L, targetBytes);
            long delta = clamped - used;
            if (delta > 0) {
                forceReserve(delta);
            } else if (delta < 0) {
                release(-delta);
            }
        }

        public void releaseAll() {
            if (used > 0) {
                parent.release(used);
                used = 0;
            }
        }
    }
}
