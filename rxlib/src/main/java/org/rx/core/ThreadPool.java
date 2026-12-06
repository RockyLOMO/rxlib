package org.rx.core;

import io.netty.channel.EventLoop;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.ThreadExecutorMap;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.bean.*;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;
import org.rx.exception.TraceHandler;
import org.rx.util.function.Action;
import org.rx.util.function.Func;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import static org.rx.core.Constants.NON_UNCHECKED;
import static org.rx.core.Extends.require;

@SuppressWarnings(NON_UNCHECKED)
@Slf4j
public class ThreadPool extends ThreadPoolExecutor {
    public enum BlockReason {
        DEPENDENCY,
        IO,
        RESOURCE,
        UNKNOWN
    }

    interface PoolFuture {
        ThreadPool targetPool();
    }

    @RequiredArgsConstructor
    @Getter
    public static class MultiTaskFuture<T, TS> {
        final CompletableFuture<T> future;
        final CompletableFuture<TS>[] subFutures;
    }

    /**
     * Standalone thread count sizing calculator (not used by ResourceWatchman online adaptive control).
     * Requires finite {@code cpuUtilization} in {@code [0, 1]}, {@code waitTime >= 0}, and {@code cpuTime > 0}.
     */
    public static int computeThreads(double cpuUtilization, long waitTime, long cpuTime) {
        require(cpuUtilization, Double.isFinite(cpuUtilization) && 0 <= cpuUtilization && cpuUtilization <= 1);
        require(waitTime, waitTime >= 0);
        require(cpuTime, cpuTime > 0);

        double raw = Math.floor(Constants.CPU_THREADS * cpuUtilization * (1.0D + (double) waitTime / (double) cpuTime));
        if (!Double.isFinite(raw) || raw >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.max(Constants.CPU_THREADS, raw);
    }

    public static boolean isPoolWorkerThread() {
        return Thread.currentThread() instanceof PoolWorkerThread;
    }

    static final class PoolWorkerThread extends FastThreadLocalThread {
        static final int STATE_ALLOCATED = 0;
        static final int STATE_STARTING = 1;
        static final int STATE_STARTED = 2;
        static final int STATE_EXITED = 3;
        static final int STATE_RECLAIMED = 4;

        final ThreadPool ownerPool;
        volatile ResourceWatchman.BudgetGroup permitGroup;
        final long threadId;
        final long createdNanos = System.nanoTime();
        final AtomicInteger lifecycleState = new AtomicInteger(STATE_ALLOCATED);
        int executionDepth;
        volatile boolean executing;
        volatile long taskEpoch;
        volatile long taskStartNanos;
        volatile long activeWallNanosTotal;
        volatile int managedBlockDepth;
        volatile long managedBlockEnterNanos;
        volatile long managedBlockedNanosTotal;
        volatile BlockReason currentBlockReason;
        volatile ThreadPool currentBlockTargetPool;
        Object activeSerialTaskId;

        // Sampler-only fields (accessed exclusively by ResourceWatchman control thread)
        long sampleLastEpoch = -1L;
        long sampleLastSnapshotNanos;
        long sampleLastActiveWallNanos;
        long sampleLastCpuNanos = -1L;
        long sampleLastBlockedNanos;

        PoolWorkerThread(ThreadGroup group, Runnable target, String name, ThreadPool ownerPool) {
            super(group, target, name);
            this.ownerPool = ownerPool;
            this.threadId = getId();
        }

        @Override
        public synchronized void start() {
            ThreadPool pool = ownerPool;
            if (pool != null) {
                pool.onWorkerStarting(this);
            }
            try {
                super.start();
            } catch (Throwable e) {
                if (pool != null) {
                    pool.onWorkerStartFailed(this);
                }
                throw e;
            }
        }

        @Override
        public void run() {
            AsyncTrace.clearWorkerStartupTrace();
            ThreadPool pool = ownerPool;
            if (pool != null) {
                pool.onWorkerStarted(this);
            }
            try {
                super.run();
            } finally {
                if (pool != null) {
                    pool.onWorkerExited(this);
                }
            }
        }
    }

    static final class PoolThreadFactory extends DefaultThreadFactory {
        volatile ThreadPool ownerPool;

        PoolThreadFactory(String poolName, int priority) {
            super(String.format("%s%s", POOL_NAME_PREFIX, poolName), true, priority);
        }

        @Override
        public Thread newThread(Runnable r) {
            ThreadPool pool = ownerPool;
            if (pool != null) {
                ResourceWatchman.BudgetGroup acquiredGroup = pool.tryAcquireWorkerPermit();
                if (acquiredGroup == PERMIT_DENIED) {
                    return null;
                }
                PoolWorkerThread worker;
                try {
                    worker = (PoolWorkerThread) super.newThread(r);
                    worker.permitGroup = acquiredGroup;
                    pool.onWorkerAllocated(worker);
                } catch (Throwable t) {
                    pool.releaseRawWorkerPermit(acquiredGroup);
                    throw t;
                }
                return worker;
            }
            return super.newThread(r);
        }

        @Override
        protected Thread newThread(Runnable r, String name) {
            return new PoolWorkerThread(threadGroup, r, name, ownerPool);
        }
    }

    public static class ThreadQueue extends LinkedTransferQueue<Runnable> {
        private static final long serialVersionUID = 4283369202482437480L;
        static final int REJECT_NONE = 0;
        static final int REJECT_CAPACITY = 1;
        static final int REJECT_NON_BLOCKING = 2;
        static final int REJECT_SHUTDOWN = 3;
        static final int REJECT_INTERRUPTED = 4;

        private static final int WAIT_ACQUIRED = 1;
        private static final int WAIT_TIMEOUT = 2;
        private static final int WAIT_INTERRUPTED = 3;
        private static final int WAIT_SHUTDOWN = 4;

        private static final int CONTROL_FAIRNESS_BURST = 4;
        private static final long REJECT_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
        private static final Runnable CONTROL_WAKEUP = () -> {
        };

        private ThreadPool pool;
        final int queueCapacity;
        final int controlReserve;
        final int ordinaryCapacity;
        final AtomicInteger counter = new AtomicInteger();
        final Semaphore availableSlots;
        final Semaphore ordinarySlots;
        final ConcurrentLinkedQueue<Runnable> controlQueue;
        final AtomicInteger controlQueuedCount;
        final AtomicInteger controlBurstCount;
        /** Coalesces control wakeups so at most ONE CONTROL_WAKEUP sentinel exists in super queue at any time. */
        final AtomicBoolean controlWakeupPending;
        final LongAdder offerBlockCount = new LongAdder();
        final LongAdder offerBlockMillis = new LongAdder();
        final AtomicLong offerBlockMaxMillis = new AtomicLong();
        final LongAdder offerRejectedCount = new LongAdder();
        final LongAdder offerReentrantBypassCount = new LongAdder();
        final LongAdder offerNonBlockingBypassCount = new LongAdder();
        final LongAdder controlEnqueuedCount = new LongAdder();
        final AtomicLong lastRejectWarnNanos = new AtomicLong();
        final LongAdder suppressedRejectWarns = new LongAdder();

        public ThreadQueue(int queueCapacity) {
            this(queueCapacity, 0);
        }

        public ThreadQueue(int queueCapacity, int controlReserve) {
            this.queueCapacity = queueCapacity;
            int safeReserve = controlReserve > 0 ? Math.min(controlReserve, Math.max(0, queueCapacity / 4)) : 0;
            this.controlReserve = safeReserve;
            this.ordinaryCapacity = queueCapacity - safeReserve;
            this.availableSlots = new Semaphore(queueCapacity, false);
            if (safeReserve > 0) {
                this.ordinarySlots = new Semaphore(ordinaryCapacity, false);
                this.controlQueue = new ConcurrentLinkedQueue<>();
                this.controlQueuedCount = new AtomicInteger();
                this.controlBurstCount = new AtomicInteger();
                this.controlWakeupPending = new AtomicBoolean();
            } else {
                this.ordinarySlots = null;
                this.controlQueue = null;
                this.controlQueuedCount = null;
                this.controlBurstCount = null;
                this.controlWakeupPending = null;
            }
        }

        static final class CapacitySnapshot {
            final int capacity;
            final int counter;
            final int remaining;
            final int slots;

            CapacitySnapshot(int capacity, int counter, int remaining, int slots) {
                this.capacity = capacity;
                this.counter = counter;
                this.remaining = remaining;
                this.slots = slots;
            }
        }

        CapacitySnapshot capacitySnapshot() {
            int c = counter.get();
            return new CapacitySnapshot(queueCapacity, c, Math.max(0, queueCapacity - c), availableSlots.availablePermits());
        }

        public boolean isFullLoad() {
            return counter.get() >= queueCapacity;
        }

        int controlQueuedSize() {
            return controlQueuedCount == null ? 0 : controlQueuedCount.get();
        }

        int rawBackingNodeCountForTest() {
            int count = 0;
            for (Iterator<Runnable> it = super.iterator(); it.hasNext(); ) {
                it.next();
                count++;
            }
            return count;
        }

        private void signalControlWakeup() {
            if (controlWakeupPending != null && controlWakeupPending.compareAndSet(false, true)) {
                super.offer(CONTROL_WAKEUP);
            }
        }

        private void onControlWakeupConsumed() {
            if (controlWakeupPending != null) {
                controlWakeupPending.set(false);
            }
        }

        @Override
        public Runnable peek() {
            if (controlQueue != null) {
                Runnable ctrl = controlQueue.peek();
                if (ctrl != null) {
                    return ctrl;
                }
                Runnable head = super.peek();
                if (head != CONTROL_WAKEUP) {
                    return head;
                }
                for (Iterator<Runnable> it = super.iterator(); it.hasNext(); ) {
                    Runnable candidate = it.next();
                    if (candidate != CONTROL_WAKEUP) {
                        return candidate;
                    }
                }
                return null;
            }
            return super.peek();
        }

        long peekHeadEnqueueNanos() {
            if (pool == null) {
                return 0L;
            }
            long oldest = 0L;
            if (controlQueue != null) {
                Runnable ctrl = controlQueue.peek();
                if (ctrl != null) {
                    Task<?> t = pool.peekTask(ctrl);
                    if (t != null && t.enqueueNanos > 0L) {
                        oldest = t.enqueueNanos;
                    }
                }
            }
            Runnable ord = super.peek();
            if (ord == CONTROL_WAKEUP) {
                ord = null;
                for (Iterator<Runnable> it = super.iterator(); it.hasNext(); ) {
                    Runnable candidate = it.next();
                    if (candidate != CONTROL_WAKEUP) {
                        ord = candidate;
                        break;
                    }
                }
            }
            if (ord != null) {
                Task<?> t = pool.peekTask(ord);
                if (t != null && t.enqueueNanos > 0L && (oldest == 0L || t.enqueueNanos < oldest)) {
                    oldest = t.enqueueNanos;
                }
            }
            return oldest;
        }

        @Override
        public boolean isEmpty() {
            return counter.get() == 0;
        }

        @Override
        public int size() {
            return counter.get();
        }

        @Override
        public boolean add(Runnable r) {
            if (offer(r)) {
                return true;
            }
            throw new IllegalStateException("ThreadPool " + poolName() + " queue full");
        }

        @Override
        public void put(Runnable r) {
            if (!offer(r)) {
                throw new RejectedExecutionException("ThreadPool " + poolName() + " queue put rejected");
            }
        }

        @Override
        public boolean offer(Runnable r, long timeout, TimeUnit unit) {
            Objects.requireNonNull(r, "runnable");
            Objects.requireNonNull(unit, "unit");
            if (isPoolShutdown()) {
                return false;
            }
            boolean control = isControlTask(r);
            boolean acquired = tryAcquireTimed(control, timeout, unit);
            if (!acquired) {
                return false;
            }
            if (isPoolShutdown()) {
                releaseAcquiredPermits(control);
                return false;
            }
            return enqueueAfterAcquire(r, control);
        }

        private boolean tryAcquireTimed(boolean control, long timeout, TimeUnit unit) {
            if (control || ordinarySlots == null) {
                try {
                    return timeout <= 0L ? availableSlots.tryAcquire() : availableSlots.tryAcquire(timeout, unit);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            long deadlineNanos = timeout <= 0L ? 0L : System.nanoTime() + unit.toNanos(timeout);
            boolean gotOrdinary;
            try {
                gotOrdinary = timeout <= 0L ? ordinarySlots.tryAcquire() : ordinarySlots.tryAcquire(timeout, unit);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (!gotOrdinary) {
                return false;
            }
            long remNanos = timeout <= 0L ? 0L : Math.max(0L, deadlineNanos - System.nanoTime());
            boolean gotTotal = false;
            try {
                gotTotal = remNanos <= 0L ? availableSlots.tryAcquire() : availableSlots.tryAcquire(remNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!gotTotal) {
                ordinarySlots.release();
                return false;
            }
            return true;
        }

        @Override
        public void transfer(Runnable e) {
            throw new UnsupportedOperationException("ThreadQueue does not support transfer()");
        }

        @Override
        public boolean tryTransfer(Runnable e) {
            throw new UnsupportedOperationException("ThreadQueue does not support tryTransfer()");
        }

        @Override
        public boolean tryTransfer(Runnable e, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException("ThreadQueue does not support tryTransfer()");
        }

        @Override
        public boolean offer(Runnable r) {
            Objects.requireNonNull(r, "runnable");
            boolean control = isControlTask(r);
            int rejectReason = acquireSlot(r, control);
            if (rejectReason != REJECT_NONE) {
                LAST_OFFER_REJECT_REASON.set(rejectReason);
                return false;
            }
            LAST_OFFER_REJECT_REASON.remove();
            return enqueueAfterAcquire(r, control);
        }

        private boolean enqueueAfterAcquire(Runnable r, boolean control) {
            boolean offered = false;
            counter.incrementAndGet();
            try {
                Task<?> task = pool != null ? pool.peekTask(r) : null;
                if (task != null && pool != null && (pool.samplingActive || counter.get() == 1)) {
                    task.enqueueNanos = System.nanoTime();
                }
                if (control && controlQueue != null) {
                    controlQueue.offer(r);
                    controlQueuedCount.incrementAndGet();
                    controlEnqueuedCount.increment();
                    // Bounded single wakeup marker: total order (incrementAndGet -> CAS) matches consumer (set(false) -> get())
                    signalControlWakeup();
                    offered = true;
                    if (pool != null) {
                        pool.onTaskEnqueued(task);
                    }
                    return true;
                }
                offered = super.offer(r);
                if (offered && pool != null) {
                    pool.onTaskEnqueued(task);
                }
                return offered;
            } finally {
                if (!offered) {
                    doNotify(control);
                }
            }
        }

        private boolean isControlTask(Runnable r) {
            if (controlReserve <= 0 || pool == null) {
                return false;
            }
            Task<?> task = pool.peekTask(r);
            return task != null && task.flags.has(RunFlag.PRIORITY);
        }

        private boolean tryAcquireImmediate(boolean control) {
            if (control || ordinarySlots == null) {
                return availableSlots.tryAcquire();
            }
            if (!ordinarySlots.tryAcquire()) {
                return false;
            }
            if (availableSlots.tryAcquire()) {
                return true;
            }
            ordinarySlots.release();
            return false;
        }

        private void releaseAcquiredPermits(boolean control) {
            availableSlots.release();
            if (!control && ordinarySlots != null) {
                ordinarySlots.release();
            }
        }

        @Override
        public int remainingCapacity() {
            return Math.max(0, queueCapacity - counter.get());
        }

        private int acquireSlot(Runnable r, boolean control) {
            if (isPoolShutdown()) {
                offerRejectedCount.increment();
                return REJECT_SHUTDOWN;
            }
            if (tryAcquireImmediate(control)) {
                if (isPoolShutdown()) {
                    releaseAcquiredPermits(control);
                    offerRejectedCount.increment();
                    return REJECT_SHUTDOWN;
                }
                return REJECT_NONE;
            }

            // Queue is full: always emit immediate demand signal so Watchman can expand within budget.
            if (pool != null) {
                pool.onQueueFullSignal();
            }

            // Non-blocking threads (EventLoop / WheelTimer / try*) and ANY PoolWorkerThread (same or cross pool) reject immediately.
            if (isNonBlockingSubmitThread()) {
                offerNonBlockingBypassCount.increment();
                offerRejectedCount.increment();
                warnRejectRateLimited("Non-blocking caller hit full queue[{}/{}], reject immediately, pool={}, task={}",
                        counter.get(), queueCapacity, poolName(), r);
                return REJECT_NON_BLOCKING;
            }
            if (isCurrentWorkerThread()) {
                offerReentrantBypassCount.increment();
                offerRejectedCount.increment();
                boolean samePool = pool != null && pool.isCurrentPoolWorker();
                warnRejectRateLimited("PoolWorkerThread submit hit full queue[{}/{}], reject immediately, samePool={}, pool={}, task={}",
                        counter.get(), queueCapacity, samePool, poolName(), r);
                return REJECT_NON_BLOCKING;
            }

            long timeoutMillis = Math.max(0L, RxConfig.INSTANCE.threadPool.queueOfferTimeoutMillis);
            if (timeoutMillis == 0L) {
                if (isPoolShutdown()) {
                    offerRejectedCount.increment();
                    return REJECT_SHUTDOWN;
                }
                if (Thread.currentThread().isInterrupted()) {
                    offerRejectedCount.increment();
                    return REJECT_INTERRUPTED;
                }
                offerRejectedCount.increment();
                warnRejectRateLimited("Reject task because queue[{}/{}] is full (timeout=0ms), pool={}, task={}",
                        counter.get(), queueCapacity, poolName(), r);
                return REJECT_CAPACITY;
            }

            long startNanos = System.nanoTime();
            int waitResult = waitForSlot(control, timeoutMillis, startNanos);
            if (waitResult == WAIT_ACQUIRED) {
                return REJECT_NONE;
            }
            if (waitResult == WAIT_SHUTDOWN) {
                offerRejectedCount.increment();
                return REJECT_SHUTDOWN;
            }
            if (waitResult == WAIT_INTERRUPTED) {
                offerRejectedCount.increment();
                return REJECT_INTERRUPTED;
            }

            recordOfferBlock(startNanos);
            offerRejectedCount.increment();
            warnRejectRateLimited("Reject task because queue[{}/{}] is full after {}ms, pool={}, task={}",
                    counter.get(), queueCapacity, timeoutMillis, poolName(), r);
            return REJECT_CAPACITY;
        }

        private void warnRejectRateLimited(String format, Object... args) {
            if (!log.isWarnEnabled()) {
                return;
            }
            long now = System.nanoTime();
            long prev = lastRejectWarnNanos.get();
            if (prev != 0L && now - prev < REJECT_LOG_INTERVAL_NANOS) {
                suppressedRejectWarns.increment();
                return;
            }
            if (lastRejectWarnNanos.compareAndSet(prev, now)) {
                long suppressed = suppressedRejectWarns.sumThenReset();
                if (suppressed > 0L) {
                    log.warn(format + " (suppressed {} similar logs)", appendArg(args, suppressed));
                } else {
                    log.warn(format, args);
                }
            } else {
                suppressedRejectWarns.increment();
            }
        }

        private static Object[] appendArg(Object[] args, Object extra) {
            Object[] out = new Object[args.length + 1];
            System.arraycopy(args, 0, out, 0, args.length);
            out[args.length] = extra;
            return out;
        }

        private int waitForSlot(boolean control, long timeoutMillis, long startNanos) {
            long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            for (;;) {
                if (isPoolShutdown()) {
                    return WAIT_SHUTDOWN;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return WAIT_TIMEOUT;
                }
                if (pool != null) {
                    pool.onQueueFullSignal();
                }
                long waitNanos = Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(50L));
                if (tryAcquireTimed(control, waitNanos, TimeUnit.NANOSECONDS)) {
                    if (isPoolShutdown()) {
                        releaseAcquiredPermits(control);
                        return WAIT_SHUTDOWN;
                    }
                    recordOfferBlock(startNanos);
                    return WAIT_ACQUIRED;
                }
                if (Thread.currentThread().isInterrupted()) {
                    return WAIT_INTERRUPTED;
                }
            }
        }

        @Override
        public Iterator<Runnable> iterator() {
            if (controlQueue == null) {
                final Iterator<Runnable> delegate = super.iterator();
                return new Iterator<Runnable>() {
                    private Runnable lastReturned;

                    @Override
                    public boolean hasNext() {
                        return delegate.hasNext();
                    }

                    @Override
                    public Runnable next() {
                        lastReturned = delegate.next();
                        return lastReturned;
                    }

                    @Override
                    public void remove() {
                        Runnable target = lastReturned;
                        if (target == null) {
                            throw new IllegalStateException();
                        }
                        lastReturned = null;
                        ThreadQueue.this.remove(target);
                    }
                };
            }
            final Iterator<Runnable> ctrlIt = controlQueue.iterator();
            final Iterator<Runnable> superIt = super.iterator();
            return new Iterator<Runnable>() {
                private Runnable nextItem;
                private Runnable lastReturned;
                private boolean prepared;

                private void prepare() {
                    if (prepared) {
                        return;
                    }
                    prepared = true;
                    nextItem = null;
                    if (ctrlIt.hasNext()) {
                        nextItem = ctrlIt.next();
                        return;
                    }
                    while (superIt.hasNext()) {
                        Runnable candidate = superIt.next();
                        if (candidate != CONTROL_WAKEUP) {
                            nextItem = candidate;
                            return;
                        }
                    }
                }

                @Override
                public boolean hasNext() {
                    prepare();
                    return nextItem != null;
                }

                @Override
                public Runnable next() {
                    prepare();
                    if (nextItem == null) {
                        throw new java.util.NoSuchElementException();
                    }
                    lastReturned = nextItem;
                    nextItem = null;
                    prepared = false;
                    return lastReturned;
                }

                @Override
                public void remove() {
                    Runnable target = lastReturned;
                    if (target == null) {
                        throw new IllegalStateException();
                    }
                    lastReturned = null;
                    ThreadQueue.this.remove(target);
                }
            };
        }

        private boolean isPoolShutdown() {
            return pool != null && pool.isShutdown();
        }

        private void recordOfferBlock(long startNanos) {
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            offerBlockCount.increment();
            offerBlockMillis.add(millis);
            long old;
            while (millis > (old = offerBlockMaxMillis.get()) && !offerBlockMaxMillis.compareAndSet(old, millis)) {
                // retry
            }
        }

        private String poolName() {
            return pool == null ? "unknown" : pool.poolName;
        }

        private Runnable pollWithControlLane() {
            if (controlQueue == null) {
                return null;
            }
            int ctrlCount = controlQueuedCount.get();
            if (ctrlCount > 0 && (controlBurstCount.get() < CONTROL_FAIRNESS_BURST || counter.get() <= ctrlCount)) {
                Runnable ctrl = controlQueue.poll();
                if (ctrl != null) {
                    int remainingCtrl = controlQueuedCount.decrementAndGet();
                    controlBurstCount.incrementAndGet();
                    doNotify(true);
                    if (remainingCtrl > 0) {
                        signalControlWakeup();
                    }
                    return ctrl;
                }
            }
            Runnable r;
            while ((r = super.poll()) == CONTROL_WAKEUP) {
                onControlWakeupConsumed();
            }
            if (r != null) {
                controlBurstCount.set(0);
                doNotify(false);
                if (controlQueuedCount.get() > 0) {
                    signalControlWakeup();
                }
                return r;
            }
            Runnable ctrl = controlQueue.poll();
            if (ctrl != null) {
                int remainingCtrl = controlQueuedCount.decrementAndGet();
                controlBurstCount.incrementAndGet();
                doNotify(true);
                if (remainingCtrl > 0) {
                    signalControlWakeup();
                }
                return ctrl;
            }
            return null;
        }

        @Override
        public Runnable poll(long timeout, TimeUnit unit) throws InterruptedException {
            if (controlQueue == null) {
                boolean ok = true;
                try {
                    Runnable r = super.poll(timeout, unit);
                    ok = r != null;
                    return r;
                } catch (InterruptedException e) {
                    ok = false;
                    throw e;
                } finally {
                    if (ok) {
                        if (log.isDebugEnabled()) {
                            log.debug("Notify poll");
                        }
                        doNotify(false);
                    }
                }
            }

            Runnable fast = pollWithControlLane();
            if (fast != null) {
                return fast;
            }
            long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
            for (;;) {
                long rem = deadlineNanos - System.nanoTime();
                if (rem <= 0L) {
                    return pollWithControlLane();
                }
                Runnable r = super.poll(rem, TimeUnit.NANOSECONDS);
                if (r == null) {
                    return pollWithControlLane();
                }
                if (r == CONTROL_WAKEUP) {
                    onControlWakeupConsumed();
                    Runnable next = pollWithControlLane();
                    if (next != null) {
                        return next;
                    }
                    continue;
                }
                controlBurstCount.set(0);
                doNotify(false);
                if (controlQueuedCount.get() > 0) {
                    signalControlWakeup();
                }
                return r;
            }
        }

        @Override
        public Runnable take() throws InterruptedException {
            if (controlQueue == null) {
                boolean ok = true;
                try {
                    return super.take();
                } catch (InterruptedException e) {
                    ok = false;
                    throw e;
                } finally {
                    if (ok) {
                        if (log.isDebugEnabled()) {
                            log.debug("Notify take");
                        }
                        doNotify(false);
                    }
                }
            }

            for (;;) {
                Runnable fast = pollWithControlLane();
                if (fast != null) {
                    return fast;
                }
                Runnable r = super.take();
                if (r == CONTROL_WAKEUP) {
                    onControlWakeupConsumed();
                    continue;
                }
                controlBurstCount.set(0);
                doNotify(false);
                if (controlQueuedCount.get() > 0) {
                    signalControlWakeup();
                }
                return r;
            }
        }

        @Override
        public boolean remove(Object o) {
            if (o == CONTROL_WAKEUP) {
                return false;
            }
            if (controlQueue != null && controlQueue.remove(o)) {
                controlQueuedCount.decrementAndGet();
                doNotify(true);
                onTaskDiscarded(o);
                return true;
            }
            boolean ok = super.remove(o);
            if (ok) {
                if (log.isDebugEnabled()) {
                    log.debug("Notify remove");
                }
                doNotify(false);
                onTaskDiscarded(o);
            }
            return ok;
        }

        @Override
        public Runnable poll() {
            if (controlQueue != null) {
                return pollWithControlLane();
            }
            Runnable r = super.poll();
            if (r != null) {
                doNotify(false);
            }
            return r;
        }

        @Override
        public int drainTo(Collection<? super Runnable> c) {
            return drainTo(c, Integer.MAX_VALUE);
        }

        @Override
        public int drainTo(Collection<? super Runnable> c, int maxElements) {
            Objects.requireNonNull(c, "collection");
            if (c == this) {
                throw new IllegalArgumentException("Can not drain to self");
            }
            if (maxElements <= 0) {
                return 0;
            }

            int n = 0;
            if (controlQueue != null) {
                while (n < maxElements) {
                    Runnable r = controlQueue.poll();
                    if (r == null) {
                        break;
                    }
                    controlQueuedCount.decrementAndGet();
                    try {
                        c.add(r);
                        n++;
                    } finally {
                        doNotify(true);
                    }
                }
            }
            while (n < maxElements) {
                Runnable r = super.poll();
                if (r == null) {
                    break;
                }
                if (r == CONTROL_WAKEUP) {
                    onControlWakeupConsumed();
                    continue;
                }
                try {
                    c.add(r);
                    n++;
                } finally {
                    doNotify(false);
                }
            }
            if (controlQueue != null && controlQueuedCount.get() > 0) {
                signalControlWakeup();
            }
            return n;
        }

        @Override
        public void clear() {
            List<Runnable> discarded = null;
            if (controlQueue != null) {
                Runnable r;
                while ((r = controlQueue.poll()) != null) {
                    controlQueuedCount.decrementAndGet();
                    doNotify(true);
                    if (isDiscardTrackable(r)) {
                        if (discarded == null) {
                            discarded = new ArrayList<>(4);
                        }
                        discarded.add(r);
                    }
                }
            }
            for (;;) {
                Runnable r = super.poll();
                if (r == null) {
                    break;
                }
                if (r == CONTROL_WAKEUP) {
                    onControlWakeupConsumed();
                    continue;
                }
                doNotify(false);
                if (isDiscardTrackable(r)) {
                    if (discarded == null) {
                        discarded = new ArrayList<>(4);
                    }
                    discarded.add(r);
                }
            }
            if (discarded != null) {
                Throwable ex = (pool != null && pool.isShutdown())
                        ? new RejectedExecutionException("ThreadPool " + pool.poolName + " is shutdown")
                        : new CancellationException("Task cleared from queue");
                for (Runnable r : discarded) {
                    failDiscardedTask(r, ex);
                }
            }
        }

        private static boolean isDiscardTrackable(Runnable r) {
            return r instanceof SerialRunnable || r instanceof AsyncTaskRunnable || r instanceof FutureTaskAdapter;
        }

        private void onTaskDiscarded(Object o) {
            if (!(o instanceof Runnable) || !isDiscardTrackable((Runnable) o)) {
                return;
            }
            Throwable ex = (pool != null && pool.isShutdown())
                    ? new RejectedExecutionException("ThreadPool " + pool.poolName + " is shutdown")
                    : new CancellationException("Task removed from queue");
            failDiscardedTask((Runnable) o, ex);
        }

        private static void failDiscardedTask(Runnable r, Throwable ex) {
            if (r instanceof SerialRunnable) {
                ((SerialRunnable<?>) r).failAndAdvance(ex);
            } else if (r instanceof AsyncTaskRunnable) {
                ((AsyncTaskRunnable<?>) r).fail(ex);
            } else if (r instanceof FutureTaskAdapter) {
                FutureTaskAdapter<?> fta = (FutureTaskAdapter<?>) r;
                if (!fta.isDone()) {
                    if (ex instanceof CancellationException) {
                        fta.cancel(false);
                    } else {
                        fta.fail(ex);
                    }
                }
            }
        }

        private void doNotify(boolean control) {
            int c = counter.getAndUpdate(v -> Math.max(0, v - 1));
            if (c > 0) {
                availableSlots.release();
                if (!control && ordinarySlots != null) {
                    ordinarySlots.release();
                }
            } else if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record(Constants.MetricName.THREAD_QUEUE_SIZE_ERROR.name(), 1D, "message=FIX SIZE < 0");
            }
        }
    }

    public static class Task<T> implements Runnable, Callable<T>, Supplier<T> {
        private static final AtomicInteger TASK_COUNTER = new AtomicInteger();
        // 减少stackTrace
        public static Task<Void> adapt(Runnable fn) {
            return Task.<Void>adapt(fn, null, null);
        }

        public static <T> Task<T> adapt(Callable<T> fn) {
            return adapt(fn, null, null);
        }

        static <T> Task<T> adaptWithTrace(Callable<T> fn, String traceId) {
            return adaptWithTrace(fn, traceId, null);
        }

        static <T> Task<T> adaptWithTrace(Callable<T> fn, String traceId, FlagsEnum<RunFlag> flags) {
            return new Task<>(fn, flags, null, traceId);
        }

        static <T> Task<T> adapt(Callable<T> fn, FlagsEnum<RunFlag> flags, Object id) {
            Task<T> t = as(fn);
            if (t != null) {
                if (id == null && flags == null) {
                    return t;
                }
                if (t.id == id) {
                    return t;
                }
                // Inherit from existing task if not provided
                if (id == null) {
                    id = t.id;
                }
                if (flags == null) {
                    flags = t.flags;
                } else if (t.flags != null) {
                    flags.add(t.flags);
                }
            }
            return new Task<>(fn, flags, id);
        }

        static <T> Task<T> adapt(Runnable fn, FlagsEnum<RunFlag> flags, Object id) {
            Task<T> t = as(fn);
            if (t != null) {
                if (id == null && flags == null) {
                    return t;
                }
                if (t.id == id) {
                    return t;
                }
                // Inherit from existing task if not provided
                if (id == null) {
                    id = t.id;
                }
                if (flags == null) {
                    flags = t.flags;
                } else if (t.flags != null) {
                    flags.add(t.flags);
                }
            }
            return new Task<>(() -> {
                fn.run();
                return null;
            }, flags, id);
        }

        static <T> Task<T> as(Object fn) {
            return fn instanceof Task ? (Task<T>) fn : null;
        }

        final Callable<T> fn;
        final FlagsEnum<RunFlag> flags;
        final Object id;
        final String traceId;
        final StackTraceElement[] stackTrace;
        volatile boolean skipExecution;
        volatile boolean singleLockAcquired;
        volatile AsyncTrace.Scope traceScope;
        volatile boolean poolManaged;
        volatile long enqueueNanos;

        private Task(Callable<T> fn, FlagsEnum<RunFlag> flags, Object id) {
            this(fn, flags, id, traceId());
        }

        private Task(Callable<T> fn, FlagsEnum<RunFlag> flags, Object id, String traceId) {
            if (flags == null) {
                flags = RunFlag.NONE.flags();
            }
            if (flags.has(RunFlag.SINGLE) && id == null) {
                throw new InvalidException("SINGLE flag require a taskId");
            }
            RxConfig conf = RxConfig.INSTANCE;
            if (conf.threadPool.traceName != null) {
                flags.add(RunFlag.THREAD_TRACE);
            }
            Object ctxST = CTX_STACK_TRACE.getIfExists();
            if (ctxST != null) {
                if (ctxST instanceof StackTraceElement[]) {
                    stackTrace = (StackTraceElement[]) ctxST;
                } else {
                    stackTrace = null;
                }
            } else if (conf.trace.slowMethodElapsedMicros > 0) {
                int threshold = conf.threadPool.slowMethodSamplingPercent;
                if (threshold > 0 && ((TASK_COUNTER.incrementAndGet() & Integer.MAX_VALUE) % 100) < threshold) {
                    stackTrace = new Throwable().getStackTrace();
                } else {
                    stackTrace = null;
                }
            } else {
                stackTrace = null;
            }

            this.fn = fn;
            this.flags = flags;
            this.id = id;
            this.traceId = traceId;
        }

        public static void runWithTrace(String traceId, Runnable task) {
            AsyncTrace.Scope scope = AsyncTrace.attach(Strings.isNotEmpty(traceId) ? traceId : null);
            try {
                task.run();
            } finally {
                AsyncTrace.restore(scope);
            }
        }

        public static <T> T callWithTrace(String traceId, Callable<T> task) throws Exception {
            AsyncTrace.Scope scope = AsyncTrace.attach(Strings.isNotEmpty(traceId) ? traceId : null);
            try {
                return task.call();
            } finally {
                AsyncTrace.restore(scope);
            }
        }

        @SneakyThrows
        @Override
        public T call() {
            if (skipExecution) {
                return null;
            }
            AsyncTrace.Scope scope = null;
            if (!poolManaged) {
                scope = AsyncTrace.attachForTask(traceId, flags.has(RunFlag.THREAD_TRACE));
            }
            try {
                return callCore();
            } finally {
                if (scope != null) {
                    AsyncTrace.restore(scope);
                }
            }
        }

        @SneakyThrows
        private T callCore() {
            if (RxConfig.INSTANCE.trace.slowMethodElapsedMicros > 0) {
                T r = null;
                Throwable ex = null;
                long s = System.nanoTime();
                try {
                    r = fn.call();
                } catch (Throwable e) {
                    log.error(toString(), ex = e);
                    throw e;
                } finally {
                    Thread t = Thread.currentThread();
                    TraceHandler.INSTANCE.saveMethodTrace(t,
                            this.getClass().getSimpleName(), // fn.getClass().getSimpleName(),
                            stackTrace != null
                                    ? "[" + Linq.from(stackTrace).select(StackTraceElement::toString).toJoinString(Constants.STACK_TRACE_FLAG) + "]"
                                    : "Unknown",
                            id == null ? null : new Object[]{id},
                            r, ex, System.nanoTime() - s);
                }
                return r;
            }

            try {
                return fn.call();
            } catch (Throwable e) {
                log.error(toString(), e);
                throw e;
            }
        }

        @Override
        public void run() {
            call();
        }

        @Override
        public T get() {
            return call();
        }

        @Override
        public String toString() {
            String hc = id != null ? id.toString() : Integer.toHexString(hashCode());
            return "Task-" + hc + "[" + flags.getValue() + "]";
        }
    }

    static class FutureTaskAdapter<T> extends FutureTask<T> implements PoolFuture {
        volatile ThreadPool targetPool;
        final Task<T> task;
        volatile Thread runningThread;

        public FutureTaskAdapter(ThreadPool targetPool, Callable<T> callable) {
            super(callable);
            this.targetPool = targetPool;
            this.task = Task.as(callable);
        }

        public FutureTaskAdapter(ThreadPool targetPool, Runnable runnable, T result) {
            super(runnable, result);
            this.targetPool = targetPool;
            this.task = Task.as(runnable);
        }

        @Override
        public ThreadPool targetPool() {
            return targetPool;
        }

        void detachTargetPool() {
            this.targetPool = null;
        }

        @Override
        public void run() {
            runningThread = Thread.currentThread();
            try {
                super.run();
            } finally {
                runningThread = null;
            }
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            if (isDone()) {
                return super.get();
            }
            if (runningThread == Thread.currentThread()) {
                throw new IllegalStateException("Deadlock detected: task cannot synchronously wait for itself");
            }
            int token = beforeManagedBlock(BlockReason.DEPENDENCY, targetPool);
            try {
                return super.get();
            } finally {
                afterManagedBlock(token);
            }
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            if (isDone()) {
                return super.get(timeout, unit);
            }
            if (runningThread == Thread.currentThread()) {
                throw new IllegalStateException("Deadlock detected: task cannot synchronously wait for itself");
            }
            int token = beforeManagedBlock(BlockReason.DEPENDENCY, targetPool);
            try {
                return super.get(timeout, unit);
            } finally {
                afterManagedBlock(token);
            }
        }

        void fail(Throwable error) {
            setException(error);
        }
    }

    static class PoolCompletableFuture<T> extends CompletableFuture<T> implements PoolFuture {
        volatile ThreadPool targetPool;
        volatile Thread runningThread;

        PoolCompletableFuture(ThreadPool targetPool) {
            this.targetPool = targetPool;
        }

        @Override
        public ThreadPool targetPool() {
            return targetPool;
        }

        void detachTargetPool() {
            this.targetPool = null;
        }

        protected void checkWaitDeadlock() {
            if (runningThread == Thread.currentThread()) {
                throw new IllegalStateException("Deadlock detected: task cannot synchronously wait for itself");
            }
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            if (isDone()) {
                return super.get();
            }
            checkWaitDeadlock();
            int token = beforeManagedBlock(BlockReason.DEPENDENCY, targetPool);
            try {
                return super.get();
            } finally {
                afterManagedBlock(token);
            }
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            if (isDone()) {
                return super.get(timeout, unit);
            }
            checkWaitDeadlock();
            int token = beforeManagedBlock(BlockReason.DEPENDENCY, targetPool);
            try {
                return super.get(timeout, unit);
            } finally {
                afterManagedBlock(token);
            }
        }

        @Override
        public T join() {
            if (isDone()) {
                return super.join();
            }
            checkWaitDeadlock();
            int token = beforeManagedBlock(BlockReason.DEPENDENCY, targetPool);
            try {
                return super.join();
            } finally {
                afterManagedBlock(token);
            }
        }
    }

    static final class AsyncTaskRunnable<T> implements Runnable {
        final Task<T> task;
        final PoolCompletableFuture<T> future;

        AsyncTaskRunnable(Task<T> task, PoolCompletableFuture<T> future) {
            this.task = task;
            this.future = future;
        }

        @Override
        public void run() {
            if (future.isDone()) {
                return;
            }
            future.runningThread = Thread.currentThread();
            try {
                future.complete(task.call());
            } catch (Throwable e) {
                future.completeExceptionally(e);
            } finally {
                future.runningThread = null;
            }
        }

        void fail(Throwable error) {
            future.completeExceptionally(error);
        }
    }

    static final class SerialChain {
        final Object taskId;
        final ArrayDeque<SerialNode<?>> queue = new ArrayDeque<>(4);
        boolean running;
        int pendingCount;
        volatile boolean hasCancelledNodes;
        volatile SerialRunnable<?> retryingRunnable;
        volatile TimeoutFuture<?> retryTimeout;

        SerialChain(Object taskId) {
            this.taskId = taskId;
        }
    }

    static final class SerialFuture<T> extends PoolCompletableFuture<T> {
        final SerialNode<T> node;

        SerialFuture(SerialNode<T> node) {
            super(node.targetPool);
            this.node = node;
        }

        @Override
        protected void checkWaitDeadlock() {
            super.checkWaitDeadlock();
            Thread current = Thread.currentThread();
            if (current instanceof PoolWorkerThread) {
                Object activeId = ((PoolWorkerThread) current).activeSerialTaskId;
                if (activeId != null && activeId.equals(node.taskId)) {
                    throw new IllegalStateException("Deadlock detected: SERIAL task '" + node.taskId
                            + "' cannot synchronously wait on a same-id successor");
                }
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            if (cancelled) {
                node.markCancelledIfQueued();
            }
            return cancelled;
        }
    }

    static final class SerialNode<T> {
        static final int QUEUED = 0;
        static final int RUNNING = 1;
        static final int CANCELLED = 2;

        final ThreadPool targetPool;
        final Object taskId;
        final AtomicInteger state = new AtomicInteger(QUEUED);
        final SerialFuture<T> userFuture;
        volatile Task<T> task;
        volatile SerialChain chain;

        SerialNode(ThreadPool targetPool, Object taskId, Task<T> task) {
            this.targetPool = targetPool;
            this.taskId = taskId;
            this.task = task;
            this.userFuture = new SerialFuture<>(this);
        }

        void markCancelledIfQueued() {
            if (state.compareAndSet(QUEUED, CANCELLED)) {
                task = null;
                SerialChain c = chain;
                if (c != null) {
                    c.hasCancelledNodes = true;
                }
            }
        }

        boolean isCancelledOrDone() {
            return state.get() == CANCELLED || userFuture.isDone();
        }
    }

    static final class SerialRunnable<T> implements Runnable {
        final SerialNode<T> node;
        final Task<T> task;
        final AtomicBoolean advanced = new AtomicBoolean();

        SerialRunnable(SerialNode<T> node, Task<T> task) {
            this.node = node;
            this.task = task;
        }

        boolean isCancelledBeforeStart() {
            return node.state.get() == SerialNode.CANCELLED || node.userFuture.isDone();
        }

        @Override
        public void run() {
            if (!node.state.compareAndSet(SerialNode.QUEUED, SerialNode.RUNNING)) {
                return;
            }
            if (node.userFuture.isDone()) {
                node.task = null;
                return;
            }
            Thread current = Thread.currentThread();
            PoolWorkerThread worker = current instanceof PoolWorkerThread ? (PoolWorkerThread) current : null;
            Object prevSerialId = worker != null ? worker.activeSerialTaskId : null;
            if (worker != null) {
                worker.activeSerialTaskId = node.taskId;
            }
            node.userFuture.runningThread = current;
            try {
                T val = task.call();
                node.userFuture.complete(val);
            } catch (Throwable e) {
                node.userFuture.completeExceptionally(e);
            } finally {
                node.userFuture.runningThread = null;
                if (worker != null) {
                    worker.activeSerialTaskId = prevSerialId;
                }
                node.task = null;
            }
        }

        void afterPoolExecute() {
            advanceOnce();
        }

        void failAndAdvance(Throwable error) {
            node.task = null;
            node.state.compareAndSet(SerialNode.QUEUED, SerialNode.CANCELLED);
            try {
                advanceOnce();
            } finally {
                node.userFuture.completeExceptionally(error);
            }
        }

        void advanceOnce() {
            if (advanced.compareAndSet(false, true)) {
                advanceSerialChain(node.taskId);
            }
        }
    }

    /**
     * One-shot wrapper handed to custom {@link #setRejectHandler(BiPredicate)} so external execution
     * runs at most once, preserves the original Future/SINGLE/THREAD_TRACE lifecycle, and never mutates
     * this pool's worker metrics.
     */
    static final class ExternalRejectedTask implements Runnable {
        final Runnable delegate;
        final Task<?> task;
        final AtomicBoolean executed = new AtomicBoolean();

        ExternalRejectedTask(Runnable delegate, Task<?> task) {
            this.delegate = delegate;
            this.task = task;
        }

        @Override
        public void run() {
            if (!executed.compareAndSet(false, true)) {
                return;
            }
            if (task == null) {
                delegate.run();
                return;
            }
            boolean acquiredSingle = false;
            AsyncTrace.Scope traceScope = null;
            try {
                if (task.flags.has(RunFlag.SINGLE)) {
                    Object id = task.id;
                    if (id == null) {
                        throw new InvalidException("SINGLE flag require a taskId");
                    }
                    if (!runningSingleTasks.add(id)) {
                        task.skipExecution = true;
                        delegate.run();
                        return;
                    }
                    acquiredSingle = true;
                }
                task.poolManaged = true;
                traceScope = AsyncTrace.attachForTask(task.traceId, task.flags.has(RunFlag.THREAD_TRACE));
                delegate.run();
            } finally {
                task.poolManaged = false;
                AsyncTrace.restore(traceScope);
                if (acquiredSingle && task.id != null) {
                    runningSingleTasks.remove(task.id);
                }
            }
        }
    }

    // region static members
    public static volatile Func<String> traceIdGenerator;
    public static final Delegate<EventPublisher.StaticEventPublisher, String> onTraceIdChanged = Delegate.create();
    /**
     * Compatibility shim kept for tests calling {@code CTX_TRACE_ID.get().clear()};
     * production trace state is owned directly by {@link AsyncTrace}.
     */
    static final ThreadLocal<LinkedList<Object>> CTX_TRACE_ID = ThreadLocal.withInitial(() -> new LinkedList<Object>() {
        private static final long serialVersionUID = 1L;

        @Override
        public void clear() {
            super.clear();
            AsyncTrace.clear();
        }
    });
    static final FastThreadLocal<Object> CTX_STACK_TRACE = new FastThreadLocal<>();
    static final FastThreadLocal<Boolean> CONTINUE_FLAG = new FastThreadLocal<>();
    private static final FastThreadLocal<Boolean> NON_BLOCKING_SUBMIT = new FastThreadLocal<>();
    private static final FastThreadLocal<Integer> LAST_OFFER_REJECT_REASON = new FastThreadLocal<>();
    private static final FastThreadLocal<Boolean> IN_REJECT_HANDLER = new FastThreadLocal<>();
    private static final ResourceWatchman.BudgetGroup PERMIT_DENIED = new ResourceWatchman.BudgetGroup("__denied__", 0);
    private static final long UNSTARTED_WORKER_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final int SERIAL_CONTINUATION_MAX_RETRIES = 4;
    private static final long SERIAL_CONTINUATION_RETRY_BASE_MS = 10L;

    static final String POOL_NAME_PREFIX = "℞Threads-";
    static final Set<Object> runningSingleTasks = ConcurrentHashMap.newKeySet();
    static final Map<Object, SerialChain> taskSerialMap = new ConcurrentHashMap<>();

    static boolean isNonBlockingSubmitThread() {
        if (Boolean.TRUE.equals(NON_BLOCKING_SUBMIT.getIfExists())) {
            return true;
        }
        Thread current = Thread.currentThread();
        if (current instanceof WheelTimer.TimerWorkerThread) {
            return true;
        }
        return ThreadExecutorMap.currentExecutor() instanceof EventLoop;
    }

    private static void restoreNonBlockingFlag(Boolean prev) {
        if (prev == null) {
            NON_BLOCKING_SUBMIT.remove();
        } else {
            NON_BLOCKING_SUBMIT.set(prev);
        }
    }

    static <T> CompletableFuture<T> failedFuture(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    static boolean isCurrentWorkerThread() {
        return Thread.currentThread() instanceof PoolWorkerThread;
    }

    static ThreadPool currentWorkerPool() {
        Thread current = Thread.currentThread();
        return current instanceof PoolWorkerThread ? ((PoolWorkerThread) current).ownerPool : null;
    }

    /**
     * Enters a managed blocking section for rxlib {@link PoolWorkerThread}s.
     * Non-worker threads (including Netty EventLoop and WheelTimer threads) pass through with zero allocation.
     *
     * @return token to pass to {@link #afterManagedBlock(int)} in a {@code finally} block (0=no-op, 1=nested, 2=outermost)
     */
    public static int beforeManagedBlock(BlockReason reason, ThreadPool targetPool) {
        if (!RxConfig.INSTANCE.threadPool.managedBlocking) {
            return 0;
        }
        Thread current = Thread.currentThread();
        if (!(current instanceof PoolWorkerThread)) {
            return 0;
        }
        PoolWorkerThread worker = (PoolWorkerThread) current;
        int prevDepth = worker.managedBlockDepth;
        worker.managedBlockDepth = prevDepth + 1;
        if (prevDepth > 0) {
            return 1;
        }

        BlockReason effectiveReason = reason != null ? reason : BlockReason.UNKNOWN;
        ThreadPool owner = worker.ownerPool;
        worker.managedBlockEnterNanos = System.nanoTime();
        worker.currentBlockReason = effectiveReason;
        worker.currentBlockTargetPool = targetPool;
        if (owner != null) {
            owner.onWorkerBlockEnter(effectiveReason, targetPool);
        }
        return 2;
    }

    public static void afterManagedBlock(int token) {
        if (token == 0) {
            return;
        }
        Thread current = Thread.currentThread();
        if (!(current instanceof PoolWorkerThread)) {
            return;
        }
        PoolWorkerThread worker = (PoolWorkerThread) current;
        int nextDepth = Math.max(0, worker.managedBlockDepth - 1);
        worker.managedBlockDepth = nextDepth;
        if (token != 2 || nextDepth > 0) {
            return;
        }

        long entered = worker.managedBlockEnterNanos;
        if (entered > 0L) {
            worker.managedBlockedNanosTotal += Math.max(0L, System.nanoTime() - entered);
            worker.managedBlockEnterNanos = 0L;
        }
        BlockReason reason = worker.currentBlockReason;
        ThreadPool targetPool = worker.currentBlockTargetPool;
        worker.currentBlockReason = null;
        worker.currentBlockTargetPool = null;
        ThreadPool owner = worker.ownerPool;
        if (owner != null && reason != null) {
            owner.onWorkerBlockExit(reason, targetPool);
        }
    }

    public static <T> T managedBlock(@NonNull BlockReason reason, ThreadPool targetPool, @NonNull Callable<T> blocker) throws Exception {
        int token = beforeManagedBlock(reason, targetPool);
        try {
            return blocker.call();
        } finally {
            afterManagedBlock(token);
        }
    }

    public static <T> T managedBlock(@NonNull BlockReason reason, @NonNull Callable<T> blocker) throws Exception {
        return managedBlock(reason, null, blocker);
    }

    public static ThreadPool fixed(String poolName, int size, int queueCapacity) {
        int fixedSize = checkSize(size);
        return new ThreadPool(fixedSize, queueCapacity, null, poolName,
                fixedSize, fixedSize, 0, fixedSize, 0, false, false, false, null);
    }

    public static ThreadPool adaptive(String poolName, int initSize, int minIdleSize,
            int normalMaxPoolSize, int compensationMax, int hardMaxPoolSize,
            int queueCapacity, int controlReserve, ResourceWatchman.BudgetGroup budgetGroup) {
        int safeHard = Math.max(1, hardMaxPoolSize);
        int safeMin = Math.max(1, Math.min(minIdleSize, safeHard));
        int safeNormal = Math.max(safeMin, Math.min(safeHard, normalMaxPoolSize));
        int safeComp = Math.max(0, Math.min(compensationMax, safeHard - safeMin));
        int safeInit = Math.max(safeMin, Math.min(safeNormal, initSize <= 0 ? safeMin : initSize));
        return new ThreadPool(safeInit, queueCapacity, null, poolName,
                safeMin, safeNormal, safeComp, safeHard, controlReserve, true, true, false, budgetGroup);
    }

    static ThreadPool createGlobalPool() {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.threadPool;
        int cores = conf.resolveEffectiveCpuCores();
        int minIdle = Math.max(1, conf.minIdleSize);
        int normalMax = conf.globalNormalMax > 0 ? conf.globalNormalMax
                : (int) Math.min(Integer.MAX_VALUE, Math.max(4L, cores * 4L));
        int compMax = conf.managedBlocking
                ? (conf.globalCompensationMax > 0 ? conf.globalCompensationMax
                : (int) Math.min(Integer.MAX_VALUE, Math.max(4L, cores * 4L)))
                : 0;
        int hardMax = (int) Math.min(Integer.MAX_VALUE, (long) normalMax + (long) compMax);
        if (conf.maxPoolSize > 0 && conf.maxPoolSize < hardMax) {
            hardMax = Math.max(1, conf.maxPoolSize);
            minIdle = Math.min(minIdle, hardMax);
            normalMax = Math.max(minIdle, Math.min(normalMax, hardMax));
            compMax = Math.max(0, hardMax - normalMax);
        } else {
            minIdle = Math.min(minIdle, hardMax);
            normalMax = Math.max(minIdle, Math.min(normalMax, hardMax));
            compMax = Math.max(0, hardMax - normalMax);
        }
        int init = conf.initSize > 0 ? Math.max(minIdle, Math.min(conf.initSize, normalMax)) : minIdle;
        int queueCap = checkCapacity(conf.queueCapacity);
        return new ThreadPool(init, queueCap, conf.cpuWaterMark, "GLOBAL",
                minIdle, normalMax, compMax, hardMax, 0, true, true, true, ResourceWatchman.SHARED_BUDGET);
    }

    public static ThreadPool createNetPool() {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.threadPool;
        int cores = conf.resolveEffectiveCpuCores();
        int minIdle = Math.max(1, conf.minIdleSize);
        int normalMax = conf.netNormalMax > 0 ? conf.netNormalMax
                : (int) Math.min(Integer.MAX_VALUE, Math.max(8L, cores * 8L));
        int compMax = conf.managedBlocking
                ? (conf.netCompensationMax > 0 ? conf.netCompensationMax
                : (int) Math.min(Integer.MAX_VALUE, Math.max(8L, cores * 8L)))
                : 0;
        int hardMax = (int) Math.min(Integer.MAX_VALUE, (long) normalMax + (long) compMax);
        if (conf.maxPoolSize > 0 && conf.maxPoolSize < hardMax) {
            hardMax = Math.max(1, conf.maxPoolSize);
            minIdle = Math.min(minIdle, hardMax);
            normalMax = Math.max(minIdle, Math.min(normalMax, hardMax));
            compMax = Math.max(0, hardMax - normalMax);
        } else {
            minIdle = Math.min(minIdle, hardMax);
            normalMax = Math.max(minIdle, Math.min(normalMax, hardMax));
            compMax = Math.max(0, hardMax - normalMax);
        }
        int init = conf.initSize > 0 ? Math.max(minIdle, Math.min(conf.initSize, normalMax)) : minIdle;
        int queueCap = conf.netQueueCapacity > 0 ? conf.netQueueCapacity
                : (int) Math.min(Integer.MAX_VALUE, Math.max(1024L, cores * 256L));
        int reserve = conf.netControlReserve > 0 ? Math.min(conf.netControlReserve, queueCap / 4) : 0;
        return new ThreadPool(init, queueCap, conf.cpuWaterMark, "NET",
                minIdle, normalMax, compMax, hardMax, reserve, true, true, true, ResourceWatchman.SHARED_BUDGET);
    }

    public static ExecutorService nonOwningWrapper(@NonNull ThreadPool pool, @NonNull String label) {
        return new AbstractExecutorService() {
            @Override
            public Future<?> submit(Runnable task) {
                return pool.submit(task);
            }

            @Override
            public <T> Future<T> submit(Runnable task, T result) {
                return pool.submit(task, result);
            }

            @Override
            public <T> Future<T> submit(Callable<T> task) {
                return pool.submit(task);
            }

            @Override
            public void execute(Runnable command) {
                pool.execute(command);
            }

            @Override
            public void shutdown() {
                log.warn("Ignore {}.shutdown(); shared framework pool wrapper", label);
            }

            @Override
            public List<Runnable> shutdownNow() {
                log.warn("Ignore {}.shutdownNow(); shared framework pool wrapper", label);
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return pool.isShutdown();
            }

            @Override
            public boolean isTerminated() {
                return pool.isTerminated();
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return false;
            }
        };
    }

    public static String startTrace(String traceId) {
        return startTrace(traceId, false);
    }

    static String newTraceId() {
        String tid = null;
        if (traceIdGenerator != null) {
            try {
                tid = traceIdGenerator.invoke();
            } catch (Throwable e) {
                log.error("startTrace", e);
            }
        }
        if (tid == null) {
            tid = ULID.randomULID().toBase64String();
        }
        return tid;
    }

    public static String startTrace(String traceId, boolean requiresNew) {
        return AsyncTrace.startTrace(traceId, requiresNew);
    }

    public static String traceId() {
        return AsyncTrace.currentTraceId();
    }

    public static void clearTrace() {
        AsyncTrace.clear();
    }

    public static void endTrace() {
        AsyncTrace.endTrace();
    }

    static ThreadFactory newThreadFactory(String name, int priority) {
        return new DefaultThreadFactory(String.format("%s%s", POOL_NAME_PREFIX, name), true, priority);
    }

    static boolean continueFlag(boolean def) {
        Boolean ac = CONTINUE_FLAG.getIfExists();
        CONTINUE_FLAG.remove();
        if (ac == null) {
            return def;
        }
        return ac;
    }
    // endregion

    // region instance members
    @Getter
    final String poolName;
    final int minIdleSize;
    final int normalMaxPoolSize;
    final int compensationMax;
    final int maxPoolSize;
    final int controlReserve;
    final boolean dynamic;
    final boolean sharedManaged;
    volatile ResourceWatchman.BudgetGroup budgetGroup;
    volatile BiPredicate<ThreadPool, Runnable> rejectHandler;
    final Object coreResizeLock = new Object();
    final CopyOnWriteArrayList<PoolWorkerThread> workers = new CopyOnWriteArrayList<>();
    final Set<PoolWorkerThread> pendingUnstartedWorkers = ConcurrentHashMap.newKeySet();
    final AtomicInteger workerPermits = new AtomicInteger();
    final AtomicInteger liveWorkers = new AtomicInteger();
    final AtomicInteger activeWorkers = new AtomicInteger();
    final AtomicInteger startingWorkers = new AtomicInteger();
    final AtomicInteger dependencyBlockedWorkers = new AtomicInteger();
    final AtomicInteger ioBlockedWorkers = new AtomicInteger();
    final AtomicInteger resourceBlockedWorkers = new AtomicInteger();
    final AtomicInteger incomingDependencyWaiters = new AtomicInteger();
    final AtomicBoolean signalPending = new AtomicBoolean();
    volatile boolean samplingActive;
    volatile int normalTarget;
    volatile int compensationTarget;
    volatile int appliedCoreTarget;

    final LongAdder taskRejectedCount = new LongAdder();
    final LongAdder rejectedHandledCount = new LongAdder();
    final LongAdder serialRejectedCount = new LongAdder();
    final LongAdder singleSkipCount = new LongAdder();
    final LongAdder demandGrowthCount = new LongAdder();
    final LongAdder compensationGrowthCount = new LongAdder();
    final LongAdder shrinkCount = new LongAdder();
    final LongAdder workerStartFailCount = new LongAdder();
    final LongAdder managedBlockEnterCount = new LongAdder();

    /**
     * Optional per-pool custom reject handler invoked synchronously on ordinary external callers
     * when queue capacity is exhausted after {@code queueOfferTimeoutMillis}.
     * Returning {@code true} means the caller took ownership of executing/terminating the rejected task;
     * returning {@code false} (or {@code null} handler) throws {@link RejectedExecutionException}.
     * Never invoked for non-blocking callers ({@code EventLoop}, {@code WheelTimer}, {@code PoolWorkerThread},
     * {@code try*}), {@code SERIAL} tasks, {@code shutdown}, or {@code interrupt}.
     */
    public void setRejectHandler(BiPredicate<ThreadPool, Runnable> handler) {
        this.rejectHandler = handler;
    }

    public BiPredicate<ThreadPool, Runnable> getRejectHandler() {
        return rejectHandler;
    }

    @Override
    public void setCorePoolSize(int corePoolSize) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setMaximumPoolSize(int maximumPoolSize) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setThreadFactory(ThreadFactory threadFactory) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setRejectedExecutionHandler(RejectedExecutionHandler handler) {
        throw new UnsupportedOperationException();
    }

    public ThreadPool(String poolName) {
        this(RxConfig.INSTANCE.threadPool.initSize, RxConfig.INSTANCE.threadPool.queueCapacity, null, poolName);
    }

    /**
     * Adaptive ThreadPool with fast demand scaling, slow shrink, and optional managed blocking compensation.
     *
     * @param initSize      initial core size (<= 0 uses minIdleSize / CPU default)
     * @param queueCapacity bounded queue capacity (<= 0 uses auto capacity)
     */
    public ThreadPool(int initSize, int queueCapacity, IntWaterMark cpuWaterMark, String poolName) {
        this(checkSize(initSize), queueCapacity, cpuWaterMark, poolName,
                resolveMinIdleSize(0),
                resolveMaxPoolSize(initSize, 0, 0),
                RxConfig.INSTANCE.threadPool.managedBlocking
                        ? Math.max(0, resolveMaxPoolSize(initSize, 0, 0) - resolveMinIdleSize(0))
                        : 0,
                resolveMaxPoolSize(initSize, 0, 0),
                0, true, true, false, null);
    }

    private ThreadPool(int initSize, int queueCapacity, IntWaterMark cpuWaterMark, String poolName,
            int minIdleSize, int normalMaxPoolSize, int compensationMax, int hardMaxPoolSize,
            int controlReserve, boolean allowCoreThreadTimeout, boolean dynamic, boolean sharedManaged,
            ResourceWatchman.BudgetGroup budgetGroup) {
        // Keep JDK maximumPoolSize equal to corePoolSize (updated together in applyCoreTarget)
        // so JDK never spawns unauthorized non-core workers bypassing ResourceWatchman & BudgetGroup permits.
        super(Math.max(1, initSize), Math.max(1, initSize),
                Math.max(1, RxConfig.INSTANCE.threadPool.keepAliveSeconds), TimeUnit.SECONDS,
                new ThreadQueue(checkCapacity(queueCapacity), controlReserve),
                new PoolThreadFactory(poolName, Thread.NORM_PRIORITY), (r, executor) -> {
                    if (executor instanceof ThreadPool) {
                        ((ThreadPool) executor).handleRejectedExecution(r);
                        return;
                    }
                    throw new RejectedExecutionException("ThreadPool " + poolName + " rejected task");
                });
        super.allowCoreThreadTimeOut(allowCoreThreadTimeout);
        ThreadFactory factory = getThreadFactory();
        if (factory instanceof PoolThreadFactory) {
            ((PoolThreadFactory) factory).ownerPool = this;
        }
        ThreadQueue queue = (ThreadQueue) super.getQueue();
        queue.pool = this;
        this.poolName = poolName;
        this.minIdleSize = Math.max(1, minIdleSize);
        this.maxPoolSize = Math.max(Math.max(1, initSize), Math.max(this.minIdleSize, hardMaxPoolSize));
        this.normalMaxPoolSize = Math.max(this.minIdleSize, Math.min(this.maxPoolSize, normalMaxPoolSize));
        this.compensationMax = Math.max(0, Math.min(compensationMax, this.maxPoolSize - this.minIdleSize));
        this.controlReserve = queue.controlReserve;
        this.dynamic = dynamic;
        this.sharedManaged = sharedManaged;
        this.budgetGroup = budgetGroup;
        this.normalTarget = Math.max(this.minIdleSize, Math.min(this.normalMaxPoolSize, getCorePoolSize()));
        this.compensationTarget = 0;
        this.appliedCoreTarget = getCorePoolSize();

        dynamicSizeByCpuLoad(cpuWaterMark);
    }

    boolean isCurrentPoolWorker() {
        Thread t = Thread.currentThread();
        return t instanceof PoolWorkerThread && ((PoolWorkerThread) t).ownerPool == this;
    }

    ResourceWatchman.BudgetGroup tryAcquireWorkerPermit() {
        if (isShutdown()) {
            return PERMIT_DENIED;
        }
        for (;;) {
            int cur = workerPermits.get();
            if (cur >= maxPoolSize) {
                return PERMIT_DENIED;
            }
            if (workerPermits.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        ResourceWatchman.BudgetGroup group = this.budgetGroup;
        if (group != null && !group.tryAcquirePermit(this)) {
            workerPermits.updateAndGet(v -> Math.max(0, v - 1));
            return PERMIT_DENIED;
        }
        return group;
    }

    void releaseRawWorkerPermit(ResourceWatchman.BudgetGroup group) {
        workerPermits.updateAndGet(v -> Math.max(0, v - 1));
        if (group != null) {
            group.releasePermit();
        }
    }

    void releaseWorkerPermit(PoolWorkerThread worker) {
        if (worker == null) {
            return;
        }
        for (;;) {
            int st = worker.lifecycleState.get();
            if (st == PoolWorkerThread.STATE_EXITED || st == PoolWorkerThread.STATE_RECLAIMED) {
                return;
            }
            if (worker.lifecycleState.compareAndSet(st, PoolWorkerThread.STATE_EXITED)) {
                pendingUnstartedWorkers.remove(worker);
                ResourceWatchman.BudgetGroup grp = worker.permitGroup;
                worker.permitGroup = null;
                releaseRawWorkerPermit(grp);
                return;
            }
        }
    }

    void onWorkerAllocated(PoolWorkerThread worker) {
        pendingUnstartedWorkers.add(worker);
    }

    void reclaimUnstartedWorkers(boolean forceShutdown) {
        if (pendingUnstartedWorkers.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        for (PoolWorkerThread w : pendingUnstartedWorkers) {
            int st = w.lifecycleState.get();
            if (st != PoolWorkerThread.STATE_ALLOCATED) {
                pendingUnstartedWorkers.remove(w);
                continue;
            }
            // JDK 21+ ThreadPoolExecutor starts workers via ThreadContainer.start(t), bypassing PoolWorkerThread.start().
            // Never reclaim a thread that has already been started by the JVM and is merely racing into run().
            Thread.State ts = w.getState();
            if (ts != Thread.State.NEW && ts != Thread.State.TERMINATED) {
                continue;
            }
            if (forceShutdown || isShutdown() || (now - w.createdNanos >= UNSTARTED_WORKER_GRACE_NANOS)) {
                if (w.lifecycleState.compareAndSet(PoolWorkerThread.STATE_ALLOCATED, PoolWorkerThread.STATE_RECLAIMED)) {
                    pendingUnstartedWorkers.remove(w);
                    ResourceWatchman.BudgetGroup grp = w.permitGroup;
                    w.permitGroup = null;
                    releaseRawWorkerPermit(grp);
                }
            }
        }
    }

    void onWorkerStarting(PoolWorkerThread worker) {
        pendingUnstartedWorkers.remove(worker);
        for (;;) {
            int st = worker.lifecycleState.get();
            if (st == PoolWorkerThread.STATE_ALLOCATED) {
                if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_ALLOCATED, PoolWorkerThread.STATE_STARTING)) {
                    startingWorkers.incrementAndGet();
                    return;
                }
                continue;
            }
            if (st == PoolWorkerThread.STATE_RECLAIMED) {
                // Worker was reclaimed while unstarted: MUST re-acquire a valid permit before starting OS thread.
                ResourceWatchman.BudgetGroup reacquired = tryAcquireWorkerPermit();
                if (reacquired == PERMIT_DENIED) {
                    workerStartFailCount.increment();
                    throw new IllegalThreadStateException("Worker permit reclaimed and pool/group budget exhausted in " + poolName);
                }
                worker.permitGroup = reacquired;
                if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_RECLAIMED, PoolWorkerThread.STATE_STARTING)) {
                    startingWorkers.incrementAndGet();
                    return;
                }
                worker.permitGroup = null;
                releaseRawWorkerPermit(reacquired);
                continue;
            }
            throw new IllegalThreadStateException("Unexpected worker lifecycle state " + st + " on start in " + poolName);
        }
    }

    void onWorkerStartFailed(PoolWorkerThread worker) {
        if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_STARTING, PoolWorkerThread.STATE_EXITED)) {
            startingWorkers.updateAndGet(v -> Math.max(0, v - 1));
            workerStartFailCount.increment();
            ResourceWatchman.BudgetGroup grp = worker.permitGroup;
            worker.permitGroup = null;
            releaseRawWorkerPermit(grp);
            ResourceWatchman.INSTANCE.signal(this);
        }
    }

    void onWorkerStarted(PoolWorkerThread worker) {
        pendingUnstartedWorkers.remove(worker);
        for (;;) {
            int st = worker.lifecycleState.get();
            if (st == PoolWorkerThread.STATE_STARTING) {
                if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_STARTING, PoolWorkerThread.STATE_STARTED)) {
                    startingWorkers.updateAndGet(v -> Math.max(0, v - 1));
                    break;
                }
            } else if (st == PoolWorkerThread.STATE_ALLOCATED) {
                // JDK 21+ ThreadPoolExecutor invokes Thread.start(ThreadContainer), skipping PoolWorkerThread.start().
                if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_ALLOCATED, PoolWorkerThread.STATE_STARTED)) {
                    break;
                }
            } else if (st == PoolWorkerThread.STATE_RECLAIMED) {
                ResourceWatchman.BudgetGroup reacquired = tryAcquireWorkerPermit();
                if (reacquired == PERMIT_DENIED) {
                    // Leave STATE_RECLAIMED so onWorkerExited/releaseWorkerPermit will not underflow permits.
                    log.warn("Worker {} entered run() after permit reclamation with budget exhausted in {}", worker.getName(), poolName);
                    break;
                }
                worker.permitGroup = reacquired;
                if (worker.lifecycleState.compareAndSet(PoolWorkerThread.STATE_RECLAIMED, PoolWorkerThread.STATE_STARTED)) {
                    break;
                }
                worker.permitGroup = null;
                releaseRawWorkerPermit(reacquired);
            } else {
                break;
            }
        }
        liveWorkers.incrementAndGet();
        workers.add(worker);
    }

    void onWorkerExited(PoolWorkerThread worker) {
        workers.remove(worker);
        liveWorkers.updateAndGet(v -> Math.max(0, v - 1));
        releaseWorkerPermit(worker);
        if (runnableQueuedCount() > 0 && !isShutdown()) {
            ResourceWatchman.INSTANCE.signal(this);
        }
    }

    int workerPermitCount() {
        return workerPermits.get();
    }

    void onWorkerBlockEnter(BlockReason reason, ThreadPool targetPool) {
        managedBlockEnterCount.increment();
        switch (reason) {
            case DEPENDENCY:
                dependencyBlockedWorkers.incrementAndGet();
                if (targetPool != null && targetPool != this) {
                    targetPool.incomingDependencyWaiters.incrementAndGet();
                    ResourceWatchman.INSTANCE.signal(targetPool);
                } else if (targetPool == null) {
                    ResourceWatchman.INSTANCE.onUnknownTargetDependencyEnter();
                }
                ResourceWatchman.INSTANCE.signal(this);
                break;
            case IO:
                ioBlockedWorkers.incrementAndGet();
                if (dynamic) {
                    ResourceWatchman.INSTANCE.signal(this);
                }
                break;
            default:
                resourceBlockedWorkers.incrementAndGet();
                break;
        }
    }

    void onWorkerBlockExit(BlockReason reason, ThreadPool targetPool) {
        switch (reason) {
            case DEPENDENCY:
                dependencyBlockedWorkers.updateAndGet(v -> Math.max(0, v - 1));
                if (targetPool != null && targetPool != this) {
                    targetPool.incomingDependencyWaiters.updateAndGet(v -> Math.max(0, v - 1));
                    ResourceWatchman.INSTANCE.signal(targetPool);
                } else if (targetPool == null) {
                    ResourceWatchman.INSTANCE.onUnknownTargetDependencyExit();
                }
                ResourceWatchman.INSTANCE.signal(this);
                break;
            case IO:
                ioBlockedWorkers.updateAndGet(v -> Math.max(0, v - 1));
                break;
            default:
                resourceBlockedWorkers.updateAndGet(v -> Math.max(0, v - 1));
                break;
        }
    }

    void onTaskEnqueued(Task<?> task) {
        if (!dynamic && compensationMax <= 0) {
            return;
        }
        int queued = runnableQueuedCount();
        int idle = idleWorkerCount();
        int starting = startingWorkerCount();
        boolean priority = task != null && task.flags.has(RunFlag.PRIORITY);
        if (queued > idle + starting
                || dependencyBlockedWorkers.get() > 0
                || incomingDependencyWaiters.get() > 0
                || ResourceWatchman.INSTANCE.unknownTargetDependencyWaiters.get() > 0
                || (priority && idle == 0)) {
            ResourceWatchman.INSTANCE.signal(this);
        }
    }

    void onQueueFullSignal() {
        if (dynamic || compensationMax > 0) {
            ResourceWatchman.INSTANCE.signal(this);
        }
    }

    boolean applyCoreTarget(int desiredCore, boolean hasQueued) {
        synchronized (coreResizeLock) {
            if (isShutdown()) {
                return false;
            }
            int bounded = Math.max(minIdleSize, Math.min(maxPoolSize, desiredCore));
            int currentCore = getCorePoolSize();
            try {
                if (bounded > currentCore) {
                    super.setMaximumPoolSize(bounded);
                    super.setCorePoolSize(bounded);
                } else if (bounded < currentCore) {
                    super.setCorePoolSize(bounded);
                    super.setMaximumPoolSize(bounded);
                }
                int wantedPrestarts = 0;
                int actualPrestarts = 0;
                if (hasQueued && !isShutdown()) {
                    int queued = runnableQueuedCount();
                    int existingOrStarting = Math.max(liveWorkers.get() + startingWorkerCount(), getPoolSize());
                    int needed = Math.min(queued, bounded - existingOrStarting);
                    wantedPrestarts = Math.max(0, needed);
                    while (needed-- > 0 && !getQueue().isEmpty() && !isShutdown()) {
                        if (!prestartCoreThread()) {
                            break;
                        }
                        actualPrestarts++;
                    }
                }
                if (bounded > currentCore && hasQueued && wantedPrestarts > 0 && actualPrestarts == 0
                        && Math.max(liveWorkers.get() + startingWorkerCount(), getPoolSize()) < bounded) {
                    // Growth prestart was completely blocked by worker/group permits: roll back logical core target
                    // so ResourceWatchman releases phantom CPU reservation and retries once permits free up.
                    int fallbackCore = Math.max(minIdleSize, Math.min(currentCore, bounded));
                    if (fallbackCore < getCorePoolSize()) {
                        super.setCorePoolSize(fallbackCore);
                        super.setMaximumPoolSize(fallbackCore);
                    }
                    return false;
                }
                return true;
            } catch (Throwable e) {
                workerStartFailCount.increment();
                log.warn("ThreadPool {} applyCoreTarget {} failed (was {})", poolName, bounded, currentCore, e);
                if (!isShutdown()) {
                    try {
                        if (currentCore > getCorePoolSize()) {
                            super.setMaximumPoolSize(currentCore);
                            super.setCorePoolSize(currentCore);
                        } else {
                            super.setCorePoolSize(currentCore);
                            super.setMaximumPoolSize(currentCore);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return false;
            }
        }
    }

    boolean isDemandActive() {
        return runnableQueuedCount() > 0
                || dependencyBlockedWorkers.get() > 0
                || incomingDependencyWaiters.get() > 0;
    }

    int runnableQueuedCount() {
        return ((ThreadQueue) getQueue()).counter.get();
    }

    int liveWorkerCount() {
        return liveWorkers.get();
    }

    int activeWorkerCount() {
        return activeWorkers.get();
    }

    int idleWorkerCount() {
        return Math.max(0, liveWorkers.get() - activeWorkers.get());
    }

    int startingWorkerCount() {
        int tracked = startingWorkers.get();
        if (pendingUnstartedWorkers.isEmpty()) {
            return tracked;
        }
        int containerStarting = 0;
        for (PoolWorkerThread w : pendingUnstartedWorkers) {
            if (w.lifecycleState.get() == PoolWorkerThread.STATE_ALLOCATED) {
                Thread.State ts = w.getState();
                if (ts != Thread.State.NEW && ts != Thread.State.TERMINATED) {
                    containerStarting++;
                }
            }
        }
        return tracked + containerStarting;
    }

    int effectiveWorkerCount() {
        int blocked = dependencyBlockedWorkers.get() + ioBlockedWorkers.get() + resourceBlockedWorkers.get();
        return Math.max(0, liveWorkers.get() - blocked);
    }

    int footprint() {
        return Math.max(appliedCoreTarget, Math.max(workerPermits.get(), liveWorkers.get() + startingWorkers.get()));
    }

    int controlReserve() {
        return controlReserve;
    }

    long peekHeadEnqueueNanos() {
        return ((ThreadQueue) getQueue()).peekHeadEnqueueNanos();
    }

    public int normalTarget() {
        return normalTarget;
    }

    public int compensationTarget() {
        return compensationTarget;
    }

    public int dependencyBlockedCount() {
        return dependencyBlockedWorkers.get();
    }

    public int normalMaxPoolSize() {
        return normalMaxPoolSize;
    }

    public int compensationMax() {
        return compensationMax;
    }

    public boolean tryExecute(@NonNull Runnable command) {
        if (isShutdown()) {
            return false;
        }
        Boolean prev = NON_BLOCKING_SUBMIT.getIfExists();
        NON_BLOCKING_SUBMIT.set(Boolean.TRUE);
        try {
            execute(command);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        } finally {
            restoreNonBlockingFlag(prev);
        }
    }

    public <T> Future<T> trySubmit(@NonNull Callable<T> task) {
        Boolean prev = NON_BLOCKING_SUBMIT.getIfExists();
        NON_BLOCKING_SUBMIT.set(Boolean.TRUE);
        try {
            return submit(task);
        } finally {
            restoreNonBlockingFlag(prev);
        }
    }

    public CompletableFuture<Void> tryRunAsync(@NonNull Action task) {
        return tryRunAsync(task, null, null);
    }

    public CompletableFuture<Void> tryRunAsync(@NonNull Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        Boolean prev = NON_BLOCKING_SUBMIT.getIfExists();
        NON_BLOCKING_SUBMIT.set(Boolean.TRUE);
        try {
            return runAsync(task, taskId, flags);
        } catch (RejectedExecutionException e) {
            return failedFuture(e);
        } finally {
            restoreNonBlockingFlag(prev);
        }
    }

    public <T> CompletableFuture<T> tryRunAsync(@NonNull Func<T> task) {
        return tryRunAsync(task, null, null);
    }

    public <T> CompletableFuture<T> tryRunAsync(@NonNull Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        Boolean prev = NON_BLOCKING_SUBMIT.getIfExists();
        NON_BLOCKING_SUBMIT.set(Boolean.TRUE);
        try {
            return runAsync(task, taskId, flags);
        } catch (RejectedExecutionException e) {
            return failedFuture(e);
        } finally {
            restoreNonBlockingFlag(prev);
        }
    }

    private static int checkSize(int size) {
        if (size <= 0) {
            size = Math.max(1, RxConfig.INSTANCE.threadPool.minIdleSize);
        }
        return size;
    }

    private static int checkCapacity(int capacity) {
        if (capacity <= 0) {
            capacity = Math.max(64, RxConfig.INSTANCE.threadPool.resolveEffectiveCpuCores() * 64);
        }
        return capacity;
    }

    private static int resolveMinIdleSize(int minIdleSize) {
        int configured = minIdleSize > 0 ? minIdleSize : RxConfig.INSTANCE.threadPool.minIdleSize;
        return Math.max(1, configured);
    }

    private static int resolveMaxPoolSize(int initSize, int minIdleSize, int maxPoolSize) {
        int configured = maxPoolSize > 0 ? maxPoolSize : RxConfig.INSTANCE.threadPool.maxPoolSize;
        return Math.max(checkSize(initSize), Math.max(resolveMinIdleSize(minIdleSize), configured));
    }

    int minIdleSize() {
        return minIdleSize;
    }

    int maxPoolSize() {
        return maxPoolSize;
    }

    public void dynamicSizeByCpuLoad(IntWaterMark cpuWaterMark) {
        if (cpuWaterMark == null) {
            cpuWaterMark = RxConfig.INSTANCE.threadPool.cpuWaterMark;
        }
        ResourceWatchman.INSTANCE.register(this, cpuWaterMark, budgetGroup);
    }
    // endregion

    // region v1

    private void executeInternal(Runnable command) {
        LAST_OFFER_REJECT_REASON.remove();
        try {
            super.execute(command);
        } finally {
            LAST_OFFER_REJECT_REASON.remove();
        }
    }

    @Override
    public Future<?> submit(Runnable task) {
        RunnableFuture<Void> ft = newTaskFor(task, null);
        executeInternal(ft);
        return ft;
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
        RunnableFuture<T> ft = newTaskFor(task, result);
        executeInternal(ft);
        return ft;
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
        RunnableFuture<T> ft = newTaskFor(task);
        executeInternal(ft);
        return ft;
    }

    @Override
    protected final <T> RunnableFuture<T> newTaskFor(Runnable runnable, T value) {
        return new FutureTaskAdapter<>(this, Task.adapt(runnable, null, null), value);
    }

    @Override
    protected final <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
        return new FutureTaskAdapter<>(this, Task.adapt(callable, null, null));
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks) throws InterruptedException, ExecutionException {
        return super.invokeAny(Linq.from(tasks).select(p -> Task.adapt(p, null, null)).toList());
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        return super.invokeAny(Linq.from(tasks).select(p -> Task.adapt(p, null, null)).toList(), timeout, unit);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) throws InterruptedException {
        return super.invokeAll(Linq.from(tasks).select(p -> Task.adapt(p, null, null)).toList());
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) throws InterruptedException {
        return super.invokeAll(Linq.from(tasks).select(p -> Task.adapt(p, null, null)).toList(), timeout, unit);
    }

    public Future<Void> run(Action task) {
        return run(task, null, null);
    }

    public Future<Void> run(Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        Task<Void> t = Task.adapt(task, flags, taskId);
        if (t.flags.has(RunFlag.SERIAL) && t.id != null) {
            return runSerialAsync(t, t.id, t.flags);
        }
        return submit((Callable<Void>) t);
    }

    @Override
    public void execute(Runnable command) {
        if (command instanceof SerialRunnable || command instanceof AsyncTaskRunnable) {
            executeInternal(command);
            return;
        }
        Task<?> task = peekTask(command);
        if (task != null && task.flags.has(RunFlag.SERIAL) && task.id != null) {
            runSerialAsync((Task<Object>) task, task.id, task.flags);
            return;
        }
        executeInternal(Task.adapt(command, null, null));
    }

    public <T> Future<T> run(Func<T> task) {
        return run(task, null, null);
    }

    public <T> Future<T> run(Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        Task<T> t = Task.adapt(task, flags, taskId);
        if (t.flags.has(RunFlag.SERIAL) && t.id != null) {
            return runSerialAsync(t, t.id, t.flags);
        }
        return submit((Callable<T>) t);
    }

    @SneakyThrows
    public <T> T runAny(Iterable<Func<T>> tasks, long timeoutMillis) {
        List<Callable<T>> callables = Linq.from(tasks).select(p -> (Callable<T>) Task.adapt(p, null, null)).toList();
        return timeoutMillis > 0 ? super.invokeAny(callables, timeoutMillis, TimeUnit.MILLISECONDS) : super.invokeAny(callables);
    }

    @SneakyThrows
    public <T> List<Future<T>> runAll(Iterable<Func<T>> tasks, long timeoutMillis) {
        List<Callable<T>> callables = Linq.from(tasks).select(p -> (Callable<T>) Task.adapt(p, null, null)).toList();
        return timeoutMillis > 0 ? super.invokeAll(callables, timeoutMillis, TimeUnit.MILLISECONDS) : super.invokeAll(callables);
    }

    /**
     * Returns a standard JDK {@link ExecutorCompletionService} backed by this pool.
     * Note: {@code take()}/{@code poll(timeout)} do not automatically trigger Managed Blocking;
     * callers waiting inside a pool worker should wrap waits with {@link #managedBlock(BlockReason, ThreadPool, Callable)} if needed.
     */
    public <T> CompletionService<T> newCompletionService() {
        return new ExecutorCompletionService<>(this);
    }
    // endregion

    // region v2
    public CompletableFuture<Void> runAsync(Action task) {
        return runAsync(task, null, null);
    }

    public CompletableFuture<Void> runAsync(Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        Task<Void> t = Task.adapt(task, flags, taskId);
        if (t.flags.has(RunFlag.SERIAL) && t.id != null) {
            return runSerialAsync(t, t.id, t.flags);
        }
        return submitAsyncTask(t);
    }

    public <T> CompletableFuture<T> runAsync(Func<T> task) {
        return runAsync(task, null, null);
    }

    public <T> CompletableFuture<T> runAsync(Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        Task<T> t = Task.adapt(task, flags, taskId);
        if (t.flags.has(RunFlag.SERIAL) && t.id != null) {
            return runSerialAsync(t, t.id, t.flags);
        }
        return submitAsyncTask(t);
    }

    /**
     * Submits all tasks to this pool and returns a {@link MultiTaskFuture} whose aggregate future completes
     * when ANY subtask completes (matching JDK {@link CompletableFuture#anyOf}, i.e., first completion, not necessarily first success).
     * Waiting on the aggregate future inside a worker triggers Managed Blocking against this pool.
     */
    public <T> MultiTaskFuture<T, T> runAnyAsync(@NonNull Iterable<Func<T>> tasks) {
        CompletableFuture<T>[] futures = submitBatchAsyncTasks(tasks);
        if (futures.length == 0) {
            PoolCompletableFuture<T> done = new PoolCompletableFuture<>(this);
            done.complete(null);
            return new MultiTaskFuture<>(done, futures);
        }
        CompletableFuture<T> nativeAny = (CompletableFuture<T>) CompletableFuture.anyOf(futures);
        return new MultiTaskFuture<>(bridgeAggregateFuture(nativeAny, futures), futures);
    }

    /**
     * Submits all tasks to this pool and returns a {@link MultiTaskFuture} whose aggregate future completes
     * when ALL subtasks complete (matching JDK {@link CompletableFuture#allOf}).
     * Waiting on the aggregate future inside a worker triggers Managed Blocking against this pool.
     */
    public <T> MultiTaskFuture<Void, T> runAllAsync(@NonNull Iterable<Func<T>> tasks) {
        CompletableFuture<T>[] futures = submitBatchAsyncTasks(tasks);
        CompletableFuture<Void> nativeAll = CompletableFuture.allOf(futures);
        return new MultiTaskFuture<>(bridgeAggregateFuture(nativeAll, futures), futures);
    }

    private <T> CompletableFuture<T>[] submitBatchAsyncTasks(Iterable<Func<T>> tasks) {
        List<CompletableFuture<T>> submitted = new ArrayList<>();
        try {
            for (Func<T> task : tasks) {
                Task<T> t = Task.adapt(task, null, null);
                submitted.add(submitAsyncTask(t));
            }
        } catch (Throwable e) {
            for (CompletableFuture<T> f : submitted) {
                if (f != null && !f.isDone()) {
                    f.cancel(false);
                }
            }
            throw sneakyThrow(e);
        }
        return submitted.toArray(new CompletableFuture[0]);
    }

    private <R> PoolCompletableFuture<R> bridgeAggregateFuture(CompletableFuture<R> nativeAggregate,
                                                               CompletableFuture<?>[] subFutures) {
        PoolCompletableFuture<R> bridged = new PoolCompletableFuture<R>(this) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    nativeAggregate.cancel(mayInterruptIfRunning);
                    for (CompletableFuture<?> sf : subFutures) {
                        if (sf != null && !sf.isDone()) {
                            sf.cancel(mayInterruptIfRunning);
                        }
                    }
                }
                return cancelled;
            }
        };
        if (nativeAggregate.isDone()) {
            completeBridgedAggregate(bridged, nativeAggregate);
        } else {
            nativeAggregate.whenComplete((res, ex) -> {
                if (ex != null) {
                    Throwable unwrapped = (ex instanceof CompletionException && ex.getCause() != null) ? ex.getCause() : ex;
                    bridged.completeExceptionally(unwrapped);
                } else {
                    bridged.complete(res);
                }
            });
        }
        return bridged;
    }

    private static <R> void completeBridgedAggregate(PoolCompletableFuture<R> bridged, CompletableFuture<R> nativeAggregate) {
        try {
            bridged.complete(nativeAggregate.getNow(null));
        } catch (CompletionException ce) {
            bridged.completeExceptionally(ce.getCause() != null ? ce.getCause() : ce);
        } catch (Throwable e) {
            bridged.completeExceptionally(e);
        }
    }

    private <T> CompletableFuture<T> submitAsyncTask(Task<T> t) {
        PoolCompletableFuture<T> future = new PoolCompletableFuture<>(this);
        AsyncTaskRunnable<T> runnable = new AsyncTaskRunnable<>(t, future);
        executeInternal(runnable);
        return future;
    }

    public <T> Future<T> runSerial(Func<T> task, Object taskId) {
        return runSerial(task, taskId, null);
    }

    public <T> Future<T> runSerial(Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        return runSerialAsync(task, taskId, flags);
    }

    public <T> CompletableFuture<T> runSerialAsync(Func<T> task, Object taskId) {
        return runSerialAsync(task, taskId, null);
    }

    public <T> CompletableFuture<T> runSerialAsync(@NonNull Func<T> task, @NonNull Object taskId, FlagsEnum<RunFlag> flags) {
        return runSerialAsync(Task.adapt(task, flags, taskId), taskId, flags);
    }

    <T> CompletableFuture<T> runSerialAsync(@NonNull Task<T> t, @NonNull Object taskId, FlagsEnum<RunFlag> flags) {
        if (isShutdown()) {
            RejectedExecutionException ex = new RejectedExecutionException("ThreadPool " + poolName + " is shutdown");
            taskRejectedCount.increment();
            throw ex;
        }
        int maxCap = serialQueueCapacity();
        SerialNode<T> node = new SerialNode<>(this, taskId, t);
        SerialRunnable<?>[] toDispatch = new SerialRunnable<?>[1];
        boolean[] rejectedCap = new boolean[1];
        boolean[] rejectedShutdown = new boolean[1];

        taskSerialMap.compute(taskId, (k, chain) -> {
            if (isShutdown()) {
                rejectedShutdown[0] = true;
                return chain;
            }
            if (chain == null) {
                chain = new SerialChain(taskId);
            } else if (chain.hasCancelledNodes && chain.pendingCount >= maxCap) {
                // Only scan cancelled nodes under capacity pressure (avoids O(N^2) scans on long chains)
                purgeCancelledQueuedNodes(chain);
            }
            if (chain.pendingCount >= maxCap) {
                rejectedCap[0] = true;
                if (!chain.running && chain.queue.isEmpty()) {
                    return null;
                }
                return chain;
            }
            node.chain = chain;
            chain.pendingCount++;
            if (!chain.running) {
                chain.running = true;
                toDispatch[0] = new SerialRunnable<>(node, t);
            } else {
                chain.queue.addLast(node);
            }
            return chain;
        });

        if (rejectedShutdown[0]) {
            taskRejectedCount.increment();
            throw new RejectedExecutionException("ThreadPool " + poolName + " is shutdown");
        }
        if (rejectedCap[0]) {
            serialRejectedCount.increment();
            throw new RejectedExecutionException("Serial task chain for " + taskId
                    + " has exceeded capacity " + maxCap + " in pool " + poolName);
        }

        SerialRunnable<?> first = toDispatch[0];
        if (first != null) {
            try {
                executeInternal(first);
            } catch (RejectedExecutionException e) {
                first.failAndAdvance(e);
                throw e;
            } catch (Throwable e) {
                first.failAndAdvance(e);
                throw sneakyThrow(e);
            }
        }
        return node.userFuture;
    }

    private static void purgeCancelledQueuedNodes(SerialChain chain) {
        chain.hasCancelledNodes = false;
        if (chain.queue.isEmpty()) {
            return;
        }
        int size = chain.queue.size();
        for (int i = 0; i < size; i++) {
            SerialNode<?> n = chain.queue.pollFirst();
            if (n.isCancelledOrDone()) {
                n.markCancelledIfQueued();
                chain.pendingCount--;
            } else {
                chain.queue.addLast(n);
            }
        }
    }

    private static void advanceSerialChain(Object taskId) {
        while (true) {
            SerialRunnable<?>[] nextHolder = new SerialRunnable<?>[1];
            taskSerialMap.compute(taskId, (k, chain) -> {
                if (chain == null) {
                    return null;
                }
                chain.pendingCount--;

                while (!chain.queue.isEmpty()) {
                    SerialNode<?> candidate = chain.queue.pollFirst();
                    if (candidate.isCancelledOrDone()) {
                        candidate.markCancelledIfQueued();
                        chain.pendingCount--;
                        continue;
                    }
                    Task<?> candidateTask = candidate.task;
                    if (candidateTask == null) {
                        chain.pendingCount--;
                        continue;
                    }
                    nextHolder[0] = new SerialRunnable(candidate, candidateTask);
                    return chain;
                }

                chain.running = false;
                chain.hasCancelledNodes = false;
                if (chain.pendingCount <= 0) {
                    return null;
                }
                return chain;
            });

            SerialRunnable<?> next = nextHolder[0];
            if (next == null) {
                return;
            }
            if (next.isCancelledBeforeStart()) {
                next.node.markCancelledIfQueued();
                continue;
            }
            ThreadPool targetPool = next.node.targetPool;
            if (targetPool.isShutdown()) {
                RejectedExecutionException ex = new RejectedExecutionException("ThreadPool " + targetPool.poolName + " is shutdown");
                next.node.task = null;
                next.node.state.compareAndSet(SerialNode.QUEUED, SerialNode.CANCELLED);
                targetPool.completeSerialFailureOffThread(next.node, ex);
                continue;
            }
            if (targetPool.trySubmitSerialContinuation(next)) {
                return;
            }
            // Transiently saturated queue: schedule bounded non-blocking continuation retry instead of polluting worker state inline
            if (!targetPool.isShutdown() && targetPool.scheduleSerialContinuationRetry(next, 1)) {
                return;
            }
            RejectedExecutionException ex = new RejectedExecutionException("ThreadPool " + targetPool.poolName + " rejected serial continuation");
            next.node.task = null;
            next.node.state.compareAndSet(SerialNode.QUEUED, SerialNode.CANCELLED);
            targetPool.completeSerialFailureOffThread(next.node, ex);
        }
    }

    private boolean trySubmitSerialContinuation(SerialRunnable<?> next) {
        if (isShutdown()) {
            return false;
        }
        Boolean prev = NON_BLOCKING_SUBMIT.getIfExists();
        NON_BLOCKING_SUBMIT.set(Boolean.TRUE);
        try {
            executeInternal(next);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        } finally {
            restoreNonBlockingFlag(prev);
        }
    }

    private boolean scheduleSerialContinuationRetry(SerialRunnable<?> next, int attempt) {
        if (attempt > SERIAL_CONTINUATION_MAX_RETRIES || isShutdown() || Tasks.timer.isShutdown()) {
            return false;
        }
        long delayMs = SERIAL_CONTINUATION_RETRY_BASE_MS << Math.min(4, attempt - 1);
        final SerialChain chain = next.node.chain;
        final AtomicBoolean tickClaimed = new AtomicBoolean();
        if (chain != null) {
            chain.retryingRunnable = next;
        }
        try {
            TimeoutFuture<?> retryFuture = Tasks.timer.setDirectTimeout(() -> {
                if (!tickClaimed.compareAndSet(false, true)) {
                    return;
                }
                if (chain != null && chain.retryingRunnable == next) {
                    chain.retryTimeout = null;
                }
                if (next.isCancelledBeforeStart()) {
                    next.node.markCancelledIfQueued();
                    clearRetryingRunnable(chain, next);
                    dispatchSerialControlOffTimer(next);
                    return;
                }
                if (isShutdown()) {
                    clearRetryingRunnable(chain, next);
                    failSerialContinuationOffTimer(next, new RejectedExecutionException("ThreadPool " + poolName + " is shutdown"));
                    return;
                }
                if (trySubmitSerialContinuation(next)) {
                    clearRetryingRunnable(chain, next);
                    return;
                }
                if (attempt < SERIAL_CONTINUATION_MAX_RETRIES && scheduleSerialContinuationRetry(next, attempt + 1)) {
                    return;
                }
                clearRetryingRunnable(chain, next);
                failSerialContinuationOffTimer(next,
                        new RejectedExecutionException("ThreadPool " + poolName + " saturated for serial continuation after " + attempt + " retries"));
            }, delayMs);
            if (chain != null && chain.retryingRunnable == next) {
                chain.retryTimeout = retryFuture;
                if (isShutdown()) {
                    retryFuture.cancel(false);
                    if (tickClaimed.compareAndSet(false, true)) {
                        clearRetryingRunnable(chain, next);
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable e) {
            clearRetryingRunnable(chain, next);
            return false;
        }
    }

    private static void clearRetryingRunnable(SerialChain chain, SerialRunnable<?> next) {
        if (chain != null && chain.retryingRunnable == next) {
            chain.retryingRunnable = null;
            chain.retryTimeout = null;
        }
    }

    private static final int MAX_TIMER_SERIAL_CANCEL_SKIPS = 16;

    /**
     * Bounded O(1) internal chain advancement safe to invoke on WheelTimer when {@code stalled}
     * never started running (no task for {@code taskId} is currently executing).
     * Never invokes user {@code CompletableFuture.complete*} callbacks on the timer thread.
     */
    private void advanceSerialChainBoundedOnTimer(SerialRunnable<?> stalled) {
        if (!stalled.advanced.compareAndSet(false, true)) {
            return;
        }
        stalled.node.task = null;
        stalled.node.state.compareAndSet(SerialNode.QUEUED, SerialNode.CANCELLED);

        final SerialRunnable<?>[] nextHolder = new SerialRunnable<?>[1];
        taskSerialMap.compute(stalled.node.taskId, (k, chain) -> {
            if (chain == null) {
                return null;
            }
            chain.pendingCount--;
            int skipped = 0;
            while (!chain.queue.isEmpty()) {
                SerialNode<?> candidate = chain.queue.pollFirst();
                if (candidate.isCancelledOrDone()) {
                    candidate.markCancelledIfQueued();
                    chain.pendingCount--;
                    if (++skipped >= MAX_TIMER_SERIAL_CANCEL_SKIPS && !chain.queue.isEmpty()) {
                        // Bounded scan: defer remaining queue cleanup off timer thread.
                        SerialNode<?> head = chain.queue.pollFirst();
                        if (head != null) {
                            nextHolder[0] = new SerialRunnable(head, head.task);
                            return chain;
                        }
                        break;
                    }
                    continue;
                }
                Task<?> candidateTask = candidate.task;
                if (candidateTask == null) {
                    chain.pendingCount--;
                    continue;
                }
                nextHolder[0] = new SerialRunnable(candidate, candidateTask);
                return chain;
            }
            chain.running = false;
            chain.hasCancelledNodes = false;
            if (chain.pendingCount <= 0) {
                return null;
            }
            return chain;
        });

        SerialRunnable<?> successor = nextHolder[0];
        if (successor == null) {
            return;
        }
        ThreadPool targetPool = successor.node.targetPool;
        if (successor.task == null || successor.isCancelledBeforeStart()) {
            successor.node.markCancelledIfQueued();
            if (!targetPool.scheduleSerialContinuationRetry(successor, 1)) {
                dispatchSerialControlOffTimer(successor);
            }
            return;
        }
        if (!targetPool.isShutdown() && targetPool.trySubmitSerialContinuation(successor)) {
            return;
        }
        if (!targetPool.isShutdown() && targetPool.scheduleSerialContinuationRetry(successor, 1)) {
            return;
        }
        // Pool or timer is shutdown: release chain ownership cleanly without invoking user continuations on timer.
        taskSerialMap.compute(successor.node.taskId, (k, chain) -> {
            if (chain == null) {
                return null;
            }
            chain.pendingCount--;
            if (chain.queue.isEmpty()) {
                chain.running = false;
                chain.hasCancelledNodes = false;
                return chain.pendingCount <= 0 ? null : chain;
            }
            return chain;
        });
        successor.advanced.set(true);
        successor.node.task = null;
        successor.node.state.compareAndSet(SerialNode.QUEUED, SerialNode.CANCELLED);
        RejectedExecutionException ex = new RejectedExecutionException("ThreadPool " + targetPool.poolName + " rejected serial continuation");
        targetPool.completeSerialFailureOffThread(successor.node, ex);
    }

    private void dispatchSerialControlOffTimer(SerialRunnable<?> cancelled) {
        Runnable action = cancelled::advanceOnce;
        if (!isShutdown() && tryExecute(action)) {
            return;
        }
        ThreadPool fallback = this != Tasks.pool() ? Tasks.pool() : null;
        if (fallback != null && fallback.tryExecute(action)) {
            return;
        }
        if (Tasks.dispatchFinalization(action)) {
            return;
        }
        // Finalizer full: advance internal chain O(1) directly so taskSerialMap never jams.
        advanceSerialChainBoundedOnTimer(cancelled);
    }

    private void failSerialContinuationOffTimer(SerialRunnable<?> next, RejectedExecutionException ex) {
        // NEVER invoke user CompletableFuture continuations or bulk chain drains on WheelTimer thread.
        Runnable fullAction = () -> next.failAndAdvance(ex);
        ThreadPool fallback = this != Tasks.pool() ? Tasks.pool() : null;
        if (fallback != null && fallback.tryExecute(fullAction)) {
            return;
        }
        if (Tasks.dispatchFinalization(fullAction)) {
            return;
        }
        // Both shared pool and finalizer are currently full:
        // 1. Unblock internal SerialChain immediately (O(1), zero user continuation on timer).
        // 2. Deliver user-visible exception via bounded non-blocking finalizer retry.
        Runnable internalCleanup = () -> advanceSerialChainBoundedOnTimer(next);
        Runnable userDelivery = () -> next.node.userFuture.completeExceptionally(ex);
        boolean handedOff = Tasks.dispatchCriticalFinalization(internalCleanup, userDelivery,
                "serial-fail:" + poolName + ":" + next.node.taskId);
        if (!handedOff) {
            log.error("Serial continuation failure finalization exhausted on pool {} for taskId={} (internal chain advanced)",
                    poolName, next.node.taskId);
        }
    }

    private void completeSerialFailureOffThread(SerialNode<?> node, RejectedExecutionException ex) {
        Runnable action = () -> node.userFuture.completeExceptionally(ex);
        ThreadPool fallback = this != Tasks.pool() ? Tasks.pool() : null;
        if (fallback != null && fallback.tryExecute(action)) {
            return;
        }
        if (Tasks.dispatchCriticalFinalization(null, action, "serial-node-fail:" + poolName)) {
            return;
        }
        if (!WheelTimer.isTimerThread()) {
            node.userFuture.completeExceptionally(ex);
        } else {
            log.error("Serial node failure completion exhausted on timer thread for pool {} taskId={}", poolName, node.taskId);
        }
    }
    // endregion

    @Override
    protected void beforeExecute(Thread t, Runnable r) {
        PoolWorkerThread worker = (t instanceof PoolWorkerThread && ((PoolWorkerThread) t).ownerPool == this)
                ? (PoolWorkerThread) t : null;
        if (worker != null) {
            if (worker.executionDepth++ == 0) {
                activeWorkers.incrementAndGet();
                worker.taskStartNanos = samplingActive ? System.nanoTime() : 0L;
                worker.executing = true;
            }
        }
        Task<?> task = peekTask(r);
        if (task == null) {
            return;
        }
        task.poolManaged = true;
        try {
            FlagsEnum<RunFlag> flags = task.flags;
            if (flags.has(RunFlag.SINGLE)) {
                Object id = task.id;
                if (id == null) {
                    throw new InvalidException("SINGLE flag require a taskId");
                }
                if (!runningSingleTasks.add(id)) {
                    task.skipExecution = true;
                    singleSkipCount.increment();
                    log.warn("SingleScope {} -> {} already running", id, flags.name());
                    return;
                }
                task.singleLockAcquired = true;
                if (log.isDebugEnabled()) {
                    log.debug("CTX acquire {} -> {}", id, flags.name());
                }
            }
            task.traceScope = AsyncTrace.attachForTask(task.traceId, flags.has(RunFlag.THREAD_TRACE));
            afterBeforeExecuteSetup(t, r, task);
        } catch (Throwable ex) {
            if (worker != null) {
                finishWorkerExecution(worker);
            }
            cleanupTaskContext(task);
            failUnstartedTask(r, ex);
            throw sneakyThrow(ex);
        }
    }

    void afterBeforeExecuteSetup(Thread t, Runnable r, Task<?> task) {
    }

    @Override
    protected void afterExecute(Runnable r, Throwable t) {
        Thread cur = Thread.currentThread();
        if (cur instanceof PoolWorkerThread && ((PoolWorkerThread) cur).ownerPool == this) {
            finishWorkerExecution((PoolWorkerThread) cur);
        }
        Task<?> task = peekTask(r);
        if (task != null) {
            cleanupTaskContext(task);
        }
        if (r instanceof SerialRunnable) {
            ((SerialRunnable<?>) r).afterPoolExecute();
        }
    }

    private void finishWorkerExecution(PoolWorkerThread worker) {
        if (worker.executionDepth <= 0) {
            return;
        }
        if (--worker.executionDepth == 0) {
            long startNanos = worker.taskStartNanos;
            if (startNanos > 0L) {
                worker.activeWallNanosTotal += Math.max(0L, System.nanoTime() - startNanos);
                worker.taskStartNanos = 0L;
            }
            worker.executing = false;
            worker.taskEpoch++;
            activeWorkers.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    private void cleanupTaskContext(Task<?> task) {
        try {
            if (task.singleLockAcquired && task.id != null) {
                runningSingleTasks.remove(task.id);
                task.singleLockAcquired = false;
                if (log.isDebugEnabled()) {
                    log.debug("CTX release {} -> {}", task.id, task.flags.name());
                }
            }
            AsyncTrace.Scope scope = task.traceScope;
            task.traceScope = null;
            if (scope != null) {
                AsyncTrace.restore(scope);
            }
        } finally {
            if (Thread.currentThread() instanceof PoolWorkerThread) {
                AsyncTrace.clear();
            }
            task.poolManaged = false;
        }
    }

    private void failUnstartedTask(Runnable r, Throwable error) {
        if (r instanceof FutureTaskAdapter) {
            ((FutureTaskAdapter<?>) r).fail(error);
        } else if (r instanceof AsyncTaskRunnable) {
            ((AsyncTaskRunnable<?>) r).fail(error);
        } else if (r instanceof SerialRunnable) {
            ((SerialRunnable<?>) r).failAndAdvance(error);
        }
    }

    private static int serialQueueCapacity() {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.threadPool;
        int capacity = conf.serialQueueCapacity > 0 ? conf.serialQueueCapacity : checkCapacity(conf.queueCapacity);
        int hardLimit = conf.serialQueueHardLimit > 0 ? conf.serialQueueHardLimit : 100000;
        return Math.max(1, Math.min(capacity, hardLimit));
    }

    private void handleRejectedExecution(Runnable r) {
        Integer reasonBox = LAST_OFFER_REJECT_REASON.getIfExists();
        LAST_OFFER_REJECT_REASON.remove();
        int reason = reasonBox != null ? reasonBox : ThreadQueue.REJECT_CAPACITY;

        if (isShutdown() || reason == ThreadQueue.REJECT_SHUTDOWN) {
            RejectedExecutionException shutdownErr = new RejectedExecutionException("ThreadPool " + poolName + " is shutdown");
            rejectTask(r, shutdownErr);
            throw shutdownErr;
        }
        if (reason == ThreadQueue.REJECT_INTERRUPTED) {
            RejectedExecutionException intErr = new RejectedExecutionException("ThreadPool " + poolName + " queue wait interrupted");
            rejectTask(r, intErr);
            throw intErr;
        }

        boolean eligibleForHandler = reason == ThreadQueue.REJECT_CAPACITY
                && !isNonBlockingSubmitThread()
                && !isCurrentWorkerThread()
                && !(r instanceof SerialRunnable)
                && !Boolean.TRUE.equals(IN_REJECT_HANDLER.getIfExists());

        BiPredicate<ThreadPool, Runnable> handler = eligibleForHandler ? this.rejectHandler : null;
        if (handler != null) {
            ExternalRejectedTask wrapped = new ExternalRejectedTask(r, peekTask(r));
            // Detach targetPool before external handoff so Managed Blocking never compensates the original saturated pool.
            detachTargetPool(r);
            IN_REJECT_HANDLER.set(Boolean.TRUE);
            boolean handled = false;
            try {
                handled = handler.test(this, wrapped);
            } catch (Throwable handlerErr) {
                if (!wrapped.executed.get()) {
                    rejectTask(r, handlerErr);
                }
                throw sneakyThrow(handlerErr);
            } finally {
                IN_REJECT_HANDLER.remove();
            }
            if (handled) {
                rejectedHandledCount.increment();
                return;
            }
            if (wrapped.executed.get()) {
                log.warn("Custom RejectHandler executed task on {} but returned false", poolName);
            }
        }

        RejectedExecutionException error = new RejectedExecutionException("ThreadPool " + poolName + " rejected task");
        rejectTask(r, error);
        throw error;
    }

    private static void detachTargetPool(Runnable r) {
        if (r instanceof AsyncTaskRunnable) {
            ((AsyncTaskRunnable<?>) r).future.detachTargetPool();
        } else if (r instanceof FutureTaskAdapter) {
            ((FutureTaskAdapter<?>) r).detachTargetPool();
        }
    }

    private void rejectTask(Runnable r, Throwable error) {
        taskRejectedCount.increment();
        if (error != null) {
            if (r instanceof AsyncTaskRunnable) {
                ((AsyncTaskRunnable<?>) r).fail(error);
            } else if (r instanceof FutureTaskAdapter) {
                FutureTaskAdapter<?> fta = (FutureTaskAdapter<?>) r;
                if (!fta.isDone()) {
                    fta.fail(error);
                }
            }
        }
    }

    private Task<?> peekTask(Runnable r) {
        if (r instanceof FutureTaskAdapter) {
            return ((FutureTaskAdapter<?>) r).task;
        }
        if (r instanceof AsyncTaskRunnable) {
            return ((AsyncTaskRunnable<?>) r).task;
        }
        if (r instanceof SerialRunnable) {
            return ((SerialRunnable<?>) r).task;
        }
        return Task.as(r);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable e) throws E {
        throw (E) e;
    }

    @Override
    public String toString() {
        return String.format("%s%s@%s", POOL_NAME_PREFIX, poolName, Integer.toHexString(hashCode()));
    }

    @Override
    public void shutdown() {
        if (sharedManaged) {
            log.warn("Ignore shutdown() on shared managed ThreadPool {}", poolName);
            return;
        }
        shutdownManaged();
    }

    void shutdownManaged() {
        ResourceWatchman.INSTANCE.unregister(this);
        super.shutdown();
        reclaimUnstartedWorkers(true);
    }

    @Override
    public List<Runnable> shutdownNow() {
        if (sharedManaged) {
            log.warn("Ignore shutdownNow() on shared managed ThreadPool {}", poolName);
            return Collections.emptyList();
        }
        return shutdownNowManaged();
    }

    List<Runnable> shutdownNowManaged() {
        ResourceWatchman.INSTANCE.unregister(this);
        List<Runnable> queued = super.shutdownNow();
        reclaimUnstartedWorkers(true);
        RejectedExecutionException shutdownEx = new RejectedExecutionException("ThreadPool " + poolName + " shutdownNow");
        for (Runnable runnable : queued) {
            if (runnable instanceof SerialRunnable) {
                ((SerialRunnable<?>) runnable).failAndAdvance(shutdownEx);
            } else if (runnable instanceof AsyncTaskRunnable) {
                ((AsyncTaskRunnable<?>) runnable).fail(shutdownEx);
            } else if (runnable instanceof FutureTaskAdapter) {
                FutureTaskAdapter<?> fta = (FutureTaskAdapter<?>) runnable;
                if (!fta.isDone()) {
                    fta.fail(shutdownEx);
                }
            }
        }
        failQueuedSerialNodesOwnedByPool(shutdownEx);
        return queued;
    }

    private void failQueuedSerialNodesOwnedByPool(RejectedExecutionException shutdownEx) {
        if (taskSerialMap.isEmpty()) {
            return;
        }
        List<SerialNode<?>> toFail = null;
        List<SerialRunnable<?>> retryingToFail = null;
        for (Object key : new ArrayList<>(taskSerialMap.keySet())) {
            final List<SerialNode<?>> removed = new ArrayList<>();
            final SerialRunnable<?>[] retryingHolder = new SerialRunnable<?>[1];
            final TimeoutFuture<?>[] retryTimeoutHolder = new TimeoutFuture<?>[1];
            taskSerialMap.computeIfPresent(key, (k, chain) -> {
                SerialRunnable<?> retrying = chain.retryingRunnable;
                if (retrying != null && retrying.node.targetPool == this) {
                    retryingHolder[0] = retrying;
                    retryTimeoutHolder[0] = chain.retryTimeout;
                    chain.retryingRunnable = null;
                    chain.retryTimeout = null;
                }
                if (!chain.queue.isEmpty()) {
                    int size = chain.queue.size();
                    for (int i = 0; i < size; i++) {
                        SerialNode<?> n = chain.queue.pollFirst();
                        if (n.targetPool == this) {
                            n.markCancelledIfQueued();
                            chain.pendingCount--;
                            removed.add(n);
                        } else {
                            chain.queue.addLast(n);
                        }
                    }
                }
                if (!chain.running && chain.queue.isEmpty() && chain.pendingCount <= 0) {
                    return null;
                }
                return chain;
            });
            if (retryTimeoutHolder[0] != null) {
                retryTimeoutHolder[0].cancel(false);
            }
            if (retryingHolder[0] != null) {
                if (retryingToFail == null) {
                    retryingToFail = new ArrayList<>(2);
                }
                retryingToFail.add(retryingHolder[0]);
            }
            if (!removed.isEmpty()) {
                if (toFail == null) {
                    toFail = removed;
                } else {
                    toFail.addAll(removed);
                }
            }
        }
        if (toFail != null) {
            for (SerialNode<?> n : toFail) {
                n.userFuture.completeExceptionally(shutdownEx);
            }
        }
        if (retryingToFail != null) {
            for (SerialRunnable<?> sr : retryingToFail) {
                sr.failAndAdvance(shutdownEx);
            }
        }
    }

    void recordDiagnosticMetrics(ResourceWatchman.PoolEntry entry) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        String tags = "pool=" + sanitizeMetricTag(poolName);
        ThreadQueue queue = (ThreadQueue) getQueue();
        DiagnosticMetrics.record("rx.thread_pool.core.count", getCorePoolSize(), tags);
        DiagnosticMetrics.record("rx.thread_pool.normal_target.count", normalTarget, tags);
        DiagnosticMetrics.record("rx.thread_pool.compensation_target.count", compensationTarget, tags);
        DiagnosticMetrics.record("rx.thread_pool.size.count", getPoolSize(), tags);
        DiagnosticMetrics.record("rx.thread_pool.permits.count", workerPermits.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.live.count", liveWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.starting.count", startingWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.active.count", activeWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.blocked.dependency.count", dependencyBlockedWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.blocked.io.count", ioBlockedWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.blocked.resource.count", resourceBlockedWorkers.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.count", queue.size(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.control.count", queue.controlQueuedSize(), tags);
        DiagnosticMetrics.record("rx.thread_pool.completed.count", getCompletedTaskCount(), tags);
        DiagnosticMetrics.record("rx.thread_pool.largest.count", getLargestPoolSize(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.capacity", queue.queueCapacity, tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.remaining", queue.remainingCapacity(), tags);
        DiagnosticMetrics.record("rx.thread_pool.task.rejected.count", taskRejectedCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.task.rejected_handled.count", rejectedHandledCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.demand.growth.count", demandGrowthCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.compensation.growth.count", compensationGrowthCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.shrink.count", shrinkCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.worker.start_fail.count", workerStartFailCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.managed_block.count", managedBlockEnterCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.block.count", queue.offerBlockCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.block.millis", queue.offerBlockMillis.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.block.max.millis", queue.offerBlockMaxMillis.get(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.rejected.count", queue.offerRejectedCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.reentrant_bypass.count", queue.offerReentrantBypassCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.queue.offer.non_blocking_bypass.count", queue.offerNonBlockingBypassCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.serial.chain.count", taskSerialMap.size(), tags);
        DiagnosticMetrics.record("rx.thread_pool.serial.rejected.count", serialRejectedCount.sum(), tags);
        DiagnosticMetrics.record("rx.thread_pool.single.skip.count", singleSkipCount.sum(), tags);
        if (entry != null) {
            if (entry.ratioConfident && entry.workerCpuRatioEwma >= 0D) {
                DiagnosticMetrics.record("rx.thread_pool.worker.cpu_ratio", entry.workerCpuRatioEwma, tags);
            }
            DiagnosticMetrics.record("rx.thread_pool.queue.age.millis", entry.lastQueueAgeMillis, tags);
        }
    }

    private static String sanitizeMetricTag(String value) {
        if (value == null || value.length() == 0) {
            return "unknown";
        }
        return value.replace(',', '_').replace('\r', ' ').replace('\n', ' ');
    }
}
