package org.rx.core;

import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for §2.1 (unique finite-wait / timeout-reject queue policy)
 * and §2.2 (per-pool optional custom RejectHandler).
 */
public class ThreadPoolRejectHandlerTest {
    private final List<ThreadPool> pools = new ArrayList<>();
    private final List<WheelTimer> timers = new ArrayList<>();

    private ThreadPool track(ThreadPool pool) {
        pools.add(pool);
        return pool;
    }

    private WheelTimer track(WheelTimer timer) {
        timers.add(timer);
        return timer;
    }

    @AfterEach
    void tearDown() {
        for (WheelTimer timer : timers) {
            timer.shutdownNow();
        }
        timers.clear();
        for (ThreadPool pool : pools) {
            if (!pool.isShutdown()) {
                pool.shutdownNow();
            }
        }
        pools.clear();
        ThreadPool.taskSerialMap.clear();
        ThreadPool.runningSingleTasks.clear();
        ThreadPool.CTX_TRACE_ID.get().clear();
    }

    private Future<?>[] saturateFixed1x1(ThreadPool pool, CountDownLatch releaseWorker) throws Exception {
        CountDownLatch workerStarted = new CountDownLatch(1);
        Future<?> running = pool.submit(() -> {
            workerStarted.countDown();
            try {
                releaseWorker.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
        Future<?> queued = pool.submit(() -> {
        });
        waitUntil(() -> pool.getQueue().size() == 1, 3000);
        return new Future<?>[]{running, queued};
    }

    // ===== §2.1: Finite wait timeout = 0 / default 100ms / space opens during wait =====

    @Test
    void finiteWaitTimeoutZeroRejectsImmediately() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(0L);
            ThreadPool pool = track(ThreadPool.fixed("RH-ZERO", 1, 1));
            Future<?>[] sat = saturateFixed1x1(pool, release);

            long startNanos = System.nanoTime();
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 80L, "timeout=0 must reject immediately, took " + elapsedMs + "ms");

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
            assertEquals(1, ((ThreadPool.ThreadQueue) pool.getQueue()).availableSlots.availablePermits());
        } finally {
            release.countDown();
        }
    }

    @Test
    void finiteWaitAcceptsWhenSpaceOpensWithinTimeoutAndRejectsAfterTimeout() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release1 = new CountDownLatch(1);
        CountDownLatch release2 = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(120L);
            ThreadPool pool = track(ThreadPool.fixed("RH-FINITE", 1, 1));

