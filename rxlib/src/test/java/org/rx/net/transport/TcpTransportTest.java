package org.rx.net.transport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.local.LocalAddress;
import io.netty.util.ResourceLeakDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.rpc.FuryRemotingCodecFactory;
import org.rx.net.rpc.RemotingCodec;
import org.rx.net.rpc.protocol.MethodMessage;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.transport.core.TransportSession;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-TCP Transport Core tests migrated from legacy TcpClient / DefaultTcpClient / TcpServer.
 * Covers sync/async connect failures, capacity limit, heartbeat without polluting application receive handler,
 * reconnect, explicit business codec encode/decode with ByteBuf ownership, security mode boundaries,
 * LocalAddress virtual carrier, concurrency, and reconnect cause logging.
 */
class TcpTransportTest {
    static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    @Timeout(10)
    void connectFailureCompletesSynchronouslyAndAsynchronously() throws Exception {
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", freePort());

        TransportConfig syncConfig = TransportConfig.pureTcpClient(endpoint);
        syncConfig.getTcpClientConfig().setEnableReconnect(false);
        syncConfig.getTcpClientConfig().setConnectTimeoutMillis(5000);
        TransportClient syncClient = new TransportClient(syncConfig);
        try {
            long start = System.nanoTime();
            TimeoutException ex = assertThrows(TimeoutException.class, () -> syncClient.connect(endpoint));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsed < syncConfig.getTcpClientConfig().getConnectTimeoutMillis() - 500L,
                    "连接失败应早于 connectTimeoutMillis 返回，而不是等满超时, elapsed=" + elapsed);
            assertNotNull(ex.getCause(), "失败原因应透传给调用方");
        } finally {
            syncClient.close();
        }

