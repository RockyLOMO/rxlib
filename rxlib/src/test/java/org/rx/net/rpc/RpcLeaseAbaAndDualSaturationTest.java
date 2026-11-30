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
import org.rx.bean.FlagsEnum;
import org.rx.core.EventArgs;
import org.rx.core.RunFlag;
import org.rx.core.Tasks;
import org.rx.core.ThreadPool;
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
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.transport.core.TransportSession;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * V3 integration tests for:
 * <ul>
 *     <li>R4-OP-01: RPC {@link org.rx.core.ObjectPool.Lease} cross-generation ABA safety (no identity map, no raw fallback).</li>
 *     <li>R4-OP-02: RPC factory borrow remaining-deadline enforcement.</li>
 *     <li>R4-TP-02: Net + Global dual-pool saturation guarantees termination of NTP timeout, PeerUdpPuncher deadline,
 *         Remoting COMPUTE_ARGS timeout, and AbstractTcpReconnectClient retry without blocking WheelTimer.</li>
 * </ul>
 */
public class RpcLeaseAbaAndDualSaturationTest {

    // ===== R4-OP-01: RPC ClientLease ABA protection =====

    @Test
    void r4Op01RpcClientLeaseProtectsAcrossGenerationsAgainstLateDuplicateReturn() throws Exception {
        LocalAddress addr = new LocalAddress("v3-rpc-aba-" + UUID.randomUUID());
        TransportServer server = new TransportServer(TransportConfig.pureTcpServer(0));
        server.startLocal(addr);

        RpcClientConfig<Object> cfg = RpcClientConfig.localCarrier(addr, null);
        cfg.setMinPoolSize((short) 0);
        cfg.setMaxPoolSize((short) 1);
        RpcTransportClientPoolImpl clientPool = new RpcTransportClientPoolImpl(cfg);
        try {
            // Generation 1: Borrower A borrows lease1
            org.rx.core.ObjectPool.Lease<TransportClient> leaseA = clientPool.borrowLease();
            TransportClient client1 = leaseA.get();
            assertNotNull(client1);
            assertTrue(client1.isConnected());
            assertEquals(1, clientPool.pool.borrowedSize());

            // Borrower A recycles normally
            leaseA.recycle();
            assertEquals(0, clientPool.pool.borrowedSize());
            assertEquals(1, clientPool.pool.idleSize());

            // Generation 2: Borrower B borrows the SAME underlying TransportClient
            org.rx.core.ObjectPool.Lease<TransportClient> leaseB = clientPool.borrowLease();
            assertSame(client1, leaseB.get(), "expected pooled reuse of same underlying TransportClient");
            assertEquals(1, clientPool.pool.borrowedSize());
            assertEquals(0, clientPool.pool.idleSize());

            // Borrower A executes late duplicate recycle() AND discard() -> MUST be complete no-op, NEVER affect B!
            leaseA.recycle();
            leaseA.discard();
            assertEquals(1, clientPool.pool.borrowedSize(), "late duplicate leaseA return/discard must not decrement B's borrow");
            assertEquals(0, clientPool.pool.idleSize());
            assertTrue(leaseB.get().isConnected(), "B's underlying TransportClient must stay connected");

            // Borrower B cleanly recycles -> returns to idle
            leaseB.recycle();
            assertEquals(0, clientPool.pool.borrowedSize());
            assertEquals(1, clientPool.pool.idleSize());
            assertTrue(client1.isConnected());
            // Verify original connectTimeoutMillis is preserved on the pooled TransportClient
            assertEquals(cfg.getTcpConfig().getConnectTimeoutMillis(),
                    client1.getConfig().getTcpClientConfig().getConnectTimeoutMillis());
        } finally {
            clientPool.close();
            server.close();
        }
    }

    // ===== R4-OP-02: RPC factory tight borrow deadline =====

