package org.rx.net.rpc;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.core.*;
import org.rx.net.EndpointCandidate;
import org.rx.net.EndpointCandidate.AddressFamily;
import org.rx.net.EndpointCandidate.CandidateType;
import org.rx.net.EndpointCandidate.Protocol;
import org.rx.net.Sockets;
import org.rx.net.ntp.NtpClient;
import org.rx.net.rendezvous.PeerUdpPuncher;
import org.rx.net.rpc.protocol.EventFlag;
import org.rx.net.rpc.protocol.EventMessage;
import org.rx.net.rpc.protocol.MetadataMessage;
import org.rx.net.rss.tcp.AdaptiveUdpPort;
import org.rx.net.transport.AbstractTcpReconnectClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.transport.core.TransportSession;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * V5 simplified Finalizer (R6-01) and shared-pool shutdown protection verification:
 * <ol>
 *     <li>Shared Global/Net pools ignore external shutdown/shutdownNow (both direct and ExecutorService wrappers),
 *         while user-created ThreadPools shut down cleanly.</li>
 *     <li>Transient dual-pool + 1024-slot finalizer saturation recovers cleanly: normal path has zero permit gates,
 *         internal state (RPC contextMap, UDP punch sessions/pairs, SERIAL chains) cleans immediately without blocking
 *         WheelTimer, and bounded non-blocking retries deliver user completions once the finalizer drains.</li>
 *     <li>Permanent finalizer deadlock + retry exhaustion: records exhaustion metrics, keeps WheelTimer fast, cleans
 *         internal SERIAL chain so subsequent same-ID tasks continue running once pool recovers, and explicitly verifies
 *         the V5 boundary that user callbacks on a permanently deadlocked finalizer may not complete.</li>
 * </ol>
 */
public class FinalizerSaturationV4Test {

    static final class TestReconnectClient extends AbstractTcpReconnectClient {
        @Override
        protected boolean isShouldReconnect() {
            return !isClosed();
        }

        @Override
        protected SocketAddress resolveConnectEndpoint(boolean reconnect) {
            return new LocalAddress("v5-r601-missing-" + UUID.randomUUID());
        }

        @Override
        protected void dispose() {
        }

        CompletableFuture<Void> triggerConnect(Bootstrap b) {
            return beginConnect(b);
        }
    }

    @Test
    @Timeout(15)
    void sharedPoolsIgnoreExternalShutdownWhileCustomPoolsShutDownNormally() throws Exception {
        ThreadPool global = Tasks.pool();
        ThreadPool net = Sockets.scheduler();
        ExecutorService globalWrap = Tasks.executor();
        ExecutorService netWrap = Sockets.executor();

        global.shutdown();
        assertTrue(global.shutdownNow().isEmpty());
        net.shutdown();
        assertTrue(net.shutdownNow().isEmpty());
        globalWrap.shutdown();
        assertTrue(globalWrap.shutdownNow().isEmpty());
        netWrap.shutdown();
        assertTrue(netWrap.shutdownNow().isEmpty());

        assertFalse(global.isShutdown());
        assertFalse(net.isShutdown());
        assertFalse(globalWrap.isShutdown());
        assertFalse(netWrap.isShutdown());
        assertEquals(42, global.runAsync(() -> 42).get(3, TimeUnit.SECONDS));
        assertEquals(99, net.runAsync(() -> 99).get(3, TimeUnit.SECONDS));
        assertEquals(7, globalWrap.submit(() -> 7).get(3, TimeUnit.SECONDS));
        assertEquals(8, netWrap.submit(() -> 8).get(3, TimeUnit.SECONDS));

        ThreadPool custom = ThreadPool.fixed("V5-CUSTOM-SHUT", 1, 8);
        assertEquals("ok", custom.runAsync(() -> "ok").get(3, TimeUnit.SECONDS));
        custom.shutdown();
        assertTrue(custom.isShutdown());
        assertTrue(custom.awaitTermination(3, TimeUnit.SECONDS));
        assertThrows(RejectedExecutionException.class, () -> custom.runAsync(() -> "after"));
    }

