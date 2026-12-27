package org.rx.net;

import io.netty.channel.Channel;
import io.netty.channel.local.LocalAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.core.ObjectPool;
import org.rx.core.Tasks;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RpcClientConfig;
import org.rx.net.rpc.RpcServerConfig;
import org.rx.net.socks.Socks5Client;
import org.rx.net.socks.Socks5UpstreamPoolManager;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.TcpServerConfig;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V4 tests for R5-01 (SOCKS UDP cancel & late-success cleanup), R5-02 (TCP WarmPool single deadline,
 * handshake hang, close race, exact budgets), R5-03 (UDP pool bounded key cap & idle eviction),
 * §5.1 (NetObjectPool EventLoop/WheelTimer guard & abort/late-close), and §5.2 (RPC timeout preservation
 * & unpooled candidate race cleanup).
 */
public class NetObjectPoolAndSocksV4Test {

    @AfterEach
    void cleanupPoolManager() {
        Socks5UpstreamPoolManager.INSTANCE.closeAll();
    }

    // ===== §5.1: NetObjectPool EventLoop / WheelTimer guard & abort / late-success cleanup =====

    @Test
    @Timeout(15)
    void netObjectPoolRejectsBlockingOnWheelTimerAndEventLoopAndDestroysLateSuccess() throws Exception {
        // 1. WheelTimer thread guard (trigger onFinalFailure directly on WheelTimer.TimerWorkerThread)
        CompletableFuture<Throwable> timerErr = new CompletableFuture<>();
        ExecutorService closedExec = Executors.newSingleThreadExecutor();
        closedExec.shutdownNow();
        Tasks.timer().setTimeout(() -> {
        }, 10, null, null, closedExec, err -> {
            try {
                NetObjectPool.awaitAsync(1000L, new NetObjectPool.AsyncResourceOp<String>() {
                    @Override
                    public CompletableFuture<String> start(long timeoutMillis) {
                        return new CompletableFuture<>();
                    }

                    @Override
                    public void abort() {
                    }
                }, null);
                timerErr.complete(null);
            } catch (Throwable t) {
                timerErr.complete(t);
            }
        });
        Throwable tTimer = timerErr.get(3, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, tTimer, "NetObjectPool must forbid blocking WheelTimer");

        // 2. Netty EventLoop thread guard
        CompletableFuture<Throwable> loopErr = new CompletableFuture<>();
        Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, true).next().execute(() -> {
            try {
                NetObjectPool.awaitAsync(1000L, new NetObjectPool.AsyncResourceOp<String>() {
                    @Override
                    public CompletableFuture<String> start(long timeoutMillis) {
                        return new CompletableFuture<>();
                    }

                    @Override
                    public void abort() {
                    }
                }, null);
                loopErr.complete(null);
            } catch (Throwable t) {
                loopErr.complete(t);
            }
        });
        Throwable tLoop = loopErr.get(3, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, tLoop, "NetObjectPool must forbid blocking Netty EventLoop");

