package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure Transport Core loopback verification for A-03 & A-04 (zero RSS / Remoting dependency).
 */
public class NativeTransportSessionTest {
    private static final String SECRET = "native-core-test-secret-material-v1";
    private static final String SERVICE = "rpc/1";

    @Test
    public void multiplexSixStreamsPlusEventStreamAndBoundaries() throws Exception {
        int port = freeTcpUdpPort();
        FrameMemoryBudget outBudget = new FrameMemoryBudget(4096 + FrameMemoryBudget.FRAME_HEADER_BYTES);
        FrameMemoryBudget inBudget = new FrameMemoryBudget(4096 + FrameMemoryBudget.FRAME_HEADER_BYTES);

        TransportConfig svrCfg = TransportConfig.reliableServer(port);
        svrCfg.setAuthSecret(SECRET);
        svrCfg.setServiceId(SERVICE);
        svrCfg.setPeerId("svr-node");
        svrCfg.setMaxFrameBytes(4096);
        svrCfg.setInboundFrameBudget(inBudget);
        svrCfg.setOutboundFrameBudget(outBudget);
        TransportServer server = new TransportServer(svrCfg);
        AtomicReference<TransportSession> serverEventSession = new AtomicReference<TransportSession>();
        server.setReceiveHandler((s, buf) -> {
            byte[] data = new byte[buf.readableBytes()];
            buf.readBytes(data);
            if (data.length == 5 && "EVENT".equals(new String(data, StandardCharsets.US_ASCII))) {
                serverEventSession.set(s);
            }
            s.send(s.allocator().buffer(data.length).writeBytes(data));
        });
        server.start();

        MultiplexSessionPool parentPool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
        List<TransportClient> clients = new ArrayList<TransportClient>();
        try {
            InetSocketAddress ep = new InetSocketAddress("127.0.0.1", port);
            Set<Long> sessionIds = new HashSet<Long>();

            // Open 6 pooled streams sharing 1 parent session
            for (int i = 0; i < 6; i++) {
                TransportClient c = newClient(ep, ep, "peer-alpha", "pooled", parentPool, 4096, outBudget, inBudget, false, null);
                clients.add(c);
                c.connect(ep, 3000);
                assertTrue(c.isHealthy());
                assertTrue(c.session().isUsingUdp(), "Healthy UDP must stay on UDP");
                assertFalse(c.session().isAdaptiveUdpNegotiated(), "Legacy adaptive flag must stay false");
                assertNull(c.session().remotePeerId(), "Client must not spoof server peerId");
                assertTrue(sessionIds.add(c.session().sessionId()), "Each stream must have a distinct openId");
            }
            // Open 1 event stream on its own parent session (roleTag isolation)
            TransportClient evtClient = newClient(ep, ep, "peer-alpha", "event", parentPool, 4096, outBudget, inBudget, false, null);
            clients.add(evtClient);
            evtClient.connect(ep, 3000);
            assertTrue(evtClient.session().isUsingUdp());
            assertTrue(sessionIds.add(evtClient.session().sessionId()));

            assertEquals(2, parentPool.activeSessionCount(), "6 pooled + 1 event must use exactly 2 parent sessions");
            for (MultiplexTransportSession ps : parentPool.snapshotSessions()) {
                assertEquals(0, ps.tcpFallbackDialCount(), "Healthy UDP must never dial RPC TCP");
            }

            // Concurrent echo across all 6 streams + event stream
            List<CompletableFuture<byte[]>> replies = new ArrayList<CompletableFuture<byte[]>>();
            for (int i = 0; i < 6; i++) {
                TransportClient c = clients.get(i);
                CompletableFuture<byte[]> f = new CompletableFuture<byte[]>();
                c.setReceiveHandler((s, buf) -> {
                    byte[] d = new byte[buf.readableBytes()];
                    buf.readBytes(d);
                    f.complete(d);
                });
                replies.add(f);
                byte[] msg = ("stream-" + i).getBytes(StandardCharsets.US_ASCII);
                c.sendAsync(c.session().allocator().buffer(msg.length).writeBytes(msg)).get(3, TimeUnit.SECONDS);
            }
            for (int i = 0; i < 6; i++) {
                assertEquals("stream-" + i, new String(replies.get(i).get(3, TimeUnit.SECONDS), StandardCharsets.US_ASCII));
            }

            // Verify server peerId and directed event push
            CompletableFuture<String> evtEcho = new CompletableFuture<String>();
            evtClient.setReceiveHandler((s, buf) -> {
                byte[] d = new byte[buf.readableBytes()];
                buf.readBytes(d);
                evtEcho.complete(new String(d, StandardCharsets.US_ASCII));
            });
            byte[] evtReq = "EVENT".getBytes(StandardCharsets.US_ASCII);
            evtClient.sendAsync(evtClient.session().allocator().buffer(evtReq.length).writeBytes(evtReq)).get(3, TimeUnit.SECONDS);
            assertEquals("EVENT", evtEcho.get(3, TimeUnit.SECONDS));
            assertEquals("peer-alpha", serverEventSession.get().remotePeerId());

            CompletableFuture<String> pushReceived = new CompletableFuture<String>();
            evtClient.setReceiveHandler((s, buf) -> {
                byte[] d = new byte[buf.readableBytes()];
                buf.readBytes(d);
                pushReceived.complete(new String(d, StandardCharsets.US_ASCII));
            });
            byte[] push = "PUSH-OK".getBytes(StandardCharsets.US_ASCII);
            serverEventSession.get().send(serverEventSession.get().allocator().buffer(push.length).writeBytes(push));
            assertEquals("PUSH-OK", pushReceived.get(3, TimeUnit.SECONDS));

            // Frame boundaries: maxFrameBytes - 4, maxFrameBytes, maxFrameBytes + 1
            TransportClient c0 = clients.get(0);
            for (int size : new int[]{4092, 4096}) {
                byte[] payload = new byte[size];
                Arrays.fill(payload, (byte) (size & 0x7F));
                CompletableFuture<byte[]> f = new CompletableFuture<byte[]>();
                c0.setReceiveHandler((s, buf) -> {
                    byte[] d = new byte[buf.readableBytes()];
                    buf.readBytes(d);
                    f.complete(d);
                });
                c0.sendAsync(c0.session().allocator().buffer(size).writeBytes(payload)).get(3, TimeUnit.SECONDS);
                assertArrayEquals(payload, f.get(3, TimeUnit.SECONDS), "Frame boundary size=" + size + " must succeed");
            }
            ByteBuf tooBig = c0.session().allocator().buffer(4097).writeZero(4097);
            assertThrows(Exception.class, () -> c0.sendAsync(tooBig).get(2, TimeUnit.SECONDS));
            assertEquals(0L, outBudget.usedBytes(), "Rejected oversized frame must leave outbound budget at 0");
            assertEquals(0L, inBudget.usedBytes(), "Inbound budget must be 0 after boundary tests");

            // Closing one sibling stream must not affect others
            clients.get(1).close();
            CompletableFuture<String> siblingOk = new CompletableFuture<String>();
            clients.get(2).setReceiveHandler((s, buf) -> {
                byte[] d = new byte[buf.readableBytes()];
                buf.readBytes(d);
                siblingOk.complete(new String(d, StandardCharsets.US_ASCII));
            });
            byte[] ping = "still-alive".getBytes(StandardCharsets.US_ASCII);
            clients.get(2).sendAsync(clients.get(2).session().allocator().buffer(ping.length).writeBytes(ping)).get(3, TimeUnit.SECONDS);
            assertEquals("still-alive", siblingOk.get(3, TimeUnit.SECONDS));

            // Legacy RXTC TCP handshake must be rejected strictly
            try (Socket raw = new Socket("127.0.0.1", port)) {
                raw.setSoTimeout(2000);
                OutputStream os = raw.getOutputStream();
                os.write("RXTC\u0002\u0000\u0000\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1));
                os.flush();
                InputStream is = raw.getInputStream();
                assertEquals(-1, is.read(), "Legacy RXTC must be rejected on reliable Native server");
            }

            // Wrong serviceId must be rejected
            TransportClient wrongSvc = newClient(ep, ep, "peer-bad-svc", "pooled", parentPool, 4096, outBudget, inBudget, false, null);
            wrongSvc.getConfig().setServiceId("other/9");
            clients.add(wrongSvc);
            assertThrows(Exception.class, () -> wrongSvc.connect(ep, 2000));
        } finally {
            for (TransportClient c : clients) {
                c.close();
            }
            parentPool.close();
            server.close();
        }
    }

    @Test
    public void coldUdpBlackholeAndOneWayAckLossFallbackToTcpWithinBudget() throws Exception {
        assertEquals(0, ControlTimingPolicy.RPC_DEFAULT.computeColdUdpWindowMillis(2));
        assertEquals(1, ControlTimingPolicy.RPC_DEFAULT.computeColdUdpWindowMillis(3));
        assertEquals(600, ControlTimingPolicy.RPC_DEFAULT.computeColdUdpWindowMillis(3000));
        coldFallback(false, false);
        coldFallback(true, false);
        coldFallback(false, true);
    }

    private static long remaining(long start) {
        long left = TimeUnit.SECONDS.toNanos(3) - (System.nanoTime() - start);
        assertTrue(left > 0L, "Exceeded shared 3s response deadline");
        return left;
    }

    private static void assertDial(MultiplexTransportSession session, long start, long limitMs) {
        long elapsed = session.firstTcpDialNanos() - start;
        assertTrue(elapsed >= 0 && elapsed <= TimeUnit.MILLISECONDS.toNanos(limitMs),
                "First TCP dial in " + TimeUnit.NANOSECONDS.toMillis(elapsed) + "ms");
    }

    private static void coldFallback(boolean ackLoss, boolean disabled) throws Exception {
        int port = freeTcpUdpPort();
        InetSocketAddress tcp = new InetSocketAddress("127.0.0.1", port);
        TransportConfig cfg = TransportConfig.reliableServer(port);
        cfg.setAuthSecret(SECRET);
        cfg.setServiceId(SERVICE);
        cfg.setPeerId("svr-node");
        AtomicInteger executions = new AtomicInteger();
        try (TransportServer server = new TransportServer(cfg);
             UdpLoopbackRelay relay = new UdpLoopbackRelay(freeUdpPort(), tcp);
             MultiplexSessionPool pool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
             TransportClient client = newClient(tcp, new InetSocketAddress("127.0.0.1", relay.listenPort),
                     "cold", "pooled", pool, 16384, null, null, disabled, null)) {
            server.setReceiveHandler((session, buf) -> {
                executions.incrementAndGet();
                session.send(buf.retainedDuplicate());
            });
            server.start();
            relay.dropClientToServer.set(!ackLoss);
            relay.dropServerToClient.set(ackLoss);
            relay.start();
            long start = System.nanoTime();
            client.connect(tcp, 3000);
            assertFalse(client.session().isUsingUdp());
            assertDial(pool.snapshotSessions().get(0), start, 700);
            String id = disabled ? "disabled" : ackLoss ? "ack-loss" : "blackhole";
            assertEquals(id, echo(client, id, start));
            remaining(start);
            assertEquals(1, executions.get());
            assertEquals(!disabled, relay.c2sCount.get() > 0);
            assertEquals(ackLoss, relay.forwarded.get() > 0);
            // Only the server acceptor can emit SESSION_ACK after accepting this isolated open.
            assertEquals(ackLoss, relay.accepted.get() > 0);
        }
    }

    @Test
    public void activeBlackholeSwitchesToTcpAndRecoversToUdpWhileIdleStaysOnUdp() throws Exception {
        activeBlackhole(false);
    }

    @Test
    public void acceptedRequestSurvivesReplyBlackholeWithDefaultRecovery() throws Exception {
        activeBlackhole(true);
    }

    private static void activeBlackhole(boolean acceptedFirst) throws Exception {
        int port = freeTcpUdpPort();
        int relayPort = freeUdpPort();
        // Use shortened recovery initial interval ONLY in this unit test so recovery completes quickly
        ControlTimingPolicy fastRecoveryPolicy = new ControlTimingPolicy(
                "rpc-control-test", 600L, 3, 250L, 750L, 2, 1000L, 2000L, 5000L, 200L, 150L, 500L);

        TransportConfig svrCfg = TransportConfig.reliableServer(port);
        svrCfg.setAuthSecret(SECRET);
        svrCfg.setServiceId(SERVICE);
        svrCfg.setPeerId("svr-node");
        TransportServer server = new TransportServer(svrCfg);
        CompletableFuture<Runnable> held = new CompletableFuture<>();
        AtomicInteger executions = new AtomicInteger();
        server.setReceiveHandler((s, buf) -> {
            byte[] d = new byte[buf.readableBytes()];
            buf.readBytes(d);
            Runnable reply = () -> s.send(s.allocator().buffer(d.length).writeBytes(d));
            if ("request-1".equals(new String(d, StandardCharsets.US_ASCII))) {
                executions.incrementAndGet();
                held.complete(reply);
            } else {
                reply.run();
            }
        });
        server.start();

        UdpLoopbackRelay relay = new UdpLoopbackRelay(relayPort, new InetSocketAddress("127.0.0.1", port));
        relay.start();

        MultiplexSessionPool pool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
        TransportClient client = null;
        try {
            InetSocketAddress tcpEp = new InetSocketAddress("127.0.0.1", port);
            InetSocketAddress udpRelayEp = new InetSocketAddress("127.0.0.1", relayPort);
            client = newClient(tcpEp, udpRelayEp, "peer-switch", "pooled", pool, 16384, null, null, false, acceptedFirst ? null : fastRecoveryPolicy);
            client.connect(tcpEp, 3000);
            assertTrue(client.session().isUsingUdp());
            long stableSessionId = client.session().sessionId();
            assertEquals("warmup", echo(client, "warmup"));
            // Allow daily profile's 10ms coalesced KCP ACK for warmup traffic to settle before testing idle blackout.
            Thread.sleep(150L);

            // Idle blackout must NOT trigger TCP fallback
            relay.dropClientToServer.set(true);
            relay.dropServerToClient.set(true);
            Thread.sleep(1000L);
            assertTrue(client.session().isUsingUdp(), "Idle UDP blackout must not trigger TCP fallback");
            assertEquals(0, pool.snapshotSessions().get(0).tcpFallbackDialCount());

            if (acceptedFirst) {
                relay.dropClientToServer.set(false);
                relay.dropServerToClient.set(false);
                relay.dropNext.set(true);
                assertEquals("single-loss", echo(client, "single-loss"));
                assertEquals(0, pool.snapshotSessions().get(0).tcpFallbackDialCount());
            }
            CompletableFuture<String> inFlight = new CompletableFuture<>();
            client.setReceiveHandler((s, buf) -> inFlight.complete(buf.toString(StandardCharsets.US_ASCII)));
            long start = System.nanoTime();
            client.session().beginAwaitingResponse();
            try {
                client.sendAsync(Unpooled.copiedBuffer("request-1", StandardCharsets.US_ASCII))
                        .get(remaining(start), TimeUnit.NANOSECONDS);
                if (acceptedFirst) {
                    held.get(remaining(start), TimeUnit.NANOSECONDS);
                    Thread.sleep(100); // allow the request ACK, then drop only replies
                    start = System.nanoTime();
                    relay.dropServerToClient.set(true);
                }
                MultiplexTransportSession session = pool.snapshotSessions().get(0);
                // TCP_PREPARE is visible before the first dial timestamp is published.
                while (client.session().isUsingUdp() || session.firstTcpDialNanos() == 0L) {
                    remaining(start);
                    Thread.sleep(10);
                }
                assertDial(session, start, 850);
                assertEquals(stableSessionId, client.session().sessionId());
                held.get(remaining(start), TimeUnit.NANOSECONDS).run();
                assertEquals("request-1", inFlight.get(remaining(start), TimeUnit.NANOSECONDS));
                remaining(start);
            } finally {
                client.session().endAwaitingResponse();
            }

            // Restore bidirectional UDP: must recover after 2 independent probes and close fallback TCP
            relay.dropClientToServer.set(false);
            relay.dropServerToClient.set(false);
            int before = relay.probeAcks.get();
            long recoverDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!client.session().isUsingUdp() && System.nanoTime() < recoverDeadline) {
                Thread.sleep(50L);
            }
            assertTrue(client.session().isUsingUdp(), "Session must automatically recover back to UDP");
            assertTrue(relay.probeAcks.get() - before >= 2);
            assertEquals(1, executions.get());
            assertTrue(pool.snapshotSessions().get(0).recoverySwitchCount() >= 1);
            assertTrue(pool.snapshotSessions().get(0).tcpFallbackCloseCount() >= 1);
            assertEquals(stableSessionId, client.session().sessionId());
            assertEquals("after-recovery", echo(client, "after-recovery"));
        } finally {
            if (client != null) client.close();
            pool.close();
            relay.close();
            server.close();
        }
    }

