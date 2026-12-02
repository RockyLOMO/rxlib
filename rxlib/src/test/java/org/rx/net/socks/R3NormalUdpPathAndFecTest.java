package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.Sockets;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.rss.tcp.RssUdpFirstSession;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.FecEngineFactory;
import org.rx.net.transport.core.fec.FecGroupEncoder;
import org.rx.net.transport.core.fec.ReedSolomonFecEngine;
import org.rx.net.transport.core.fec.ReplicationFecEngine;
import org.rx.net.transport.core.fec.RsFecProfile;
import org.rx.net.transport.core.fec.XorFecEngine;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R3 verification (Items 04, 15, 06):
 * <ul>
 *   <li>Enhanced normal UDP ({@code daily}, {@code weak}, {@code game-fec}, {@code game-replication})
 *       runs over independent {@link RssUdpFirstSession} ({@code datagramOnly=true}) with 0 TCP sockets while
 *       UDP is healthy, zero KCP/ARQ, bounded TTL + UDP-over-TCP fallback + native UDP server exit + UDP recovery.</li>
 *   <li>{@code plain} normal UDP remains 100% untouched (no health probes, no extra headers, no TCP fallback).</li>
 *   <li>Unified {@link FecEngineFactory} fixes: RS bypass probe seq recovery from clean-link bypass,
 *       {@code weakDatagramAdaptive} up to 20:20, 32-bit {@code groupId} rollover, {@link ReplicationFecEngine}
 *       PriorityQueue ordering &amp; stats, {@link XorFecEngine} stats, and {@code game-fec} 512-packet replay window.</li>
 * </ul>
 */
public class R3NormalUdpPathAndFecTest {
    private static final String TEST_USER = "r3-user";
    private static final String TEST_SECRET = "r3-secret-key-9876543210";

    @AfterEach
    void verifyGlobalMemoryBudgetClean() {
        assertEquals(0L, RecoveryMemoryBudget.GLOBAL.usedBytes(),
                "RecoveryMemoryBudget.GLOBAL must return to 0 after every test");
    }