    @Test
    @Timeout(30)
    void r601TransientTripleSaturationCleansInternalStateAndRecoversViaBoundedRetry() throws Exception {
        TransportConfig rpcServerCfg = TransportConfig.pureTcpServer(0);
        rpcServerCfg.getTcpServerConfig().setConnectTimeoutMillis(300);
        TransportServer rpcServer = new TransportServer(rpcServerCfg);
        RpcServerConfig rpcSrvConf = new RpcServerConfig(rpcServerCfg);
        rpcSrvConf.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        RemotingCodec codec = rpcSrvConf.getCodecFactory().newCodec();
        EventMessage warmup = new EventMessage("v5Warmup", EventFlag.COMPUTE_ARGS);
        warmup.eventArgs = EventArgs.EMPTY;
        ByteBuf warmupBuf = codec.encode(UnpooledByteBufAllocator.DEFAULT, warmup);
        warmupBuf.release();

        ThreadPool netPool = Sockets.scheduler();
        ThreadPool globalPool = Tasks.pool();
        waitUntil(() -> netPool.getActiveCount() == 0 && globalPool.getActiveCount() == 0
                && Tasks.finalizerQueueSize() == 0 && Tasks.finalizerPendingRetries() == 0, 3000L);

        ThreadPool serialPool = ThreadPool.fixed("V5-SER-REC", 1, 1);

        CountDownLatch releasePools = new CountDownLatch(1);
        CountDownLatch releaseFinalizerWorkers = new CountDownLatch(1);
        CountDownLatch finalizerWorkersBlocked = new CountDownLatch(2);
        List<Future<?>> poolBlockers = new ArrayList<>();
        DefaultEventLoopGroup localGroup = new DefaultEventLoopGroup(1);
        NtpClient ntpClient = new NtpClient();
        ntpClient.setTimeoutMillis(300);
        int deadUdpPort;
        try (DatagramSocket ds = new DatagramSocket(0)) {
            deadUdpPort = ds.getLocalPort();
        }
        InetSocketAddress deadUdp = new InetSocketAddress("127.0.0.1", deadUdpPort);

        AdaptiveUdpPort punchPort = AdaptiveUdpPort.bindShared(new InetSocketAddress("127.0.0.1", 0));
        PeerUdpPuncher puncher = new PeerUdpPuncher();
        PeerUdpPuncher.LocalUdpBinding binding = new PeerUdpPuncher.LocalUdpBinding(
                "v5-r601", punchPort, AddressFamily.IPV4, "127.0.0.1", CandidateType.LAN, false);
        puncher.attachToBinding(binding, null);
        TestReconnectClient reconnectClient = new TestReconnectClient();

        int prevGlobalMax = RxConfig.INSTANCE.getThreadPool().getGlobalMaxThreads();
        try {
            RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(4);

            Remoting.ServerBean serverBean = new Remoting.ServerBean(rpcSrvConf, codec, rpcServer);
            Remoting.ServerBean.EventBean eventBean = new Remoting.ServerBean.EventBean();
            Channel mockCh = mock(Channel.class);
            when(mockCh.alloc()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
            TransportSession computingSub = mock(TransportSession.class);
            when(computingSub.isConnected()).thenReturn(true);
            when(computingSub.channel()).thenReturn(mockCh);
            when(computingSub.attr(Remoting.HANDSHAKE_META_KEY)).thenReturn(new MetadataMessage(1));
            when(computingSub.remoteEndpoint()).thenReturn(new InetSocketAddress("127.0.0.1", 31001));
            doAnswer(inv -> {
                ((ByteBuf) inv.getArgument(0)).release();
                return null;
            }).when(computingSub).send(any(ByteBuf.class));
            TransportSession callerSess = mock(TransportSession.class);
            when(callerSess.isConnected()).thenReturn(true);
            when(callerSess.channel()).thenReturn(mockCh);
            when(callerSess.remoteEndpoint()).thenReturn(new InetSocketAddress("127.0.0.1", 31002));
            doAnswer(inv -> {
                ((ByteBuf) inv.getArgument(0)).release();
                return null;
            }).when(callerSess).send(any(ByteBuf.class));
            eventBean.subscribe.add(computingSub);
            Bootstrap failingBootstrap = new Bootstrap()
                    .group(localGroup)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                        }
                    });
            byte[] punchKey = new byte[32];
            java.util.Arrays.fill(punchKey, (byte) 0x55);
            EndpointCandidate deadCand = new EndpointCandidate(AddressFamily.IPV4, "127.0.0.1", deadUdpPort,
                    Protocol.UDP, CandidateType.LAN, "dead", System.currentTimeMillis(), 10_000L, false);
            PeerUdpPuncher.UdpCandidatePair pair = new PeerUdpPuncher.UdpCandidatePair(
                    binding, deadCand, deadCand.toSocketAddress(), 100);