    @Test
    void r4Op02RpcPoolRespectsTightBorrowDeadlineInsteadOfFullConnectTimeout() {
        // Non-existent local address fails fast or respects tight borrow timeout without waiting 5s
        RpcClientConfig<Object> cfg = RpcClientConfig.poolMode(new InetSocketAddress("192.0.2.1", 65000), 0, 1);
        cfg.setMinPoolSize((short) 0);
        cfg.setMaxPoolSize((short) 1);
        cfg.getTcpConfig().setConnectTimeoutMillis(5000);
        cfg.setRequestTimeoutMillis(220);

        RpcTransportClientPoolImpl clientPool = new RpcTransportClientPoolImpl(cfg);
        try {
            long start = System.nanoTime();
            assertThrows(Throwable.class, clientPool::borrowLease);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 2500L,
                    "RPC borrow must honor tight request/borrow deadline (~220ms) instead of 5000ms connectTimeout, took " + elapsedMs + "ms");
        } finally {
            clientPool.close();
        }
    }

    // ===== R4-TP-02: Dual-pool (Net + Global) saturation termination & WheelTimer non-blocking =====

    @Test
    void r4Tp02DualPoolSaturationTerminatesNtpPuncherRemotingAndReconnectWithoutStallingWheelTimer() throws Exception {
        // Warm up Fury codec & pools BEFORE saturating so cold JIT does not outlast tight 150ms timeouts
        TransportConfig rpcServerCfg = TransportConfig.pureTcpServer(0);
        rpcServerCfg.getTcpServerConfig().setConnectTimeoutMillis(180);
        TransportServer rpcServer = new TransportServer(rpcServerCfg);
        RpcServerConfig rpcSrvConf = new RpcServerConfig(rpcServerCfg);
        rpcSrvConf.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        RemotingCodec codec = rpcSrvConf.getCodecFactory().newCodec();
        EventMessage warmupMsg = new EventMessage("v3Warmup", EventFlag.COMPUTE_ARGS);
        warmupMsg.eventArgs = EventArgs.EMPTY;
        ByteBuf warmupBuf = codec.encode(UnpooledByteBufAllocator.DEFAULT, warmupMsg);
        warmupBuf.release();

        // Ensure both shared pools are initialized and any prior test's background work has settled before saturating
        ThreadPool netPool = Sockets.scheduler();
        ThreadPool globalPool = Tasks.pool();
        long settleDeadline = System.currentTimeMillis() + 3000L;
        while ((netPool.getActiveCount() > 0 || globalPool.getActiveCount() > 0)
                && System.currentTimeMillis() < settleDeadline) {
            Thread.sleep(20);
        }

        CountDownLatch releaseSaturation = new CountDownLatch(1);
        List<Future<?>> saturationHandles = new ArrayList<>();

        // Allocate an unresponsive closed UDP port on localhost
        int deadUdpPort;
        try (DatagramSocket ds = new DatagramSocket(0)) {
            deadUdpPort = ds.getLocalPort();
        }
        InetSocketAddress deadUdp = new InetSocketAddress("127.0.0.1", deadUdpPort);

        NtpClient ntpClient = new NtpClient();
        AdaptiveUdpPort punchPort = AdaptiveUdpPort.bindShared(new InetSocketAddress("127.0.0.1", 0));
        PeerUdpPuncher puncher = new PeerUdpPuncher();
        PeerUdpPuncher.LocalUdpBinding binding = new PeerUdpPuncher.LocalUdpBinding(
                "v3-sat", punchPort, AddressFamily.IPV4, "127.0.0.1", CandidateType.LAN, false);
        puncher.attachToBinding(binding, null);

        CountDownLatch releaseBlockingUserCb = new CountDownLatch(1);
        CountDownLatch blockingUserCbEntered = new CountDownLatch(1);

        int prevGlobalMax = org.rx.core.RxConfig.INSTANCE.getThreadPool().getGlobalMaxThreads();
        try {
            // Cap globalMaxThreads so ResourceWatchman cannot expand Net/Global out of saturation mid-test,
            // guaranteeing deterministic dual-pool rejection into Tasks.dispatchFinalization.
            org.rx.core.RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(4);
            // Saturate BOTH Net (workers + normal + priority queue) and Global (workers + normal queue)
            for (int round = 0; round < 4; round++) {
                saturatePool(netPool, true, releaseSaturation, saturationHandles);
                saturatePool(globalPool, false, releaseSaturation, saturationHandles);
                if (netPool.getQueue().remainingCapacity() == 0 && globalPool.getQueue().remainingCapacity() == 0) {
                    break;
                }
                Thread.sleep(30);
            }

            // Confirm both pools reject new submissions while saturated
            assertFalse(netPool.tryExecute(() -> {}), "Net pool should be saturated");
            assertFalse(globalPool.tryExecute(() -> {}), "Global pool should be saturated");

            // 1. NtpClient pending request timeout MUST complete exceptionally even when both pools are saturated!
            ntpClient.setTimeoutMillis(120);
            CompletableFuture<org.rx.net.ntp.NtpResult> ntpFuture = ntpClient.getTimeAsync(deadUdp);
            // Attach a deliberately blocking user continuation to prove WheelTimer is NOT blocked by it!
            ntpFuture.whenComplete((res, ex) -> {
                if (ex != null) {
                    blockingUserCbEntered.countDown();
                    try {
                        releaseBlockingUserCb.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            // 2. PeerUdpPuncher deadline MUST settle even when both pools are saturated!
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 0x33);
            EndpointCandidate deadCand = new EndpointCandidate(AddressFamily.IPV4, "127.0.0.1", deadUdpPort,
                    Protocol.UDP, CandidateType.LAN, "dead", System.currentTimeMillis(), 10_000L, false);
            PeerUdpPuncher.UdpCandidatePair pair = new PeerUdpPuncher.UdpCandidatePair(
                    binding, deadCand, deadCand.toSocketAddress(), 100);
            CompletableFuture<PeerUdpPuncher.VerifiedUdpPath> punchFuture = puncher.startPunchSession(
                    9001L, key, System.currentTimeMillis() + 180L,
                    Collections.singletonList(pair), 1, 1, 100L, 180L, 4096L, 0L, null);

            // 3. Remoting COMPUTE_ARGS timeout MUST clean contextMap & complete computedPromise under dual saturation!
            Remoting.ServerBean serverBean = new Remoting.ServerBean(rpcSrvConf, codec, rpcServer);
            Remoting.ServerBean.EventBean eventBean = new Remoting.ServerBean.EventBean();
            Channel mockCh = mock(Channel.class);
            when(mockCh.alloc()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
            TransportSession computingSub = mock(TransportSession.class);
            when(computingSub.isConnected()).thenReturn(true);
            when(computingSub.channel()).thenReturn(mockCh);
            when(computingSub.attr(Remoting.HANDSHAKE_META_KEY)).thenReturn(new MetadataMessage(1));
            when(computingSub.remoteEndpoint()).thenReturn(new InetSocketAddress("127.0.0.1", 19001));
            doAnswer(inv -> {
                ((ByteBuf) inv.getArgument(0)).release();
                return null;
            }).when(computingSub).send(any(ByteBuf.class));
            TransportSession callerSess = mock(TransportSession.class);
            when(callerSess.isConnected()).thenReturn(true);
            when(callerSess.channel()).thenReturn(mockCh);
            when(callerSess.remoteEndpoint()).thenReturn(new InetSocketAddress("127.0.0.1", 19002));
            doAnswer(inv -> {
                ((ByteBuf) inv.getArgument(0)).release();
                return null;
            }).when(callerSess).send(any(ByteBuf.class));
            eventBean.subscribe.add(computingSub);
            EventMessage computeMsg = new EventMessage("v3SatEvent", EventFlag.PUBLISH);
            computeMsg.eventArgs = EventArgs.EMPTY;
            Remoting.dispatchPublishComputeAsync(serverBean, eventBean, computeMsg, callerSess, rpcServer);
            assertEquals(1, eventBean.contextMap.size(), "expected active COMPUTE_ARGS context");

            // 4. AbstractTcpReconnectClient retry under dual saturation MUST terminate connectPromise cleanly!
            DefaultEventLoopGroup localGroup = new DefaultEventLoopGroup(1);
            CountDownLatch reconnectFailureCb = new CountDownLatch(1);
            class TestReconnectClient extends AbstractTcpReconnectClient {
                @Override
                protected boolean isShouldReconnect() {
                    return true;
                }

                @Override
                protected SocketAddress resolveConnectEndpoint(boolean reconnect) {
                    return new LocalAddress("non-existent-v3-" + UUID.randomUUID());
                }

                @Override
                protected void onConnectFailure(SocketAddress endpoint, boolean reconnect, Throwable cause) {
                    reconnectFailureCb.countDown();
                }

                @Override
                protected void dispose() {
                }

                CompletableFuture<Void> triggerConnect(Bootstrap b) {
                    return beginConnect(b);
                }
            }
            TestReconnectClient reconnectClient = new TestReconnectClient();
            Bootstrap localBootstrap = new Bootstrap()
                    .group(localGroup)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                        }
                    });
            CompletableFuture<Void> reconnectFuture = reconnectClient.triggerConnect(localBootstrap);

            try {
                // Verify NTP, Puncher, Remoting COMPUTE_ARGS, and Reconnect ALL terminate cleanly under dual saturation!
                assertTrue(blockingUserCbEntered.await(3, TimeUnit.SECONDS),
                        "NTP timeout callback must fire off-timer under dual-pool saturation");
                assertThrows(ExecutionException.class, () -> ntpFuture.get(3, TimeUnit.SECONDS));
                assertTrue(ntpFuture.isCompletedExceptionally());

                assertNull(punchFuture.get(3, TimeUnit.SECONDS), "PeerUdpPuncher deadline must settle cleanly under dual saturation");
                long lingerDeadline = System.currentTimeMillis() + 3000L;
                while (puncher.activeSessionCount() > 0 && System.currentTimeMillis() < lingerDeadline) {
                    Thread.sleep(15);
                }
                assertEquals(0, puncher.activeSessionCount(), "PeerUdpPuncher linger cleanup must remove session under dual saturation");

                long computeWaitDeadline = System.currentTimeMillis() + 3000L;
                while (!eventBean.contextMap.isEmpty() && System.currentTimeMillis() < computeWaitDeadline) {
                    Thread.sleep(15);
                }
                assertTrue(eventBean.contextMap.isEmpty(),
                        "Remoting COMPUTE_ARGS contextMap must drain cleanly under dual-pool saturation");

                assertTrue(reconnectFailureCb.await(3, TimeUnit.SECONDS),
                        "AbstractTcpReconnectClient retry failure callback must fire under dual saturation");
                assertThrows(ExecutionException.class, () -> reconnectFuture.get(3, TimeUnit.SECONDS));

                // 5. While NTP's user callback is STILL BLOCKED on releaseBlockingUserCb, WheelTimer MUST keep advancing!
                ExecutorService timerVerifyExec = Executors.newSingleThreadExecutor();
                try {
                    CountDownLatch timerAlive = new CountDownLatch(1);
                    long t0 = System.nanoTime();
                    Tasks.timer().setTimeout(() -> timerAlive.countDown(), 20L, null, null, timerVerifyExec);
                    assertTrue(timerAlive.await(1, TimeUnit.SECONDS),
                            "WheelTimer thread MUST stay responsive while user failure callback is blocked");
                    long tickMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                    assertTrue(tickMs < 600, "WheelTimer tick latency must stay low, got " + tickMs + "ms");
                } finally {
                    timerVerifyExec.shutdownNow();
                }
            } finally {
                reconnectClient.close();
                localGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
                rpcServer.close();
            }
        } finally {
            org.rx.core.RxConfig.INSTANCE.getThreadPool().setGlobalMaxThreads(prevGlobalMax);
            releaseBlockingUserCb.countDown();
            releaseSaturation.countDown();
            for (Future<?> f : saturationHandles) {
                f.cancel(true);
            }
            // Wait briefly for shared pools to drain cleanly
            long drainDeadline = System.currentTimeMillis() + 3000L;
            while ((!netPool.getQueue().isEmpty() || !globalPool.getQueue().isEmpty())
                    && System.currentTimeMillis() < drainDeadline) {
                Thread.sleep(15);
            }
            puncher.close();
            punchPort.close();
            ntpClient.close();
        }
    }

    private static void saturatePool(ThreadPool pool, boolean alsoFillPriority, CountDownLatch release,
                                     List<Future<?>> handles) throws Exception {
        java.util.concurrent.atomic.AtomicInteger blockedWorkers = new java.util.concurrent.atomic.AtomicInteger();
        Runnable blocker = () -> {
            blockedWorkers.incrementAndGet();
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            // Fill workers + normal queue using non-blocking tryExecute
            int maxAttempts = Math.max(2, pool.getMaximumPoolSize()) + Math.max(1024, pool.getQueue().remainingCapacity() + 512);
            int consecutiveRejects = 0;
            for (int i = 0; i < maxAttempts && consecutiveRejects < 4; i++) {
                if (pool.tryExecute(blocker)) {
                    consecutiveRejects = 0;
                } else {
                    consecutiveRejects++;
                }
            }
            if (alsoFillPriority) {
                for (int i = 0; i < 256; i++) {
                    try {
                        handles.add(pool.run(() -> {
                            blockedWorkers.incrementAndGet();
                            try {
                                release.await(15, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }, null, RunFlag.PRIORITY.flags()));
                    } catch (RejectedExecutionException e) {
                        break;
                    }
                }
            }
            // Wait until every live worker in the pool is genuinely parked inside OUR blocker (not a prior test's task)
            // AND both normal and priority queues are completely full.
            if (blockedWorkers.get() >= pool.getPoolSize() && pool.getQueue().remainingCapacity() == 0) {
                boolean prioFull = true;
                if (alsoFillPriority) {
                    try {
                        handles.add(pool.run(() -> {
                            blockedWorkers.incrementAndGet();
                            try {
                                release.await(15, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }, null, RunFlag.PRIORITY.flags()));
                        prioFull = false;
                    } catch (RejectedExecutionException expected) {
                        prioFull = true;
                    }
                }
                if (prioFull && pool.getQueue().remainingCapacity() == 0 && blockedWorkers.get() >= pool.getPoolSize()) {
                    return;
                }
            }
            Thread.sleep(25);
        }
    }
}