            // 1. Stays full past 120ms -> rejects around 120ms
            Future<?>[] sat1 = saturateFixed1x1(pool, release1);
            long start1 = System.nanoTime();
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
            long elapsed1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start1);
            assertTrue(elapsed1 >= 70L && elapsed1 < 1500L, "should wait near timeout before rejecting, actual " + elapsed1 + "ms");
            release1.countDown();
            sat1[0].get(3, TimeUnit.SECONDS);
            sat1[1].get(3, TimeUnit.SECONDS);

            // 2. Frees after 40ms (< 2000ms) -> accepts and completes
            conf.setQueueOfferTimeoutMillis(2000L);
            Future<?>[] sat2 = saturateFixed1x1(pool, release2);
            Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                release2.countDown();
            });
            releaser.start();

            CompletableFuture<String> accepted = pool.runAsync(() -> "admitted");
            assertEquals("admitted", accepted.get(3, TimeUnit.SECONDS));
            releaser.join(3000);
            sat2[0].get(3, TimeUnit.SECONDS);
            sat2[1].get(3, TimeUnit.SECONDS);
        } finally {
            release1.countDown();
            release2.countDown();
        }
    }

    // ===== §2.2: Custom RejectHandler null / false / true / exception =====

    @Test
    void customRejectHandlerDefaultNullAndReturnFalseRejectWithException() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(0L);
            ThreadPool pool = track(ThreadPool.fixed("RH-NULL-FALSE", 1, 1));
            assertNull(pool.getRejectHandler());
            Future<?>[] sat = saturateFixed1x1(pool, release);

            assertThrows(RejectedExecutionException.class, () -> pool.submit(() -> "x"));

            AtomicInteger calls = new AtomicInteger();
            pool.setRejectHandler((p, r) -> {
                assertSame(pool, p);
                calls.incrementAndGet();
                return false;
            });
            assertThrows(RejectedExecutionException.class, () -> pool.runAsync(() -> "y"));
            assertEquals(1, calls.get());

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void customRejectHandlerReturnTrueCompletesOriginalFuturesAtMostOnceAndPreservesSingleAndTrace() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService fallbackExec = Executors.newSingleThreadExecutor();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(0L);
            ThreadPool pool = track(ThreadPool.fixed("RH-TRUE", 1, 1));
            Future<?>[] sat = saturateFixed1x1(pool, release);

            AtomicInteger execCount = new AtomicInteger();
            // Handler invokes r.run() twice on fallback executor to prove at-most-once execution guard
            pool.setRejectHandler((p, r) -> {
                fallbackExec.execute(() -> {
                    r.run();
                    r.run();
                });
                return true;
            });

            // 1. submit() Future completes with value
            Future<String> f1 = pool.submit(() -> {
                execCount.incrementAndGet();
                return "from-fallback";
            });
            assertEquals("from-fallback", f1.get(3, TimeUnit.SECONDS));
            assertEquals(1, execCount.get(), "ExternalRejectedTask must execute at most once even if handler runs r twice");

            // 2. runAsync() CompletableFuture completes with value AND exception propagates properly
            CompletableFuture<Integer> cfOk = pool.runAsync(() -> 42);
            assertEquals(42, cfOk.get(3, TimeUnit.SECONDS).intValue());

            CompletableFuture<Integer> cfErr = pool.runAsync(() -> {
                throw new IllegalStateException("fallback-boom");
            });
            ExecutionException err = assertThrows(ExecutionException.class, () -> cfErr.get(3, TimeUnit.SECONDS));
            assertTrue(err.getCause() instanceof IllegalStateException);
            assertEquals("fallback-boom", err.getCause().getMessage());

            // 3. SINGLE + THREAD_TRACE preserved and rolled back cleanly without polluting activeWorkerCount
            String singleId = "rh-single-" + UUID.randomUUID();
            String traceId = "rh-trace-" + UUID.randomUUID();
            AtomicReference<String> seenTrace = new AtomicReference<>();
            AtomicBoolean seenSingleLock = new AtomicBoolean();
            int activeBefore = pool.activeWorkerCount();

            ThreadPool.startTrace(traceId);
            CompletableFuture<String> cfTrace;
            try {
                cfTrace = pool.runAsync(() -> {
                    seenTrace.set(ThreadPool.traceId());
                    seenSingleLock.set(ThreadPool.runningSingleTasks.contains(singleId));
                    return "traced";
                }, singleId, RunFlag.SINGLE.flags(RunFlag.THREAD_TRACE));
            } finally {
                ThreadPool.endTrace();
            }
            assertEquals("traced", cfTrace.get(3, TimeUnit.SECONDS));
            assertEquals(traceId, seenTrace.get());
            assertTrue(seenSingleLock.get(), "SINGLE lock must be held during rejected handler execution");
            assertFalse(ThreadPool.runningSingleTasks.contains(singleId), "SINGLE lock must be released in finally");
            assertEquals(activeBefore, pool.activeWorkerCount(), "external reject handler must not mutate pool worker stats");

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
            assertEquals(0, pool.activeWorkerCount());
            assertEquals(1, ((ThreadPool.ThreadQueue) pool.getQueue()).availableSlots.availablePermits());
        } finally {
            release.countDown();
            fallbackExec.shutdownNow();
        }
    }

    @Test
    void customRejectHandlerExceptionPropagatesCleanlyWithoutLeakingSlots() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(0L);
            ThreadPool pool = track(ThreadPool.fixed("RH-THROW", 1, 1));
            Future<?>[] sat = saturateFixed1x1(pool, release);

            pool.setRejectHandler((p, r) -> {
                throw new IllegalArgumentException("handler-error");
            });

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> pool.execute(() -> {
            }));
            assertEquals("handler-error", ex.getMessage());

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
            assertEquals(1, ((ThreadPool.ThreadQueue) pool.getQueue()).availableSlots.availablePermits());
        } finally {
            release.countDown();
        }
    }

    @Test
    void customRejectHandlerReentrantSubmitToSamePoolMustNotRecurse() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(0L);
            ThreadPool pool = track(ThreadPool.fixed("RH-REENT", 1, 1));
            Future<?>[] sat = saturateFixed1x1(pool, release);

            AtomicInteger depth = new AtomicInteger();
            AtomicReference<Throwable> reentrantErr = new AtomicReference<>();
            pool.setRejectHandler((p, r) -> {
                depth.incrementAndGet();
                try {
                    p.execute(() -> {
                    });
                } catch (Throwable t) {
                    reentrantErr.set(t);
                }
                r.run();
                return true;
            });

            AtomicBoolean outerRan = new AtomicBoolean();
            pool.execute(() -> outerRan.set(true));
            assertTrue(outerRan.get());
            assertEquals(1, depth.get(), "reentrant submit inside rejectHandler must NOT recursively invoke rejectHandler");
            assertTrue(reentrantErr.get() instanceof RejectedExecutionException);

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    // ===== §2.2 Bypass Guarantees: Shutdown, Interrupt, Worker, EventLoop, WheelTimer, try*, SERIAL =====

    @Test
    void customRejectHandlerMustNotRunOnShutdownOrInterruptDuringWait() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            ThreadPool pool = track(ThreadPool.fixed("RH-SHUT", 1, 1));
            AtomicInteger handlerCalls = new AtomicInteger();
            pool.setRejectHandler((p, r) -> {
                handlerCalls.incrementAndGet();
                r.run();
                return true;
            });
            Future<?>[] sat = saturateFixed1x1(pool, release);

            CountDownLatch callerWaiting = new CountDownLatch(1);
            AtomicReference<Throwable> waitErr = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                callerWaiting.countDown();
                try {
                    pool.execute(() -> {
                    });
                } catch (Throwable t) {
                    waitErr.set(t);
                }
            });
            caller.start();
            assertTrue(callerWaiting.await(3, TimeUnit.SECONDS));
            Thread.sleep(80L);

            pool.shutdown();
            caller.join(3000);
            assertFalse(caller.isAlive());
            assertTrue(waitErr.get() instanceof RejectedExecutionException);
            assertEquals(0, handlerCalls.get(), "shutdown during wait must NOT invoke custom RejectHandler");

            // Post-shutdown submit must also bypass RejectHandler
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
            assertEquals(0, handlerCalls.get(), "post-shutdown submit must NOT invoke custom RejectHandler");

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void customRejectHandlerMustNotRunForWorkersEventLoopWheelTimerTryOrSerial() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            conf.setSerialQueueCapacity(1);
            conf.setSerialQueueHardLimit(1);

            ThreadPool pool = track(ThreadPool.fixed("RH-BYPASS", 1, 1));
            ThreadPool otherPool = track(ThreadPool.fixed("RH-OTHER", 1, 4));
            WheelTimer timer = track(new WheelTimer(pool));

            AtomicInteger handlerCalls = new AtomicInteger();
            pool.setRejectHandler((p, r) -> {
                handlerCalls.incrementAndGet();
                r.run();
                return true;
            });

            Future<?>[] sat = saturateFixed1x1(pool, release);

            // 1. Cross-pool PoolWorkerThread -> fast reject, no handler
            CompletableFuture<Throwable> crossWorker = otherPool.runAsync(() -> {
                try {
                    pool.execute(() -> {
                    });
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            assertTrue(crossWorker.get(2, TimeUnit.SECONDS) instanceof RejectedExecutionException);

            // 2. Netty EventLoop -> fast reject, no handler
            EventLoop el = group.next();
            CompletableFuture<Throwable> elRes = new CompletableFuture<>();
            el.execute(() -> {
                try {
                    pool.execute(() -> {
                    });
                    elRes.complete(null);
                } catch (Throwable t) {
                    elRes.complete(t);
                }
            });
            assertTrue(elRes.get(2, TimeUnit.SECONDS) instanceof RejectedExecutionException);

            // 3. WheelTimer -> fast reject (after bounded timer retries), no handler
            ScheduledFuture<?> sf = timer.schedule(() -> {
            }, 10, TimeUnit.MILLISECONDS);
            ExecutionException timerErr = assertThrows(ExecutionException.class, () -> sf.get(2, TimeUnit.SECONDS));
            assertTrue(timerErr.getCause() instanceof RejectedExecutionException);

            // 4. tryExecute / tryRunAsync -> fast reject, no handler
            assertFalse(pool.tryExecute(() -> {
            }));
            assertTrue(pool.tryRunAsync(() -> {
            }).isCompletedExceptionally());

            // 5. SERIAL task -> bypasses custom RejectHandler even on capacity exhaustion
            String serialId = "rh-serial-" + UUID.randomUUID();
            assertThrows(RejectedExecutionException.class, () -> pool.runSerialAsync(() -> "s1", serialId));

            assertEquals(0, handlerCalls.get(),
                    "custom RejectHandler must NEVER run for workers, EventLoop, WheelTimer, try*, or SERIAL");

            release.countDown();
            sat[0].get(3, TimeUnit.SECONDS);
            sat[1].get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private void waitUntil(Condition condition, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!condition.ok() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.ok());
    }

    private interface Condition {
        boolean ok();
    }
}
