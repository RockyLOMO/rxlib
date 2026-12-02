package org.rx.net.transport.core.stream;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Strictly atomic, bounded global recovery memory budget shared across KCP queues,
 * stream resume buffers, FEC groups, paused inbound queues, and pending writes/datagrams
 * (default 32 MiB hard cap for 1 vCPU / 768 MiB servers).
 *
 * <p>Hard invariants:
 * <ul>
 *   <li>Every allocation MUST atomically reserve via {@link #tryReserve(long)} or
 *       {@link #tryReserveControl(long)} BEFORE allocating; {@code usedBytes() <= limitBytes()} is never breached.</li>
 *   <li>Data reservations draw from {@code dataLimitBytes = limitBytes - controlReserveBytes}, while control-plane
 *       reservations draw from the dedicated {@code controlReserveBytes} pool (falling back to unused data pool if
 *       control temporarily needs more). Thus bulk exhaustion never starves ACKs/WINS/FIN/RESET/switch control,
 *       and control usage does not shrink the data pool while within {@code controlReserveBytes}.</li>
 *   <li>Releasing bytes wakes backpressured waiters registered via {@link #registerWaiter(Runnable)}
 *       so sessions never permanently starve.</li>
 * </ul>
 * </p>
 */
public final class RecoveryMemoryBudget {
    public static final long DEFAULT_GLOBAL_LIMIT_BYTES = 32L * 1024L * 1024L;
    public static final long DEFAULT_CONTROL_RESERVE_BYTES = 512L * 1024L;
    public static final RecoveryMemoryBudget GLOBAL =
            new RecoveryMemoryBudget(DEFAULT_GLOBAL_LIMIT_BYTES, DEFAULT_CONTROL_RESERVE_BYTES);

    private static final int MAX_WAKEUPS_PER_RELEASE = 16;

    private final long limitBytes;
    private final long controlReserveBytes;
    private final long dataLimitBytes;
    private final AtomicLong dataUsedBytes = new AtomicLong();
    private final AtomicLong controlUsedBytes = new AtomicLong();
    private final AtomicLong peakBytes = new AtomicLong();
    private final AtomicLong rejections = new AtomicLong();
    private final AtomicLong controlRejections = new AtomicLong();
    private final ConcurrentLinkedQueue<Runnable> waiters = new ConcurrentLinkedQueue<>();

    public RecoveryMemoryBudget(long limitBytes) {
        this(limitBytes, limitBytes >= 256L * 1024L ? Math.min(DEFAULT_CONTROL_RESERVE_BYTES, limitBytes / 16L) : 0L);
    }

    public RecoveryMemoryBudget(long limitBytes, long controlReserveBytes) {
        if (limitBytes <= 0) {
            throw new IllegalArgumentException("limitBytes must be > 0");
        }
        if (controlReserveBytes < 0 || controlReserveBytes >= limitBytes) {
            throw new IllegalArgumentException("controlReserveBytes must be in [0, limitBytes): " + controlReserveBytes);
        }
        this.limitBytes = limitBytes;
        this.controlReserveBytes = controlReserveBytes;
        this.dataLimitBytes = limitBytes - controlReserveBytes;
    }

    public long limitBytes() {
        return limitBytes;
    }

    public long controlReserveBytes() {
        return controlReserveBytes;
    }

    public long dataLimitBytes() {
        return dataLimitBytes;
    }

    public long dataUsedBytes() {
        return dataUsedBytes.get();
    }

    public long controlUsedBytes() {
        return controlUsedBytes.get();
    }

    public long usedBytes() {
        return dataUsedBytes.get() + controlUsedBytes.get();
    }

    public long peakBytes() {
        return peakBytes.get();
    }

    public long rejections() {
        return rejections.get();
    }

    public long controlRejections() {
        return controlRejections.get();
    }

    public long remainingBytes() {
        long rem = dataLimitBytes - dataUsedBytes.get();
        return rem > 0 ? rem : 0;
    }

    public long remainingTotalBytes() {
        long rem = limitBytes - usedBytes();
        return rem > 0 ? rem : 0;
    }

    /**
     * Atomically reserves {@code bytes} for data-plane buffers within {@link #dataLimitBytes()}.
     * Never breaches {@link #limitBytes()}.
     */
    public boolean tryReserve(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        if (!tryAddCapped(dataUsedBytes, bytes, dataLimitBytes)) {
            rejections.incrementAndGet();
            return false;
        }
        updatePeak(dataUsedBytes.get() + controlUsedBytes.get());
        return true;
    }

    /**
     * Atomically reserves {@code bytes} for control-plane frames (ACK, WINS, FIN, RESET, switch control).
     * Draws from the dedicated {@link #controlReserveBytes()} pool first, then falls back to unused
     * {@link #dataLimitBytes()} if control reserve is smaller than {@code bytes}. Never breaches {@link #limitBytes()}.
     */
    public boolean tryReserveControl(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        if (controlReserveBytes > 0 && tryAddCapped(controlUsedBytes, bytes, controlReserveBytes)) {
            updatePeak(dataUsedBytes.get() + controlUsedBytes.get());
            return true;
        }
        if (tryAddCapped(dataUsedBytes, bytes, dataLimitBytes)) {
            updatePeak(dataUsedBytes.get() + controlUsedBytes.get());
            return true;
        }
        controlRejections.incrementAndGet();
        return false;
    }

    private static boolean tryAddCapped(AtomicLong counter, long delta, long cap) {
        for (; ; ) {
            long cur = counter.get();
            long next = cur + delta;
            if (next > cap || next < cur) {
                return false;
            }
            if (counter.compareAndSet(cur, next)) {
                return true;
            }
        }
    }

    private static long subtractClamped(AtomicLong counter, long delta) {
        for (; ; ) {
            long cur = counter.get();
            if (cur <= 0L) {
                return 0L;
            }
            long actual = Math.min(cur, delta);
            if (counter.compareAndSet(cur, cur - actual)) {
                return actual;
            }
        }
    }

    /**
     * Releases previously reserved data bytes (falling back to control pool if any overflowed)
     * and wakes backpressured sessions waiting for capacity.
     */
    public void release(long bytes) {
        if (bytes <= 0) {
            return;
        }
        long fromData = subtractClamped(dataUsedBytes, bytes);
        long rem = bytes - fromData;
        if (rem > 0L) {
            subtractClamped(controlUsedBytes, rem);
        }
        notifyWaiters();
    }

    /**
     * Releases previously reserved control bytes (falling back to data pool if overflowed).
     */
    public void releaseControl(long bytes) {
        if (bytes <= 0) {
            return;
        }
        long fromCtrl = subtractClamped(controlUsedBytes, bytes);
        long rem = bytes - fromCtrl;
        if (rem > 0L) {
            subtractClamped(dataUsedBytes, rem);
        }
        notifyWaiters();
    }

    /**
     * Registers a one-shot wakeup callback invoked when budget capacity is released.
     */
    public void registerWaiter(Runnable waiter) {
        if (waiter != null) {
            waiters.offer(waiter);
        }
    }

    private void notifyWaiters() {
        if (waiters.isEmpty()) {
            return;
        }
        for (int i = 0; i < MAX_WAKEUPS_PER_RELEASE; i++) {
            Runnable r = waiters.poll();
            if (r == null) {
                break;
            }
            try {
                r.run();
            } catch (Throwable ignored) {
                // Waiter callbacks schedule onto EventLoops and must never break release accounting.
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
     * Thread-safe hierarchical per-peer or per-session slice backed by a parent {@link RecoveryMemoryBudget}
     * (and optional parent {@link Slice}), enforcing exact atomic reservation and leak-free refund on close.
     */
    public static final class Slice {
        private final RecoveryMemoryBudget root;
        private final Slice parentSlice;
        private final long maxBytes;
        private final long controlHeadroomBytes;
        private final AtomicLong dataUsed = new AtomicLong();
        private final AtomicLong controlUsed = new AtomicLong();
        private final AtomicLong sliceRejections = new AtomicLong();
        private final AtomicBoolean waiterPending = new AtomicBoolean();
        private volatile Runnable wakeupCallback;

        public Slice(RecoveryMemoryBudget parent, long maxBytes) {
            this(parent, null, maxBytes);
        }

        public Slice(Slice parentSlice, long maxBytes) {
            this(parentSlice == null ? GLOBAL : parentSlice.root, parentSlice, maxBytes);
        }

        private Slice(RecoveryMemoryBudget root, Slice parentSlice, long maxBytes) {
            this.root = root == null ? GLOBAL : root;
            this.parentSlice = parentSlice;
            this.maxBytes = Math.max(0L, maxBytes);
            this.controlHeadroomBytes = Math.min(64L * 1024L, Math.max(4096L, this.maxBytes / 16L));
        }

        public RecoveryMemoryBudget root() {
            return root;
        }

        public long usedBytes() {
            return dataUsed.get() + controlUsed.get();
        }

        public long maxBytes() {
            return maxBytes;
        }

        public long rejections() {
            return sliceRejections.get();
        }

        public long remainingBytes() {
            long localRem = Math.max(0L, maxBytes - dataUsed.get());
            long parentRem = parentSlice != null ? parentSlice.remainingBytes() : root.remainingBytes();
            return Math.min(localRem, parentRem);
        }

        public void setWakeupCallback(Runnable callback) {
            this.wakeupCallback = callback;
        }

        /**
         * Advisory hint only; callers MUST ALWAYS use {@link #tryReserve(long)} before allocating.
         */
        public boolean canReserve(long bytes) {
            if (bytes <= 0) {
                return true;
            }
            return remainingBytes() >= bytes;
        }

        public boolean tryReserve(long bytes) {
            return tryReserveInternal(bytes, false);
        }

        public boolean tryReserveControl(long bytes) {
            return tryReserveInternal(bytes, true);
        }

        private boolean tryReserveInternal(long bytes, boolean control) {
            if (bytes <= 0) {
                return true;
            }
            AtomicLong target = control ? controlUsed : dataUsed;
            long cap = control ? (maxBytes + controlHeadroomBytes) : maxBytes;
            if (!tryAddCapped(target, bytes, cap)) {
                sliceRejections.incrementAndGet();
                if (!control) {
                    scheduleWakeupRegistration();
                }
                return false;
            }
            boolean parentOk = parentSlice != null
                    ? parentSlice.tryReserveInternal(bytes, control)
                    : (control ? root.tryReserveControl(bytes) : root.tryReserve(bytes));
            if (!parentOk) {
                target.addAndGet(-bytes);
                if (!control) {
                    scheduleWakeupRegistration();
                }
                return false;
            }
            return true;
        }

        private void scheduleWakeupRegistration() {
            Runnable cb = wakeupCallback;
            if (cb == null) {
                return;
            }
            if (waiterPending.compareAndSet(false, true)) {
                root.registerWaiter(() -> {
                    waiterPending.set(false);
                    Runnable current = wakeupCallback;
                    if (current != null) {
                        current.run();
                    }
                });
            }
        }

        public void release(long bytes) {
            if (bytes <= 0) {
                return;
            }
            long fromData = subtractClamped(dataUsed, bytes);
            long rem = bytes - fromData;
            long fromCtrl = rem > 0L ? subtractClamped(controlUsed, rem) : 0L;
            if (fromData > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseData(fromData);
                } else {
                    root.release(fromData);
                }
            }
            if (fromCtrl > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseControl(fromCtrl);
                } else {
                    root.releaseControl(fromCtrl);
                }
            }
        }

        private void releaseData(long bytes) {
            long actual = subtractClamped(dataUsed, bytes);
            if (actual > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseData(actual);
                } else {
                    root.release(actual);
                }
            }
        }

        public void releaseControl(long bytes) {
            if (bytes <= 0) {
                return;
            }
            long fromCtrl = subtractClamped(controlUsed, bytes);
            long rem = bytes - fromCtrl;
            long fromData = rem > 0L ? subtractClamped(dataUsed, rem) : 0L;
            if (fromCtrl > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseControl(fromCtrl);
                } else {
                    root.releaseControl(fromCtrl);
                }
            }
            if (fromData > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseData(fromData);
                } else {
                    root.release(fromData);
                }
            }
        }

        public void releaseAll() {
            long prevData = dataUsed.getAndSet(0L);
            long prevCtrl = controlUsed.getAndSet(0L);
            if (prevData > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseData(prevData);
                } else {
                    root.release(prevData);
                }
            }
            if (prevCtrl > 0L) {
                if (parentSlice != null) {
                    parentSlice.releaseControl(prevCtrl);
                } else {
                    root.releaseControl(prevCtrl);
                }
            }
        }
    }
}
