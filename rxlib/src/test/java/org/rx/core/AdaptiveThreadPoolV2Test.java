package org.rx.core;

import io.netty.channel.EventLoop;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.rx.net.Sockets;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RemotingException;
import org.rx.net.rpc.RpcClientConfig;
import org.rx.net.rpc.RpcServerConfig;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;

import java.util.ArrayList;
import java.util.Collections;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AdaptiveThreadPoolV2Test {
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

    @BeforeAll
    static void warmUpFrameworkClasses() throws Exception {
        // Warm up one-time JVM class init (TraceHandler / Sys / H2) so cold startup isn't charged to latency assertions.
        Tasks.pool().runAsync(() -> "warmup").get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() {
        CpuWatchman.INSTANCE.resetMetricsProviderForTest(null);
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

    // 1. 1 Worker / Queue not full: parent waits synchronously for child -> immediate compensation (even at 100% CPU & long sampling)

    @Test
    void managedBlockingAdvancesChildWhenQueueNotFullAndCpuSaturated() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(5000L);
            conf.setIdleSamplingMillis(60000L);
            conf.setManagedBlocking(true);
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            ThreadPool pool = track(ThreadPool.adaptive("V2-STARVE", 1, 1, 1, 3, 4, 16, 0, null));
            long startNanos = System.nanoTime();
            CompletableFuture<String> parent = pool.runAsync(() -> {
                CompletableFuture<String> child = pool.runAsync(() -> "child-done");
                return child.get(3, TimeUnit.SECONDS);
            });

            assertEquals("child-done", parent.get(3, TimeUnit.SECONDS));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMillis < 500L, "must advance immediately without waiting for 5s/60s sampling, took " + elapsedMillis + "ms");
            assertTrue(pool.compensationGrowthCount.sum() >= 1L);
            assertEquals(0, pool.dependencyBlockedCount());
        }
    }

    // 2. Worker blocks BEFORE task arrives; external/EventLoop submits task later -> triggers compensation without blind spawn

    @Test
    void managedBlockingDoesNotSpawnWhenQueueEmptyAndAdvancesWhenTaskArrivesLater() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        CountDownLatch workerBlocking = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setManagedBlocking(true);
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            ThreadPool pool = track(ThreadPool.adaptive("V2-DEFERRED", 1, 1, 1, 2, 3, 16, 0, null));
            ResetEventWait signal = new ResetEventWait(false, pool);

            CompletableFuture<Boolean> waiter = pool.runAsync(() -> {
                workerBlocking.countDown();
                return signal.waitOne(5000L);
            });
            assertTrue(workerBlocking.await(3, TimeUnit.SECONDS));
            waitUntil(() -> pool.dependencyBlockedCount() == 1, 2000);

            // Queue is empty -> compensation must NOT blindly spawn extra threads
            CpuWatchman.INSTANCE.runControlCycle();
            assertEquals(0, pool.compensationTarget(), "must not spawn compensation thread while queue is empty");
            assertEquals(1, pool.getCorePoolSize());

            // Now Netty EventLoop submits the task that signals the waiting worker
            EventLoop eventLoop = group.next();
            eventLoop.execute(() -> pool.execute(signal::set));

            assertTrue(waiter.get(3, TimeUnit.SECONDS));
            waitUntil(() -> pool.dependencyBlockedCount() == 0, 2000);
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    // 3. Multi-level recursive dependency & hard-cap bounded timeout

    @Test
    void multiLevelDependencyAdvancesWithinBudgetAndFailsBoundedAtHardCap() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setManagedBlocking(true);
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            // 1 normal + 2 compensation = 3 max threads -> depth 3 (A -> B -> C) succeeds
            ThreadPool pool = track(ThreadPool.adaptive("V2-DEPTH", 1, 1, 1, 2, 3, 16, 0, null));
            CompletableFuture<Integer> depth3 = pool.runAsync(() -> {
                CompletableFuture<Integer> b = pool.runAsync(() -> {
                    CompletableFuture<Integer> c = pool.runAsync(() -> 42);
                    return c.get(3, TimeUnit.SECONDS);
                });
                return b.get(3, TimeUnit.SECONDS);
            });
            assertEquals(42, depth3.get(5, TimeUnit.SECONDS).intValue());
            assertTrue(pool.getLargestPoolSize() <= 3);

            // Hard cap = 2 (1 normal + 1 compensation) -> depth 3 must hit timeout cleanly, never exceeding cap 2
            ThreadPool capped = track(ThreadPool.adaptive("V2-CAP2", 1, 1, 1, 1, 2, 16, 0, null));
            CompletableFuture<String> tooDeep = capped.runAsync(() -> {
                CompletableFuture<String> b = capped.runAsync(() -> {
                    CompletableFuture<String> c = capped.runAsync(() -> "unreachable-before-timeout");
                    return c.get(250, TimeUnit.MILLISECONDS);
                });
                return b.get(2, TimeUnit.SECONDS);
            });
            ExecutionException ex = assertThrows(ExecutionException.class, () -> tooDeep.get(4, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof ExecutionException && ex.getCause().getCause() instanceof TimeoutException
                    || ex.getCause() instanceof TimeoutException, "expected TimeoutException cause, got " + ex.getCause());
            assertTrue(capped.getLargestPoolSize() <= 2, "must never exceed hard cap 2");
        }
    }

    // 4. Cross-pool dependency propagation (Pool A waits on Pool B future while Pool B is busy at 100% CPU)

    @Test
    void crossPoolDependencyPropagatesCompensationToTargetPool() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        CountDownLatch poolBBusy = new CountDownLatch(1);
        CountDownLatch releasePoolB = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setManagedBlocking(true);
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            ThreadPool poolA = track(ThreadPool.adaptive("V2-CROSS-A", 1, 1, 1, 2, 3, 16, 0, null));
            ThreadPool poolB = track(ThreadPool.adaptive("V2-CROSS-B", 1, 1, 1, 2, 3, 16, 0, null));

            // Occupy poolB's only normal worker
            Future<?> blocker = poolB.submit(() -> {
                poolBBusy.countDown();
                try {
                    releasePoolB.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(poolBBusy.await(3, TimeUnit.SECONDS));

            // Worker on poolA submits work to poolB and waits synchronously -> poolB must compensate and finish!
            CompletableFuture<String> cross = poolA.runAsync(() -> {
                CompletableFuture<String> targetWork = poolB.runAsync(() -> "from-B");
                return targetWork.get(3, TimeUnit.SECONDS);
            });

            assertEquals("from-B", cross.get(4, TimeUnit.SECONDS));
            assertTrue(poolB.compensationGrowthCount.sum() >= 1L, "target poolB should receive cross-pool compensation");

            releasePoolB.countDown();
            blocker.get(3, TimeUnit.SECONDS);
        } finally {
            releasePoolB.countDown();
        }
    }

    // 5. Fail-fast deadlock detection: SERIAL same-ID successor wait & same-Future self-wait

    @Test
    void serialSameIdSuccessorWaitAndSelfWaitMustFailFast() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("V2-CYCLE", 2, 1, 4, 2, 6, 32, 0, null));
        String serialId = "serial-cycle-" + UUID.randomUUID();
        String otherId = "serial-other-" + UUID.randomUUID();

        // SERIAL same-ID synchronous wait must fail fast with IllegalStateException
        CompletableFuture<Void> sameIdWait = pool.runSerialAsync(() -> {
            CompletableFuture<String> successor = pool.runSerialAsync(() -> "never", serialId);
            try {
                successor.get(5, TimeUnit.SECONDS);
            } finally {
                successor.cancel(true);
            }
            return null;
        }, serialId);

        ExecutionException serialErr = assertThrows(ExecutionException.class, () -> sameIdWait.get(3, TimeUnit.SECONDS));
        assertTrue(serialErr.getCause() instanceof IllegalStateException,
                "same-id SERIAL wait must fail fast with IllegalStateException, got " + serialErr.getCause());

        // SERIAL waiting on a DIFFERENT serial taskId must succeed normally
        CompletableFuture<String> diffIdWait = pool.runSerialAsync(() -> {
            CompletableFuture<String> other = pool.runSerialAsync(() -> "other-ok", otherId);
            return other.get(3, TimeUnit.SECONDS);
        }, serialId);
        assertEquals("other-ok", diffIdWait.get(3, TimeUnit.SECONDS));

        // Same-future self-wait must fail fast
        AtomicReference<CompletableFuture<Void>> selfRef = new AtomicReference<>();
        CountDownLatch refPublished = new CountDownLatch(1);
        CompletableFuture<Void> selfWait = pool.runAsync(() -> {
            assertTrue(refPublished.await(3, TimeUnit.SECONDS));
            selfRef.get().join();
        });
        selfRef.set(selfWait);
        refPublished.countDown();
        ExecutionException selfErr = assertThrows(ExecutionException.class, () -> selfWait.get(3, TimeUnit.SECONDS));
        assertTrue(selfErr.getCause() instanceof IllegalStateException,
                "self-wait must fail fast with IllegalStateException, got " + selfErr.getCause());
    }

    // 6. Managed blocking nesting, completed future skip, interrupt, cancel, exception restoration

    @Test
    void managedBlockingNestingInterruptCancelAndDoneFutureSkipPreserveInvariants() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("V2-NEST", 1, 1, 2, 2, 4, 16, 0, null));

        // Done future must not enter managed blocking
        long beforeDoneCount = pool.managedBlockEnterCount.sum();
        CompletableFuture<String> alreadyDone = pool.runAsync(() -> "done");
        assertEquals("done", alreadyDone.get(3, TimeUnit.SECONDS));
        CompletableFuture<String> checkDone = pool.runAsync(() -> {
            assertEquals("done", alreadyDone.get());
            assertEquals("done", Tasks.await(alreadyDone));
            return "checked";
        });
        assertEquals("checked", checkDone.get(3, TimeUnit.SECONDS));
        assertEquals(beforeDoneCount, pool.managedBlockEnterCount.sum(), "already-done future must not trigger managedBlock");

        // Nested managedBlock counts only once and restores cleanly on exception & interrupt
        AtomicInteger observedDepth = new AtomicInteger();
        AtomicInteger observedDepCount = new AtomicInteger();
        CompletableFuture<Void> nested = pool.runAsync(() -> {
            int outer = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, pool);
            try {
                int inner = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, pool);
                try {
                    observedDepth.set(inner);
                    observedDepCount.set(pool.dependencyBlockedCount());
                    throw new IllegalArgumentException("boom");
                } finally {
                    ThreadPool.afterManagedBlock(inner);
                }
            } finally {
                ThreadPool.afterManagedBlock(outer);
            }
        });
        ExecutionException err = assertThrows(ExecutionException.class, () -> nested.get(3, TimeUnit.SECONDS));
        assertTrue(err.getCause() instanceof IllegalArgumentException);
        assertEquals(1, observedDepth.get(), "inner nested block should return token=1");
        assertEquals(1, observedDepCount.get(), "nested block must only count once");
        assertEquals(0, pool.dependencyBlockedCount(), "dependencyBlockedCount must restore to 0 after exception");

        // Cancel & interrupt restore counters cleanly
        CountDownLatch childBlocking = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        CompletableFuture<String> cancellableChild = pool.runAsync(() -> {
            childBlocking.countDown();
            releaseChild.await(5, TimeUnit.SECONDS);
            return "never";
        });
        assertTrue(childBlocking.await(3, TimeUnit.SECONDS));
        CompletableFuture<Void> waiterOnCancelled = pool.runAsync(() -> {
            try {
                cancellableChild.get(3, TimeUnit.SECONDS);
            } catch (CancellationException expected) {
                throw expected;
            }
        });
        waitUntil(() -> pool.dependencyBlockedCount() == 1, 2000);
        assertTrue(cancellableChild.cancel(true));
        assertThrows(CancellationException.class, () -> waiterOnCancelled.get(3, TimeUnit.SECONDS));
        waitUntil(() -> pool.dependencyBlockedCount() == 0, 2000);
        releaseChild.countDown();
    }

    // 7. Lock contention & Resource pool wait must NOT trigger runaway I/O or dependency scaling

    @Test
    void lockContentionAndResourceWaitMustNotTriggerRunawayScaling() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        metrics.processCpu = 0.10D;
        metrics.systemCpu = 0.10D;
        metrics.threadCpuSupported = false;
        Object monitor = new Object();
        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        CountDownLatch releaseMonitor = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setEffectiveCpuCores(2);
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(20L);
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            ThreadPool pool = track(ThreadPool.adaptive("V2-LOCK", 2, 1, 8, 2, 10, 32, 0, null));
            Future<?> holder = pool.submit(() -> {
                synchronized (monitor) {
                    holderEntered.countDown();
                    try {
                        releaseMonitor.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            assertTrue(holderEntered.await(3, TimeUnit.SECONDS));

            Future<?> contender = pool.submit(() -> {
                waiterStarted.countDown();
                synchronized (monitor) {
                    // blocked on monitor
                }
            });
            assertTrue(waiterStarted.await(3, TimeUnit.SECONDS));
            Future<?> queued = pool.submit(() -> {
            });

            // Wait until contender enters Thread.State.BLOCKED on monitor
            waitUntil(() -> {
                for (ThreadPool.PoolWorkerThread w : pool.workers) {
                    if (w.getState() == Thread.State.BLOCKED) {
                        return true;
                    }
                }
                return false;
            }, 3000);

            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            CpuWatchman.PoolEntry entry = CpuWatchman.INSTANCE.entryOf(pool);
            assertTrue(entry.lockContentionDetected, "monitor contention must be detected");
            assertEquals(2, pool.normalTarget(), "lock contention must block normal scaling");

            releaseMonitor.countDown();
            holder.get(3, TimeUnit.SECONDS);
            contender.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);

            // RESOURCE wait at 100% CPU must NOT trigger dependency compensation
            metrics.processCpu = 1.0D;
            metrics.systemCpu = 1.0D;
            ThreadPool resPool = track(ThreadPool.adaptive("V2-RES", 1, 1, 1, 3, 4, 16, 0, null));
            CountDownLatch inResBlock = new CountDownLatch(1);
            CountDownLatch releaseRes = new CountDownLatch(1);
            Future<?> resTask = resPool.submit(() -> {
                int token = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.RESOURCE, null);
                try {
                    inResBlock.countDown();
                    releaseRes.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    ThreadPool.afterManagedBlock(token);
                }
            });
            assertTrue(inResBlock.await(3, TimeUnit.SECONDS));
            Future<?> resQueued = resPool.submit(() -> {
            });
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertEquals(0, resPool.compensationTarget(), "RESOURCE wait must not consume dependency compensation budget");
            assertEquals(1, resPool.getCorePoolSize());

            releaseRes.countDown();
            resTask.get(3, TimeUnit.SECONDS);
            resQueued.get(3, TimeUnit.SECONDS);
        } finally {
            releaseMonitor.countDown();
        }
    }

    // 8. Low CPU I/O scaling with worker CPU ratio & fallback when MXBean unavailable + slow shrink

    @Test
    void ioBoundDynamicScalingAndSlowIdleShrinkAndInvalidMxBeanFallback() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CpuWatchmanResizeTest.StubMetrics metrics = new CpuWatchmanResizeTest.StubMetrics();
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setEffectiveCpuCores(1);
            conf.setTargetCpu(70);
            conf.setGrowthFactor(0.5D);
            conf.setMaxGrowthStep(8);
            conf.setActiveSamplingMillis(20L);
            conf.setIdleSamplingMillis(100L);
            conf.setShrinkIdleSeconds(1);
            conf.setResizeCooldownMillis(50L);
            metrics.processCpu = 0.30D;
            metrics.systemCpu = 0.30D;
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            CpuWatchman.INSTANCE.setAutoControlPausedForTest(true);

            // 8 workers, R=0.05 -> H_cpu=0.40 -> cpuGrowth=8, step=ceil(8*0.5)=4 -> grows by 4 (8 -> 12), not all 8 at once!
            ThreadPool pool = track(ThreadPool.adaptive("V2-IO", 8, 1, 20, 0, 20, 64, 0, null));
            CountDownLatch allRunning = new CountDownLatch(8);
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < 28; i++) {
                jobs.add(pool.submit(() -> {
                    allRunning.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            assertTrue(allRunning.await(3, TimeUnit.SECONDS));

            CpuWatchman.PoolEntry entry = CpuWatchman.INSTANCE.entryOf(pool);
            entry.workerCpuRatioEwma = 0.05D;
            entry.ratioConfident = true;

            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertEquals(12, pool.normalTarget(), "expected dynamic step 4 (8 -> 12) for N=8, R=5%, H_cpu=0.4");

            // Invalid MXBean sample (-1) with unknown R -> conservative +1 probe fallback
            metrics.processCpu = -1D;
            metrics.systemCpu = -1D;
            metrics.threadCpuSupported = false;
            entry.ratioConfident = false;
            entry.workerCpuRatioEwma = -1D;
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertEquals(13, pool.normalTarget(), "invalid CPU / unknown R must conservatively probe +1");

            // Release all tasks -> pool goes idle -> slow shrink lowers normalTarget step by step
            release.countDown();
            for (Future<?> f : jobs) {
                f.get(5, TimeUnit.SECONDS);
            }
            waitUntil(() -> pool.activeWorkerCount() == 0 && pool.runnableQueuedCount() == 0, 3000);
            int targetBeforeShrink = pool.normalTarget();
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle(); // starts idle clock
            metrics.advanceMillis(1200);
            CpuWatchman.INSTANCE.runControlCycle(); // shrinks by 1
            assertEquals(targetBeforeShrink - 1, pool.normalTarget(), "sustained idle must shrink normalTarget slowly by 1");
        } finally {
            release.countDown();
        }
    }

    // 9. Control reserve lane: ordinary flood cannot block PRIORITY control tasks; fairness prevents starvation

    @Test
    void controlReserveLaneAdmitsAndPrioritizesControlTasksUnderOrdinaryFlood() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferMode(ThreadPoolQueueOfferMode.TIMEOUT_REJECT);
            conf.setQueueOfferTimeoutMillis(0L);

            // capacity=8, controlReserve=2 -> ordinaryCapacity=6
            ThreadPool pool = track(ThreadPool.adaptive("V2-CTRL", 1, 1, 1, 0, 1, 8, 2, null));
            Future<?> running = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));

            // Fill all 6 ordinary slots
            List<CompletableFuture<Void>> ordinary = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final int idx = i;
                ordinary.add(pool.runAsync(() -> {
                    order.add("ord-" + idx);
                }));
            }
            // 7th ordinary task must be rejected (cannot steal control reserve!)
            assertThrows(RejectedExecutionException.class, () -> pool.runAsync(() -> {
                order.add("ord-overflow");
            }));

            // Control PRIORITY task must still be admitted into control reserve and run BEFORE queued ordinary tasks!
            CompletableFuture<Void> ctrl1 = pool.runAsync(() -> {
                order.add("ctrl-1");
            }, null, RunFlag.PRIORITY.flags());
            CompletableFuture<Void> ctrl2 = pool.runAsync(() -> {
                order.add("ctrl-2");
            }, null, RunFlag.PRIORITY.flags());
            assertEquals(8, pool.getQueue().size());

            releaseWorker.countDown();
            running.get(3, TimeUnit.SECONDS);
            ctrl1.get(3, TimeUnit.SECONDS);
            ctrl2.get(3, TimeUnit.SECONDS);
            for (CompletableFuture<Void> f : ordinary) {
                f.get(3, TimeUnit.SECONDS);
            }
            assertEquals("ctrl-1", order.get(0));
            assertEquals("ctrl-2", order.get(1));
            assertEquals(8, order.size());

            ThreadPool.ThreadQueue queue = (ThreadPool.ThreadQueue) pool.getQueue();
            assertEquals(0, queue.size());
            assertEquals(8, queue.availableSlots.availablePermits());
            assertEquals(6, queue.ordinarySlots.availablePermits());
        } finally {
            releaseWorker.countDown();
        }
    }

    // 10. Cross-pool PoolWorkerThread must never infinitely block on saturated target pool

    @Test
    void crossPoolWorkerSubmitToSaturatedPoolMustNotBlockIndefinitely() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch bStarted = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferMode(ThreadPoolQueueOfferMode.BLOCK);
            ThreadPool poolA = track(ThreadPool.fixed("V2-CROSS-SRC", 1, 4));
            ThreadPool poolB = track(ThreadPool.fixed("V2-CROSS-DST", 1, 1));

            Future<?> b1 = poolB.submit(() -> {
                bStarted.countDown();
                try {
                    releaseB.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(bStarted.await(3, TimeUnit.SECONDS));
            Future<?> b2 = poolB.submit(() -> {
            });
            waitUntil(() -> poolB.getQueue().size() == 1, 3000);

            CompletableFuture<Throwable> res = poolA.runAsync(() -> {
                try {
                    poolB.execute(() -> {
                    });
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            Throwable caught = res.get(2, TimeUnit.SECONDS);
            assertTrue(caught instanceof RejectedExecutionException,
                    "cross-pool worker must bypass infinite BLOCK and reject fast, got " + caught);

            releaseB.countDown();
            b1.get(3, TimeUnit.SECONDS);
            b2.get(3, TimeUnit.SECONDS);
        } finally {
            releaseB.countDown();
        }
    }

    // 11. WheelTimer: explicit executor routing, one-shot transient rejection retry, and direct timeout signals

    @Test
    void wheelTimerRoutesExecutorsRetriesTransientOneShotAndFiresDirectTimeoutUnderSaturation() throws Exception {
        ThreadPool poolA = track(ThreadPool.fixed("V2-TMR-A", 1, 4));
        ThreadPool poolB = track(ThreadPool.fixed("V2-TMR-B", 1, 1));
        WheelTimer timer = track(new WheelTimer(poolA));

        // 1. Explicit target executor routing on a single shared WheelTimer
        AtomicReference<String> threadA = new AtomicReference<>();
        AtomicReference<String> threadB = new AtomicReference<>();
        TimeoutFuture<?> fA = timer.setTimeout(() -> threadA.set(Thread.currentThread().getName()), 20L);
        TimeoutFuture<?> fB = timer.setTimeout(() -> threadB.set(Thread.currentThread().getName()), 20L, poolB);
        fA.get(3, TimeUnit.SECONDS);
        fB.get(3, TimeUnit.SECONDS);
        assertTrue(threadA.get().contains("V2-TMR-A"), "expected poolA thread, got " + threadA.get());
        assertTrue(threadB.get().contains("V2-TMR-B"), "expected poolB thread, got " + threadB.get());

        // 2. Transient saturation on poolB -> one-shot timer retries and succeeds once poolB frees up; direct timeout fires immediately
        CountDownLatch bStarted = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        Future<?> bBusy = poolB.submit(() -> {
            bStarted.countDown();
            try {
                releaseB.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(bStarted.await(3, TimeUnit.SECONDS));
        Future<?> bQueued = poolB.submit(() -> {
        });
        waitUntil(() -> poolB.getQueue().size() == 1, 3000);

        AtomicBoolean oneShotRan = new AtomicBoolean();
        AtomicBoolean directRan = new AtomicBoolean();
        TimeoutFuture<?> retryOneShot = timer.setTimeout(() -> oneShotRan.set(true), 20L, poolB);
        TimeoutFuture<?> directSignal = timer.setDirectTimeout(() -> directRan.set(true), 20L);

        // Direct timeout signal MUST complete while poolB is still 100% saturated
        directSignal.get(2, TimeUnit.SECONDS);
        assertTrue(directRan.get(), "direct timeout signal must fire independent of saturated pool");

        // Wait until at least one transient retry occurs, then release saturation -> one-shot succeeds!
        waitUntil(() -> timer.transientRetryCount.sum() >= 1L, 2000);
        releaseB.countDown();
        bBusy.get(3, TimeUnit.SECONDS);
        bQueued.get(3, TimeUnit.SECONDS);

        retryOneShot.get(3, TimeUnit.SECONDS);
        assertTrue(oneShotRan.get(), "one-shot timer must recover after transient saturation");
    }

    // 12. Dual Global / Net pools isolation & shutdown guard

    @Test
    void globalAndNetPoolsAreDistinctDynamicAndIgnoreAccidentalShutdown() throws Exception {
        ThreadPool global = Tasks.pool();
        ThreadPool net = Sockets.scheduler();
        assertNotSame(global, net);
        assertTrue(global.dynamic && net.dynamic);
        assertTrue(net.controlReserve() > 0, "Net pool must reserve control lane slots");

        net.shutdown();
        assertFalse(net.isShutdown(), "Net shared pool must ignore external shutdown()");
        Sockets.executor().shutdown();
        assertFalse(net.isShutdown());

        AtomicReference<String> netTimerThread = new AtomicReference<>();
        Sockets.setTimeout(() -> netTimerThread.set(Thread.currentThread().getName()), 20L).get(3, TimeUnit.SECONDS);
        assertTrue(netTimerThread.get().contains("NET"), "Sockets.setTimeout must execute on Net pool, got " + netTimerThread.get());
    }

    // 13. RPC overload rejection replies explicitly instead of hanging until timeout

    public interface OverloadRpcService extends AutoCloseable {
        String echo(String value);

        @Override
        default void close() {
        }
    }

    @Test
    void rpcServerRejectionMustReturnExplicitOverloadErrorInsteadOfTimeout() throws Exception {
        LocalAddress addr = new LocalAddress("v2-rpc-overload-" + UUID.randomUUID());
        CountDownLatch inFlightStarted = new CountDownLatch(1);
        CountDownLatch releaseInFlight = new CountDownLatch(1);

        OverloadRpcService impl = value -> {
            if ("block".equals(value)) {
                inFlightStarted.countDown();
                try {
                    releaseInFlight.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return "echo:" + value;
        };

        // 1-thread executor with 0 queue slots (SynchronousQueue + AbortPolicy) so 2nd concurrent RPC immediately rejects
        ExecutorService tightExec = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        RpcServerConfig serverConf = RpcServerConfig.localCarrier(addr, TransportConfig.pureTcpServer(0));
        serverConf.setExecutor(tightExec);
        TransportServer server = Remoting.register(impl, serverConf);

        RpcClientConfig<OverloadRpcService> clientConf = RpcClientConfig.localCarrier(addr, null);
        clientConf.setRequestTimeoutMillis(5000);
        OverloadRpcService client = Remoting.createFacade(OverloadRpcService.class, clientConf);

        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = callers.submit(() -> client.echo("block"));
            assertTrue(inFlightStarted.await(3, TimeUnit.SECONDS));

            long startNanos = System.nanoTime();
            RemotingException overloadEx = assertThrows(RemotingException.class, () -> client.echo("second"));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(overloadEx.getMessage() != null && overloadEx.getMessage().contains("Server overloaded"),
                    "expected explicit overload error, got: " + overloadEx.getMessage());
            assertTrue(elapsedMillis < 2000L, "overload reply must return fast without waiting 5s timeout, took " + elapsedMillis + "ms");

            releaseInFlight.countDown();
            assertEquals("echo:block", first.get(3, TimeUnit.SECONDS));
        } finally {
            releaseInFlight.countDown();
            callers.shutdownNow();
            client.close();
            server.close();
            tightExec.shutdownNow();
        }
    }

    // 14. Queue full + concurrent non-core expansion race + shutdown invariants

    @Test
    void concurrentQueueFullNonCoreExpansionAndShutdownPreserveInvariants() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("V2-RACE-SHUT", 1, 1, 6, 0, 6, 4, 0, null));
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        int totalTasks = 240;
        AtomicInteger[] runCounts = new AtomicInteger[totalTasks];
        for (int i = 0; i < totalTasks; i++) {
            runCounts[i] = new AtomicInteger();
        }
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService producers = Executors.newFixedThreadPool(4);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setQueueOfferMode(ThreadPoolQueueOfferMode.TIMEOUT_REJECT);
            conf.setQueueOfferTimeoutMillis(1L);

            List<Future<?>> submitters = new ArrayList<>();
            for (int p = 0; p < 4; p++) {
                final int producer = p;
                submitters.add(producers.submit(() -> {
                    try {
                        startGate.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int k = 0; k < totalTasks / 4; k++) {
                        final int idx = producer * (totalTasks / 4) + k;
                        try {
                            pool.execute(() -> {
                                runCounts[idx].incrementAndGet();
                                try {
                                    Thread.sleep(1L);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
                            accepted.incrementAndGet();
                        } catch (RejectedExecutionException e) {
                            rejected.incrementAndGet();
                        }
                    }
                }));
            }
            startGate.countDown();
            Thread.sleep(8L);
            pool.shutdown();
            for (Future<?> f : submitters) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "pool must terminate cleanly");

            int executedSum = 0;
            for (int i = 0; i < totalTasks; i++) {
                int c = runCounts[i].get();
                assertTrue(c == 0 || c == 1, "task " + i + " executed " + c + " times (duplicate!)");
                executedSum += c;
            }
            assertEquals(totalTasks, accepted.get() + rejected.get(), "every submission must be either accepted or rejected");
            assertEquals(accepted.get(), executedSum, "every accepted task before shutdown() must execute exactly once");

            ThreadPool.ThreadQueue queue = (ThreadPool.ThreadQueue) pool.getQueue();
            assertEquals(0, queue.size());
            assertEquals(queue.queueCapacity, queue.availableSlots.availablePermits(), "no queue slot permit leak");
        } finally {
            producers.shutdownNow();
        }
    }

    // 15. Real ThreadMXBean sampling separates CPU-bound from I/O-bound workers

    @Test
    void realThreadMxBeanSeparatesCpuBoundFromIoBoundWorkerRatio() throws Exception {
        CpuWatchman.INSTANCE.resetMetricsProviderForTest(null);
        CpuWatchman.CpuMetricsProvider realProvider = CpuWatchman.INSTANCE.metricsProvider;
        if (!realProvider.isThreadCpuTimeAvailable()) {
            return;
        }
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch cpuRunning = new CountDownLatch(1);
        CountDownLatch ioRunning = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setActiveSamplingMillis(20L);
            conf.setIdleSamplingMillis(100L);
            CpuWatchman.INSTANCE.setAutoControlPausedForTest(true);

            ThreadPool cpuPool = track(ThreadPool.adaptive("V2-REAL-CPU", 1, 1, 1, 0, 1, 8, 0, null));
            ThreadPool ioPool = track(ThreadPool.adaptive("V2-REAL-IO", 1, 1, 1, 0, 1, 8, 0, null));

            Future<?> cpuTask = cpuPool.submit(() -> {
                cpuRunning.countDown();
                long acc = 0;
                while (!stop.get()) {
                    acc += System.nanoTime() & 7L;
                }
                if (acc == -1L) {
                    throw new IllegalStateException();
                }
            });
            Future<?> ioTask = ioPool.submit(() -> {
                ioRunning.countDown();
                while (!stop.get()) {
                    try {
                        Thread.sleep(15L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            });
            // Enqueue one pending task in each so demandActive=true and worker CPU sampler runs
            Future<?> cpuQueued = cpuPool.submit(() -> {
            });
            Future<?> ioQueued = ioPool.submit(() -> {
            });
            assertTrue(cpuRunning.await(3, TimeUnit.SECONDS));
            assertTrue(ioRunning.await(3, TimeUnit.SECONDS));

            // Baseline sample + 2 real windows
            CpuWatchman.INSTANCE.runControlCycle();
            Thread.sleep(60L);
            CpuWatchman.INSTANCE.runControlCycle();
            Thread.sleep(60L);
            CpuWatchman.INSTANCE.runControlCycle();

            CpuWatchman.PoolEntry cpuEntry = CpuWatchman.INSTANCE.entryOf(cpuPool);
            CpuWatchman.PoolEntry ioEntry = CpuWatchman.INSTANCE.entryOf(ioPool);
            assertTrue(cpuEntry.ratioConfident, "CPU pool worker ratio should become confident");
            assertTrue(ioEntry.ratioConfident, "IO pool worker ratio should become confident");
            assertTrue(cpuEntry.workerCpuRatioEwma > 0.50D,
                    "CPU-bound worker should report high CPU ratio (>0.50), got " + cpuEntry.workerCpuRatioEwma);
            assertTrue(ioEntry.workerCpuRatioEwma < 0.25D,
                    "Sleep/IO-bound worker should report low CPU ratio (<0.25), got " + ioEntry.workerCpuRatioEwma);

            stop.set(true);
            cpuTask.get(3, TimeUnit.SECONDS);
            ioTask.get(3, TimeUnit.SECONDS);
            cpuQueued.get(3, TimeUnit.SECONDS);
            ioQueued.get(3, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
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
