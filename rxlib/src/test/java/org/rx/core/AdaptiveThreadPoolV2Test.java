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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(null);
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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(5000L);
            conf.setIdleSamplingMillis(60000L);
            conf.setManagedBlocking(true);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        CountDownLatch workerBlocking = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setManagedBlocking(true);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            ThreadPool pool = track(ThreadPool.adaptive("V2-DEFERRED", 1, 1, 1, 2, 3, 16, 0, null));
            ResetEventWait signal = new ResetEventWait(false, pool);

            CompletableFuture<Boolean> waiter = pool.runAsync(() -> {
                workerBlocking.countDown();
                return signal.waitOne(5000L);
            });
            assertTrue(workerBlocking.await(3, TimeUnit.SECONDS));
            waitUntil(() -> pool.dependencyBlockedCount() == 1, 2000);

            // Queue is empty -> compensation must NOT blindly spawn extra threads
            ResourceWatchman.INSTANCE.runControlCycle();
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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setManagedBlocking(true);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        CountDownLatch poolBBusy = new CountDownLatch(1);
        CountDownLatch releasePoolB = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setManagedBlocking(true);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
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
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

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
            ResourceWatchman.INSTANCE.runControlCycle();
            ResourceWatchman.PoolEntry entry = ResourceWatchman.INSTANCE.entryOf(pool);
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
            ResourceWatchman.INSTANCE.runControlCycle();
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
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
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
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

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

            ResourceWatchman.PoolEntry entry = ResourceWatchman.INSTANCE.entryOf(pool);
            entry.workerCpuRatioEwma = 0.05D;
            entry.ratioConfident = true;

            metrics.advanceMillis(100);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals(12, pool.normalTarget(), "expected dynamic step 4 (8 -> 12) for N=8, R=5%, H_cpu=0.4");

            // Invalid MXBean sample (-1) immediately after growth must NOT release unverified reservation (TP-04);
            // once the stale reservation window elapses, conservative +1 probe fallback resumes
            metrics.processCpu = -1D;
            metrics.systemCpu = -1D;
            metrics.threadCpuSupported = false;
            entry.ratioConfident = false;
            entry.workerCpuRatioEwma = -1D;
            metrics.advanceMillis(100);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals(12, pool.normalTarget(), "invalid CPU right after growth must not prematurely release pending reservation");

            metrics.advanceMillis(2100);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals(13, pool.normalTarget(), "after stale reservation expires, invalid CPU / unknown R must conservatively probe +1");

            // Release all tasks -> pool goes idle -> slow shrink lowers normalTarget step by step
            release.countDown();
            for (Future<?> f : jobs) {
                f.get(5, TimeUnit.SECONDS);
            }
            waitUntil(() -> pool.activeWorkerCount() == 0 && pool.runnableQueuedCount() == 0, 3000);
            int targetBeforeShrink = pool.normalTarget();
            metrics.advanceMillis(100);
            ResourceWatchman.INSTANCE.runControlCycle(); // starts idle clock
            metrics.advanceMillis(1200);
            ResourceWatchman.INSTANCE.runControlCycle(); // shrinks by 1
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
            conf.setQueueOfferTimeoutMillis(5000L);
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
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(null);
        ResourceWatchman.MetricsProvider realProvider = ResourceWatchman.INSTANCE.metricsProvider;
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
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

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
            ResourceWatchman.INSTANCE.runControlCycle();
            Thread.sleep(60L);
            ResourceWatchman.INSTANCE.runControlCycle();
            Thread.sleep(60L);
            ResourceWatchman.INSTANCE.runControlCycle();

            ResourceWatchman.PoolEntry cpuEntry = ResourceWatchman.INSTANCE.entryOf(cpuPool);
            ResourceWatchman.PoolEntry ioEntry = ResourceWatchman.INSTANCE.entryOf(ioPool);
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

    // ===== V2 Hardening Regression Tests (TP-01 ~ TP-09) =====

    // TP-01: Pure control-task burst must NOT accumulate CONTROL_WAKEUP nodes or lose wakeups
    @Test
    void tp01ControlWakeupMustStayCoalescedUnderSustainedPriorityFlood() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("V2-TP01-CTRL", 1, 1, 2, 0, 2, 16, 4, null));
        ThreadPool.ThreadQueue queue = (ThreadPool.ThreadQueue) pool.getQueue();
        CountDownLatch holdStarted = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        try {
            // 1. Hold single worker busy, enqueue 4 PRIORITY tasks -> backing queue must hold at most 1 CONTROL_WAKEUP sentinel
            Future<?> holder = pool.submit(() -> {
                holdStarted.countDown();
                try {
                    releaseHold.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holdStarted.await(3, TimeUnit.SECONDS));

            List<CompletableFuture<Integer>> batch = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final int v = i;
                batch.add(pool.runAsync(() -> v, null, RunFlag.PRIORITY.flags()));
            }
            assertTrue(queue.rawBackingNodeCountForTest() <= 1,
                    "backing queue must coalesce CONTROL_WAKEUP to <= 1 sentinel, actual: " + queue.rawBackingNodeCountForTest());

            releaseHold.countDown();
            holder.get(3, TimeUnit.SECONDS);
            for (int i = 0; i < batch.size(); i++) {
                assertEquals(i, batch.get(i).get(3, TimeUnit.SECONDS).intValue());
            }

            // 2. Sustained 200 PRIORITY tasks wave: zero lost wakeups, bounded backing nodes, zero permit leaks
            List<CompletableFuture<Integer>> flood = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final int v = i;
                flood.add(pool.runAsync(() -> v, null, RunFlag.PRIORITY.flags()));
                assertTrue(queue.rawBackingNodeCountForTest() <= 2,
                        "raw backing nodes must stay bounded during pure PRIORITY flood, actual: " + queue.rawBackingNodeCountForTest());
            }
            for (int i = 0; i < flood.size(); i++) {
                assertEquals(i, flood.get(i).get(5, TimeUnit.SECONDS).intValue());
            }
            waitUntil(() -> queue.size() == 0 && queue.rawBackingNodeCountForTest() == 0, 3000);
            assertEquals(16, queue.availableSlots.availablePermits());
            assertEquals(12, queue.ordinarySlots.availablePermits());
        } finally {
            releaseHold.countDown();
        }
    }

    // TP-02: Blocking synchronous continuation on priority timeout future must NOT stall WheelTimer
    @Test
    void tp02BlockingContinuationOnPriorityTimeoutMustNotStallWheelTimer() throws Exception {
        ThreadPool pool = track(ThreadPool.adaptive("V2-TP02-TMR", 2, 1, 4, 0, 4, 16, 4, null));
        WheelTimer timer = track(new WheelTimer(pool));
        CountDownLatch contEntered = new CountDownLatch(1);
        CountDownLatch releaseCont = new CountDownLatch(1);
        AtomicReference<String> timeoutThread = new AtomicReference<>();
        try {
            CompletableFuture<Void> target = new CompletableFuture<>();
            target.whenComplete((v, ex) -> {
                timeoutThread.set(Thread.currentThread().getName());
                contEntered.countDown();
                try {
                    releaseCont.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            timer.setPriorityTimeout(() -> target.completeExceptionally(new TimeoutException("timeout")),
                    20L, null, null, pool, err -> target.completeExceptionally(err));
            assertTrue(contEntered.await(3, TimeUnit.SECONDS));
            assertFalse(timeoutThread.get().contains("WheelTimer"),
                    "priority timeout callback must run on worker pool, not WheelTimer thread: " + timeoutThread.get());

            // While that synchronous continuation is blocked, another WheelTimer tick MUST still fire promptly!
            CountDownLatch otherTick = new CountDownLatch(1);
            long start = System.nanoTime();
            timer.setPriorityTimeout(otherTick::countDown, 30L, null, null, pool, null);
            assertTrue(otherTick.await(1, TimeUnit.SECONDS),
                    "WheelTimer must not be stalled by blocking continuation of another timeout");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 800L, "subsequent timer tick stalled: " + elapsedMs + "ms");
        } finally {
            releaseCont.countDown();
        }
    }

    // TP-03: CPU 100% + full queue + worker/EventLoop submit must NEVER spawn unauthorized Non-Core workers
    @Test
    void tp03Cpu100FullQueueWorkerAndEventLoopSubmitMustNotBypassCpuCap() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setQueueOfferTimeoutMillis(0L);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

            ThreadPool pool = track(ThreadPool.adaptive("V2-TP03-CAP", 1, 1, 6, 0, 6, 1, 0, null));
            Future<?> running = pool.submit(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
            Future<?> queued = pool.submit(() -> {
            });
            waitUntil(() -> pool.getQueue().size() == 1, 3000);

            // EventLoop submit on full queue at 100% CPU must reject without spawning Non-Core worker
            CompletableFuture<Throwable> elRes = new CompletableFuture<>();
            group.next().execute(() -> {
                try {
                    pool.execute(() -> {
                    });
                    elRes.complete(null);
                } catch (Throwable t) {
                    elRes.complete(t);
                }
            });
            assertTrue(elRes.get(2, TimeUnit.SECONDS) instanceof RejectedExecutionException);

            // Control cycle at 100% CPU must keep normalTarget == 1
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals(1, pool.normalTarget());
            assertEquals(1, pool.getMaximumPoolSize());
            assertEquals(1, pool.getLargestPoolSize());

            releaseWorker.countDown();
            running.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
        } finally {
            releaseWorker.countDown();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    // TP-04: Invalid CPU (-1) must NOT release unverified reservation; dual-pool unknown R probe must not double-spend headroom
    @Test
    void tp04InvalidCpuMustNotReleaseReservationAndDualPoolProbeRespectsHeadroom() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 0.20D;
        metrics.systemCpu = 0.20D;
        CountDownLatch holdA = new CountDownLatch(1);
        CountDownLatch holdB = new CountDownLatch(1);
        CountDownLatch aStarted = new CountDownLatch(1);
        CountDownLatch bStarted = new CountDownLatch(1);
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(50L);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

            ResourceWatchman.BudgetGroup group = new ResourceWatchman.BudgetGroup("TP04-GRP", 16);
            ThreadPool poolA = track(ThreadPool.adaptive("V2-TP04-A", 1, 1, 8, 0, 8, 16, 0, group));
            ThreadPool poolB = track(ThreadPool.adaptive("V2-TP04-B", 1, 1, 8, 0, 8, 16, 0, group));

            Future<?> fa = poolA.submit(() -> {
                aStarted.countDown();
                try {
                    holdA.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Future<?> fb = poolB.submit(() -> {
                bStarted.countDown();
                try {
                    holdB.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(aStarted.await(3, TimeUnit.SECONDS));
            assertTrue(bStarted.await(3, TimeUnit.SECONDS));

            // Enqueue waiting tasks in both pools (ratioConfident == false -> unknown R probe)
            Future<?> fa2 = poolA.submit(() -> {
            });
            Future<?> fb2 = poolB.submit(() -> {
            });
            waitUntil(() -> poolA.getQueue().size() == 1 && poolB.getQueue().size() == 1, 3000);

            // Cycle 1: valid CPU sample -> at most ONE pool should probe +1 in this window!
            metrics.advanceMillis(100L);
            ResourceWatchman.INSTANCE.runControlCycle();
            int totalTargetAfter1 = poolA.normalTarget() + poolB.normalTarget();
            assertEquals(3, totalTargetAfter1,
                    "dual unknown-R pools in same BudgetGroup must rate-limit +1 probe to 1 total per window, got A="
                            + poolA.normalTarget() + ", B=" + poolB.normalTarget());
            assertTrue(group.pendingCpuReservation > 0D, "probe must record pendingCpuReservation");

            // Cycle 2: invalid CPU (-1) arrives -> must NOT clear pendingCpuReservation or expand again!
            metrics.processCpu = -1D;
            metrics.systemCpu = -1D;
            metrics.advanceMillis(100L);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals(3, poolA.normalTarget() + poolB.normalTarget(),
                    "invalid CPU (-1) must NOT trigger expansion or release unverified reservation");
            assertTrue(group.pendingCpuReservation > 0D,
                    "invalid CPU (-1) must NOT clear pendingCpuReservation");

            holdA.countDown();
            holdB.countDown();
            fa.get(3, TimeUnit.SECONDS);
            fb.get(3, TimeUnit.SECONDS);
            fa2.get(3, TimeUnit.SECONDS);
            fb2.get(3, TimeUnit.SECONDS);
        } finally {
            holdA.countDown();
            holdB.countDown();
        }
    }

    // TP-05: BudgetGroup strict activePermits cap across closing-but-alive pool + concurrent starts
    @Test
    void tp05BudgetGroupActivePermitsEnforcesHardCapIncludingClosingAliveWorkers() throws Exception {
        ResourceWatchman.BudgetGroup group = new ResourceWatchman.BudgetGroup("TP05-STRICT", 2);
        CountDownLatch p1Started = new CountDownLatch(2);
        CountDownLatch releaseP1 = new CountDownLatch(1);
        CountDownLatch p2Started = new CountDownLatch(1);
        try {
            ThreadPool p1 = track(ThreadPool.adaptive("V2-TP05-P1", 2, 1, 2, 0, 2, 8, 0, group));
            Future<?> t1 = p1.submit(() -> {
                p1Started.countDown();
                try {
                    releaseP1.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Future<?> t2 = p1.submit(() -> {
                p1Started.countDown();
                try {
                    releaseP1.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(p1Started.await(3, TimeUnit.SECONDS));
            assertEquals(2, group.activePermitCount());

            // Call shutdown() on p1 while its 2 workers are still alive (holding OS threads!)
            p1.shutdown();
            assertEquals(2, group.activePermitCount(), "closing pool with alive workers must retain activePermits");

            // Create p2 in the same BudgetGroup(cap=2): must NOT spawn a 3rd OS thread while p1 workers are alive!
            ThreadPool p2 = track(ThreadPool.adaptive("V2-TP05-P2", 1, 1, 2, 0, 2, 8, 0, group));
            CompletableFuture<String> p2Task = p2.runAsync(() -> {
                p2Started.countDown();
                return "p2-ok";
            });
            Thread.sleep(60L);
            assertTrue(group.activePermitCount() <= 2,
                    "BudgetGroup activePermits must NEVER exceed hard cap 2, actual: " + group.activePermitCount());
            assertEquals(0, p2.workerPermitCount(), "p2 must not steal permit while p1 still holds both");

            // Release p1 workers -> p1 terminates and releases permits -> p2 acquires permit and finishes!
            releaseP1.countDown();
            t1.get(3, TimeUnit.SECONDS);
            t2.get(3, TimeUnit.SECONDS);
            assertTrue(p1.awaitTermination(3, TimeUnit.SECONDS));
            waitUntil(() -> p1.workerPermitCount() == 0, 3000);

            // Trigger Watchman / demand signal so p2 prestarts its core worker now that budget opened
            ResourceWatchman.INSTANCE.signal(p2);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertEquals("p2-ok", p2Task.get(3, TimeUnit.SECONDS));
            assertTrue(p2Started.await(3, TimeUnit.SECONDS));
            assertTrue(group.activePermitCount() <= 2);

            p2.shutdownNow();
            assertTrue(p2.awaitTermination(3, TimeUnit.SECONDS));
            waitUntil(() -> group.activePermitCount() == 0, 3000);
        } finally {
            releaseP1.countDown();
        }
    }

    // TP-06: Idle transition and MXBean unavailability must reset stale workerCpuRatioEwma & ratioConfident
    @Test
    void tp06IdleAndMxBeanUnavailableMustResetStaleWorkerCpuRatio() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 0.25D;
        metrics.systemCpu = 0.25D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setActiveSamplingMillis(50L);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

            ThreadPool pool = track(ThreadPool.adaptive("V2-TP06-RATIO", 1, 1, 4, 0, 4, 16, 0, null));
            ResourceWatchman.PoolEntry entry = ResourceWatchman.INSTANCE.entryOf(pool);

            // Simulate a real previous sampled R with lastValidRatioNanos > 0
            entry.workerCpuRatioEwma = 0.85D;
            entry.ratioConfident = true;
            entry.lastValidRatioNanos = metrics.nanoTime();

            // Pool is completely idle (active == 0) -> control cycle must reset stale R!
            metrics.advanceMillis(100L);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertFalse(entry.ratioConfident, "idle pool must invalidate stale ratioConfident");
            assertEquals(-1D, entry.workerCpuRatioEwma, 0.0001D, "idle pool must reset stale workerCpuRatioEwma");
            assertEquals(0L, entry.lastValidRatioNanos);

            // Also verify MXBean becoming unavailable resets stale R
            entry.workerCpuRatioEwma = 0.75D;
            entry.ratioConfident = true;
            entry.lastValidRatioNanos = metrics.nanoTime();
            metrics.threadCpuSupported = false;
            metrics.advanceMillis(100L);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertFalse(entry.ratioConfident, "unavailable ThreadMXBean must invalidate ratioConfident");
            assertEquals(-1D, entry.workerCpuRatioEwma, 0.0001D);
        }
    }

    // TP-09: SERIAL queue.remove / queue.clear / shutdownNow / post-shutdown reject leave zero stranded futures
    @Test
    void tp09SerialShutdownNowQueueClearAndPostShutdownLeaveZeroStrandedFutures() throws Exception {
        // 1. shutdownNow while head is running and successors are queued in SerialQueue -> all queued futures fail cleanly
        ThreadPool pool1 = track(ThreadPool.fixed("V2-TP09-SHUT", 1, 8));
        String id1 = "tp09-shut-" + UUID.randomUUID();
        CountDownLatch headStarted = new CountDownLatch(1);
        CompletableFuture<String> s1 = pool1.runSerialAsync(() -> {
            headStarted.countDown();
            Thread.sleep(5000L);
            return "s1";
        }, id1);
        assertTrue(headStarted.await(3, TimeUnit.SECONDS));

        CompletableFuture<String> s2 = pool1.runSerialAsync(() -> "s2", id1);
        CompletableFuture<String> s3 = pool1.runSerialAsync(() -> "s3", id1);

        pool1.shutdownNow();
        assertThrows(ExecutionException.class, () -> s2.get(3, TimeUnit.SECONDS));
        assertThrows(ExecutionException.class, () -> s3.get(3, TimeUnit.SECONDS));
        assertTrue(s2.isCompletedExceptionally());
        assertTrue(s3.isCompletedExceptionally());
        assertThrows(RejectedExecutionException.class, () -> pool1.runSerialAsync(() -> "after-shut", id1));
        assertTrue(pool1.awaitTermination(3, TimeUnit.SECONDS));
        waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(id1), 3000);

        // 2. Direct queue.clear() while a SerialRunnable is queued in ThreadQueue -> fails chain cleanly, no stranded entry
        ThreadPool pool2 = track(ThreadPool.fixed("V2-TP09-CLR", 1, 8));
        CountDownLatch holdStarted = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        String id2 = "tp09-clr-" + UUID.randomUUID();
        try {
            Future<?> blocker = pool2.submit(() -> {
                holdStarted.countDown();
                try {
                    releaseHold.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holdStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<String> q1 = pool2.runSerialAsync(() -> "q1", id2);
            CompletableFuture<String> q2 = pool2.runSerialAsync(() -> "q2", id2);
            waitUntil(() -> pool2.getQueue().size() == 1, 3000);

            pool2.getQueue().clear();
            assertThrows(CancellationException.class, () -> q1.get(3, TimeUnit.SECONDS));

            releaseHold.countDown();
            blocker.get(3, TimeUnit.SECONDS);
            // Clearing queued head q1 advances the chain so queued successor q2 executes cleanly instead of stranding!
            assertEquals("q2", q2.get(3, TimeUnit.SECONDS));
            waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(id2), 3000);
        } finally {
            releaseHold.countDown();
        }
    }

    // ===== V3 Tests: R4-TP-01 / R4-TP-03 / R4-TP-04 / R4-TP-05 / R4-TP-06 / 5 Restored APIs =====

    @Test
    void r4Tp01SerialFailureOffloadsBlockingUserCallbackWithoutStallingWheelTimer() throws Exception {
        ThreadPool pool = track(ThreadPool.fixed("V3-TP01-SER", 1, 1));
        String serialId = "v3-tp01-" + UUID.randomUUID();
        CountDownLatch headStarted = new CountDownLatch(1);
        CountDownLatch releaseHead = new CountDownLatch(1);
        CountDownLatch cbEntered = new CountDownLatch(1);
        CountDownLatch releaseCb = new CountDownLatch(1);
        try {
            // Occupy the single worker with a SERIAL head task
            CompletableFuture<String> head = pool.runSerialAsync(() -> {
                headStarted.countDown();
                releaseHead.await(5, TimeUnit.SECONDS);
                return "head";
            }, serialId);
            assertTrue(headStarted.await(3, TimeUnit.SECONDS));

            // Queue successor s2 and s3 on the same serial chain; attach an intentionally blocking failure callback on s2
            CompletableFuture<String> s2 = pool.runSerialAsync(() -> "s2", serialId);
            CompletableFuture<String> s3 = pool.runSerialAsync(() -> "s3", serialId);
            s2.whenComplete((v, ex) -> {
                if (ex != null) {
                    cbEntered.countDown();
                    try {
                        releaseCb.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            // Fill the single queue slot and shut down the pool BEFORE releasing head -> s2/s3 fail via off-timer path
            pool.shutdown();
            releaseHead.countDown();
            assertEquals("head", head.get(3, TimeUnit.SECONDS));

            // Wait until the blocking user failure callback is actively running & blocked
            assertTrue(cbEntered.await(3, TimeUnit.SECONDS));

            // WheelTimer MUST NOT be stalled while user failure callback is blocked!
            CountDownLatch timerTick = new CountDownLatch(1);
            long t0 = System.nanoTime();
            Tasks.timer().setTimeout(timerTick::countDown, 20);
            assertTrue(timerTick.await(1, TimeUnit.SECONDS), "WheelTimer must keep advancing while SERIAL failure callback blocks");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 800, "WheelTimer latency must stay low despite blocked SERIAL callback, got " + elapsedMs + "ms");

            // Both s2 and s3 must terminate cleanly (no stranded futures)
            assertThrows(ExecutionException.class, () -> s2.get(3, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> s3.get(3, TimeUnit.SECONDS));
            waitUntil(() -> !ThreadPool.taskSerialMap.containsKey(serialId), 3000);
        } finally {
            releaseHead.countDown();
            releaseCb.countDown();
        }
    }

    @Test
    void r4Tp03WorkerPermitLifecycleReclaimVsStartAndBudgetGroupFairness() throws Exception {
        // 1. Atomic ALLOCATED -> RECLAIMED -> onWorkerStarting re-acquire (both success and exhausted budget)
        ResourceWatchman.BudgetGroup group = new ResourceWatchman.BudgetGroup("V3-TP03-GRP", 1);
        ThreadPool pool = track(ThreadPool.adaptive("V3-TP03", 1, 1, 1, 1, 1, 8, 0, group));

        ResourceWatchman.BudgetGroup acquired = pool.tryAcquireWorkerPermit();
        assertSame(group, acquired);
        assertEquals(1, pool.workerPermits.get());
        assertEquals(1, group.activePermitCount());

        ThreadPool.PoolWorkerThread worker = new ThreadPool.PoolWorkerThread(null, () -> {}, "v3-worker-sim", pool);
        worker.permitGroup = acquired;
        pool.onWorkerAllocated(worker);

        // Force reclaim unstarted worker -> permit atomically released
        pool.reclaimUnstartedWorkers(true);
        assertEquals(ThreadPool.PoolWorkerThread.STATE_RECLAIMED, worker.lifecycleState.get());
        assertEquals(0, pool.workerPermits.get());
        assertEquals(0, group.activePermitCount());

        // Consume the single group permit elsewhere so re-acquisition MUST be denied
        ResourceWatchman.BudgetGroup occupied = pool.tryAcquireWorkerPermit();
        assertSame(group, occupied);
        assertThrows(IllegalThreadStateException.class, () -> pool.onWorkerStarting(worker),
                "reclaimed worker MUST NOT start when permit budget is exhausted");
        assertEquals(1, pool.workerPermits.get());
        assertEquals(1, group.activePermitCount());

        // Release occupied permit -> now reclaimed worker re-acquires validly on start and cleans up on start failure
        pool.releaseRawWorkerPermit(occupied);
        assertEquals(0, pool.workerPermits.get());
        pool.onWorkerStarting(worker);
        assertEquals(ThreadPool.PoolWorkerThread.STATE_STARTING, worker.lifecycleState.get());
        assertEquals(1, pool.workerPermits.get());
        assertEquals(1, group.activePermitCount());

        // Simulate start failure rollback -> single release, idempotent second release
        pool.onWorkerStartFailed(worker);
        pool.releaseWorkerPermit(worker);
        assertEquals(ThreadPool.PoolWorkerThread.STATE_EXITED, worker.lifecycleState.get());
        assertEquals(0, pool.workerPermits.get());
        assertEquals(0, group.activePermitCount());

        // 2. BudgetGroup cap=2 reserves 1 slot for GLOBAL on SHARED_BUDGET
        ResourceWatchman.BudgetGroup cap2 = new ResourceWatchman.BudgetGroup("V3-CAP2", 2);
        ThreadPool netLike = track(ThreadPool.adaptive("V3-NET", 1, 1, 1, 2, 2, 8, 2, cap2));
        ThreadPool globalLike = track(ThreadPool.adaptive("V3-GLOB", 1, 1, 1, 2, 2, 8, 0, cap2));
        assertTrue(cap2.tryAcquirePermit(netLike));
        assertTrue(cap2.tryAcquirePermit(globalLike));
        assertFalse(cap2.tryAcquirePermit(netLike));
        cap2.releasePermit();
        cap2.releasePermit();
        assertEquals(0, cap2.activePermitCount());
    }

    @Test
    void r4Tp04OrdinaryFuturesDiscardAndShutdownNowTerminateCleanly() throws Exception {
        // 1. queue.remove() and queue.clear() terminate ordinary runAsync & submit futures (zero permanently pending)
        ThreadPool pool1 = track(ThreadPool.fixed("V3-TP04-REM", 1, 8));
        CountDownLatch holdStart = new CountDownLatch(1);
        CountDownLatch holdRelease = new CountDownLatch(1);
        try {
            Future<?> blocker = pool1.submit(() -> {
                holdStart.countDown();
                try {
                    holdRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holdStart.await(3, TimeUnit.SECONDS));

            CompletableFuture<String> asyncF = pool1.runAsync(() -> "async-val");
            Future<String> submitF = pool1.submit(() -> "submit-val");
            waitUntil(() -> pool1.getQueue().size() == 2, 3000);

            // Clear queue directly -> both framework futures MUST terminate immediately!
            pool1.getQueue().clear();
            assertThrows(CancellationException.class, () -> asyncF.get(2, TimeUnit.SECONDS));
            assertTrue(submitF.isCancelled() || submitF.isDone(), "cleared submit Future must terminate");

            holdRelease.countDown();
            blocker.get(3, TimeUnit.SECONDS);
        } finally {
            holdRelease.countDown();
        }

        // 2. shutdownNow() returns drained runnables AND fails drained ordinary runAsync / submit futures
        ThreadPool pool2 = track(ThreadPool.fixed("V3-TP04-SHUT", 1, 8));
        CountDownLatch holdStart2 = new CountDownLatch(1);
        pool2.submit(() -> {
            holdStart2.countDown();
            try {
                Thread.sleep(5000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(holdStart2.await(3, TimeUnit.SECONDS));

        CompletableFuture<String> qAsync = pool2.runAsync(() -> "never");
        Future<String> qSubmit = pool2.submit(() -> "never2");
        waitUntil(() -> pool2.getQueue().size() == 2, 3000);

        List<Runnable> drained = pool2.shutdownNow();
        assertEquals(2, drained.size(), "shutdownNow must still return drained runnable list");
        assertThrows(ExecutionException.class, () -> qAsync.get(2, TimeUnit.SECONDS));
        assertTrue(qAsync.isCompletedExceptionally());
        assertThrows(ExecutionException.class, () -> qSubmit.get(2, TimeUnit.SECONDS));
        assertTrue(pool2.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test
    void r4Tp05RejectHandlerDetachesTargetPoolAndRunsTaskAtMostOnce() throws Exception {
        ExecutorService external = Executors.newSingleThreadExecutor();
        CountDownLatch holdStart = new CountDownLatch(1);
        CountDownLatch holdRelease = new CountDownLatch(1);
        CountDownLatch extStart = new CountDownLatch(1);
        CountDownLatch extRelease = new CountDownLatch(1);
        try {
            // 1. External handoff detaches targetPool so awaiting handed-off future from original pool does NOT falsely compensate
            ThreadPool satPool = track(ThreadPool.adaptive("V3-TP05-SAT", 1, 1, 1, 1, 2, 1, 0, null));
            satPool.setRejectHandler((p, r) -> {
                external.execute(r);
                return true;
            });

            Future<?> workerBlocker = satPool.submit(() -> {
                holdStart.countDown();
                try {
                    holdRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holdStart.await(3, TimeUnit.SECONDS));
            // Fill the single queue slot
            Future<?> queueFiller = satPool.submit(() -> {});

            // Next runAsync saturates satPool -> handed off to external executor
            CompletableFuture<String> handedOff = satPool.runAsync(() -> {
                extStart.countDown();
                extRelease.await(5, TimeUnit.SECONDS);
                return "from-external";
            });
            assertTrue(extStart.await(3, TimeUnit.SECONDS));
            assertTrue(handedOff instanceof ThreadPool.PoolCompletableFuture);
            assertNull(((ThreadPool.PoolCompletableFuture<?>) handedOff).targetPool,
                    "handed-off future MUST detach targetPool so Managed Blocking does not falsely compensate saturated pool");

            extRelease.countDown();
            assertEquals("from-external", handedOff.get(3, TimeUnit.SECONDS));
            holdRelease.countDown();
            workerBlocker.get(3, TimeUnit.SECONDS);
            queueFiller.get(3, TimeUnit.SECONDS);

            // 2. Handler executing task then returning false runs task AT MOST ONCE
            AtomicInteger execCount = new AtomicInteger();
            CountDownLatch h2Start = new CountDownLatch(1);
            CountDownLatch h2Release = new CountDownLatch(1);
            ThreadPool satPool2 = track(ThreadPool.fixed("V3-TP05-ONCE", 1, 1));
            satPool2.setRejectHandler((p, r) -> {
                r.run();
                return false;
            });
            try {
                Future<?> b2 = satPool2.submit(() -> {
                    h2Start.countDown();
                    try {
                        h2Release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertTrue(h2Start.await(3, TimeUnit.SECONDS));
                satPool2.submit(() -> {});
                assertThrows(RejectedExecutionException.class, () -> satPool2.runAsync(() -> execCount.incrementAndGet()));
                assertEquals(1, execCount.get(), "misbehaving reject handler returning false after run must execute task at most once");
                h2Release.countDown();
                b2.get(3, TimeUnit.SECONDS);
            } finally {
                h2Release.countDown();
            }
        } finally {
            holdRelease.countDown();
            extRelease.countDown();
            external.shutdownNow();
        }
    }

    @Test
    void r4Tp06ApplyCoreTargetPermitRollbackAndControlWakeupBounded() throws Exception {
        // 1. applyCoreTarget rolls back logical target & returns false when prestart is completely permit-denied
        ResourceWatchman.BudgetGroup tightGroup = new ResourceWatchman.BudgetGroup("V3-TP06-GRP", 2);
        ThreadPool poolA = track(ThreadPool.adaptive("V3-TP06-A", 2, 2, 2, 2, 2, 8, 0, tightGroup));
        ThreadPool poolB = track(ThreadPool.adaptive("V3-TP06-B", 1, 1, 1, 2, 2, 8, 0, tightGroup));

        CountDownLatch aHeld = new CountDownLatch(2);
        CountDownLatch aRelease = new CountDownLatch(1);
        try {
            Future<?> aTask1 = poolA.submit(() -> {
                aHeld.countDown();
                try {
                    aRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Future<?> aTask2 = poolA.submit(() -> {
                aHeld.countDown();
                try {
                    aRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(aHeld.await(3, TimeUnit.SECONDS));
            assertEquals(2, tightGroup.activePermitCount());

            // Enqueue a real task onto poolB while tightGroup is full (2/2): worker start is permit-denied so task waits in queue.
            CompletableFuture<String> bPending = poolB.runAsync(() -> "b-recovered");
            assertEquals(1, poolB.runnableQueuedCount());

            // poolB has queued work and 0 workers, budgetGroup is full (2/2) -> growing core from 1 to 2 cannot prestart any worker -> must return false & roll back!
            assertFalse(poolB.applyCoreTarget(2, true),
                    "applyCoreTarget must return false when growth prestart is completely blocked by permits");
            assertEquals(1, poolB.getCorePoolSize(), "logical core must roll back on blocked growth prestart");

            // Release poolA and shut it down so both permits return -> poolB can now grow to 2 and drain bPending cleanly!
            aRelease.countDown();
            aTask1.get(3, TimeUnit.SECONDS);
            aTask2.get(3, TimeUnit.SECONDS);
            poolA.shutdown();
            assertTrue(poolA.awaitTermination(3, TimeUnit.SECONDS));
            waitUntil(() -> tightGroup.activePermitCount() <= 1, 3000);

            assertTrue(poolB.applyCoreTarget(2, true), "applyCoreTarget must succeed once budget permits release");
            assertEquals("b-recovered", bPending.get(3, TimeUnit.SECONDS));
        } finally {
            aRelease.countDown();
        }

        // 2. Priority offers trigger coalesced CONTROL_WAKEUP and keep raw backing nodes strictly bounded
        ThreadPool ctrlPool = track(ThreadPool.adaptive("V3-TP06-CTRL", 1, 1, 1, 1, 1, 64, 8, null));
        ThreadPool.ThreadQueue q = (ThreadPool.ThreadQueue) ctrlPool.getQueue();
        for (int i = 0; i < 8; i++) {
            ThreadPool.Task<Void> pt = ThreadPool.Task.adapt((Runnable) () -> {}, RunFlag.PRIORITY.flags(), null);
            assertTrue(q.offer(new ThreadPool.AsyncTaskRunnable<>(pt, new ThreadPool.PoolCompletableFuture<Void>(ctrlPool))));
        }
        assertTrue(q.rawBackingNodeCountForTest() <= 1,
                "coalesced control wakeup must stay <= 1 raw node in normal queue, got " + q.rawBackingNodeCountForTest());
        List<Runnable> drained = new ArrayList<>();
        q.drainTo(drained);
        assertEquals(8, drained.size(), "drainTo must strip CONTROL_WAKEUP marker and return only the 8 real tasks");
        assertEquals(0, q.rawBackingNodeCountForTest());
    }

    @Test
    void v3RestoredApisSupportManagedBlockingPartialRejectAndCancelPropagation() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        ResourceWatchmanTest.StubMetrics metrics = new ResourceWatchmanTest.StubMetrics();
        metrics.processCpu = 1.0D;
        metrics.systemCpu = 1.0D;
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(5000L);
            conf.setIdleSamplingMillis(60000L);
            conf.setManagedBlocking(true);
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            // 1. Inside 1-worker pool under 100% CPU, awaiting runAllAsync & runAnyAsync MUST trigger Managed Blocking (no deadlock!)
            ThreadPool pool = track(ThreadPool.adaptive("V3-AGG-MB", 1, 1, 1, 3, 4, 16, 0, null));
            long t0 = System.nanoTime();
            CompletableFuture<String> parentAll = pool.runAsync(() -> {
                List<org.rx.util.function.Func<Integer>> subs = new ArrayList<>();
                subs.add(() -> 10);
                subs.add(() -> 20);
                ThreadPool.MultiTaskFuture<Void, Integer> all = pool.runAllAsync(subs);
                all.getFuture().get(3, TimeUnit.SECONDS);
                return "sum=" + (all.getSubFutures()[0].get() + all.getSubFutures()[1].get());
            });
            assertEquals("sum=30", parentAll.get(3, TimeUnit.SECONDS));
            long allMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(allMs < 1500, "runAllAsync Managed Blocking should avoid starvation, took " + allMs + "ms");

            CompletableFuture<String> parentAny = pool.runAsync(() -> {
                List<org.rx.util.function.Func<String>> subs = new ArrayList<>();
                subs.add(() -> "winner");
                ThreadPool.MultiTaskFuture<String, String> any = pool.runAnyAsync(subs);
                return any.getFuture().get(3, TimeUnit.SECONDS);
            });
            assertEquals("winner", parentAny.get(3, TimeUnit.SECONDS));

            // 2. newCompletionService() explicit managedBlock inside 1-worker pool avoids starvation
            CompletableFuture<String> parentCs = pool.runAsync(() -> {
                java.util.concurrent.CompletionService<String> cs = pool.newCompletionService();
                cs.submit(() -> "cs-ok");
                return ThreadPool.managedBlock(ThreadPool.BlockReason.DEPENDENCY, pool, () -> cs.take().get(3, TimeUnit.SECONDS));
            });
            assertEquals("cs-ok", parentCs.get(3, TimeUnit.SECONDS));

            // 3. Aggregate future.cancel(true) propagates cancellation to subFutures
            ThreadPool cancelPool = track(ThreadPool.fixed("V3-AGG-CAN", 1, 8));
            CountDownLatch gate = new CountDownLatch(1);
            try {
                List<org.rx.util.function.Func<String>> subs = new ArrayList<>();
                subs.add(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return "a";
                });
                subs.add(() -> "b");
                ThreadPool.MultiTaskFuture<Void, String> mf = cancelPool.runAllAsync(subs);
                assertTrue(mf.getFuture().cancel(true));
                assertTrue(mf.getSubFutures()[1].isCancelled(), "aggregate cancel must propagate to pending subFutures");
            } finally {
                gate.countDown();
            }

            // 4. Partial rejection cancels already-submitted subFutures cleanly
            ThreadPool tinyPool = track(ThreadPool.fixed("V3-AGG-REJ", 1, 1));
            CountDownLatch bStart = new CountDownLatch(1);
            CountDownLatch bRel = new CountDownLatch(1);
            AtomicInteger executed = new AtomicInteger();
            try {
                Future<?> blocker = tinyPool.submit(() -> {
                    bStart.countDown();
                    try {
                        bRel.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertTrue(bStart.await(3, TimeUnit.SECONDS));

                List<org.rx.util.function.Func<String>> tooMany = new ArrayList<>();
                tooMany.add(() -> {
                    executed.incrementAndGet();
                    return "first";
                });
                tooMany.add(() -> {
                    executed.incrementAndGet();
                    return "second";
                });
                assertThrows(RejectedExecutionException.class, () -> tinyPool.runAllAsync(tooMany));
                bRel.countDown();
                blocker.get(3, TimeUnit.SECONDS);
                Thread.sleep(80);
                assertEquals(0, executed.get(), "partial rejection must cancel already-submitted subFuture before execution");
            } finally {
                bRel.countDown();
            }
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
