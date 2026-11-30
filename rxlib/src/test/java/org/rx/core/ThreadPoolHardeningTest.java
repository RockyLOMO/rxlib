package org.rx.core;

import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.exception.InvalidException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ThreadPoolHardeningTest {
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

    // ========== TP-01: Same-pool worker reentrant submit must not deadlock ==========

    @Test
    void tp01SamePoolWorkerReentrantSubmitMustFailFastNotDeadlock() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch queueFilled = new CountDownLatch(1);
        AtomicReference<Throwable> innerError = new AtomicReference<>();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            ThreadPool pool = track(ThreadPool.fixed("TP01-FIXED", 1, 1));

            Future<?> outer = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    assertTrue(queueFilled.await(5, TimeUnit.SECONDS));
                    pool.execute(() -> {
                    });
                } catch (Throwable t) {
                    innerError.set(t);
                }
            });
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));

            // Fill the single queue slot
            Future<?> queued = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);
            queueFilled.countDown();

            outer.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            assertTrue(innerError.get() instanceof RejectedExecutionException,
                    "reentrant submit on saturated fixed pool should throw RejectedExecutionException, actual: " + innerError.get());
            assertTrue(((ThreadPool.ThreadQueue) pool.getQueue()).offerReentrantBypassCount.sum() >= 1L);
        }
    }

    @Test
    void tp01SamePoolWorkerReentrantSubmitInElasticPoolMustFailFastWithoutNonCoreBypass() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch queueFilled = new CountDownLatch(1);
        AtomicReference<Throwable> innerError = new AtomicReference<>();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            conf.setMaxPoolSize(4);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);
            ThreadPool pool = track(new ThreadPool(1, 1, null, "TP01-ELASTIC"));

            Future<?> outer = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    assertTrue(queueFilled.await(5, TimeUnit.SECONDS));
                    pool.submit(() -> "never");
                } catch (Throwable t) {
                    innerError.set(t);
                }
            });
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));

            Future<?> queued = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);
            queueFilled.countDown();

            outer.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            assertTrue(innerError.get() instanceof RejectedExecutionException,
                    "worker submit on saturated elastic pool must fail fast without unauthorized non-core bypass, actual: " + innerError.get());
            assertEquals(1, pool.getMaximumPoolSize(), "JDK maximumPoolSize must stay synced with Watchman coreTarget");
            assertEquals(1, pool.getLargestPoolSize(), "must not spawn unauthorized non-core worker");
        } finally {
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(false);
        }
    }

    // ========== TP-02 / TP-04 / TP-09: SERIAL order, cancel/complete isolation, capacity & RunFlag ==========

    @Test
    void tp02CancelQueuedMiddleTaskMustNotStartSuccessorWhileHeadRunning() throws Exception {
        ThreadPool pool = track(ThreadPool.fixed("TP02-CANCEL", 4, 32));
        String taskId = "tp02-cancel-" + UUID.randomUUID();
        CountDownLatch aStarted = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicBoolean aFinished = new AtomicBoolean();
        AtomicBoolean bRan = new AtomicBoolean();
        AtomicBoolean cSawAFinished = new AtomicBoolean();

        CompletableFuture<String> a = pool.runSerialAsync(() -> {
            aStarted.countDown();
            assertTrue(releaseA.await(5, TimeUnit.SECONDS));
            aFinished.set(true);
            return "A-RESULT";
        }, taskId);
        assertTrue(aStarted.await(3, TimeUnit.SECONDS));

        CompletableFuture<String> b = pool.runSerialAsync(() -> {
            bRan.set(true);
            return "B-RESULT";
        }, taskId);

        CompletableFuture<String> c = pool.runSerialAsync(() -> {
            cSawAFinished.set(aFinished.get());
            return "C-RESULT";
        }, taskId);

        assertTrue(b.cancel(true));
        // Even after B is cancelled, C must NOT run while A is still executing
        Thread.sleep(100);
        assertFalse(c.isDone(), "C must wait until A truly finishes");

        releaseA.countDown();
        assertEquals("A-RESULT", a.get(3, TimeUnit.SECONDS));
        assertThrows(CancellationException.class, () -> b.get(3, TimeUnit.SECONDS));
        assertEquals("C-RESULT", c.get(3, TimeUnit.SECONDS));
        assertFalse(bRan.get(), "cancelled middle task B must not execute");
        assertTrue(cSawAFinished.get(), "C must execute strictly after A finished");
        waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(taskId), 3000);
    }

    @Test
    void tp02ExternalCompleteOfRunningFutureMustNotBreakSerialMutualExclusion() throws Exception {
        ThreadPool pool = track(ThreadPool.fixed("TP02-COMPLETE", 4, 32));
        String taskId = "tp02-complete-" + UUID.randomUUID();
        CountDownLatch aStarted = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicBoolean aFinished = new AtomicBoolean();
        AtomicBoolean bSawAFinished = new AtomicBoolean();

        CompletableFuture<String> a = pool.runSerialAsync(() -> {
            aStarted.countDown();
            assertTrue(releaseA.await(5, TimeUnit.SECONDS));
            aFinished.set(true);
            return "A-REAL";
        }, taskId);
        assertTrue(aStarted.await(3, TimeUnit.SECONDS));

        CompletableFuture<String> b = pool.runSerialAsync(() -> {
            bSawAFinished.set(aFinished.get());
            return "B-REAL";
        }, taskId);

        // External caller prematurely completes A's future
        assertTrue(a.complete("FORCED"));
        Thread.sleep(100);
        assertFalse(b.isDone(), "external complete of A future must not start B before A body exits");

        releaseA.countDown();
        assertEquals("B-REAL", b.get(3, TimeUnit.SECONDS));
        assertTrue(bSawAFinished.get(), "B must run only after A's actual body finishes");
        waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(taskId), 3000);
    }

    @Test
    void tp09SerialSubtasksMustHonorSingleAndTrace() throws Exception {
        ThreadPool pool = track(ThreadPool.fixed("TP09-FLAGS", 2, 16));
        String taskId = "tp09-flags-" + UUID.randomUUID();
        String singleId = "tp09-single-" + UUID.randomUUID();
        CountDownLatch aStarted = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicReference<String> bTrace = new AtomicReference<>();
        AtomicBoolean bAcquiredSingle = new AtomicBoolean();

        String expectedTrace = ThreadPool.startTrace("tp09-trace-" + UUID.randomUUID());
        try {
            CompletableFuture<String> a = pool.runSerialAsync(() -> {
                aStarted.countDown();
                assertTrue(releaseA.await(5, TimeUnit.SECONDS));
                return "VAL-A";
            }, taskId, RunFlag.SERIAL.flags(RunFlag.THREAD_TRACE));
            assertTrue(aStarted.await(3, TimeUnit.SECONDS));

            // Second task in serial chain carries SINGLE + THREAD_TRACE
            CompletableFuture<String> b = pool.runSerialAsync(() -> {
                bTrace.set(ThreadPool.traceId());
                bAcquiredSingle.set(ThreadPool.runningSingleTasks.contains(taskId));
                return "VAL-B";
            }, taskId, RunFlag.SERIAL.flags(RunFlag.SINGLE, RunFlag.THREAD_TRACE));

            releaseA.countDown();
            assertEquals("VAL-A", a.get(3, TimeUnit.SECONDS));
            assertEquals("VAL-B", b.get(3, TimeUnit.SECONDS));
            assertEquals(expectedTrace, bTrace.get());
            assertTrue(bAcquiredSingle.get(), "subsequent SERIAL task must run through beforeExecute and acquire SINGLE lock");
            waitUntil(() -> !ThreadPool.runningSingleTasks.contains(taskId)
                    && !ThreadPool.runningSingleTasks.contains(singleId)
                    && !ThreadPool.taskSerialMap.containsKey(taskId), 3000);
        } finally {
            ThreadPool.clearTrace();
        }
    }

    @Test
    void tp02SerialChainOnSaturatedFixedPoolShouldCompleteViaBoundedContinuationRetryWithoutDeadlock() throws Exception {
        CountDownLatch aStarted = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        String taskId = "tp02-retry-" + UUID.randomUUID();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            ThreadPool pool = track(ThreadPool.fixed("TP02-RETRY", 1, 1));

            CompletableFuture<Integer> a = pool.runSerialAsync(() -> {
                aStarted.countDown();
                assertTrue(releaseA.await(5, TimeUnit.SECONDS));
                order.add(1);
                return 1;
            }, taskId);
            assertTrue(aStarted.await(3, TimeUnit.SECONDS));

            // Occupy the only queue slot with an unrelated task
            Future<?> blocker = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);

            CompletableFuture<Integer> b = pool.runSerialAsync(() -> {
                order.add(2);
                return 2;
            }, taskId);
            CompletableFuture<Integer> c = pool.runSerialAsync(() -> {
                order.add(3);
                return 3;
            }, taskId);

            releaseA.countDown();
            assertEquals(1, a.get(5, TimeUnit.SECONDS).intValue());
            assertEquals(2, b.get(5, TimeUnit.SECONDS).intValue());
            assertEquals(3, c.get(5, TimeUnit.SECONDS).intValue());
            blocker.get(5, TimeUnit.SECONDS);
            assertEquals(java.util.Arrays.asList(1, 2, 3), order);
            waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(taskId) && pool.activeWorkerCount() == 0, 3000);
        }
    }

    @Test
    void tp04SerialCapacityUnderHighConcurrencyNeverExceedsLimitAndCleansUp() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        String taskId = "tp04-conc-" + UUID.randomUUID();
        int maxCap = 4;
        AtomicInteger concurrentRunning = new AtomicInteger();
        AtomicInteger maxConcurrentRunning = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService submitters = Executors.newFixedThreadPool(4);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setSerialQueueCapacity(maxCap);
            conf.setSerialQueueHardLimit(maxCap);
            ThreadPool pool = track(ThreadPool.fixed("TP04-CONC", 4, 64));

            List<CompletableFuture<Integer>> accepted = Collections.synchronizedList(new ArrayList<>());
            List<Future<?>> submitFutures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                submitFutures.add(submitters.submit(() -> {
                    for (int i = 0; i < 40; i++) {
                        try {
                            CompletableFuture<Integer> f = pool.runSerialAsync(() -> {
                                int cur = concurrentRunning.incrementAndGet();
                                maxConcurrentRunning.accumulateAndGet(cur, Math::max);
                                try {
                                    Thread.sleep(2);
                                    return completed.incrementAndGet();
                                } finally {
                                    concurrentRunning.decrementAndGet();
                                }
                            }, taskId);
                            accepted.add(f);
                        } catch (RejectedExecutionException e) {
                            rejected.incrementAndGet();
                        }
                    }
                }));
            }
            for (Future<?> sf : submitFutures) {
                sf.get(15, TimeUnit.SECONDS);
            }
            for (CompletableFuture<Integer> f : accepted) {
                f.get(15, TimeUnit.SECONDS);
            }
            assertEquals(1, maxConcurrentRunning.get(), "serial tasks must never overlap");
            assertEquals(accepted.size(), completed.get());
            assertTrue(rejected.get() > 0, "high burst should trigger capacity rejection");
            waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(taskId), 3000);
        } finally {
            submitters.shutdownNow();
        }
    }

    // ========== TP-03: WheelTimer & Netty EventLoop non-blocking submit ==========

    @Test
    void tp03WheelTimerMustNotBlockWhenTargetPoolIsFullAndPeriodicRecovers() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch blockWorker = new CountDownLatch(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch periodicRan = new CountDownLatch(2);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            ThreadPool pool = track(ThreadPool.fixed("TP03-FULL", 1, 1));
            WheelTimer timer = track(new WheelTimer(pool));

            // Saturate worker + single queue slot
            Future<?> running = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    blockWorker.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
            Future<?> queued = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);

            // Schedule a periodic task while pool is saturated: must not kill periodic task
            ScheduledFuture<?> periodic = timer.scheduleAtFixedRate(periodicRan::countDown, 10, 40, TimeUnit.MILLISECONDS);
            // Also schedule a one-shot task that will be rejected fast without hanging the timer thread
            ScheduledFuture<?> oneShot = timer.schedule(() -> {
            }, 15, TimeUnit.MILLISECONDS);

            ExecutionException err = assertThrows(ExecutionException.class, () -> oneShot.get(2, TimeUnit.SECONDS));
            assertTrue(err.getCause() instanceof RejectedExecutionException);
            assertTrue(timer.rejectedCount.sum() >= 1L);
            assertFalse(periodic.isDone(), "periodic task must survive transient pool saturation");

            // Release pool saturation -> periodic task must recover and execute
            blockWorker.countDown();
            running.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            assertTrue(periodicRan.await(3, TimeUnit.SECONDS), "periodic task should resume after pool recovers");
            periodic.cancel(true);
        }
    }

    @Test
    void tp03NettyEventLoopSubmitMustBypassFiniteWaitAndRejectHandler() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        CountDownLatch blockWorker = new CountDownLatch(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicBoolean ranOnEventLoop = new AtomicBoolean();
        AtomicInteger handlerCalled = new AtomicInteger();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            ThreadPool pool = track(ThreadPool.fixed("TP03-EL", 1, 1));
            pool.setRejectHandler((p, r) -> {
                handlerCalled.incrementAndGet();
                r.run();
                return true;
            });
            Future<?> running = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    blockWorker.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
            Future<?> queued = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);

            EventLoop eventLoop = group.next();

            // EventLoop must reject immediately without waiting 5s timeout or invoking custom RejectHandler
            long startNanos = System.nanoTime();
            CompletableFuture<Throwable> res = new CompletableFuture<>();
            eventLoop.execute(() -> {
                try {
                    pool.execute(() -> ranOnEventLoop.set(true));
                    res.complete(null);
                } catch (Throwable t) {
                    res.complete(t);
                }
            });
            assertTrue(res.get(2, TimeUnit.SECONDS) instanceof RejectedExecutionException);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos) < 1000L,
                    "EventLoop submit must reject immediately without waiting finite timeout");
            assertFalse(ranOnEventLoop.get(), "EventLoop must never inline rejected task");
            assertEquals(0, handlerCalled.get(), "custom RejectHandler must never be invoked for EventLoop caller");
            assertTrue(((ThreadPool.ThreadQueue) pool.getQueue()).offerNonBlockingBypassCount.sum() >= 1L);

            // Explicit tryExecute / tryRunAsync on regular thread
            assertFalse(pool.tryExecute(() -> {
            }));
            CompletableFuture<Void> failed = pool.tryRunAsync(() -> {
            });
            assertTrue(failed.isCompletedExceptionally());
            assertEquals(0, handlerCalled.get(), "custom RejectHandler must never be invoked for try* calls");

            blockWorker.countDown();
            running.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
        } finally {
            blockWorker.countDown();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    // ========== Dual-Pool Ownership: Single Global Pool & Shutdown Guard ==========

    @Test
    void tp05SharedGlobalPoolShouldIgnoreExternalShutdown() throws Exception {
        ThreadPool global = Tasks.pool();
        global.shutdown();
        assertFalse(global.isShutdown(), "shared Global pool must ignore accidental shutdown()");
        assertTrue(global.shutdownNow().isEmpty(), "shared Global pool must ignore accidental shutdownNow()");
        assertFalse(global.isShutdown());
        assertEquals("alive", Tasks.runAsync(() -> "alive").get(3, TimeUnit.SECONDS));
    }

    // ========== TP-06: ThreadQueue inherited APIs & purge() slot/counter invariants ==========

    @Test
    void tp06ThreadQueueInheritedApisAndPurgeKeepCounterAndSlotsConsistent() throws Exception {
        ThreadPool pool = track(ThreadPool.fixed("TP06-QUEUE", 1, 4));
        ThreadPool.ThreadQueue queue = (ThreadPool.ThreadQueue) pool.getQueue();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        Future<?> active = pool.submit(() -> {
            workerStarted.countDown();
            try {
                releaseWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(workerStarted.await(3, TimeUnit.SECONDS));

        Future<?> c1 = pool.submit(() -> {
        });
        Future<?> c2 = pool.submit(() -> {
        });
        assertEquals(2, queue.size());
        assertEquals(2, queue.availableSlots.availablePermits());

        // Cancel both and call pool.purge() which uses queue.iterator().remove()
        assertTrue(c1.cancel(false));
        assertTrue(c2.cancel(false));
        pool.purge();

        assertEquals(0, queue.size(), "purge() must decrement counter via iterator.remove()");
        assertEquals(4, queue.availableSlots.availablePermits(), "purge() must release slots via iterator.remove()");

        // Verify direct add / offer(timeout) / iterator.remove invariants
        Runnable r1 = () -> {
        };
        assertTrue(queue.add(r1));
        assertEquals(1, queue.size());
        assertEquals(3, queue.availableSlots.availablePermits());

        Iterator<Runnable> it = queue.iterator();
        assertTrue(it.hasNext());
        assertEquals(r1, it.next());
        it.remove();
        assertEquals(0, queue.size());
        assertEquals(4, queue.availableSlots.availablePermits());

        // Direct transfer / tryTransfer must be rejected explicitly
        assertThrows(UnsupportedOperationException.class, () -> queue.transfer(() -> {
        }));
        assertThrows(UnsupportedOperationException.class, () -> queue.tryTransfer(() -> {
        }));
        assertThrows(UnsupportedOperationException.class, () -> queue.tryTransfer(() -> {
        }, 10, TimeUnit.MILLISECONDS));

        releaseWorker.countDown();
        active.get(3, TimeUnit.SECONDS);
    }

    // ========== TP-07: SINGLE validation & beforeExecute failure rollback ==========

    @Test
    void tp07SingleFlagWithoutTaskIdShouldFailFastAtSubmission() {
        ThreadPool pool = track(ThreadPool.fixed("TP07-SINGLE", 1, 4));
        assertThrows(InvalidException.class, () -> pool.runAsync(() -> {
        }, null, RunFlag.SINGLE.flags()));
        assertThrows(InvalidException.class, () -> pool.run(() -> {
        }, null, RunFlag.SINGLE.flags()));
    }

    @Test
    void tp07BeforeExecuteExceptionShouldRollbackLocksAndCompleteFutures() throws Exception {
        String singleId = "tp07-rollback-" + UUID.randomUUID();
        String serialId = "tp07-serial-" + UUID.randomUUID();
        AtomicBoolean failNext = new AtomicBoolean(true);
        ThreadPool pool = track(new ThreadPool(1, 8, null, "TP07-FAIL") {
            @Override
            void afterBeforeExecuteSetup(Thread t, Runnable r, Task<?> task) {
                if (failNext.compareAndSet(true, false)) {
                    throw new IllegalStateException("injected beforeExecute failure");
                }
            }
        });
        // 1. AsyncTaskRunnable: beforeExecute acquires SINGLE + trace, then fails
        CompletableFuture<String> asyncFail = pool.runAsync(() -> "should-not-run",
                singleId, RunFlag.SINGLE.flags(RunFlag.THREAD_TRACE));
        ExecutionException asyncErr = assertThrows(ExecutionException.class, () -> asyncFail.get(3, TimeUnit.SECONDS));
        assertTrue(asyncErr.getCause() instanceof IllegalStateException);
        assertFalse(ThreadPool.runningSingleTasks.contains(singleId),
                "SINGLE lock must be rolled back when beforeExecute fails");

        // 2. FutureTaskAdapter: also fails cleanly instead of hanging forever
        failNext.set(true);
        Future<String> futureFail = pool.run(() -> "should-not-run",
                singleId, RunFlag.SINGLE.flags(RunFlag.THREAD_TRACE));
        ExecutionException futureErr = assertThrows(ExecutionException.class, () -> futureFail.get(3, TimeUnit.SECONDS));
        assertTrue(futureErr.getCause() instanceof IllegalStateException);
        assertFalse(ThreadPool.runningSingleTasks.contains(singleId));

        // 3. SerialRunnable: first fails inside beforeExecute, chain MUST advance to second
        failNext.set(true);
        CompletableFuture<String> s1 = pool.runSerialAsync(() -> "s1-never",
                serialId, RunFlag.SERIAL.flags(RunFlag.SINGLE, RunFlag.THREAD_TRACE));
        CompletableFuture<String> s2 = pool.runSerialAsync(() -> "s2-ok", serialId);
        ExecutionException s1Err = assertThrows(ExecutionException.class, () -> s1.get(3, TimeUnit.SECONDS));
        assertTrue(s1Err.getCause() instanceof IllegalStateException);
        assertEquals("s2-ok", s2.get(3, TimeUnit.SECONDS));
        assertFalse(ThreadPool.runningSingleTasks.contains(serialId));
        waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(serialId), 3000);
    }

    // ========== TP-08: RejectHandler must not execute on interrupt or shutdown ==========

    @Test
    void tp08RejectHandlerMustNotRunTaskWhenInterruptedOrShutdownDuringWait() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicBoolean taskExecuted = new AtomicBoolean();
        AtomicInteger handlerInvoked = new AtomicInteger();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferTimeoutMillis(5000L);
            ThreadPool pool = track(ThreadPool.fixed("TP08-INT", 1, 1));
            pool.setRejectHandler((p, r) -> {
                handlerInvoked.incrementAndGet();
                r.run();
                return true;
            });
            ThreadPool.ThreadQueue queue = (ThreadPool.ThreadQueue) pool.getQueue();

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
            waitUntil(() -> queue.size() == 1, 3000);

            CountDownLatch callerWaiting = new CountDownLatch(1);
            AtomicBoolean interruptedFlagPreserved = new AtomicBoolean();
            AtomicReference<Throwable> callerException = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                callerWaiting.countDown();
                try {
                    pool.execute(() -> taskExecuted.set(true));
                } catch (Throwable t) {
                    callerException.set(t);
                    interruptedFlagPreserved.set(Thread.currentThread().isInterrupted());
                }
            }, "tp08-caller");
            caller.start();
            assertTrue(callerWaiting.await(3, TimeUnit.SECONDS));
            Thread.sleep(80);
            caller.interrupt();
            caller.join(3000);

            assertFalse(caller.isAlive());
            assertFalse(taskExecuted.get(), "interrupted caller must NOT run task inline");
            assertEquals(0, handlerInvoked.get(), "custom RejectHandler must NOT run when caller was interrupted");
            assertTrue(callerException.get() instanceof RejectedExecutionException);
            assertTrue(interruptedFlagPreserved.get(), "interrupt status must be preserved");
            assertEquals(1L, queue.offerRejectedCount.sum(), "offerRejectedCount should increment exactly once");

            releaseWorker.countDown();
            running.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            assertEquals(1, queue.availableSlots.availablePermits(), "no slot permit leaked");
        }
    }

    // ========== TP-10 ==========

    @Test
    void tp10ResourceWatchmanConcurrentControlCyclesStayWithinBounds() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("TP10-WATCH", 2, 1, 4, 2, 6, 32, 0, null));
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                futures.add(exec.submit(() -> {
                    for (int i = 0; i < 40; i++) {
                        ResourceWatchman.INSTANCE.signal(pool);
                        ResourceWatchman.INSTANCE.runControlCycle();
                        int core = pool.getCorePoolSize();
                        assertTrue(core >= pool.minIdleSize() && core <= pool.maxPoolSize(),
                                "core out of bounds: " + core);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            exec.shutdownNow();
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
