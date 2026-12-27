package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.ControlTimingPolicy;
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
        int port = freeTcpUdpPort();
        int relayPort = freeUdpPort();
        TransportConfig svrCfg = TransportConfig.reliableServer(port);
        svrCfg.setAuthSecret(SECRET);
        svrCfg.setServiceId(SERVICE);
        svrCfg.setPeerId("svr-node");
        TransportServer server = new TransportServer(svrCfg);
        server.setReceiveHandler((s, buf) -> {
            byte[] d = new byte[buf.readableBytes()];
            buf.readBytes(d);
            s.send(s.allocator().buffer(d.length).writeBytes(d));
        });
        server.start();

        UdpLoopbackRelay relay = new UdpLoopbackRelay(relayPort, new InetSocketAddress("127.0.0.1", port));
        relay.dropClientToServer.set(true); // total blackhole
        relay.start();

        MultiplexSessionPool pool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
        TransportClient blackholeClient = null;
        TransportClient oneWayClient = null;
        TransportClient disabledUdpClient = null;
        try {
            InetSocketAddress tcpEp = new InetSocketAddress("127.0.0.1", port);
            InetSocketAddress udpRelayEp = new InetSocketAddress("127.0.0.1", relayPort);

            // 1. Cold UDP blackhole -> TCP within 600ms + 250ms scheduling tolerance, total < 3s
            blackholeClient = newClient(tcpEp, udpRelayEp, "peer-blackhole", "pooled", pool, 16384, null, null, false, null);
            long startMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            blackholeClient.connect(tcpEp, 3000);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - startMs;
            assertFalse(blackholeClient.session().isUsingUdp(), "Blackholed cold UDP must land on TCP");
            assertTrue(elapsedMs < 3000, "Cold fallback must finish within 3s, took " + elapsedMs + "ms");
            assertEquals("ok-bh", echo(blackholeClient, "ok-bh"));
            blackholeClient.close();
            blackholeClient = null;

            // 2. One-way ACK loss: server receives SESSION_OPEN on UDP, all server->client ACKs dropped
            relay.dropClientToServer.set(false);
            relay.dropServerToClient.set(true);
            oneWayClient = newClient(tcpEp, udpRelayEp, "peer-oneway", "pooled", pool, 16384, null, null, false, null);
            oneWayClient.connect(tcpEp, 3000);
            assertTrue(relay.c2sCount.get() >= 1, "Server must have received UDP SESSION_OPEN");
            assertFalse(oneWayClient.session().isUsingUdp(), "One-way ACK loss must re-handshake over TCP");
            assertEquals("ok-1way", echo(oneWayClient, "ok-1way"));
            oneWayClient.close();
            oneWayClient = null;

            // 3. udpCarrierDisabled=true skips UDP immediately
            disabledUdpClient = newClient(tcpEp, null, "peer-noudp", "pooled", pool, 16384, null, null, true, null);
            int beforeC2s = relay.c2sCount.get();
            disabledUdpClient.connect(tcpEp, 2000);
            assertFalse(disabledUdpClient.session().isUsingUdp());
            assertEquals(beforeC2s, relay.c2sCount.get(), "udpCarrierDisabled must emit zero UDP packets");
            assertEquals("ok-noudp", echo(disabledUdpClient, "ok-noudp"));
        } finally {
            if (blackholeClient != null) blackholeClient.close();
            if (oneWayClient != null) oneWayClient.close();
            if (disabledUdpClient != null) disabledUdpClient.close();
            pool.close();
            relay.close();
            server.close();
        }
    }

    @Test
    public void activeBlackholeSwitchesToTcpAndRecoversToUdpWhileIdleStaysOnUdp() throws Exception {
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
        AtomicBoolean holdEcho = new AtomicBoolean(false);
        List<Runnable> heldReplies = Collections.synchronizedList(new ArrayList<Runnable>());
        server.setReceiveHandler((s, buf) -> {
            byte[] d = new byte[buf.readableBytes()];
            buf.readBytes(d);
            Runnable reply = () -> s.send(s.allocator().buffer(d.length).writeBytes(d));
            if (holdEcho.get()) {
                heldReplies.add(reply);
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
            client = newClient(tcpEp, udpRelayEp, "peer-switch", "pooled", pool, 16384, null, null, false, fastRecoveryPolicy);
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

            // Active request waiting for peer reply (after KCP ACK) MUST trigger probe -> TCP switch!
            holdEcho.set(true);
            CompletableFuture<String> inFlight = new CompletableFuture<String>();
            client.setReceiveHandler((s, buf) -> {
                byte[] d = new byte[buf.readableBytes()];
                buf.readBytes(d);
                inFlight.complete(new String(d, StandardCharsets.US_ASCII));
            });
            client.session().beginAwaitingResponse();
            byte[] req = "inflight-during-blackhole".getBytes(StandardCharsets.US_ASCII);
            client.sendAsync(client.session().allocator().buffer(req.length).writeBytes(req)).get(2, TimeUnit.SECONDS);

            // Wait up to 3s for TCP_ACTIVE switch
            long switchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (client.session().isUsingUdp() && System.nanoTime() < switchDeadline) {
                Thread.sleep(25L);
            }
            assertFalse(client.session().isUsingUdp(), "Active blackhole must switch session to TCP");
            assertEquals(stableSessionId, client.session().sessionId(), "Path switch must preserve logical sessionId");

            // Release held reply: must arrive over TCP_ACTIVE cleanly!
            holdEcho.set(false);
            synchronized (heldReplies) {
                for (Runnable r : heldReplies) {
                    r.run();
                }
                heldReplies.clear();
            }
            assertEquals("inflight-during-blackhole", inFlight.get(3, TimeUnit.SECONDS));
            client.session().endAwaitingResponse();

            // Restore bidirectional UDP: must recover after 2 independent probes and close fallback TCP
            relay.dropClientToServer.set(false);
            relay.dropServerToClient.set(false);
            long recoverDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!client.session().isUsingUdp() && System.nanoTime() < recoverDeadline) {
                Thread.sleep(50L);
            }
            assertTrue(client.session().isUsingUdp(), "Session must automatically recover back to UDP");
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
        CompletableFuture<String> reply = new CompletableFuture<String>();
        client.setReceiveHandler((s, buf) -> {
            byte[] d = new byte[buf.readableBytes()];
            buf.readBytes(d);
            reply.complete(new String(d, StandardCharsets.US_ASCII));
        });
        byte[] b = msg.getBytes(StandardCharsets.US_ASCII);
        client.sendAsync(client.session().allocator().buffer(b.length).writeBytes(b)).get(3, TimeUnit.SECONDS);
        return reply.get(3, TimeUnit.SECONDS);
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
                        if (!dropClientToServer.get()) {
                            backSocket.send(new DatagramPacket(p.getData(), p.getLength(), serverAddr));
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
                        InetSocketAddress cli = clientAddr;
                        if (cli != null && !dropServerToClient.get()) {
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