            // Start 5 operations WITHOUT any FinalizationPermit overhead
            CompletableFuture<org.rx.net.ntp.NtpResult> admittedNtp = ntpClient.getTimeAsync(deadUdp);
            CompletableFuture<PeerUdpPuncher.VerifiedUdpPath> admittedPunch = puncher.startPunchSession(
                    909101L, punchKey, System.currentTimeMillis() + 450L,
                    Collections.singletonList(pair), 1, 1, 200L, 450L, 4096L, 0L, null);
            EventMessage pubMsg = new EventMessage("v5Evt", EventFlag.PUBLISH);
            pubMsg.eventArgs = EventArgs.EMPTY;
            Remoting.dispatchPublishComputeAsync(serverBean, eventBean, pubMsg, callerSess, rpcServer);
            assertEquals(1, eventBean.contextMap.size());
            Remoting.ServerBean.EventContext rpcCtx = eventBean.contextMap.values().iterator().next();
            CompletableFuture<Void> admittedReconnect = reconnectClient.triggerConnect(failingBootstrap);

            CountDownLatch serialFirstStarted = new CountDownLatch(1);
            CountDownLatch releaseSerialFirst = new CountDownLatch(1);
            Object serialId = "v5-serial-rec";
            CompletableFuture<String> serialFirst = serialPool.runSerialAsync(() -> {
                serialFirstStarted.countDown();
                releaseSerialFirst.await(15, TimeUnit.SECONDS);
                return "s1";
            }, serialId);
            assertTrue(serialFirstStarted.await(3, TimeUnit.SECONDS));
            CompletableFuture<String> serialSecond = serialPool.runSerialAsync(() -> "s2", serialId);

            // Saturate Global, Net, AND block both finalizer threads + fill all 1024 JDK queue slots
            for (int round = 0; round < 4; round++) {
                saturatePool(netPool, true, releasePools, poolBlockers);
                saturatePool(globalPool, false, releasePools, poolBlockers);
                if (netPool.getQueue().remainingCapacity() == 0 && globalPool.getQueue().remainingCapacity() == 0) {
                    break;
                }
                Thread.sleep(20);
            }

