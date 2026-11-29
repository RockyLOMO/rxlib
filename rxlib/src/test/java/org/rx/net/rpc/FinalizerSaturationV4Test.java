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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * V4 tests for R5-05: triple saturation (Global pool + Net pool + BOTH finalizer workers blocked & 1024 queue full)
 * covering SERIAL, NTP, UDP punch, RPC COMPUTE_ARGS, and AbstractTcpReconnectClient.
 */
public class FinalizerSaturationV4Test {

    static final class TestReconnectClient extends AbstractTcpReconnectClient {
        @Override
        protected boolean isShouldReconnect() {
            return !isClosed();
        }

        @Override
        protected SocketAddress resolveConnectEndpoint(boolean reconnect) {
            return new LocalAddress("v4-r505-missing-" + UUID.randomUUID());
        }

        @Override
        protected void dispose() {
        }

        CompletableFuture<Void> triggerConnect(Bootstrap b) {
            return beginConnect(b);
        }
    }

    @Test
    @Timeout(30)
    void r505TripleSaturationPreservesAdmittedFinalizationsRejectsNewOverflowAndKeepsWheelTimerFast() throws Exception {
        // Warm up Fury codec before saturation
        TransportConfig rpcServerCfg = TransportConfig.pureTcpServer(0);
        rpcServerCfg.getTcpServerConfig().setConnectTimeoutMillis(350);
        TransportServer rpcServer = new TransportServer(rpcServerCfg);
        RpcServerConfig rpcSrvConf = new RpcServerConfig(rpcServerCfg);
        rpcSrvConf.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        RemotingCodec codec = rpcSrvConf.getCodecFactory().newCodec();
        EventMessage warmup = new EventMessage("v4Warmup", EventFlag.COMPUTE_ARGS);
        warmup.eventArgs = EventArgs.EMPTY;
        ByteBuf warmupBuf = codec.encode(UnpooledByteBufAllocator.DEFAULT, warmup);
        warmupBuf.release();

        ThreadPool netPool = Sockets.scheduler();
        ThreadPool globalPool = Tasks.pool();
        long settleDeadline = System.currentTimeMillis() + 3000L;
        while ((netPool.getActiveCount() > 0 || globalPool.getActiveCount() > 0 || Tasks.finalizerOccupiedSlots() > 0)
                && System.currentTimeMillis() < settleDeadline) {
            Thread.sleep(20);
        }

        ThreadPool serialPool = ThreadPool.fixed("V4-SER", 1, 1);

        CountDownLatch releasePools = new CountDownLatch(1);
        CountDownLatch releaseFinalizerWorkers = new CountDownLatch(1);
        CountDownLatch finalizerWorkersBlocked = new CountDownLatch(2);
        List<Future<?>> poolBlockers = new ArrayList<>();
        DefaultEventLoopGroup localGroup = new DefaultEventLoopGroup(1);
        NtpClient ntpClient = new NtpClient();
        ntpClient.setTimeoutMillis(350);
        int deadUdpPort;
        try (DatagramSocket ds = new DatagramSocket(0)) {
            deadUdpPort = ds.getLocalPort();
        }
        InetSocketAddress deadUdp = new InetSocketAddress("127.0.0.1", deadUdpPort);

        AdaptiveUdpPort punchPort = AdaptiveUdpPort.bindShared(new InetSocketAddress("127.0.0.1", 0));
        PeerUdpPuncher puncher = new PeerUdpPuncher();
        PeerUdpPuncher.LocalUdpBinding binding = new PeerUdpPuncher.LocalUdpBinding(
                "v4-r505", punchPort, AddressFamily.IPV4, "127.0.0.1", CandidateType.LAN, false);
        puncher.attachToBinding(binding, null);
        TestReconnectClient reconnectClient = new TestReconnectClient();

        int prevGlobalMax = RxConfig.INSTANCE.getThreadPool().getGlobalMaxThreads();
        try {
            RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(4);

            // Prepare Mockito mocks & Netty bootstrap BEFORE starting timed operations so cold JIT/Mockito init
            // never outlasts the pre-admitted timeouts before Step 2 saturates the pools!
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
            java.util.Arrays.fill(punchKey, (byte) 0x44);
            EndpointCandidate deadCand = new EndpointCandidate(AddressFamily.IPV4, "127.0.0.1", deadUdpPort,
                    Protocol.UDP, CandidateType.LAN, "dead", System.currentTimeMillis(), 10_000L, false);
            PeerUdpPuncher.UdpCandidatePair pair = new PeerUdpPuncher.UdpCandidatePair(
                    binding, deadCand, deadCand.toSocketAddress(), 100);

            // ===== Step 1: Pre-admit all 5 critical operations (they reserve FinalizationPermits!) =====
            // 1a. NTP request
            CompletableFuture<org.rx.net.ntp.NtpResult> admittedNtp = ntpClient.getTimeAsync(deadUdp);

            // 1b. UDP Punch session
            CompletableFuture<PeerUdpPuncher.VerifiedUdpPath> admittedPunch = puncher.startPunchSession(
                    909001L, punchKey, System.currentTimeMillis() + 500L,
                    Collections.singletonList(pair), 1, 1, 200L, 500L, 4096L, 0L, null);

            // 1c. RPC COMPUTE_ARGS
            EventMessage pubMsg = new EventMessage("v4Evt", EventFlag.PUBLISH);
            pubMsg.eventArgs = EventArgs.EMPTY;
            Remoting.dispatchPublishComputeAsync(serverBean, eventBean, pubMsg, callerSess, rpcServer);
            assertEquals(1, eventBean.contextMap.size());
            Remoting.ServerBean.EventContext rpcCtx = eventBean.contextMap.values().iterator().next();

            // 1d. Reconnect client (will fail LocalAddress connect and enter scheduleRetry with reserved permit)
            CompletableFuture<Void> admittedReconnect = reconnectClient.triggerConnect(failingBootstrap);

            // 1e. SERIAL chain on tiny serialPool
            CountDownLatch serialFirstStarted = new CountDownLatch(1);
            CountDownLatch releaseSerialFirst = new CountDownLatch(1);
            Object serialId = "v4-serial-key";
            CompletableFuture<String> serialFirst = serialPool.runSerialAsync(() -> {
                serialFirstStarted.countDown();
                releaseSerialFirst.await(15, TimeUnit.SECONDS);
                return "s1";
            }, serialId);
            assertTrue(serialFirstStarted.await(3, TimeUnit.SECONDS));
            CompletableFuture<String> serialSecond = serialPool.runSerialAsync(() -> "s2", serialId);

            assertTrue(Tasks.finalizerActivePermits() >= 4,
                    "admitted critical operations must hold reserved finalization permits, got " + Tasks.finalizerActivePermits());

            // ===== Step 2: Saturate Global, Net, AND block BOTH finalizer workers + fill all remaining 1024 slots =====
            for (int round = 0; round < 4; round++) {
                saturatePool(netPool, true, releasePools, poolBlockers);
                saturatePool(globalPool, false, releasePools, poolBlockers);
                if (netPool.getQueue().remainingCapacity() == 0 && globalPool.getQueue().remainingCapacity() == 0) {
                    break;
                }
                Thread.sleep(20);
            }

            // Block BOTH finalizer worker threads (max 2 daemon threads)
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
            assertTrue(finalizerWorkersBlocked.await(3, TimeUnit.SECONDS), "both finalizer workers must be blocked");

            // Fill EVERY remaining unreserved slot in the 1024-slot finalizer queue!
            int filledGeneral = 0;
            while (Tasks.dispatchFinalization(() -> {})) {
                filledGeneral++;
                if (filledGeneral > 2000) {
                    fail("finalizer queue must remain strictly bounded at 1024");
                }
            }
            assertTrue(Tasks.isFinalizerSaturated(), "finalizer must now be at 1024/1024 capacity");
            assertEquals(1024, Tasks.finalizerOccupiedSlots(), "occupiedSlots must be exact 1024");

            // Fill serialPool's 1-slot queue, then let serialFirst finish so serialSecond hits continuation retry & finalizer
            Future<?> serialQueueFiller = serialPool.submit(() -> {
                try {
                    releasePools.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
            releaseSerialFirst.countDown();
            assertEquals("s1", serialFirst.get(3, TimeUnit.SECONDS));

            // ===== Step 3: Verify admission rejection for NEW requests while 1024/1024 saturated =====
            CompletableFuture<org.rx.net.ntp.NtpResult> rejectedNtp = ntpClient.getTimeAsync(deadUdp);
            assertTrue(rejectedNtp.isCompletedExceptionally(), "new NTP request must fail fast when finalizer is 1024/1024 full");

            CompletableFuture<PeerUdpPuncher.VerifiedUdpPath> rejectedPunch = puncher.startPunchSession(
                    909002L, punchKey, System.currentTimeMillis() + 5000L,
                    Collections.singletonList(pair), 1, 1, 80L, 200L, 4096L, 0L, null);
            assertTrue(rejectedPunch.isCompletedExceptionally(), "new UDP punch must fail fast when finalizer is 1024/1024 full");

            assertThrows(RejectedExecutionException.class,
                    () -> serialPool.runSerialAsync(() -> "new-serial-rejected", "v4-new-key"),
                    "new SERIAL on saturated pool + saturated finalizer must reject");

            // Unreserved critical finalization enters bounded retry without blocking WheelTimer
            AtomicBoolean unreservedCleanupRan = new AtomicBoolean();
            AtomicBoolean unreservedDelivered = new AtomicBoolean();
            AtomicBoolean unreservedRanOnTimer = new AtomicBoolean();
            assertTrue(Tasks.dispatchCriticalFinalization(
                    null,
                    () -> unreservedCleanupRan.set(true),
                    () -> {
                        unreservedRanOnTimer.set(WheelTimer.isTimerThread());
                        unreservedDelivered.set(true);
                    },
                    "v4-unreserved-retry"));
            assertTrue(unreservedCleanupRan.get(), "internal cleanup must run immediately");
            assertFalse(unreservedDelivered.get(), "must NOT run userDelivery inline while finalizer is full");

            // ===== Step 4: Wait for WheelTimer timeouts to fire & measure WheelTimer responsiveness =====
            Thread.sleep(600);
            ExecutorService timerVerifyExec = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch timerProbe = new CountDownLatch(1);
                AtomicLong timerDelayMs = new AtomicLong();
                long probeStart = System.nanoTime();
                Tasks.timer().setTimeout(() -> {
                    timerDelayMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probeStart));
                    timerProbe.countDown();
                }, 25, null, null, timerVerifyExec);
                assertTrue(timerProbe.await(2, TimeUnit.SECONDS), "WheelTimer must NEVER stall under triple saturation");
                assertTrue(timerDelayMs.get() < 500L, "WheelTimer latency must stay low, got " + timerDelayMs.get() + "ms");
            } finally {
                timerVerifyExec.shutdownNow();
            }

            // Internal cleanup for pre-admitted RPC COMPUTE & Puncher MUST already be done (zero leaked map entries!)
            long cleanDeadline = System.currentTimeMillis() + 4000L;
            while ((!eventBean.contextMap.isEmpty() || puncher.activeSessionCount() > 0)
                    && System.currentTimeMillis() < cleanDeadline) {
                Thread.sleep(30);
            }
            assertTrue(eventBean.contextMap.isEmpty(), "RPC COMPUTE_ARGS contextMap must be cleaned immediately on timeout");
            assertEquals(0, puncher.activeSessionCount(), "UDP punch activeSessions must be cleaned immediately on timeout");
            assertEquals(0, puncher.trackedPairCount(), "UDP punch trackedPairCount must return to 0");

            // ===== Step 5: Release blocked finalizer workers & pools -> ALL admitted futures + retry MUST complete! =====
            releaseFinalizerWorkers.countDown();
            releasePools.countDown();

            // 1. Pre-admitted NTP future MUST complete with TimeoutException (NOT lost!)
            ExecutionException ntpEx = assertThrows(ExecutionException.class,
                    () -> admittedNtp.get(6, TimeUnit.SECONDS));
            assertTrue(ntpEx.getCause() instanceof TimeoutException,
                    "admitted NTP must complete with TimeoutException, got " + ntpEx.getCause());

            // 2. Pre-admitted UDP punch future MUST complete (NOT lost!)
            assertNull(admittedPunch.get(6, TimeUnit.SECONDS));

            // 3. Pre-admitted RPC COMPUTE_ARGS promise MUST complete (NOT lost!)
            assertTrue(rpcCtx.computedPromise.await(6, TimeUnit.SECONDS));
            assertTrue(rpcCtx.computedPromise.isSuccess());

            // 4. Pre-admitted reconnect future MUST complete exceptionally (NOT lost!)
            ExecutionException recEx = assertThrows(ExecutionException.class,
                    () -> admittedReconnect.get(6, TimeUnit.SECONDS));
            assertNotNull(recEx.getCause());

            // 5. Pre-admitted SERIAL continuation MUST complete (either executed or RejectedExecutionException — NEVER pending!)
            try {
                assertEquals("s2", serialSecond.get(6, TimeUnit.SECONDS));
            } catch (ExecutionException serEx) {
                assertTrue(serEx.getCause() instanceof RejectedExecutionException,
                        "serial continuation failure must be RejectedExecutionException, got " + serEx.getCause());
            }

            // 6. Unreserved bounded retry MUST deliver off WheelTimer once queue drains
            long retryDeadline = System.currentTimeMillis() + 5000L;
            while (!unreservedDelivered.get() && System.currentTimeMillis() < retryDeadline) {
                Thread.sleep(20);
            }
            assertTrue(unreservedDelivered.get(), "bounded retry must deliver once finalizer drains");
            assertFalse(unreservedRanOnTimer.get(), "userDelivery must NEVER run on WheelTimer thread");
            assertTrue(Tasks.finalizerRetriedCount() >= 1);

            serialQueueFiller.cancel(true);
            // Finalizer counters return to clean idle state
            long drainDeadline = System.currentTimeMillis() + 5000L;
            while ((Tasks.finalizerOccupiedSlots() > 0 || Tasks.finalizerPendingRetries() > 0)
                    && System.currentTimeMillis() < drainDeadline) {
                Thread.sleep(20);
            }
            assertEquals(0, Tasks.finalizerOccupiedSlots(), "finalizer occupiedSlots must return to 0");
            assertEquals(0, Tasks.finalizerPendingRetries(), "finalizer pendingRetries must return to 0");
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
