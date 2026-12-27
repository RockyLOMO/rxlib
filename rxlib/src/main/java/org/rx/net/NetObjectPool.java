package org.rx.net;

import io.netty.channel.Channel;
import io.netty.util.internal.PlatformDependent;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.Extends;
import org.rx.core.ObjectPool;
import org.rx.core.ResourcePressure;
import org.rx.core.ResourceWatchman;
import org.rx.core.ThreadPool;
import org.rx.core.WheelTimer;
import org.rx.util.function.Func;
import org.rx.util.function.PredicateFunc;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Thin network-layer resource pool composing {@link ObjectPool}.
 * <ul>
 *     <li>Reuses {@link ObjectPool}'s generation-safe {@link ObjectPool.Lease}, capacity/demand/idle/leak state machine,
 *         atomic {@link ObjectPool.Config} initialization, and statistics without duplicating any queue or timer state.</li>
 *     <li>Defaults maintenance execution to {@link Sockets#scheduler()} without introducing any new thread pool.</li>
 *     <li>Provides {@link #asyncFactory(long, Func, Consumer)} and {@link #awaitAsync(long, AsyncResourceOp, Consumer)}
 *         to enforce single-deadline network connects/handshakes, Managed Blocking, EventLoop/WheelTimer non-blocking
 *         guards, best-effort abort on timeout/cancel, and late-success ownership cleanup.</li>
 * </ul>
 */
@Slf4j
public final class NetObjectPool<T> extends Disposable {
    static {
        // Contribute Netty direct buffer usage into ResourceWatchman without coupling org.rx.core to Netty.
        ResourceWatchman.registerDirectMemoryProvider(new ResourcePressure.DirectMemoryProvider() {
            @Override
            public long usedBytes() {
                long used = PlatformDependent.usedDirectMemory();
                return used >= 0L ? used : -1L;
            }

            @Override
            public long maxBytes() {
                long max = PlatformDependent.maxDirectMemory();
                return max > 0L ? max : -1L;
            }
        });
    }

    /**
     * Group-level shared resource &amp; in-flight creation budget for network pools (e.g. multi-key UDP leases,
     * RPC client pools). Invoked strictly on create/destroy slow paths — zero overhead on hot idle hits.
     * Dynamic cap lowering stops new admissions without killing already-live resources.
     */
    public static final class ResourceBudget implements ObjectPool.AdmissionBudget {
        private final String name;
        private volatile int maxTotal;
        private volatile int maxInFlightCreates;
        private final AtomicInteger activeResources = new AtomicInteger();
        private final AtomicInteger inFlightCreates = new AtomicInteger();
        private final LongAdder rejectedCount = new LongAdder();

        public ResourceBudget(@NonNull String name, int maxTotal, int maxInFlightCreates) {
            if (maxTotal < 1) {
                throw new IllegalArgumentException("maxTotal must be >= 1: " + maxTotal);
            }
            if (maxInFlightCreates < 0) {
                throw new IllegalArgumentException("maxInFlightCreates must be >= 0: " + maxInFlightCreates);
            }
            this.name = name;
            this.maxTotal = maxTotal;
            this.maxInFlightCreates = maxInFlightCreates;
        }

        public String name() {
            return name;
        }

        public int maxTotal() {
            return maxTotal;
        }

        public void setMaxTotal(int maxTotal) {
            if (maxTotal < 1) {
                throw new IllegalArgumentException("maxTotal must be >= 1: " + maxTotal);
            }
            this.maxTotal = maxTotal;
        }

        public int maxInFlightCreates() {
            return maxInFlightCreates;
        }

        public void setMaxInFlightCreates(int maxInFlightCreates) {
            if (maxInFlightCreates < 0) {
                throw new IllegalArgumentException("maxInFlightCreates must be >= 0: " + maxInFlightCreates);
            }
            this.maxInFlightCreates = maxInFlightCreates;
        }

        public int activeResources() {
            return activeResources.get();
        }

        public int inFlightCreates() {
            return inFlightCreates.get();
        }

        public long rejectedCount() {
            return rejectedCount.sum();
        }

        @Override
        public boolean tryAcquireCreate() {
            if (!tryIncrementBelow(activeResources, maxTotal)) {
                rejectedCount.increment();
                return false;
            }
            int inFlightCap = maxInFlightCreates;
            if (inFlightCap > 0 && !tryIncrementBelow(inFlightCreates, inFlightCap)) {
                activeResources.updateAndGet(v -> v > 0 ? v - 1 : 0);
                rejectedCount.increment();
                return false;
            }
            if (inFlightCap <= 0) {
                inFlightCreates.incrementAndGet();
            }
            return true;
        }

        @Override
        public void releaseInFlight() {
            inFlightCreates.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }

        @Override
        public void releaseResource() {
            activeResources.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }

        @Override
        public int remainingAllowance() {
            return Math.max(0, maxTotal - activeResources.get());
        }

        private static boolean tryIncrementBelow(AtomicInteger counter, int cap) {
            for (;;) {
                int cur = counter.get();
                if (cur >= cap) {
                    return false;
                }
                if (counter.compareAndSet(cur, cur + 1)) {
                    return true;
                }
            }
        }
    }

    /**
     * Asynchronous network creation/handshake handle adapted to {@link ObjectPool} factory creation.
     * Implementations MUST ensure that if {@link #abort()} is invoked or the returned future is already
     * cancelled/completed when the underlying resource becomes ready, the late resource is closed immediately.
     */
    public interface AsyncResourceOp<T> {
        CompletableFuture<T> start(long timeoutMillis) throws Exception;

        void abort();
    }

    private static final double LATENCY_EWMA_ALPHA = 0.25D;

    private final ObjectPool<T> delegate;
    private final LongAdder createFailureCount = new LongAdder();
    private final AtomicInteger consecutiveCreateFailures = new AtomicInteger();
    private volatile double createLatencyEwmaMillis = -1D;

    public NetObjectPool(@NonNull ObjectPool.Config<T> config) {
        if (config.getMaintainExecutor() == null) {
            config.maintainExecutor(Sockets.scheduler());
        }
        // Network pools default to CPU-aware proactive warmup suppression (on-demand borrow stays unaffected).
        config.cpuAwareWarmup(true);
        final Func<T> rawCreate = config.getCreateHandler();
        if (rawCreate != null) {
            config.createHandler(() -> {
                long startNanos = System.nanoTime();
                try {
                    T res = rawCreate.get();
                    if (res == null) {
                        onCreateFailure();
                    } else {
                        onCreateSuccess(System.nanoTime() - startNanos);
                    }
                    return res;
                } catch (Throwable e) {
                    onCreateFailure();
                    throw e;
                }
            });
        }
        this.delegate = new ObjectPool<>(config);
    }

    private void onCreateSuccess(long elapsedNanos) {
        consecutiveCreateFailures.set(0);
        double ms = Math.max(0D, elapsedNanos / 1_000_000.0D);
        double prev = createLatencyEwmaMillis;
        createLatencyEwmaMillis = prev < 0D ? ms : (LATENCY_EWMA_ALPHA * ms + (1.0D - LATENCY_EWMA_ALPHA) * prev);
    }

    private void onCreateFailure() {
        createFailureCount.increment();
        consecutiveCreateFailures.incrementAndGet();
    }

    public static Consumer<Channel> channelDestroyer() {
        return Sockets::closeOnFlushed;
    }

    /**
     * Builds a synchronous {@link ObjectPool} factory over an asynchronous network operation with:
     * <ul>
     *     <li>Single effective timeout via {@link ObjectPool#resolveBorrowTimeout(long)} (fail-fast on exhausted budget).</li>
     *     <li>Non-blocking guard forbidding execution on {@link WheelTimer} or Netty {@link Sockets} EventLoop threads.</li>
     *     <li>{@link ThreadPool#beforeManagedBlock} around blocking wait so Net/Global worker threads cannot deadlock.</li>
     *     <li>Atomic cancel + {@link AsyncResourceOp#abort()} + late-success destruction on timeout/interrupt/failure.</li>
     * </ul>
     */
    public static <T> Func<T> asyncFactory(long defaultTimeoutMillis,
                                           @NonNull Func<AsyncResourceOp<T>> opSupplier,
                                           Consumer<T> destroyer) {
        if (defaultTimeoutMillis <= 0L) {
            throw new IllegalArgumentException("defaultTimeoutMillis must be positive: " + defaultTimeoutMillis);
        }
        return () -> {
            AsyncResourceOp<T> op = opSupplier.get();
            if (op == null) {
                throw new IllegalStateException("NetObjectPool opSupplier returned null");
            }
            return awaitAsync(defaultTimeoutMillis, op, destroyer);
        };
    }

    public static void guardBlockingThread(String operation) {
        if (WheelTimer.isTimerThread()) {
            throw new IllegalStateException("Cannot synchronously block WheelTimer thread inside " + operation);
        }
        if (Sockets.isEventLoopThread()) {
            throw new IllegalStateException("Cannot synchronously block Netty EventLoop thread inside " + operation);
        }
    }

    public static <T> T awaitAsync(long defaultTimeoutMillis,
                                   @NonNull AsyncResourceOp<T> op,
                                   Consumer<T> destroyer) throws Exception {
        guardBlockingThread("NetObjectPool.awaitAsync");
        long effectiveTimeoutMillis = ObjectPool.resolveBorrowTimeout(defaultTimeoutMillis);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMillis);
        CompletableFuture<T> future = null;
        int blockToken = 0;
        try {
            future = op.start(effectiveTimeoutMillis);
            if (future == null) {
                throw new IllegalStateException("NetObjectPool AsyncResourceOp.start returned null future");
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                // Strict monotonic deadline linearization: do NOT silently accept a late resource after deadline.
                throw new TimeoutException("Network resource creation timed out after " + effectiveTimeoutMillis + "ms");
            }
            if (!future.isDone()) {
                // EventLoop-driven network I/O wait: mark as IO (NOT Net worker DEPENDENCY) so watchman does not over-compensate.
                blockToken = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.IO, null);
            }
            T resource = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            if (resource == null) {
                throw new IllegalStateException("NetObjectPool async creation returned null resource");
            }
            return resource;
        } catch (Throwable e) {
            boolean cancelled = false;
            if (future != null) {
                cancelled = future.cancel(true);
            }
            // Single-owner cleanup contract:
            // - If future completed normally (ownership already transferred to awaitAsync), destroy ONCE via destroyer
            //   and do NOT also abort() a live already-transferred handle (avoids double-destroy on non-idempotent resources).
            // - Otherwise ownership remained with producer: invoke idempotent abort() once (producer destroys any late result
            //   whose complete(...) now returns false).
            boolean destroyedDelivered = false;
            if (future != null && !cancelled && future.isDone() && !future.isCompletedExceptionally()) {
                try {
                    T late = future.getNow(null);
                    if (late != null) {
                        destroySafely(late, destroyer);
                        destroyedDelivered = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!destroyedDelivered) {
                try {
                    op.abort();
                } catch (Throwable abortErr) {
                    log.debug("NetObjectPool abort error", abortErr);
                }
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw (InterruptedException) e;
            }
            if (e instanceof TimeoutException) {
                throw (TimeoutException) e;
            }
            if (e instanceof ExecutionException) {
                Throwable cause = e.getCause();
                if (cause instanceof TimeoutException) {
                    throw (TimeoutException) cause;
                }
                if (cause instanceof Exception) {
                    throw (Exception) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new IllegalStateException(cause);
            }
            if (e instanceof CancellationException) {
                TimeoutException te = new TimeoutException("Network resource creation cancelled");
                te.initCause(e);
                throw te;
            }
            if (e instanceof Exception) {
                throw (Exception) e;
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new IllegalStateException(e);
        } finally {
            ThreadPool.afterManagedBlock(blockToken);
        }
    }

    private static <T> void destroySafely(T resource, Consumer<T> destroyer) {
        if (resource == null) {
            return;
        }
        try {
            if (destroyer != null) {
                destroyer.accept(resource);
            } else {
                Extends.tryClose(resource);
            }
        } catch (Throwable e) {
            log.warn("NetObjectPool late resource destroy error", e);
        }
    }

    public ObjectPool.Lease<T> borrowLease() throws TimeoutException {
        guardBlockingThread("NetObjectPool.borrowLease");
        checkNotClosed();
        return delegate.borrowLease();
    }

    public ObjectPool.Lease<T> borrowLeaseUntil(long deadlineNanos) throws TimeoutException {
        guardBlockingThread("NetObjectPool.borrowLeaseUntil");
        checkNotClosed();
        return delegate.borrowLeaseUntil(deadlineNanos);
    }

    /**
     * Non-blocking idle-only borrow attempt. Never waits on pool conditions, never creates new resources,
     * and returns {@code null} on empty pool or lock contention.
     * Safe on I/O threads ONLY when the configured {@code activateHandler} and {@code validateHandler} are fast and non-blocking.
     */
    public ObjectPool.Lease<T> tryBorrowLease() {
        if (isClosed()) {
            return null;
        }
        return delegate.tryBorrowLease();
    }

    /**
     * Raw borrow API (no cross-generation ABA protection on duplicate raw returns).
     * Network callers should prefer {@link #borrowLease()}.
     */
    public T borrow() throws TimeoutException {
        guardBlockingThread("NetObjectPool.borrow");
        checkNotClosed();
        return delegate.borrow();
    }

    public void recycle(@NonNull T obj) {
        delegate.recycle(obj);
    }

    public ObjectPool<T> delegate() {
        return delegate;
    }

    public int size() {
        return delegate.size();
    }

    public int capacity() {
        return delegate.capacity();
    }

    public int idleSize() {
        return delegate.idleSize();
    }

    public int borrowedSize() {
        return delegate.borrowedSize();
    }

    public int waitingSize() {
        return delegate.waitingSize();
    }

    public int inFlightCreateCount() {
        return delegate.inFlightCreateCount();
    }

    public long createdCount() {
        return delegate.createdCount();
    }

    public long retiredCount() {
        return delegate.retiredCount();
    }

    public long leakedRetiredCount() {
        return delegate.leakedRetiredCount();
    }

    public long borrowTimeoutCount() {
        return delegate.borrowTimeoutCount();
    }

    public long maintainRejectedCount() {
        return delegate.maintainRejectedCount();
    }

    public long budgetRejectedCount() {
        return delegate.budgetRejectedCount();
    }

    public long pressureSuppressedCount() {
        return delegate.pressureSuppressedCount();
    }

    public double createLatencyEwmaMillis() {
        return createLatencyEwmaMillis;
    }

    public long createFailureCount() {
        return createFailureCount.sum();
    }

    public int consecutiveCreateFailures() {
        return consecutiveCreateFailures.get();
    }

    public boolean anyMatch(@NonNull PredicateFunc<T> predicate) {
        return !isClosed() && delegate.anyMatch(predicate);
    }

    public void forEach(@NonNull Consumer<T> consumer) {
        delegate.forEach(consumer);
    }

    @Override
    protected void dispose() {
        delegate.close();
    }
}