            for (int i = 0; i < 2; i++) {
                assertTrue(Tasks.dispatchFinalization(() -> {
                    finalizerWorkersBlocked.countDown();
                    try {
                        releaseFinalizerWorkers.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            assertTrue(finalizerWorkersBlocked.await(3, TimeUnit.SECONDS));

            int filled = 0;
            while (Tasks.dispatchFinalization(() -> {})) {
                filled++;
                if (filled > 2000) {
                    fail("finalizer queue must remain bounded at 1024");
                }
            }
            assertEquals(1024, Tasks.finalizerQueueSize(), "JDK bounded queue must sit at 1024");

            Future<?> serialQueueFiller = serialPool.submit(() -> {
                try {
                    releasePools.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
            releaseSerialFirst.countDown();
            assertEquals("s1", serialFirst.get(3, TimeUnit.SECONDS));

            // Critical finalization while full -> runs O(1) internal cleanup immediately & enters bounded retry
            AtomicBoolean cleanupRan = new AtomicBoolean();
            AtomicInteger deliveryCount = new AtomicInteger();
            AtomicBoolean ranOnTimer = new AtomicBoolean();
            assertTrue(Tasks.dispatchCriticalFinalization(
                    () -> cleanupRan.set(true),
                    () -> {
                        ranOnTimer.set(WheelTimer.isTimerThread());
                        deliveryCount.incrementAndGet();
                    },
                    "v5-transient-retry"));
            assertTrue(cleanupRan.get(), "internal cleanup must run immediately");
            assertEquals(0, deliveryCount.get(), "user delivery must NOT run inline while finalizer is full");

            // Wait for timeouts to fire while saturated; verify WheelTimer latency stays low
            Thread.sleep(500);
            ExecutorService timerVerifyExec = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch timerProbe = new CountDownLatch(1);
                AtomicLong timerDelayMs = new AtomicLong();
                long probeStart = System.nanoTime();
                Tasks.timer().setTimeout(() -> {
                    timerDelayMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probeStart));
                    timerProbe.countDown();
                }, 25, null, null, timerVerifyExec);
                assertTrue(timerProbe.await(2, TimeUnit.SECONDS));
                assertTrue(timerDelayMs.get() < 500L, "WheelTimer must stay fast, got " + timerDelayMs.get() + "ms");
            } finally {
                timerVerifyExec.shutdownNow();
            }

            // Internal cleanup for RPC & UDP punch completes BEFORE finalizer unblocks
            waitUntil(() -> eventBean.contextMap.isEmpty() && puncher.activeSessionCount() == 0, 3000L);
            assertTrue(eventBean.contextMap.isEmpty(), "RPC contextMap cleaned immediately");
            assertEquals(0, puncher.activeSessionCount(), "UDP punch activeSessions cleaned immediately");
            assertEquals(0, puncher.trackedPairCount(), "UDP punch trackedPairCount cleaned immediately");

            // Recover finalizer & pools -> bounded retries MUST deliver all completions (at most once)
            releaseFinalizerWorkers.countDown();
            releasePools.countDown();

            ExecutionException ntpEx = assertThrows(ExecutionException.class, () -> admittedNtp.get(6, TimeUnit.SECONDS));
            assertTrue(ntpEx.getCause() instanceof TimeoutException);
            assertNull(admittedPunch.get(6, TimeUnit.SECONDS));
            assertTrue(rpcCtx.computedPromise.await(6, TimeUnit.SECONDS));
            assertTrue(rpcCtx.computedPromise.isSuccess());
            ExecutionException recEx = assertThrows(ExecutionException.class, () -> admittedReconnect.get(6, TimeUnit.SECONDS));
            assertNotNull(recEx.getCause());
            try {
                assertEquals("s2", serialSecond.get(6, TimeUnit.SECONDS));
            } catch (ExecutionException serEx) {
                assertTrue(serEx.getCause() instanceof RejectedExecutionException);
            }

            waitUntil(() -> deliveryCount.get() >= 1 && Tasks.finalizerQueueSize() == 0 && Tasks.finalizerPendingRetries() == 0, 5000L);
            assertEquals(1, deliveryCount.get(), "at-most-once user delivery via bounded retry");
            assertFalse(ranOnTimer.get(), "user delivery must NEVER run on WheelTimer");
            assertTrue(Tasks.finalizerRetriedCount() >= 1);
            assertEquals(0, Tasks.finalizerQueueSize());
            assertEquals(0, Tasks.finalizerPendingRetries());

            serialQueueFiller.cancel(true);
        } finally {
            RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(prevGlobalMax);
            releaseFinalizerWorkers.countDown();
            releasePools.countDown();
            for (Future<?> f : poolBlockers) {
                f.cancel(true);
            }
            serialPool.shutdownNow();
            reconnectClient.close();
            puncher.close();
            punchPort.close();
            ntpClient.close();
            rpcServer.close();
            localGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(30)
    void r601PermanentFinalizerBlockExhaustsRetriesWithoutBlockingTimerOrStuckSerialChain() throws Exception {
        ThreadPool netPool = Sockets.scheduler();
        ThreadPool globalPool = Tasks.pool();
        waitUntil(() -> netPool.getActiveCount() == 0 && globalPool.getActiveCount() == 0
                && Tasks.finalizerQueueSize() == 0 && Tasks.finalizerPendingRetries() == 0, 3000L);

        ThreadPool serialPoolA = ThreadPool.fixed("V5-SER-EXH-A", 1, 2);
        ThreadPool serialPoolB = ThreadPool.fixed("V5-SER-EXH-B", 1, 1);
        CountDownLatch releasePools = new CountDownLatch(1);
        CountDownLatch releaseFinalizerWorkers = new CountDownLatch(1);
        CountDownLatch finalizerBlocked = new CountDownLatch(2);
        List<Future<?>> poolBlockers = new ArrayList<>();
        int prevGlobalMax = RxConfig.INSTANCE.getThreadPool().getGlobalMaxThreads();
        try {
            RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(4);

            // Saturate Global so serialPoolB cannot fall back to Global
            for (int round = 0; round < 3; round++) {
                saturatePool(globalPool, false, releasePools, poolBlockers);
                if (globalPool.getQueue().remainingCapacity() == 0) {
                    break;
                }
                Thread.sleep(20);
            }
            // Permanently block BOTH finalizer threads and fill all 1024 slots
            for (int i = 0; i < 2; i++) {
                assertTrue(Tasks.dispatchFinalization(() -> {
                    finalizerBlocked.countDown();
                    try {
                        releaseFinalizerWorkers.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            assertTrue(finalizerBlocked.await(3, TimeUnit.SECONDS));
            while (Tasks.dispatchFinalization(() -> {})) {
                // fill 1024 queue
            }

            // Completely saturate serialPoolB BEFORE s1 finishes: 1 running + 1 queued blocker
            CountDownLatch bWorkerBlocked = new CountDownLatch(1);
            CountDownLatch releaseBBlockers = new CountDownLatch(1);
            Future<?> bRunning = serialPoolB.submit(() -> {
                bWorkerBlocked.countDown();
                try {
                    releaseBBlockers.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
            assertTrue(bWorkerBlocked.await(3, TimeUnit.SECONDS));
            Future<?> bQueued = serialPoolB.submit(() -> {
                try {
                    releaseBBlockers.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });

            long exhaustedBefore = Tasks.finalizerExhaustedCount();
            long droppedBefore = Tasks.finalizerDroppedCount();

            // Submit s1 on serialPoolA and s2 (same serialId) targeting already-saturated serialPoolB!
            Object serialId = "v5-serial-exhaust-key";
            CountDownLatch s1Started = new CountDownLatch(1);
            CountDownLatch releaseS1 = new CountDownLatch(1);
            CompletableFuture<String> s1 = serialPoolA.runSerialAsync(() -> {
                s1Started.countDown();
                releaseS1.await(10, TimeUnit.SECONDS);
                return "s1";
            }, serialId);
            assertTrue(s1Started.await(3, TimeUnit.SECONDS));
            CompletableFuture<String> s2 = serialPoolB.runSerialAsync(() -> "s2", serialId);

            releaseS1.countDown();
            assertEquals("s1", s1.get(3, TimeUnit.SECONDS));

            // Wait for s2's WheelTimer serial continuation retries + finalizer bounded retries to exhaust
            waitUntil(() -> Tasks.finalizerExhaustedCount() > exhaustedBefore && Tasks.finalizerPendingRetries() == 0, 8000L);
            assertTrue(Tasks.finalizerDroppedCount() > droppedBefore, "dropped metric must increment");
            assertTrue(Tasks.finalizerExhaustedCount() > exhaustedBefore, "exhausted metric must increment");

            // Explicit V5 boundary: s2's userFuture may remain incomplete because finalizer workers are deadlocked,
            // YET internal SerialChain MUST have been unblocked so a new task s3 on the SAME serialId executes cleanly!
            releaseBBlockers.countDown();
            bRunning.get(3, TimeUnit.SECONDS);
            bQueued.get(3, TimeUnit.SECONDS);
            CompletableFuture<String> s3 = serialPoolB.runSerialAsync(() -> "s3-after-exhaustion", serialId);
            assertEquals("s3-after-exhaustion", s3.get(3, TimeUnit.SECONDS),
                    "same-ID SERIAL chain must NOT stay permanently jammed after finalizer exhaustion");
        } finally {
            RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(prevGlobalMax);
            releaseFinalizerWorkers.countDown();
            releasePools.countDown();
            for (Future<?> f : poolBlockers) {
                f.cancel(true);
            }
            serialPoolA.shutdownNow();
            serialPoolB.shutdownNow();
            waitUntil(() -> Tasks.finalizerQueueSize() == 0 && Tasks.finalizerPendingRetries() == 0, 5000L);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    private static void saturatePool(ThreadPool pool, boolean alsoFillPriority, CountDownLatch release, List<Future<?>> handles) {
        org.rx.util.function.Action blocker = () -> {
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        for (int i = 0; i < 4096; i++) {
            CompletableFuture<Void> f = pool.tryRunAsync(blocker, null, null);
            if (f.isCompletedExceptionally()) {
                break;
            }
            handles.add(f);
        }
        if (alsoFillPriority) {
            for (int i = 0; i < 256; i++) {
                CompletableFuture<Void> f = pool.tryRunAsync(blocker, null, RunFlag.PRIORITY.flags());
                if (f.isCompletedExceptionally()) {
                    break;
                }
                handles.add(f);
            }
        }
    }
}