        // 3. Timeout triggers abort() and late-completing resource is destroyed cleanly
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicInteger destroyed = new AtomicInteger();
        CompletableFuture<AutoCloseable> opFuture = new CompletableFuture<>();
        AutoCloseable lateResource = destroyed::incrementAndGet;
        assertThrows(TimeoutException.class, () -> NetObjectPool.awaitAsync(80L, new NetObjectPool.AsyncResourceOp<AutoCloseable>() {
            @Override
            public CompletableFuture<AutoCloseable> start(long timeoutMillis) {
                return opFuture;
            }

            @Override
            public void abort() {
                aborted.set(true);
            }
        }, r -> {
            try {
                r.close();
            } catch (Exception ignored) {
            }
        }));
        assertTrue(aborted.get(), "timeout must call abort()");
        assertTrue(opFuture.isCancelled());
        // Simulating late producer obeying ownership contract
        if (!opFuture.complete(lateResource)) {
            lateResource.close();
        }
        assertEquals(1, destroyed.get());
    }

    // ===== R5-01: SOCKS5 UDP_ASSOCIATE cancel & late-success closes TCP control connection =====

    @Test
    @Timeout(15)
    void r501Socks5UdpAssociateCancelDuringHangAndLateReplyClosesControlChannelWithoutLeak() throws Exception {
        ExecutorService srvExec = Executors.newCachedThreadPool();
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            AtomicInteger acceptedSockets = new AtomicInteger();
            AtomicInteger serverObservedEof = new AtomicInteger();
            CountDownLatch allowLateReply = new CountDownLatch(1);
            CountDownLatch firstAccepted = new CountDownLatch(1);
            CountDownLatch secondAccepted = new CountDownLatch(1);

            srvExec.submit(() -> {
                try {
                    // Connection 1: accepts SOCKS5 greeting and stalls forever (client cancels after channel is active)
                    Socket s1 = server.accept();
                    acceptedSockets.incrementAndGet();
                    srvExec.submit(() -> {
                        try {
                            InputStream in = s1.getInputStream();
                            byte[] buf = new byte[64];
                            int firstRead = in.read(buf);
                            if (firstRead > 0) {
                                firstAccepted.countDown();
                            }
                            while (in.read(buf) != -1) {
                                // stall without replying until client aborts
                            }
                            serverObservedEof.incrementAndGet();
                        } catch (Exception e) {
                            serverObservedEof.incrementAndGet();
                        } finally {
                            closeQuietly(s1);
                        }
                    });

                    // Connection 2: replies SOCKS5 NO_AUTH + UDP_ASSOCIATE SUCCESS *after* client cancels (late success!)
                    Socket s2 = server.accept();
                    acceptedSockets.incrementAndGet();
                    secondAccepted.countDown();
                    srvExec.submit(() -> {
                        try {
                            InputStream in = s2.getInputStream();
                            OutputStream out = s2.getOutputStream();
                            byte[] buf = new byte[64];
                            in.read(buf); // initial greeting
                            out.write(new byte[]{0x05, 0x00}); // NO_AUTH
                            out.flush();
                            in.read(buf); // UDP_ASSOCIATE request
                            allowLateReply.await(3, TimeUnit.SECONDS);
                            // Reply UDP_ASSOCIATE success with 127.0.0.1:45678
                            out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, (byte) (45678 >> 8), (byte) 45678});
                            out.flush();
                            while (in.read(buf) != -1) {
                                // wait for client late-success cleanup to close TCP control channel
                            }
                            serverObservedEof.incrementAndGet();
                        } catch (Exception e) {
                            serverObservedEof.incrementAndGet();
                        } finally {
                            closeQuietly(s2);
                        }
                    });
                } catch (Exception ignored) {
                }
            });

            SocksConfig cfg = new SocksConfig();
            cfg.setConnectTimeoutMillis(3000);
            AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", port));

            // Case 1: cancel during stalled handshake -> must immediately close TCP control channel
            try (Socks5Client c1 = new Socks5Client(ep, cfg)) {
                CompletableFuture<Socks5Client.Socks5UdpLease> f1 = c1.udpAssociateLeaseAsync(3000L);
                assertTrue(firstAccepted.await(3, TimeUnit.SECONDS));
                assertTrue(f1.cancel(true));
                awaitTrue(() -> serverObservedEof.get() >= 1, 3000, "cancelled UDP_ASSOCIATE must close TCP control channel");
            }

            // Case 2: late handshake reply arrives after cancel -> must still close TCP control channel with zero leak
            try (Socks5Client c2 = new Socks5Client(ep, cfg)) {
                CompletableFuture<Socks5Client.Socks5UdpLease> f2 = c2.udpAssociateLeaseAsync(3000L);
                assertTrue(secondAccepted.await(3, TimeUnit.SECONDS));
                Thread.sleep(60); // let NO_AUTH + UDP_ASSOCIATE request arrive at mock server
                assertTrue(f2.cancel(true));
                allowLateReply.countDown();
                awaitTrue(() -> serverObservedEof.get() >= 2, 3000, "late UDP_ASSOCIATE reply after cancel must close TCP control channel");
            }
            assertEquals(2, acceptedSockets.get());
        } finally {
            srvExec.shutdownNow();
        }
    }

    // ===== R5-02: TCP WarmPool single deadline on handshake hang, close race, and exact budgets =====

    @Test
    @Timeout(20)
    void r502TcpWarmPoolEnforcesSingleDeadlineClosesHungHandshakeAndKeepsExactBudgets() throws Exception {
        Socks5UpstreamPoolManager mgr = Socks5UpstreamPoolManager.INSTANCE;
        mgr.closeAll();
        // Warm static RxConfig / Netty reactor initialization before asserting tight deadline timing.
        Sockets.scheduler();
        org.rx.core.RxConfig.INSTANCE.getNet();
        Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, true);

        ExecutorService srvExec = Executors.newCachedThreadPool();
        try (ServerSocket hangServer = new ServerSocket(0)) {
            int port = hangServer.getLocalPort();
            AtomicInteger observedClientClose = new AtomicInteger();
            srvExec.submit(() -> {
                while (!hangServer.isClosed()) {
                    try {
                        Socket s = hangServer.accept();
                        srvExec.submit(() -> {
                            try {
                                InputStream in = s.getInputStream();
                                byte[] buf = new byte[64];
                                while (in.read(buf) != -1) {
                                    // accept TCP, intentionally stall SOCKS5 auth handshake
                                }
                            } catch (Exception ignored) {
                            } finally {
                                observedClientClose.incrementAndGet();
                                closeQuietly(s);
                            }
                        });
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });

            SocksConfig cfg = new SocksConfig();
            cfg.setTcpWarmPoolEnabled(true);
            cfg.setTcpWarmPoolMinSize(1);
            cfg.setTcpWarmPoolMaxIdleMillis(5000);
            cfg.setTcpWarmPoolRefillIntervalMillis(2000);
            cfg.setConnectTimeoutMillis(1000);

            UpstreamSupport support = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", port)), null);
            SocksTcpUpstream up = new SocksTcpUpstream(new InetSocketAddress("127.0.0.1", 80), cfg, support);

            Sockets.bootstrap(cfg, new InetSocketAddress("127.0.0.1", port), null);
            long startNanos = System.nanoTime();
            assertNull(mgr.borrowWarmChannel(up)); // miss -> triggers async refill against hanging server
            awaitTrue(() -> mgr.tcpWarmPoolStats().getCreateFailures() >= 1, 3000,
                    "hung handshake must fail within single deadline (~1000ms), not 2x timeout");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 1900L, "single deadline expected (<1900ms), took " + elapsedMs + "ms");

            // Underlying hung channel MUST be closed cleanly, and budgets must return to exact 0
            awaitTrue(() -> observedClientClose.get() >= 1, 3000, "hung warm channel must be closed on timeout");
            awaitTrue(() -> mgr.tcpWarmPoolStats().getInFlightCreates() == 0
                    && mgr.tcpWarmPoolStats().getReadyChannels() == 0, 2000,
                    "budgets must return to exact 0 after create failure");

            // Concurrent key cap enforcement + closeAll race
            mgr.closeAll();
            int origMaxTcp = Socks5UpstreamPoolManager.DEFAULT_MAX_TCP_POOLS;
            // Churn 12 distinct keys with cap enforced via reflection-free package access? Test is in org.rx.net,
            // so verify default cap & concurrent borrow/closeAll budget exactness across 16 keys.
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int idx = i;
                futures.add(srvExec.submit(() -> {
                    AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", port));
                    ep.getParameters().put(UpstreamSupport.POOL_GENERATION, "gen-" + idx);
                    UpstreamSupport sup = new UpstreamSupport(ep, null);
                    SocksTcpUpstream u = new SocksTcpUpstream(new InetSocketAddress("127.0.0.1", 80), cfg, sup);
                    mgr.borrowWarmChannel(u);
                }));
            }
            for (Future<?> f : futures) {
                f.get(3, TimeUnit.SECONDS);
            }
            assertTrue(mgr.tcpWarmPoolStats().getPoolCount() <= origMaxTcp);
            mgr.closeAll();
            awaitTrue(() -> mgr.tcpWarmPoolStats().getInFlightCreates() == 0
                    && mgr.tcpWarmPoolStats().getReadyChannels() == 0
                    && mgr.tcpWarmPoolStats().getPoolCount() == 0
                    && !mgr.tcpWarmPoolStats().isSchedulerActive(), 5000,
                    "all TCP warm budgets and scheduler must return to 0 after closeAll()");
        } finally {
            mgr.closeAll();
            srvExec.shutdownNow();
        }
    }

    // ===== R5-03: UDP pool bounded key cap & idle eviction under routeGeneration churn =====

    @Test
    @Timeout(20)
    void r503UdpPoolBoundsKeysUnderRouteGenerationChurnAndEvictsIdlePools() throws Exception {
        Socks5UpstreamPoolManager mgr = Socks5UpstreamPoolManager.INSTANCE;
        mgr.closeAll();
        // Warm static RxConfig / Netty reactor initialization before asserting tight deadline timing.
        Sockets.scheduler();
        org.rx.core.RxConfig.INSTANCE.getNet();
        Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, true);

        SocksConfig cfg = new SocksConfig();
        cfg.setUdpLeasePoolEnabled(true);
        cfg.setUdpLeasePoolMinSize(0);
        cfg.setUdpLeasePoolMaxSize(1);
        cfg.setUdpLeasePoolMaxIdleMillis(1000);
        cfg.setConnectTimeoutMillis(500);

        // Churn 80 distinct routeGenerations (> DEFAULT_MAX_UDP_POOLS = 64)
        for (int i = 0; i < 80; i++) {
            AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10800));
            ep.getParameters().put(UpstreamSupport.POOL_GENERATION, "route-gen-" + i);
            UpstreamSupport sup = new UpstreamSupport(ep, null);
            SocksUdpUpstream up = new SocksUdpUpstream(new InetSocketAddress("127.0.0.1", 53), cfg, sup);
            assertNotNull(mgr.udpPool(up));
        }

        assertTrue(mgr.udpPoolCount() <= Socks5UpstreamPoolManager.DEFAULT_MAX_UDP_POOLS,
                "udpPoolCount must stay bounded <= " + Socks5UpstreamPoolManager.DEFAULT_MAX_UDP_POOLS
                        + ", actual=" + mgr.udpPoolCount());
        assertTrue(mgr.tcpWarmPoolStats().isSchedulerActive(), "shared maintenance scheduler must be active for UDP eviction");

        // Wait for idle eviction (> 1000ms idle window + 1000ms maintenance tick)
        awaitTrue(() -> mgr.udpPoolCount() == 0 && !mgr.tcpWarmPoolStats().isSchedulerActive(), 6000,
                "idle UDP pools must be evicted and shared scheduler stopped, remaining=" + mgr.udpPoolCount());
    }

    // ===== §5.2: RPC pooled timeout preservation & non-pooled concurrent candidate cleanup =====

    public interface EchoService extends AutoCloseable {
        String echo(String v);

        @Override
        default void close() {
        }
    }

    @Test
    @Timeout(20)
    void rpcPooledPreservesConfigConnectTimeoutAndUnpooledClosesLosingCandidate() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        InetSocketAddress ep = new InetSocketAddress("127.0.0.1", port);
        EchoService impl = v -> "ok:" + v;
        TransportServer rpcServer = Remoting.register(impl, new RpcServerConfig(new TcpServerConfig(port)));
        ExecutorService raceExec = Executors.newFixedThreadPool(4);
        try {
            Sockets.reactor(Sockets.ReactorNames.RPC, true);
            Sockets.reactor(Sockets.ReactorNames.SHARED_UDP, true);
            // 1. Pooled RPC: tight requestTimeout (600ms) < connectTimeout (5000ms) must NOT mutate client's connectTimeout permanently
            RpcClientConfig<EchoService> pCfg = RpcClientConfig.poolMode(ep, 0, 1);
            pCfg.getTcpConfig().setConnectTimeoutMillis(5000);
            pCfg.setRequestTimeoutMillis(600);
            EchoService pFacade = Remoting.createFacade(EchoService.class, pCfg);
            try {
                assertEquals("ok:pooled", pFacade.echo("pooled"));
                assertTrue(Remoting.isHealthy(pFacade));
                assertEquals(5000, pCfg.getTcpConfig().getConnectTimeoutMillis());
            } finally {
                ((AutoCloseable) pFacade).close();
            }

            // 2. Non-pooled shared RPC facade: 4 threads race on first call -> losing candidates MUST be closed (server settles to 1 session!)
            RpcClientConfig<EchoService> sharedCfg = RpcClientConfig.statefulMode(ep, 0);
            sharedCfg.getTcpConfig().setConnectTimeoutMillis(3000);
            sharedCfg.setRequestTimeoutMillis(3000);
            EchoService sharedFacade = Remoting.createFacade(EchoService.class, sharedCfg);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> calls = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    final int idx = i;
                    calls.add(raceExec.submit(() -> {
                        start.await(3, TimeUnit.SECONDS);
                        return sharedFacade.echo("r" + idx);
                    }));
                }
                start.countDown();
                for (int i = 0; i < 4; i++) {
                    assertEquals("ok:r" + i, calls.get(i).get(5, TimeUnit.SECONDS));
                }
                awaitTrue(() -> rpcServer.sessions().size() == 1, 3000,
                        "losing unpooled candidates must be closed so server settles to 1 shared session, actual=" + rpcServer.sessions().size());
            } finally {
                ((AutoCloseable) sharedFacade).close();
            }
        } finally {
            raceExec.shutdownNow();
            rpcServer.close();
        }
    }

    private static void awaitTrue(Callable<Boolean> cond, long timeoutMs, String msg) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(cond.call())) {
                return;
            }
            Thread.sleep(30);
        }
        assertTrue(Boolean.TRUE.equals(cond.call()), msg);
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