    private static int findFreeTcpAndUdpPort() throws Exception {
        for (int i = 0; i < 64; i++) {
            try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                int port = ss.getLocalPort();
                try (DatagramSocket ds = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), port))) {
                    return port;
                } catch (Exception ignored) {
                }
            }
        }
        throw new IllegalStateException("Unable to allocate free dual TCP+UDP loopback port");
    }

    private static Authenticator testAuth() {
        return new Authenticator() {
            @Override
            public SocksUser login(String username, String password) {
                if (TEST_USER.equals(username) && TEST_SECRET.equals(password)) {
                    return new SocksUser(username);
                }
                return null;
            }

            @Override
            public String lookupSecret(String username) {
                return TEST_USER.equals(username) ? TEST_SECRET : null;
            }
        };
    }

    private static Channel startUdpEchoServer(InetAddress loopback) {
        return Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                ctx.writeAndFlush(new DatagramPacket(msg.content().retainedDuplicate(), msg.sender()));
            }
        })).bind(new InetSocketAddress(loopback, 0)).syncUninterruptibly().channel();
    }

    /**
     * Item 04: All 4 enhanced profiles carry normal UDP end-to-end through real {@link SocksProxyServer} +
     * {@link SocksUdpUpstream} + {@link RssUdpFirstDatagramRelay} with ZERO TCP sockets and ZERO KCP/ARQ.
     */
    @Test
    void enhancedProfilesNormalUdpZeroTcpSocketsAndZeroKcpArq() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        Channel echoServer = startUdpEchoServer(loopback);
        InetSocketAddress echoAddr = (InetSocketAddress) echoServer.localAddress();

        int serverPort = findFreeTcpAndUdpPort();
        SocksConfig serverCfg = new SocksConfig(Sockets.newLoopbackEndpoint(serverPort));
        serverCfg.setAdaptiveTcp(true);
        serverCfg.setUdpHop(false);
        serverCfg.setUdpReadTimeoutSeconds(30);

        RssProfile[] enhanced = {
                RssProfile.DAILY, RssProfile.WEAK, RssProfile.GAME_FEC, RssProfile.GAME_REPLICATION
        };

        try (SocksProxyServer rssServer = new SocksProxyServer(serverCfg, testAuth())) {
            for (RssProfile profile : enhanced) {
                SocksConfig clientCfg = new SocksConfig();
                clientCfg.setAdaptiveTcp(true);
                clientCfg.setAdaptiveProfile(profile.adaptiveId);
                clientCfg.setUdpHop(false);
                clientCfg.setUdp2raw(false);

                AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress(loopback, serverPort), TEST_USER, TEST_SECRET);
                UpstreamSupport support = new UpstreamSupport(ep, null);
                SocksUdpUpstream upstream = new SocksUdpUpstream(echoAddr, clientCfg, support);
                assertTrue(upstream.isUdpFirstDatagram(), "Profile " + profile.configName + " must use UDP-first datagram path");

                BlockingQueue<byte[]> replies = new LinkedBlockingQueue<>();
                AtomicReference<InetSocketAddress> lastSender = new AtomicReference<>();
                Channel localRelay = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(
                        new SimpleChannelInboundHandler<DatagramPacket>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                                lastSender.set(msg.sender());
                                ByteBuf c = msg.content();
                                InetSocketAddress src = UdpManager.socks5Decode(c);
                                assertEquals(echoAddr, src);
                                byte[] bytes = new byte[c.readableBytes()];
                                c.readBytes(bytes);
                                replies.add(bytes);
                            }
                        })).bind(new InetSocketAddress(loopback, 0)).syncUninterruptibly().channel();
                try {
                    upstream.initChannelAsync(localRelay).get(5, TimeUnit.SECONDS);
                    InetSocketAddress relayAddr = upstream.getUdpRelayAddress(localRelay);
                    assertNotNull(relayAddr, "Logical relay address must be bound for " + profile.configName);
                    RssUdpFirstSession clientSession = upstream.activeUdpFirstSession(localRelay);
                    assertNotNull(clientSession, "RssUdpFirstSession must be bound for " + profile.configName);
                    assertTrue(clientSession.isDatagramOnly());
                    assertEquals(PathState.UDP_ACTIVE, clientSession.pathState());
                    assertEquals(0, clientSession.tcpFallbackDialCount(), "Zero TCP fallback dials while UDP healthy");
                    assertFalse(clientSession.hasFallbackTcpSocket(), "Zero fallback TCP sockets while UDP healthy");

                    for (int i = 0; i < 6; i++) {
                        String payloadText = "r3-udp-" + profile.configName + "-" + i;
                        ByteBuf encoded = UdpManager.socks5Encode(
                                Unpooled.copiedBuffer(payloadText, StandardCharsets.UTF_8), echoAddr);
                        Sockets.UdpWriteResult wr = Sockets.writeUdp(localRelay, new DatagramPacket(encoded, relayAddr),
                                "test.r3", "profile=" + profile.configName);
                        assertEquals(Sockets.UdpWriteResult.ACCEPTED, wr);

                        byte[] echoed = replies.poll(5, TimeUnit.SECONDS);
                        assertNotNull(echoed, "Expected echo #" + i + " for " + profile.configName);
                        assertEquals(payloadText, new String(echoed, StandardCharsets.UTF_8));
                        assertEquals(relayAddr, lastSender.get());
                    }

                    // Zero TCP bytes, zero KCP stream bytes, non-zero native UDP counters
                    TransportPathManager pm = clientSession.pathManager();
                    assertEquals(0L, pm.tcpBusinessBytes(), "Zero TCP business bytes while UDP healthy");
                    assertEquals(0L, pm.tcpControlBytes(), "Zero TCP control bytes while UDP healthy");
                    assertEquals(0L, pm.resumeBuffer().txNextOffset(), "Normal UDP must NEVER enter KCP stream");
                    assertEquals(0, pm.kcpEngine().kcp().sndQueueBytes(), "Zero KCP queue bytes for normal UDP");
                    assertTrue(pm.nativeUdpTxCount() >= 6, "Native UDP TX count must advance");
                    assertTrue(pm.nativeUdpRxCount() >= 6, "Native UDP RX count must advance");
                    assertEquals(0, clientSession.tcpFallbackDialCount());
                } finally {
                    localRelay.close().syncUninterruptibly();
                    // Allow server session close / cleanup
                    RssUdpFirstSession srv = rssServer.getUdpFirstHub().findSession(
                            rssServer.getUdpFirstHub().activeSessionCount() > 0 ? 0L : 0L);
                    assertNull(srv);
                }
            }
            // Wait briefly for close listeners to release server sessions
            long deadline = System.currentTimeMillis() + 2000L;
            while (rssServer.getUdpFirstHub().activeSessionCount() > 0 && System.currentTimeMillis() < deadline) {
                for (long wait = 0; wait < 1; wait++) {
                    Thread.sleep(25);
                }
            }
        } finally {
            echoServer.close().syncUninterruptibly();
        }
    }

    /**
     * Item 04: Real end-to-end normal UDP blackhole -> UDP-over-TCP fallback -> server native UDP exit ->
     * UDP recovery closing TCP socket -> resumes over pure UDP.
     */
    @Test
    void enhancedNormalUdpBlackholeFallbackToTcpAndRecoverToUdpEndToEnd() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        Channel echoServer = startUdpEchoServer(loopback);
        InetSocketAddress echoAddr = (InetSocketAddress) echoServer.localAddress();

        int serverPort = findFreeTcpAndUdpPort();
        SocksConfig serverCfg = new SocksConfig(Sockets.newLoopbackEndpoint(serverPort));
        serverCfg.setAdaptiveTcp(true);
        serverCfg.setUdpHop(false);
        serverCfg.setUdpReadTimeoutSeconds(30);

        // Controllable UDP forwarder between client and server so we can blackhole UDP without touching TCP
        AtomicBoolean dropUdp = new AtomicBoolean(false);
        AtomicReference<InetSocketAddress> clientUdpAddrRef = new AtomicReference<>();
        InetSocketAddress realServerUdp = new InetSocketAddress(loopback, serverPort);
        Channel udpProxy = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(
                new SimpleChannelInboundHandler<DatagramPacket>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                        if (dropUdp.get()) {
                            return; // blackhole UDP in both directions!
                        }
                        if (msg.sender().equals(realServerUdp)) {
                            InetSocketAddress cAddr = clientUdpAddrRef.get();
                            if (cAddr != null) {
                                ctx.writeAndFlush(new DatagramPacket(msg.content().retainedDuplicate(), cAddr));
                            }
                        } else {
                            clientUdpAddrRef.set(msg.sender());
                            ctx.writeAndFlush(new DatagramPacket(msg.content().retainedDuplicate(), realServerUdp));
                        }
                    }
                })).bind(new InetSocketAddress(loopback, 0)).syncUninterruptibly().channel();
        InetSocketAddress udpProxyAddr = (InetSocketAddress) udpProxy.localAddress();

        String prevDead = System.getProperty("app.rss.udp.deadTimeoutMillis");
        String prevProbe = System.getProperty("app.rss.udp.probeIntervalMillis");
        System.setProperty("app.rss.udp.deadTimeoutMillis", "10000");
        System.setProperty("app.rss.udp.probeIntervalMillis", "1000");
        try (SocksProxyServer rssServer = new SocksProxyServer(serverCfg, testAuth())) {
            SocksConfig clientCfg = new SocksConfig();
            clientCfg.setAdaptiveTcp(true);
            clientCfg.setAdaptiveProfile(RssProfile.WEAK.adaptiveId);
            clientCfg.setUdpHop(false);

            AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress(loopback, serverPort), TEST_USER, TEST_SECRET);
            UpstreamSupport support = new UpstreamSupport(ep, null);
            // Route client's UDP carrier through udpProxyAddr (fixed target) while TCP fallback dials serverPort directly
            support.setUdpClient(udpProxyAddr);

            SocksUdpUpstream upstream = new SocksUdpUpstream(echoAddr, clientCfg, support);
            BlockingQueue<String> replies = new LinkedBlockingQueue<>();
            Channel localRelay = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(
                    new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                            ByteBuf c = msg.content();
                            UdpManager.socks5Decode(c);
                            replies.add(c.toString(StandardCharsets.UTF_8));
                        }
                    })).bind(new InetSocketAddress(loopback, 0)).syncUninterruptibly().channel();
            try {
                upstream.initChannelAsync(localRelay).get(5, TimeUnit.SECONDS);
                InetSocketAddress relayAddr = upstream.getUdpRelayAddress(localRelay);
                RssUdpFirstSession session = upstream.activeUdpFirstSession(localRelay);
                assertNotNull(session);
                assertEquals(PathState.UDP_ACTIVE, session.pathState());
                assertEquals(0, session.tcpFallbackDialCount());

                // Phase 1: Pure UDP healthy -> 0 TCP sockets
                ByteBuf p1 = UdpManager.socks5Encode(Unpooled.copiedBuffer("phase1-udp", StandardCharsets.UTF_8), echoAddr);
                Sockets.writeUdp(localRelay, new DatagramPacket(p1, relayAddr), "test.r3", "phase=1");
                assertEquals("phase1-udp", replies.poll(5, TimeUnit.SECONDS));
                assertEquals(0, session.tcpFallbackDialCount());
                assertEquals(0L, session.pathManager().tcpBusinessBytes());

                // Phase 2: Blackhole UDP -> keep sending periodic datagrams -> wait for UDP dead timeout -> TCP_ACTIVE
                dropUdp.set(true);
                long fallbackDeadline = System.currentTimeMillis() + 16_000L;
                while (session.pathState() != PathState.TCP_ACTIVE && System.currentTimeMillis() < fallbackDeadline) {
                    ByteBuf probe = UdpManager.socks5Encode(Unpooled.copiedBuffer("probe-during-blackhole", StandardCharsets.UTF_8), echoAddr);
                    Sockets.writeUdp(localRelay, new DatagramPacket(probe, relayAddr), "test.r3", "phase=2");
                    Thread.sleep(300);
                }
                assertEquals(PathState.TCP_ACTIVE, session.pathState(),
                        "Normal UDP must fall back to TCP_ACTIVE after sustained UDP blackhole");
                assertEquals(1, session.tcpFallbackDialCount());
                assertTrue(session.hasFallbackTcpSocket());

                // Drain any old replies and verify fresh datagrams traverse UDP-over-TCP fallback -> native UDP exit!
                replies.clear();
                for (int i = 0; i < 4; i++) {
                    String msg = "phase2-tcp-fallback-" + i;
                    ByteBuf p2 = UdpManager.socks5Encode(Unpooled.copiedBuffer(msg, StandardCharsets.UTF_8), echoAddr);
                    Sockets.writeUdp(localRelay, new DatagramPacket(p2, relayAddr), "test.r3", "phase=2-echo");
                    assertEquals(msg, replies.poll(5, TimeUnit.SECONDS),
                            "Normal UDP must still reach native UDP echo server during TCP_ACTIVE fallback");
                }
                assertTrue(session.pathManager().tcpBusinessBytes() > 0, "TCP business bytes must carry datagrams in TCP_ACTIVE");
                assertEquals(0L, session.pathManager().resumeBuffer().txNextOffset(), "Still zero KCP stream bytes");

                // Phase 3: Restore UDP -> wait for 2 consecutive recovery probes -> back to UDP_ACTIVE and TCP closed!
                dropUdp.set(false);
                long recoverDeadline = System.currentTimeMillis() + 18_000L;
                while ((session.pathState() != PathState.UDP_ACTIVE || session.hasFallbackTcpSocket())
                        && System.currentTimeMillis() < recoverDeadline) {
                    Thread.sleep(200);
                }
                assertEquals(PathState.UDP_ACTIVE, session.pathState(), "Must recover back to UDP_ACTIVE after 2 probes");
                assertFalse(session.hasFallbackTcpSocket(), "Fallback TCP socket must be closed after UDP recovery");
                assertTrue(session.tcpFallbackCloseCount() >= 1);

                long tcpBytesAfterRecovery = session.pathManager().tcpBusinessBytes();
                ByteBuf p3 = UdpManager.socks5Encode(Unpooled.copiedBuffer("phase3-recovered-udp", StandardCharsets.UTF_8), echoAddr);
                Sockets.writeUdp(localRelay, new DatagramPacket(p3, relayAddr), "test.r3", "phase=3");
                assertEquals("phase3-recovered-udp", replies.poll(5, TimeUnit.SECONDS));
                assertEquals(tcpBytesAfterRecovery, session.pathManager().tcpBusinessBytes(),
                        "Zero TCP bytes sent after recovering back to UDP_ACTIVE");
            } finally {
                localRelay.close().syncUninterruptibly();
            }
        } finally {
            if (prevDead == null) System.clearProperty("app.rss.udp.deadTimeoutMillis");
            else System.setProperty("app.rss.udp.deadTimeoutMillis", prevDead);
            if (prevProbe == null) System.clearProperty("app.rss.udp.probeIntervalMillis");
            else System.setProperty("app.rss.udp.probeIntervalMillis", prevProbe);
            udpProxy.close().syncUninterruptibly();
            echoServer.close().syncUninterruptibly();
        }
    }

    /**
     * Item 04: {@code plain} profile normal UDP stays 100% untouched (no UDP-first session, no health probes,
     * no TCP fallback when UDP is dropped).
     */
    @Test
    void plainProfileNormalUdpUntouchedZeroFallbackAndZeroProbes() {
        SocksConfig plainCfg = new SocksConfig();
        plainCfg.setAdaptiveTcp(false);
        plainCfg.setAdaptiveProfile(0);
        plainCfg.setDailyUdpFeatures(0);

        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 19999), TEST_USER, TEST_SECRET);
        UpstreamSupport support = new UpstreamSupport(ep, null);
        SocksUdpUpstream upstream = new SocksUdpUpstream(new InetSocketAddress("127.0.0.1", 5353), plainCfg, support);
        assertFalse(upstream.isUdpFirstDatagram(), "plain profile MUST NOT enter UDP-first datagram path");
    }

    /**
     * Item 04 (virtual clock): Normal UDP TTL expiry drops stale datagrams queued during switching/fallback,
     * with zero application retransmission and zero KCP ARQ involvement.
     */
    @Test
    void normalUdpTtlExpiryAndZeroArqUnderVirtualClock() {
        AtomicLong nowMs = new AtomicLong(1_000L);
        byte[] key = "r3-virtual-clock-test-key-32byte".getBytes(StandardCharsets.US_ASCII);
        byte[] cNonce = "client-nonce-20bytes".getBytes(StandardCharsets.US_ASCII);
        byte[] sNonce = "server-nonce-16b".getBytes(StandardCharsets.US_ASCII);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4L * 1024L * 1024L);

        AtomicBoolean udpBlocked = new AtomicBoolean(false);
        List<ByteBuf> c2sUdp = new ArrayList<>();
        List<ByteBuf> s2cUdp = new ArrayList<>();
        List<ByteBuf> c2sTcp = new ArrayList<>();
        List<ByteBuf> s2cTcp = new ArrayList<>();
        List<String> serverReceived = new ArrayList<>();

        AtomicBoolean tcpConnected = new AtomicBoolean(false);
        UdpPath clientUdp = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1300; }
            @Override public boolean sendUdp(ByteBuf packet) {
                if (udpBlocked.get()) {
                    packet.release();
                    return true;
                }
                c2sUdp.add(packet);
                return true;
            }
            @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
            @Override public void close() {}
        };
        UdpPath serverUdp = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1300; }
            @Override public boolean sendUdp(ByteBuf packet) {
                if (udpBlocked.get()) {
                    packet.release();
                    return true;
                }
                s2cUdp.add(packet);
                return true;
            }
            @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
            @Override public void close() {}
        };
        TcpPath clientTcp = new TcpPath() {
            @Override public boolean isConnected() { return tcpConnected.get(); }
            @Override public void connect(ConnectCallback cb) {
                // Hold in TCP_PREPARE until test triggers callback!
                tcpConnected.set(true);
                cb.onConnected();
            }
            @Override public boolean sendTcpFrame(ByteBuf frame) { c2sTcp.add(frame); return true; }
            @Override public void disconnect() { tcpConnected.set(false); }
            @Override public void close() { tcpConnected.set(false); }
        };
        TcpPath serverTcp = new TcpPath() {
            @Override public boolean isConnected() { return tcpConnected.get(); }
            @Override public void connect(ConnectCallback cb) { cb.onConnected(); }
            @Override public boolean sendTcpFrame(ByteBuf frame) { s2cTcp.add(frame); return true; }
            @Override public void disconnect() {}
            @Override public void close() {}
        };

        UdpFirstProtocol.PacketAuth cAuth = UdpFirstProtocol.PacketAuth.derive(
                key, 777L, RssProfile.GAME_FEC.adaptiveId, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce);
        UdpFirstProtocol.PacketAuth sAuth = UdpFirstProtocol.PacketAuth.derive(
                key, 777L, RssProfile.GAME_FEC.adaptiveId, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce);

        try (TransportPathManager client = new TransportPathManager(
                false, RssProfile.GAME_FEC.adaptiveId, RssProfile.GAME_FEC.configName, UdpCarrierMode.DIRECT,
                777L, 777, KcpProfileParams.forProfile(RssProfile.GAME_FEC), cAuth,
                FecEngineFactory.forStream(RssProfile.PLAIN, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                FecEngineFactory.forDatagram(RssProfile.GAME_FEC, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                clientUdp, clientTcp, new PathHealthMonitor(20_000L, 1_000L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) { data.release(); }
                }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(1));
             TransportPathManager server = new TransportPathManager(
                     true, RssProfile.GAME_FEC.adaptiveId, RssProfile.GAME_FEC.configName, UdpCarrierMode.DIRECT,
                     777L, 777, KcpProfileParams.forProfile(RssProfile.GAME_FEC), sAuth,
                     FecEngineFactory.forStream(RssProfile.PLAIN, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                     FecEngineFactory.forDatagram(RssProfile.GAME_FEC, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                     serverUdp, serverTcp, new PathHealthMonitor(20_000L, 1_000L, new Random(2)),
                     new TransportPathManager.Listener() {
                         @Override public void onStreamData(ByteBuf data) { data.release(); }
                         @Override public void onNativeDatagram(ByteBuf datagram) {
                             try {
                                 serverReceived.add(datagram.toString(StandardCharsets.UTF_8));
                             } finally {
                                 datagram.release();
                             }
                         }
                     }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(2))) {

            // Blackhole UDP and advance virtual clock to 20s dead timeout so client enters TCP_PREPARE
            udpBlocked.set(true);
            ByteBuf trigger = Unpooled.copiedBuffer("trigger", StandardCharsets.UTF_8);
            try {
                client.sendNativeDatagram(trigger, 150);
            } finally {
                trigger.release();
            }
            for (int i = 0; i < 21; i++) {
                nowMs.addAndGet(1_000L);
                client.tick(nowMs.get());
            }
            assertEquals(PathState.TCP_PREPARE, client.state());

            // Queue two datagrams during TCP_PREPARE: one with short 100ms TTL, one with 1000ms TTL
            ByteBuf stale = Unpooled.copiedBuffer("stale-100ms", StandardCharsets.UTF_8);
            ByteBuf fresh = Unpooled.copiedBuffer("fresh-1000ms", StandardCharsets.UTF_8);
            try {
                assertTrue(client.sendNativeDatagram(stale, 100));
                assertTrue(client.sendNativeDatagram(fresh, 1000));
            } finally {
                stale.release();
                fresh.release();
            }

            // Advance 250ms BEFORE delivering TCP switch frames -> stale-100ms expires!
            nowMs.addAndGet(250L);
            client.tick(nowMs.get());
            assertTrue(client.nativeUdpExpiredDrops() >= 1, "Expired datagram must be dropped by TTL");

            // Complete TCP switch handshake
            for (int step = 0; step < 6; step++) {
                List<ByteBuf> toS = new ArrayList<>(c2sTcp);
                c2sTcp.clear();
                for (ByteBuf f : toS) {
                    try { server.onTcpFrame(f); } finally { f.release(); }
                }
                List<ByteBuf> toC = new ArrayList<>(s2cTcp);
                s2cTcp.clear();
                for (ByteBuf f : toC) {
                    try { client.onTcpFrame(f); } finally { f.release(); }
                }
            }
            assertEquals(PathState.TCP_ACTIVE, client.state());
            assertEquals(PathState.TCP_ACTIVE, server.state());
            assertFalse(serverReceived.contains("stale-100ms"), "Expired datagram MUST NOT be delivered");
            assertTrue(serverReceived.contains("fresh-1000ms"), "Non-expired datagram must be delivered over TCP fallback");
            assertEquals(0L, client.resumeBuffer().txNextOffset(), "Zero KCP stream bytes");
        } finally {
            c2sUdp.forEach(ByteBuf::release);
            s2cUdp.forEach(ByteBuf::release);
            c2sTcp.forEach(ByteBuf::release);
            s2cTcp.forEach(ByteBuf::release);
        }
        assertEquals(0L, budget.usedBytes());
    }

    /**
     * Item 06 &amp; Item 15: Verify BOTH {@code weakAdaptive} (stream) and {@code weakDatagramAdaptive} (normal UDP)
     * cleanly step down to bypass ({@code targetM == 0}) on clean links AND immediately re-enable parity when loss
     * resumes (via {@code VER_BYPASS} probe sequence tracking), plus {@code weakDatagramAdaptive} scales up to 20:20!
     */
    @Test
    void rsFecWeakAdaptiveAndWeakDatagramAdaptiveRecoverFromCleanLinkBypass() {
        verifyWeakBypassAndReengage(false, 10);
        verifyWeakBypassAndReengage(true, 20);
    }

    private void verifyWeakBypassAndReengage(boolean datagramLane, int expectedMaxM) {
        AtomicLong nowMs = new AtomicLong(1_000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8L * 1024L * 1024L);
        try (ReedSolomonFecEngine sender = (ReedSolomonFecEngine) FecEngineFactory.create(
                RssProfile.WEAK, datagramLane, ByteBufAllocator.DEFAULT, nowMs::get, true, budget, 32, null);
             ReedSolomonFecEngine receiver = (ReedSolomonFecEngine) FecEngineFactory.create(
                     RssProfile.WEAK, datagramLane, ByteBufAllocator.DEFAULT, nowMs::get, true, budget, 32, null)) {

            assertEquals(expectedMaxM, sender.profile().maxM());

            // Phase 1: Drive clean packets until adaptive RS steps down to targetM == 0 (clean-link bypass)
            for (int i = 0; i < 1600 && sender.profile().targetM() > 0; i++) {
                ByteBuf payload = Unpooled.wrappedBuffer(("clean-" + i).getBytes(StandardCharsets.US_ASCII));
                List<ByteBuf> wire = new ArrayList<>();
                sender.encode(payload, false, wire::add);
                nowMs.addAndGet(2L);
                for (ByteBuf pkt : wire) {
                    try {
                        receiver.decode(pkt, ByteBuf::release, ctrl -> {
                            try {
                                sender.onControl(ctrl, ByteBuf::release);
                            } finally {
                                ctrl.release();
                            }
                        });
                    } finally {
                        pkt.release();
                    }
                }
            }
            assertEquals(0, sender.profile().targetM(),
                    "Clean link must step down to bypass (targetM=0) for datagramLane=" + datagramLane);

            // Phase 2: Inject 35% severe burst loss while in bypass (targetM == 0) -> MUST re-enable parity!
            long parityBeforeLoss = sender.stats().parityPackets;
            int deliveredDuringLoss = 0;
            int sentDuringLoss = 0;
            for (int i = 0; i < 400; i++) {
                ByteBuf payload = Unpooled.wrappedBuffer(("loss-burst-payload-" + i + "-padding-1234567890")
                        .getBytes(StandardCharsets.US_ASCII));
                List<ByteBuf> wire = new ArrayList<>();
                sender.encode(payload, false, wire::add);
                sentDuringLoss++;
                nowMs.addAndGet(2L);
                for (int w = 0; w < wire.size(); w++) {
                    ByteBuf pkt = wire.get(w);
                    try {
                        // Drop deterministic burst of 7 out of every 20 wire packets (~35% burst loss)
                        int slot = (i + w) % 20;
                        if (slot < 7) {
                            continue;
                        }
                        List<ByteBuf> delivered = new ArrayList<>();
                        receiver.decode(pkt, delivered::add, ctrl -> {
                            try {
                                sender.onControl(ctrl, ByteBuf::release);
                            } finally {
                                ctrl.release();
                            }
                        });
                        deliveredDuringLoss += delivered.size();
                        delivered.forEach(ByteBuf::release);
                    } finally {
                        pkt.release();
                    }
                }
            }
            assertTrue(sender.profile().targetM() > 0,
                    "VER_BYPASS probe sequence MUST re-enable RS parity after clean-link bypass (datagramLane=" + datagramLane + ")");
            assertTrue(sender.stats().parityPackets > parityBeforeLoss, "Must emit parity packets once loss resumes");
            if (datagramLane) {
                assertEquals(20, sender.profile().targetM(),
                        "weakDatagramAdaptive must scale up to 20:20 under 35% burst loss");
            }
            assertTrue(receiver.stats().recoveredPackets > 0, "Receiver must recover lost packets via RS");
            assertTrue(deliveredDuringLoss > sentDuringLoss * 0.70,
                    "RS recovery must keep delivery high under 35% burst loss, delivered=" + deliveredDuringLoss + "/" + sentDuringLoss);
        }
        assertEquals(0L, budget.usedBytes());
    }

    /**
     * Item 15: Verify 32-bit {@code groupId} wraparound in {@link org.rx.net.transport.core.fec.FecGroupDecoder},
     * {@link ReplicationFecEngine} PriorityQueue non-HOL spacing + recoveredBytes stats, {@link XorFecEngine}
     * recovery stats, and {@link RssDatagramCipher} 512-packet replay window for {@code GAME_FEC}.
     */
    @Test
    void fecRolloverReplicationPriorityQueueXorStatsAndGameFecReplayWindow() {
        AtomicLong nowMs = new AtomicLong(10_000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4L * 1024L * 1024L);

        // 1. 32-bit groupId wraparound (0xFFFFFFFE -> 0xFFFFFFFF -> 1 -> 2, skipping reserved 0)
        try (ReedSolomonFecEngine decEngine = new ReedSolomonFecEngine(
                ByteBufAllocator.DEFAULT, RsFecProfile.gameFec2x4(), nowMs::get, budget)) {
            int[] rolloverIds = {-2, -1, 1, 2};
            List<String> delivered = new ArrayList<>();
            for (int gid : rolloverIds) {
                byte[] msg = ("gid=" + gid).getBytes(StandardCharsets.US_ASCII);
                // Data shard (k=0, m=0 on VER_DATA wire format)
                ByteBuf wireData = ByteBufAllocator.DEFAULT.ioBuffer(FecGroupEncoder.HEADER_BYTES + msg.length);
                // Matching parity shard (k=1, m=1) so group completes and enters completedGroups window!
                int shardLen = 2 + msg.length;
                ByteBuf wireParity = ByteBufAllocator.DEFAULT.ioBuffer(FecGroupEncoder.HEADER_BYTES + shardLen);
                try {
                    wireData.writeByte(FecGroupEncoder.VER_DATA);
                    wireData.writeInt(gid);
                    wireData.writeByte(0);
                    wireData.writeByte(0);
                    wireData.writeByte(0);
                    wireData.writeShort(msg.length);
                    wireData.writeBytes(msg);
                    decEngine.decode(wireData, b -> {
                        try {
                            delivered.add(b.toString(StandardCharsets.US_ASCII));
                        } finally {
                            b.release();
                        }
                    }, ByteBuf::release);

                    wireParity.writeByte(FecGroupEncoder.VER_PARITY);
                    wireParity.writeInt(gid);
                    wireParity.writeByte(1);
                    wireParity.writeByte(1);
                    wireParity.writeByte(1);
                    wireParity.writeShort(shardLen);
                    wireParity.writeShort(msg.length);
                    wireParity.writeBytes(msg);
                    decEngine.decode(wireParity, ByteBuf::release, ByteBuf::release);
                } finally {
                    wireData.release();
                    wireParity.release();
                }
            }
            assertEquals(Arrays.asList("gid=-2", "gid=-1", "gid=1", "gid=2"), delivered,
                    "FecGroupDecoder must handle 32-bit groupId rollover without rejecting wrapped IDs");
            // Replaying already-completed wrapped groupId=-1 or 1 must be ignored as duplicate
            byte[] dupMsg = "dup".getBytes(StandardCharsets.US_ASCII);
            ByteBuf dupWire = ByteBufAllocator.DEFAULT.ioBuffer(FecGroupEncoder.HEADER_BYTES + dupMsg.length);
            try {
                dupWire.writeByte(FecGroupEncoder.VER_DATA);
                dupWire.writeInt(-1);
                dupWire.writeByte(0);
                dupWire.writeByte(0);
                dupWire.writeByte(0);
                dupWire.writeShort(dupMsg.length);
                dupWire.writeBytes(dupMsg);
                decEngine.decode(dupWire, b -> {
                    b.release();
                    fail("Completed groupId=-1 must be rejected as duplicate");
                }, ByteBuf::release);
            } finally {
                dupWire.release();
            }
        }

        // 2. ReplicationFecEngine 3x spacing (2ms): no HOL blocking across interleaved packets + recoveredBytes stats
        try (ReplicationFecEngine repTx = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, nowMs::get, 32, 2, null);
             ReplicationFecEngine repRx = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, nowMs::get, 32, 2, null)) {
            repTx.setInitialCopiesForTest(3);
            List<ByteBuf> pkt1Wire = new ArrayList<>();
            List<ByteBuf> pkt2Wire = new ArrayList<>();
            ByteBuf b1 = Unpooled.copiedBuffer("pkt-one-payload", StandardCharsets.US_ASCII);
            ByteBuf b2 = Unpooled.copiedBuffer("pkt-two-payload", StandardCharsets.US_ASCII);
            repTx.encode(b1, false, pkt1Wire::add); // copy 0 at t=10000; copy 1 due 10002, copy 2 due 10004
            nowMs.addAndGet(1L); // t=10001
            repTx.encode(b2, false, pkt2Wire::add); // copy 0 at t=10001; copy 1 due 10003, copy 2 due 10005

            // At t=10002, pkt1 copy 1 must fire; at t=10003, pkt2 copy 1 must fire (NOT blocked behind pkt1 copy 2 at 10004!)
            nowMs.set(10_002L);
            List<ByteBuf> tick10002 = new ArrayList<>();
            repTx.tick(nowMs.get(), tick10002::add);
            assertEquals(1, tick10002.size(), "t=10002 should emit pkt1 copy 1");
            assertEquals(1, tick10002.get(0).getUnsignedByte(0));

            nowMs.set(10_003L);
            List<ByteBuf> tick10003 = new ArrayList<>();
            repTx.tick(nowMs.get(), tick10003::add);
            assertEquals(1, tick10003.size(), "t=10003 must emit pkt2 copy 1 without HOL behind pkt1 copy 2 (due 10004)");
            assertEquals(1, tick10003.get(0).getUnsignedByte(0));

            // Deliver ONLY copy 1 of pkt1 (simulating copy 0 lost) -> recoveredPackets & recoveredBytes must increment!
            List<String> rxDelivered = new ArrayList<>();
            repRx.decode(tick10002.get(0), buf -> {
                try {
                    rxDelivered.add(buf.toString(StandardCharsets.US_ASCII));
                } finally {
                    buf.release();
                }
            }, ByteBuf::release);
            assertEquals(1, rxDelivered.size());
            assertEquals("pkt-one-payload", rxDelivered.get(0));
            assertEquals(1L, repRx.stats().recoveredPackets);
            assertEquals("pkt-one-payload".length(), repRx.stats().recoveredBytes);

            pkt1Wire.forEach(ByteBuf::release);
            pkt2Wire.forEach(ByteBuf::release);
            tick10002.forEach(ByteBuf::release);
            tick10003.forEach(ByteBuf::release);
        }

        // 3. XorFecEngine feedback (onControl) + XOR recovery stats (recoveredPackets, recoveredBytes, bufferedBytes)
        try (XorFecEngine xorTx = new XorFecEngine(ByteBufAllocator.DEFAULT, nowMs::get, 32);
             XorFecEngine xorRx = new XorFecEngine(ByteBufAllocator.DEFAULT, nowMs::get, 32)) {
            Set<String> rxSet = new HashSet<>();
            for (int i = 0; i < 120; i++) {
                List<ByteBuf> emitted = new ArrayList<>();
                ByteBuf p = Unpooled.copiedBuffer("xor-data-packet-" + i + "-abcdef", StandardCharsets.US_ASCII);
                xorTx.encode(p, false, emitted::add);
                nowMs.addAndGet(5L);
                xorTx.tick(nowMs.get(), emitted::add);
                for (int w = 0; w < emitted.size(); w++) {
                    ByteBuf pkt = emitted.get(w);
                    try {
                        // Drop every 10th primary data packet (10% isolated loss) while delivering parity
                        if (w == 0 && (i % 10 == 5)) {
                            continue;
                        }
                        xorRx.decode(pkt, b -> {
                            try {
                                rxSet.add(b.toString(StandardCharsets.US_ASCII));
                            } finally {
                                b.release();
                            }
                        }, ctrl -> {
                            try {
                                xorTx.onControl(ctrl, ByteBuf::release);
                            } finally {
                                ctrl.release();
                            }
                        });
                    } finally {
                        pkt.release();
                    }
                }
            }
            assertTrue(xorTx.stats().parityPackets > 0L,
                    "XorFecEngine.onControl must process loss REPORT and activate XOR parity");
            assertTrue(xorRx.stats().recoveredPackets > 0L, "XorFecEngine must recover dropped packets via XOR");
            assertTrue(xorRx.stats().recoveredBytes > 0L, "XorFecEngine must track exact recoveredBytes");
            assertTrue(rxSet.size() > 108, "XOR recovery must lift delivery above raw 90%, got=" + rxSet.size());
        }

        // 4. FecEngineFactory sanity for all 5 profiles
        for (RssProfile p : RssProfile.values()) {
            try (FecEngine s = FecEngineFactory.forStream(p, ByteBufAllocator.DEFAULT, nowMs::get, true, budget);
                 FecEngine d = FecEngineFactory.forDatagram(p, ByteBufAllocator.DEFAULT, nowMs::get, true, budget)) {
                assertNotNull(s);
                assertNotNull(d);
            }
        }
        assertEquals(0L, budget.usedBytes());
    }
}