    private static String echo(TransportClient client, String msg) throws Exception {
        return echo(client, msg, System.nanoTime());
    }

    private static String echo(TransportClient client, String msg, long start) throws Exception {
        CompletableFuture<String> reply = new CompletableFuture<String>();
        client.setReceiveHandler((s, buf) -> {
            byte[] d = new byte[buf.readableBytes()];
            buf.readBytes(d);
            reply.complete(new String(d, StandardCharsets.US_ASCII));
        });
        byte[] b = msg.getBytes(StandardCharsets.US_ASCII);
        client.sendAsync(client.session().allocator().buffer(b.length).writeBytes(b)).get(remaining(start), TimeUnit.NANOSECONDS);
        return reply.get(remaining(start), TimeUnit.NANOSECONDS);
    }

    private static TransportClient newClient(InetSocketAddress tcpEp,
                                             InetSocketAddress udpEp,
                                             String peerId,
                                             String roleTag,
                                             MultiplexSessionPool parentPool,
                                             int maxFrameBytes,
                                             FrameMemoryBudget outBudget,
                                             FrameMemoryBudget inBudget,
                                             boolean disableUdp,
                                             ControlTimingPolicy policy) {
        TransportConfig cfg = TransportConfig.reliableClient(tcpEp);
        cfg.setAuthSecret(SECRET);
        cfg.setServiceId(SERVICE);
        cfg.setPeerId(peerId);
        cfg.setRoleTag(roleTag);
        cfg.setUdpEndpoint(udpEp);
        cfg.setUdpCarrierDisabled(disableUdp);
        cfg.setMaxFrameBytes(maxFrameBytes);
        cfg.setParentSessionPool(parentPool);
        cfg.setOutboundFrameBudget(outBudget);
        cfg.setInboundFrameBudget(inBudget);
        if (policy != null) {
            cfg.setControlTimingPolicy(policy);
        }
        cfg.getTcpClientConfig().setConnectTimeoutMillis(3000);
        return new TransportClient(cfg);
    }

