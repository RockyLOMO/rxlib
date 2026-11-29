package org.rx.net;

import io.netty.channel.Channel;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.Extends;
import org.rx.core.ObjectPool;
import org.rx.core.ThreadPool;
import org.rx.core.WheelTimer;
import org.rx.util.function.Func;
import org.rx.util.function.PredicateFunc;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
    /**
     * Asynchronous network creation/handshake handle adapted to {@link ObjectPool} factory creation.
     * Implementations MUST ensure that if {@link #abort()} is invoked or the returned future is already
     * cancelled/completed when the underlying resource becomes ready, the late resource is closed immediately.
     */
    public interface AsyncResourceOp<T> {
        CompletableFuture<T> start(long timeoutMillis) throws Exception;

        void abort();
    }

    private final ObjectPool<T> delegate;

    public NetObjectPool(@NonNull ObjectPool.Config<T> config) {
        if (config.getMaintainExecutor() == null) {
            config.maintainExecutor(Sockets.scheduler());
        }
        this.delegate = new ObjectPool<>(config);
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

    public static <T> T awaitAsync(long defaultTimeoutMillis,
                                   @NonNull AsyncResourceOp<T> op,
                                   Consumer<T> destroyer) throws Exception {
        if (WheelTimer.isTimerThread()) {
            throw new IllegalStateException("Cannot synchronously block WheelTimer thread inside NetObjectPool");
        }
        if (Sockets.isEventLoopThread()) {
            throw new IllegalStateException("Cannot synchronously block Netty EventLoop thread inside NetObjectPool");
        }
        long effectiveTimeoutMillis = ObjectPool.resolveBorrowTimeout(defaultTimeoutMillis);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMillis);
        CompletableFuture<T> future = null;
        int blockToken = 0;
        try {
            future = op.start(effectiveTimeoutMillis);
            if (future == null) {
                throw new IllegalStateException("NetObjectPool AsyncResourceOp.start returned null future");
            }
            if (!future.isDone()) {
                blockToken = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, Sockets.scheduler());
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                if (future.isDone() && !future.isCompletedExceptionally()) {
                    T done = future.getNow(null);
                    if (done != null) {
                        return done;
                    }
                }
                throw new TimeoutException("Network resource creation timed out after " + effectiveTimeoutMillis + "ms");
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
            try {
                op.abort();
            } catch (Throwable abortErr) {
                log.debug("NetObjectPool abort error", abortErr);
            }
            if (future != null && !cancelled && future.isDone() && !future.isCompletedExceptionally()) {
                try {
                    T late = future.getNow(null);
                    destroySafely(late, destroyer);
                } catch (Throwable ignored) {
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
        checkNotClosed();
        return delegate.borrowLease();
    }

    /**
     * Raw borrow API (no cross-generation ABA protection on duplicate raw returns).
     * Network callers should prefer {@link #borrowLease()}.
     */
    public T borrow() throws TimeoutException {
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

    public int idleSize() {
        return delegate.idleSize();
    }

    public int borrowedSize() {
        return delegate.borrowedSize();
    }

    public int waitingSize() {
        return delegate.waitingSize();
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