        TransportConfig asyncConfig = TransportConfig.pureTcpClient(endpoint);
        asyncConfig.getTcpClientConfig().setEnableReconnect(false);
        asyncConfig.getTcpClientConfig().setConnectTimeoutMillis(5000);
        TransportClient asyncClient = new TransportClient(asyncConfig);
        try {
            Future<Void> future = asyncClient.connectAsync(endpoint);
            awaitTrue(future::isDone, asyncConfig.getTcpClientConfig().getConnectTimeoutMillis(),
                    "异步连接失败后 future 必须结束");
            ExecutionException ex = assertThrows(ExecutionException.class, future::get);
            assertNotNull(ex.getCause(), "异步失败原因应透传给调用方");
        } finally {
            asyncClient.close();
        }
    }

    @Test
    @Timeout(15)
    void serverCapacityLimitRejectsOverflowConnections() throws Exception {
        int port = freePort();
        TransportConfig serverCfg = TransportConfig.pureTcpServer(port);
        serverCfg.getTcpServerConfig().setCapacity(1);

        AtomicInteger connectedCount = new AtomicInteger();
        TransportServer server = new TransportServer(serverCfg);
        server.onConnected.add((s, e) -> connectedCount.incrementAndGet());
        server.start();
        assertEquals(0, server.udpPort(), "pureTcpServer must create zero UDP sockets");

        InetSocketAddress ep = new InetSocketAddress("127.0.0.1", port);
        TransportConfig firstCfg = TransportConfig.pureTcpClient(ep);
        firstCfg.getTcpClientConfig().setConnectTimeoutMillis(2000);
        TransportConfig secondCfg = TransportConfig.pureTcpClient(ep);
        secondCfg.getTcpClientConfig().setConnectTimeoutMillis(1200);

        try (TransportClient first = new TransportClient(firstCfg);
             TransportClient second = new TransportClient(secondCfg)) {
            first.connect(ep);
            awaitTrue(() -> server.sessions().size() == 1, 2000, "首个连接应成功注册");
            long firstSessionId = first.session().sessionId();

            assertThrows(Exception.class, () -> second.connect(ep), "超出容量的连接应被拒绝");
            awaitTrue(() -> server.sessions().size() == 1, 2000, "超出容量的连接不应进入 sessions");
            assertEquals(1, connectedCount.get(), "容量满时不应再触发 onConnected");
            assertNotNull(server.getSession(firstSessionId), "已接入连接应保持在 sessions 中");
        } finally {
            server.close();
        }
    }

    @Test
    @Timeout(15)
    void pureTcpHeartbeatUpdatesStateWithoutPollutingReceiveHandler() throws Exception {
        int port = freePort();
        TransportConfig serverCfg = TransportConfig.pureTcpServer(port);
        serverCfg.getTcpServerConfig().setHeartbeatTimeout(4);
        TransportConfig clientCfg = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", port));
        clientCfg.getTcpClientConfig().setHeartbeatTimeout(2);

        AtomicInteger appFramesOnServer = new AtomicInteger();
        AtomicInteger appFramesOnClient = new AtomicInteger();
        AtomicReference<TransportSession> serverSession = new AtomicReference<>();

        try (TransportServer server = new TransportServer(serverCfg);
             TransportClient client = new TransportClient(clientCfg)) {
            server.onConnected.add((s, e) -> serverSession.set(e.getValue()));
            server.setReceiveHandler((s, buf) -> appFramesOnServer.incrementAndGet());
            client.setReceiveHandler((s, buf) -> appFramesOnClient.incrementAndGet());

            server.start();
            assertEquals(0, server.udpPort());
            client.connect(new InetSocketAddress("127.0.0.1", port));

            awaitTrue(() -> client.session() != null && client.session().lastHeartbeatMillis() > 0L
                            && client.session().heartbeatRttMillis() >= 0L
                            && serverSession.get() != null && serverSession.get().lastHeartbeatMillis() > 0L,
                    6000, "heartbeat ping/pong should update lastHeartbeatMillis & RTT");
            assertEquals(0, appFramesOnServer.get(), "heartbeat frames must not leak to server receiveHandler");
            assertEquals(0, appFramesOnClient.get(), "heartbeat frames must not leak to client receiveHandler");
        }
    }

    @Test
    @Timeout(20)
    void pureTcpExplicitBusinessCodecBidirectionalByteBufAndZeroLeak() throws Exception {
        ResourceLeakDetector.Level prevLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        int port = freePort();
        TransportConfig serverCfg = TransportConfig.pureTcpServer(port);
        TransportConfig clientCfg = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", port));
        RemotingCodec codec = FuryRemotingCodecFactory.createDefault().newCodec();

        BlockingQueue<MethodMessage> replies = new LinkedBlockingQueue<>();
        CountDownLatch sessionReadyLatch = new CountDownLatch(1);
        try (TransportServer server = new TransportServer(serverCfg);
             TransportClient client = new TransportClient(clientCfg)) {
            server.setReceiveHandler((session, frame) -> {
                try {
                    MethodMessage req = (MethodMessage) codec.decode(frame);
                    MethodMessage resp = new MethodMessage(req.id, req.methodName, null, req.traceId);
                    resp.returnValue = "echo:" + req.parameters[0];
                    ByteBuf out = codec.encode(PooledByteBufAllocator.DEFAULT, resp);
                    session.send(out);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            client.onSessionReady.add((s, e) -> sessionReadyLatch.countDown());
            client.setReceiveHandler((session, frame) -> {
                try {
                    Object decoded = codec.decode(frame);
                    replies.offer((MethodMessage) decoded);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            server.start();
            assertEquals(0, server.udpPort(), "pure TCP mode creates zero UDP sockets");
            client.connect(new InetSocketAddress("127.0.0.1", port));
            assertTrue(sessionReadyLatch.await(3, TimeUnit.SECONDS), "onSessionReady must fire");
            assertTrue(client.isSessionReady());

            for (int i = 0; i < 16; i++) {
                MethodMessage req = new MethodMessage(i + 1, "ping", new Object[]{"msg-" + i}, "t-" + i);
                ByteBuf encoded = codec.encode(PooledByteBufAllocator.DEFAULT, req);
                client.send(encoded);
                MethodMessage reply = replies.poll(3, TimeUnit.SECONDS);
                assertNotNull(reply);
                assertEquals(i + 1, reply.id);
                assertEquals("echo:msg-" + i, reply.returnValue);
            }
        } finally {
            ResourceLeakDetector.setLevel(prevLevel);
        }
    }

    @Test
    @Timeout(20)
    void pureTcpReconnectRestoresSessionAfterServerRestart() throws Exception {
        int port = freePort();
        InetSocketAddress ep = new InetSocketAddress("127.0.0.1", port);
        TransportConfig serverCfg1 = TransportConfig.pureTcpServer(port);
        TransportConfig clientCfg = TransportConfig.pureTcpClient(ep);
        clientCfg.getTcpClientConfig().setEnableReconnect(true);
        clientCfg.getTcpClientConfig().setWaitConnectMillis(3000);

        CountDownLatch reconnectedLatch = new CountDownLatch(1);
        BlockingQueue<String> rx = new LinkedBlockingQueue<>();

        TransportServer server1 = new TransportServer(serverCfg1);
        server1.setReceiveHandler((s, buf) -> s.send(buf.retainedSlice()));
        server1.start();

        TransportServer server2 = null;
        try (TransportClient client = new TransportClient(clientCfg)) {
            client.onReconnected.add((s, e) -> reconnectedLatch.countDown());
            client.setReceiveHandler((s, buf) -> rx.offer(buf.toString(StandardCharsets.UTF_8)));

            client.connect(ep);
            client.send(Unpooled.copiedBuffer("before-restart", StandardCharsets.UTF_8));
            assertEquals("before-restart", rx.poll(3, TimeUnit.SECONDS));

            // Restart server on same port
            server1.close();
            server1 = null;
            Thread.sleep(150);

            server2 = new TransportServer(TransportConfig.pureTcpServer(port));
            server2.setReceiveHandler((s, buf) -> s.send(buf.retainedSlice()));
            server2.start();

            assertTrue(reconnectedLatch.await(8, TimeUnit.SECONDS), "client must auto-reconnect after server restart");
            awaitTrue(client::isSessionReady, 3000, "reconnected session must become ready");
            client.send(Unpooled.copiedBuffer("after-restart", StandardCharsets.UTF_8));
            assertEquals("after-restart", rx.poll(3, TimeUnit.SECONDS));
        } finally {
            if (server1 != null) {
                server1.close();
            }
            if (server2 != null) {
                server2.close();
            }
        }
    }

    @Test
    @Timeout(20)
    void securityModeFastAeadBoundaryLocalCarrierAndConcurrency() throws Exception {
        // 1. SecurityMode.NONE forbids enableEncryption=true
        TransportConfig invalid = TransportConfig.pureTcpServer(0);
        invalid.setSecurityMode(SecurityMode.NONE);
        assertThrows(IllegalArgumentException.class, () -> invalid.setEnableEncryption(true));
        TransportConfig invalid2 = TransportConfig.pureTcpServer(0);
        invalid2.setEnableEncryption(true);
        assertThrows(IllegalArgumentException.class, () -> invalid2.setSecurityMode(SecurityMode.NONE));

        // 2. Pure-TCP FAST AES-128-GCM + HMAC-SHA256 with concurrent clients (zero UDP sockets)
        int port = freePort();
        String secret = "pure-tcp-v4-aead-secret";
        TransportConfig serverCfg = TransportConfig.pureTcpServer(port);
        serverCfg.setSecurityMode(SecurityMode.FAST);
        serverCfg.setAuthSecret(secret);
        serverCfg.setEnableEncryption(true);

        ExecutorService exec = Executors.newFixedThreadPool(4);
        try (TransportServer server = new TransportServer(serverCfg)) {
            server.setReceiveHandler((s, buf) -> s.send(buf.retainedSlice()));
            server.start();
            assertEquals(0, server.udpPort(), "FAST encrypted pure-TCP must bind zero UDP sockets");

            List<Future<Boolean>> futures = new ArrayList<>();
            for (int c = 0; c < 4; c++) {
                final int cid = c;
                futures.add(exec.submit(() -> {
                    TransportConfig cliCfg = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", port));
                    cliCfg.setSecurityMode(SecurityMode.FAST);
                    cliCfg.setAuthSecret(secret);
                    cliCfg.setEnableEncryption(true);
                    BlockingQueue<String> q = new LinkedBlockingQueue<>();
                    try (TransportClient cli = new TransportClient(cliCfg)) {
                        cli.setReceiveHandler((s, buf) -> q.offer(buf.toString(StandardCharsets.UTF_8)));
                        cli.connect(new InetSocketAddress("127.0.0.1", port));
                        assertTrue(cli.session().isEncrypted());
                        assertFalse(cli.session().isUsingUdp());
                        for (int m = 0; m < 10; m++) {
                            String msg = "c" + cid + "-m" + m;
                            cli.send(Unpooled.copiedBuffer(msg, StandardCharsets.UTF_8));
                            assertEquals(msg, q.poll(3, TimeUnit.SECONDS));
                        }
                        return true;
                    }
                }));
            }
            for (Future<Boolean> f : futures) {
                assertTrue(f.get(10, TimeUnit.SECONDS));
            }
        } finally {
            exec.shutdownNow();
        }

        // 3. LocalAddress virtual carrier round-trip
        LocalAddress localAddr = new LocalAddress("tcp-transport-local-" + UUID.randomUUID());
        BlockingQueue<String> localRx = new LinkedBlockingQueue<>();
        try (TransportServer localSrv = new TransportServer(TransportConfig.pureTcpServer(0));
             TransportClient localCli = new TransportClient(TransportConfig.pureTcpClient(null))) {
            localSrv.setReceiveHandler((s, buf) -> s.send(buf.retainedSlice()));
            localCli.setReceiveHandler((s, buf) -> localRx.offer(buf.toString(StandardCharsets.UTF_8)));
            localSrv.startLocal(localAddr);
            localCli.connectLocal(localAddr);
            localCli.send(Unpooled.copiedBuffer("local-ok", StandardCharsets.UTF_8));
            assertEquals("local-ok", localRx.poll(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void reconnectCauseSummaryDoesNotRequireStackTrace() {
        IllegalStateException cause = new IllegalStateException("boom");

        assertEquals(cause.toString(), Sockets.reconnectCauseText(cause));
        assertNull(Sockets.reconnectCauseText(null));
        assertFalse(Sockets.shouldLogReconnectCauseStack(null));
    }

    @Test
    void reconnectRetryWarnKeepsCauseSummaryWithoutStack() {
        Logger logger = (Logger) LoggerFactory.getLogger(Sockets.class);
        Level oldLevel = logger.getLevel();
        boolean oldAdditive = logger.isAdditive();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        logger.setAdditive(false);
        try {
            InetSocketAddress endpoint = InetSocketAddress.createUnresolved("svc-mercury", 1211);
            UnknownHostException cause = new UnknownHostException("svc-mercury");

            Sockets.logReconnectRetry(logger, new Sockets.ReconnectLogState(), "client", endpoint, 5000L, cause, true);

            assertEquals(1, appender.list.size());
            ILoggingEvent event = appender.list.get(0);
            assertEquals(Level.WARN, event.getLevel());
            assertNull(event.getThrowableProxy());
            assertTrue(event.getFormattedMessage().contains("cause=java.net.UnknownHostException: svc-mercury"));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(oldLevel);
            logger.setAdditive(oldAdditive);
        }
    }

    static void awaitTrue(BooleanSupplier condition, long timeoutMillis, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