    private static final class UdpLoopbackRelay implements AutoCloseable {
        final int listenPort;
        final InetSocketAddress serverAddr;
        final AtomicBoolean dropClientToServer = new AtomicBoolean();
        final AtomicBoolean dropServerToClient = new AtomicBoolean();
        final AtomicInteger forwarded = new AtomicInteger();
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger probeAcks = new AtomicInteger();
        final AtomicBoolean dropNext = new AtomicBoolean();
        final AtomicInteger c2sCount = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean();
        private DatagramSocket frontSocket;
        private DatagramSocket backSocket;
        private volatile InetSocketAddress clientAddr;
        private Thread c2sThread;
        private Thread s2cThread;

        UdpLoopbackRelay(int listenPort, InetSocketAddress serverAddr) {
            this.listenPort = listenPort;
            this.serverAddr = serverAddr;
        }

        void start() throws Exception {
            running.set(true);
            frontSocket = new DatagramSocket(new InetSocketAddress("127.0.0.1", listenPort));
            backSocket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            c2sThread = new Thread(() -> {
                byte[] buf = new byte[4096];
                while (running.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        frontSocket.receive(p);
                        clientAddr = (InetSocketAddress) p.getSocketAddress();
                        c2sCount.incrementAndGet();
                        if (!dropClientToServer.get() && !dropNext.getAndSet(false)) {
                            backSocket.send(new DatagramPacket(p.getData(), p.getLength(), serverAddr));
                            forwarded.incrementAndGet();
                        }
                    } catch (Exception e) {
                        if (running.get()) break;
                    }
                }
            }, "udp-relay-c2s-" + listenPort);
            s2cThread = new Thread(() -> {
                byte[] buf = new byte[4096];
                while (running.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        backSocket.receive(p);
                        if (p.getLength() >= 6 && buf[5] == NativeProtocol.PKT_SESSION_ACK
                                && java.nio.ByteBuffer.wrap(buf).getInt() == NativeProtocol.MAGIC) {
                            accepted.incrementAndGet();
                        }
                        InetSocketAddress cli = clientAddr;
                        if (cli != null && !dropServerToClient.get()) {
                            if (p.getLength() >= 2 && buf[1] == NativeProtocol.PKT_PROBE_ACK) {
                                probeAcks.incrementAndGet();
                            }
                            frontSocket.send(new DatagramPacket(p.getData(), p.getLength(), cli));
                        }
                    } catch (Exception e) {
                        if (running.get()) break;
                    }
                }
            }, "udp-relay-s2c-" + listenPort);
            c2sThread.setDaemon(true);
            s2cThread.setDaemon(true);
            c2sThread.start();
            s2cThread.start();
        }

        @Override
        public void close() {
            running.set(false);
            if (frontSocket != null) frontSocket.close();
            if (backSocket != null) backSocket.close();
        }
    }

    private static int freeTcpUdpPort() throws Exception {
        for (int i = 0; i < 256; i++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(10000, 48000);
            try (ServerSocket tcp = new ServerSocket()) {
                tcp.setReuseAddress(false);
                tcp.bind(new InetSocketAddress(port));
                DatagramSocket udp = new DatagramSocket(null);
                try {
                    udp.setReuseAddress(false);
                    udp.bind(new InetSocketAddress(port));
                    return port;
                } finally {
                    udp.close();
                }
            } catch (java.io.IOException busy) {
                // retry
            }
        }
        throw new IllegalStateException("No free TCP+UDP port");
    }

    private static int freeUdpPort() throws Exception {
        try (DatagramSocket udp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            return udp.getLocalPort();
        }
    }
}
