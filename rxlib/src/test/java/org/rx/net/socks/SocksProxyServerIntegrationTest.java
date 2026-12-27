package org.rx.net.socks;

import org.rx.net.rss.tcp.AdaptiveTcpHandler;
import org.rx.net.EgressCodec;

import java.util.concurrent.TimeUnit;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.socket.DatagramPacket;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.*;
import org.rx.net.AuthenticEndpoint;
import org.rx.core.RxConfig;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.socks.upstream.Udp2rawUpstream;
import org.rx.net.socks.upstream.UdpClientUpstream;
import org.rx.net.socks.upstream.Upstream;
import java.net.InetSocketAddress;
import org.rx.net.support.UpstreamSupport;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Arrays;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Slf4j
class SocksProxyServerIntegrationTest {
    static final class LocalRpcFacade implements SocksRpcContract {
        private final SocksProxyServer server;

        LocalRpcFacade(SocksProxyServer server) {
            this.server = server;
        }

        @Override
        public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) {
            SocksRpcContract.requireValidRpcToken(token);
            SocksRpcContract.fakeDict().putIfAbsent(fakeHost, org.rx.net.Sockets.parseEndpoint(realEndpoint));
            return true;
        }

        @Override
        public void addWhiteList(InetAddress endpoint, String token) {
            SocksRpcContract.requireValidRpcToken(token);
            server.getConfig().getWhiteList().add(endpoint);
        }

        @Override
        public List<InetAddress> resolveHost(InetAddress srcIp, String host) {
            try {
                return Collections.singletonList(InetAddress.getByName(host));
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean resetUdpRelay(int relayPort, String token) {
            return server.resetUdpRelay(relayPort, token);
        }

        @Override
        public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
            throw new UnsupportedOperationException("not used in SocksProxyServerIntegrationTest");
        }

        @Override
        public boolean claimUdpRelay(int relayPort, InetSocketAddress clientAddr, String token) {
            return server.claimUdpRelay(relayPort, clientAddr, token);
        }

        @Override
        public SocksRpcCapabilities capabilities(String token) {
            return server.socksRpcCapabilities(token);
        }

        @Override
        public UdpRelayGroupOpenResult openUdpRelayGroup(UdpRelayGroupOpenRequest request, String token) {
            return server.openUdpRelayGroup(request, token);
        }

        @Override
        public UdpRelayGroupUpdateResult addUdpRelays(String groupId, int count, String token) {
            return server.addUdpRelays(groupId, count, token);
        }

        @Override
        public boolean removeUdpRelay(String groupId, int relayPort, String token) {
            return server.removeUdpRelay(groupId, relayPort, token);
        }

        @Override
        public boolean heartbeatUdpRelayGroup(String groupId, String token) {
            return server.heartbeatUdpRelayGroup(groupId, token);
        }

        @Override
        public boolean closeUdpRelayGroup(String groupId, String token) {
            return server.closeUdpRelayGroup(groupId, token);
        }

        @Override
        public Udp2rawOpenResult openUdp2rawTunnel(Udp2rawOpenRequest request, String token) {
            return server.openUdp2rawTunnel(request, token);
        }

        @Override
        public boolean heartbeatUdp2rawTunnel(String tunnelId, String token) {
            return server.heartbeatUdp2rawTunnel(tunnelId, token);
        }

        @Override
        public boolean closeUdp2rawTunnel(String tunnelId, String token) {
            return server.closeUdp2rawTunnel(tunnelId, token);
        }
    }

    static final int TCP_ECHO_PORT = 15299;
    static final int TCP_BYPASS_ECHO_PORT = 15443;
    static final int UDP_ECHO_PORT = 15300;
    static ServerBootstrap tcpEchoBootstrap;
    static Channel tcpEchoChannel;
    static Channel tcpBypassEchoChannel;
    static Channel udpEchoChannel;
    static Bootstrap udpEchoBootstrap;

    @BeforeAll
    static void setup() throws Exception {
        RxConfig.INSTANCE.getStorage().setH2DbPath("./target/test-h2-socks-" + System.nanoTime());
        tcpEchoBootstrap = Sockets.serverBootstrap(ch -> ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ctx.writeAndFlush(msg);
            }
        }));
        tcpEchoChannel = tcpEchoBootstrap.bind(Sockets.newAnyEndpoint(TCP_ECHO_PORT)).sync().channel();
        tcpBypassEchoChannel = tcpEchoBootstrap.bind(Sockets.newAnyEndpoint(TCP_BYPASS_ECHO_PORT)).sync().channel();

        udpEchoBootstrap = Sockets.udpBootstrap(null, ob -> ob.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                // Echo back to sender
                ByteBuf content = msg.content().retain();
                ctx.writeAndFlush(new DatagramPacket(content, msg.sender()));
            }
        }));
        udpEchoChannel = udpEchoBootstrap.bind(Sockets.newAnyEndpoint(UDP_ECHO_PORT)).sync().channel();

        Thread.sleep(300);
        // Pre-load to avoid blocking Netty worker threads during first init
        Socks5InitialRequestHandler.DEFAULT.hashCode();
    }

    @AfterAll
    static void teardown() {
        if (tcpEchoChannel != null)
            tcpEchoChannel.close();
        if (tcpBypassEchoChannel != null)
            tcpBypassEchoChannel.close();
        if (tcpEchoBootstrap != null)
            Sockets.closeBootstrap(tcpEchoBootstrap);
        if (udpEchoChannel != null)
            udpEchoChannel.close();
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void rpcControlRejectsInvalidToken() {
        SocksProxyServer proxy = new SocksProxyServer(new SocksConfig(0));
        try {
            UdpRelayGroupOpenRequest request = new UdpRelayGroupOpenRequest();
            request.setInitialRelayCount(1);
            request.setMinActiveRelays(1);
            request.setMaxRelayCount(1);

            assertThrows(SecurityException.class, () -> proxy.socksRpcCapabilities("bad-token"));
            assertThrows(SecurityException.class, () -> proxy.openUdpRelayGroup(request, "bad-token"));
            assertThrows(SecurityException.class, () -> proxy.addUdpRelays("missing", 1, "bad-token"));
            assertThrows(SecurityException.class, () -> proxy.removeUdpRelay("missing", 1, "bad-token"));
            assertThrows(SecurityException.class, () -> proxy.heartbeatUdpRelayGroup("missing", "bad-token"));
            assertThrows(SecurityException.class, () -> proxy.closeUdpRelayGroup("missing", "bad-token"));
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void claimUdpRelayWithNullClientDoesNotLockRelay() {
        SocksConfig config = new SocksConfig(0);
        SocksProxyServer proxy = new SocksProxyServer(config);
        Channel relay = null;
        try {
            relay = Sockets.udpBootstrap(config, ch -> ch.pipeline().addLast(SocksUdpRelayHandler.DEFAULT))
                    .attr(SocksContext.SOCKS_SVR, proxy)
                    .bind(Sockets.newAnyEndpoint(0))
                    .sync()
                    .channel();
            proxy.registerUdpRelay(relay);

            int relayPort = ((InetSocketAddress) relay.localAddress()).getPort();
            assertTrue(proxy.claimUdpRelay(relayPort, null, SocksRpcContract.rpcToken()));
            assertNull(relay.attr(SocksUdpRelayHandler.ATTR_CLIENT_ADDR).get());
            assertFalse(Boolean.TRUE.equals(relay.attr(UdpRelayAttributes.ATTR_CLIENT_LOCKED).get()));
        } finally {
            if (relay != null) {
                relay.close().syncUninterruptibly();
            }
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5TcpConnect_withPasswordAuth_e2e() {
        int proxyPort = 15280;
        SocksUser usr = new SocksUser("u1");
        usr.setPassword("p1");

        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList(); // Trigger lazy init in calling thread
        SocksProxyServer proxy = new SocksProxyServer(config, new SocksAuthenticator(Collections.singletonList(usr)));

        try {
            Thread.sleep(1000);
            try (Socket s = new Socket("127.0.0.1", proxyPort)) {
                s.setSoTimeout(4000);
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();

                // 1) greeting supports username/password auth (0x02)
                log.info("Client sending greeting...");
                out.write(new byte[] {0x05, 0x01, 0x02});
                out.flush();
                byte[] hs = readExact(in, 2, 8000);
                assertArrayEquals(new byte[] {0x05, 0x02}, hs);
                log.info("Client received handshake response");

                // 2) auth subnegotiation (RFC1929)
                byte[] u = "u1".getBytes(StandardCharsets.US_ASCII);
                byte[] p = "p1".getBytes(StandardCharsets.US_ASCII);
                ByteBuf auth = Unpooled.buffer();
                auth.writeByte(0x01);
                auth.writeByte(u.length);
                auth.writeBytes(u);
                auth.writeByte(p.length);
                auth.writeBytes(p);
                log.info("Client sending auth...");
                out.write(toBytes(auth));
                out.flush();
                byte[] authResp = readExact(in, 2, 8000);
                assertArrayEquals(new byte[] {0x01, 0x00}, authResp);
                log.info("Client auth success");

                // 3) connect to tcp echo server
                out.write(buildSocks5ConnectReqIpv4("127.0.0.1", TCP_ECHO_PORT));
                out.flush();
                byte[] conn = readAtLeast(in, 4, 10, 3000);
                assertEquals(0x05, conn[0] & 0xFF);
                assertEquals(0x00, conn[1] & 0xFF);

                // 4) payload roundtrip
                String message = "auth-tcp-e2e";
                out.write(message.getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] back = readExact(in, message.getBytes(StandardCharsets.UTF_8).length, 5000);
                assertEquals(message, new String(back, StandardCharsets.UTF_8));

                // 5) Additional rounds
                for (int i = 0; i < 10; i++) {
                    String loopMsg = "loop-msg-" + i;
                    out.write(loopMsg.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    byte[] loopBack = readExact(in, loopMsg.getBytes(StandardCharsets.UTF_8).length, 5000);
                    assertEquals(loopMsg, new String(loopBack, StandardCharsets.UTF_8));
                }
            }
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5UdpRelay_e2e() {
        // RFC 1928: UDP relay requires a TCP control connection with UDP_ASSOCIATE command first.
        int proxyPort = 15281;
        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList(); // Trigger lazy init in calling thread
        SocksProxyServer proxy = new SocksProxyServer(config, null);

        try {
            Thread.sleep(1000);

            // 1) Establish TCP control connection and request UDP_ASSOCIATE
            Socket tcp = new Socket("127.0.0.1", proxyPort);
            tcp.setSoTimeout(4000);
            OutputStream tcpOut = tcp.getOutputStream();
            InputStream tcpIn = tcp.getInputStream();

            // Greeting: no auth
            tcpOut.write(new byte[] {0x05, 0x01, 0x00});
            tcpOut.flush();
            byte[] hsResp = readExact(tcpIn, 2, 4000);
            assertArrayEquals(new byte[] {0x05, 0x00}, hsResp);

            // UDP_ASSOCIATE request (0x03), DST = 0.0.0.0:0
            tcpOut.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            tcpOut.flush();

            // Read response: VER(1) + REP(1) + RSV(1) + ATYP(1) + BND.ADDR + BND.PORT
            byte[] udpAssocResp = readAtLeast(tcpIn, 10, 32, 4000);
            assertEquals(0x05, udpAssocResp[0] & 0xFF, "VER");
            assertEquals(0x00, udpAssocResp[1] & 0xFF, "REP must be SUCCESS");
            // ATYP == 0x01 (IPv4): BND.ADDR(4) + BND.PORT(2)
            assertEquals(0x01, udpAssocResp[3] & 0xFF, "ATYP must be IPv4");
            int relayPort = ((udpAssocResp[8] & 0xFF) << 8) | (udpAssocResp[9] & 0xFF);
            assertTrue(relayPort > 0 && relayPort < 65536, "relayPort must be valid: " + relayPort);
            log.info("UDP relay port: {}", relayPort);

            // 2) Send UDP datagrams to the relay port
            DatagramSocket sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            sock.setSoTimeout(4000);
            try {
                byte[] payload = "udp-e2e".getBytes(StandardCharsets.UTF_8);
                ByteBuf header = Unpooled.buffer();
                header.writeZero(3); // RSV(2)+FRAG(1)
                header.writeByte(0x01); // IPv4
                header.writeBytes(new byte[] {127, 0, 0, 1});
                header.writeShort(UDP_ECHO_PORT);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                sock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPort));

                byte[] resp = new byte[256];
                java.net.DatagramPacket p = new java.net.DatagramPacket(resp, resp.length);
                sock.receive(p);

                assertTrue(p.getLength() >= 10, "response too short");
                assertEquals(0, resp[0]);
                assertEquals(0, resp[1]);
                assertEquals(0, resp[2]);
                assertEquals(0x01, resp[3]);
                assertEquals(127, resp[4]);
                assertEquals(0, resp[5]);
                assertEquals(0, resp[6]);
                assertEquals(1, resp[7]);
                int respPort = ((resp[8] & 0xFF) << 8) | (resp[9] & 0xFF);
                assertEquals(UDP_ECHO_PORT, respPort);

                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(resp, 10, echoed, 0, echoed.length);
                assertArrayEquals(payload, echoed);

                // Additional UDP rounds
                for (int i = 0; i < 10; i++) {
                    byte[] mPayload = ("udp-msg-" + i).getBytes(StandardCharsets.UTF_8);
                    ByteBuf mHeader = Unpooled.buffer();
                    mHeader.writeZero(3);
                    mHeader.writeByte(0x01);
                    mHeader.writeBytes(new byte[] {127, 0, 0, 1});
                    mHeader.writeShort(UDP_ECHO_PORT);
                    mHeader.writeBytes(mPayload);
                    byte[] mReq = toBytes(mHeader);
                    sock.send(new java.net.DatagramPacket(mReq, mReq.length,
                            InetAddress.getByName("127.0.0.1"), relayPort));

                    byte[] mResp = new byte[256];
                    java.net.DatagramPacket mp = new java.net.DatagramPacket(mResp, mResp.length);
                    sock.receive(mp);
                    byte[] mEchoed = new byte[mp.getLength() - 10];
                    System.arraycopy(mResp, 10, mEchoed, 0, mEchoed.length);
                    assertArrayEquals(mPayload, mEchoed);
                }
            } finally {
                sock.close();
                tcp.close();
            }
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5UdpAssociate_FakeCommandDestinationDoesNotFailRecovery() {
        int proxyPort = 15324;
        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList();
        SocksProxyServer proxy = new SocksProxyServer(config, null);

        try {
            Thread.sleep(300);
            try (Socket tcp = new Socket("127.0.0.1", proxyPort)) {
                tcp.setSoTimeout(4000);
                OutputStream out = tcp.getOutputStream();
                InputStream in = tcp.getInputStream();

                out.write(new byte[]{0x05, 0x01, 0x00});
                out.flush();
                assertArrayEquals(new byte[]{0x05, 0x00}, readExact(in, 2, 4000));

                byte[] host = SocksRpcContract.newFakeHost().getBytes(StandardCharsets.US_ASCII);
                ByteBuf req = Unpooled.buffer(7 + host.length);
                req.writeByte(0x05);
                req.writeByte(0x03);
                req.writeByte(0x00);
                req.writeByte(0x03);
                req.writeByte(host.length);
                req.writeBytes(host);
                req.writeShort(443);
                out.write(toBytes(req));
                out.flush();

                byte[] resp = readAtLeast(in, 10, 32, 4000);
                assertEquals(0x05, resp[0] & 0xFF, "VER");
                assertEquals(0x00, resp[1] & 0xFF, "UDP_ASSOCIATE must ignore fake command dst");
            }
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 60)
    void socks5UdpRelay_chained_e2e() {
        // Scenario: Client -> Proxy A (15284) -> Proxy B (15285) -> UDP Echo Server (UDP_ECHO_PORT)
        int proxyAPort = 15284;
        int proxyBPort = 15285;

        // 1) Started Proxy B (Relay Server)
        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB, null);

        // 2) Started Proxy A (Client Server) with custom UDP route
        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA, null);

        // Setup Upstream for A to forward to B
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        proxyA.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dstEp = e.getFirstDestination();
            log.info("ProxyA routing UDP to ProxyB for dst: {}", dstEp);
            e.setUpstream(new SocksUdpUpstream(dstEp, configA, supportB));
        });

        try {
            Thread.sleep(1000);

            // 3) Client -> Proxy A: Establish TCP control and request UDP_ASSOCIATE
            Socket tcp = new Socket("127.0.0.1", proxyAPort);
            tcp.setSoTimeout(10000);
            OutputStream tcpOut = tcp.getOutputStream();
            InputStream tcpIn = tcp.getInputStream();

            // Greeting
            tcpOut.write(new byte[] {0x05, 0x01, 0x00});
            tcpOut.flush();
            readExact(tcpIn, 2, 4000);

            // UDP_ASSOCIATE
            tcpOut.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            tcpOut.flush();
            byte[] response = readAtLeast(tcpIn, 10, 32, 4000);
            int relayPortA = ((response[8] & 0xFF) << 8) | (response[9] & 0xFF);
            log.info("Proxy A relay port: {}", relayPortA);

            // 4) Send UDP packet to Proxy A relay port
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(10000);
            try {
                byte[] payload = "chained-udp-test".getBytes(StandardCharsets.UTF_8);
                ByteBuf header = Unpooled.buffer();
                header.writeZero(3);
                header.writeByte(0x01); // IPv4
                header.writeBytes(new byte[] {127, 0, 0, 1});
                header.writeShort(UDP_ECHO_PORT);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                clientSock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPortA));

                // 5) Receive echo response
                byte[] respBuf = new byte[512];
                java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                clientSock.receive(p);

                assertTrue(p.getLength() >= 10);
                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(respBuf, 10, echoed, 0, echoed.length);
                assertEquals("chained-udp-test", new String(echoed, StandardCharsets.UTF_8));
                log.info("Chained UDP relay success!");
            } finally {
                clientSock.close();
                tcp.close();
            }
        } finally {
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 60)
    void socks5UdpRelay_chained_withUdpRedundant_plainReplyToClient_e2e() {
        int proxyAPort = 15318;
        int proxyBPort = 15319;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        configB.setUdpRedundantMultiplier(2);
        SocksProxyServer proxyB = new SocksProxyServer(configB, null);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpRedundantMultiplier(2);
        SocksProxyServer proxyA = new SocksProxyServer(configA, null);

        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);

            Socket tcp = new Socket("127.0.0.1", proxyAPort);
            tcp.setSoTimeout(10000);
            OutputStream tcpOut = tcp.getOutputStream();
            InputStream tcpIn = tcp.getInputStream();

            tcpOut.write(new byte[] {0x05, 0x01, 0x00});
            tcpOut.flush();
            readExact(tcpIn, 2, 4000);

            tcpOut.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            tcpOut.flush();
            byte[] response = readAtLeast(tcpIn, 10, 32, 4000);
            int relayPortA = ((response[8] & 0xFF) << 8) | (response[9] & 0xFF);

            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(10000);
            try {
                byte[] payload = "chained-udp-rdnt".getBytes(StandardCharsets.UTF_8);
                ByteBuf header = Unpooled.buffer();
                header.writeZero(3);
                header.writeByte(0x01);
                header.writeBytes(new byte[] {127, 0, 0, 1});
                header.writeShort(UDP_ECHO_PORT);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                clientSock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPortA));

                byte[] resp = new byte[512];
                java.net.DatagramPacket p = new java.net.DatagramPacket(resp, resp.length);
                clientSock.receive(p);

                assertTrue(p.getLength() >= 10);
                assertEquals(0, resp[0] & 0xFF, "local SOCKS5 client 不应看到 RDNT 头");
                assertEquals(0, resp[1] & 0xFF, "local SOCKS5 client 不应看到 RDNT 头");
                assertEquals(0, resp[2] & 0xFF, "FRAG must stay 0");
                assertEquals(0x01, resp[3] & 0xFF, "ATYP must remain IPv4");
                int respPort = ((resp[8] & 0xFF) << 8) | (resp[9] & 0xFF);
                assertEquals(UDP_ECHO_PORT, respPort);

                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(resp, 10, echoed, 0, echoed.length);
                assertArrayEquals(payload, echoed);
            } finally {
                clientSock.close();
                tcp.close();
            }
        } finally {
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 30)
    void socks5TcpConnect_chained_withCompressedTunnel_bypassCandidatePort_e2e() {
        int proxyAPort = 15322;
        int proxyBPort = 15323;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        configB.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        SocksProxyServer proxyB = new SocksProxyServer(configB, null);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA, null);

        SocksConfig tunnelConf = new SocksConfig();
        tunnelConf.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        tunnelConf.setTcpCompressionLevel(5);
        tunnelConf.setConnectTimeoutMillis(4000);

        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        proxyA.onTcpRoute.replace((s, e) -> e.setUpstream(new SocksTcpUpstream(e.getFirstDestination(), tunnelConf, supportB)));

        try {
            Thread.sleep(1000);
            try (Socket s = new Socket("127.0.0.1", proxyAPort)) {
                s.setSoTimeout(4000);
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();

                out.write(new byte[] {0x05, 0x01, 0x00});
                out.flush();
                assertArrayEquals(new byte[] {0x05, 0x00}, readExact(in, 2, 8000));

                out.write(buildSocks5ConnectReqIpv4("127.0.0.1", TCP_BYPASS_ECHO_PORT));
                out.flush();
                byte[] conn = readAtLeast(in, 4, 10, 3000);
                assertEquals(0x05, conn[0] & 0xFF);
                assertEquals(0x00, conn[1] & 0xFF);

                String message = "compressed-bypass-candidate";
                out.write(message.getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] back = readExact(in, message.getBytes(StandardCharsets.UTF_8).length, 5000);
                assertEquals(message, new String(back, StandardCharsets.UTF_8));

                for (int i = 0; i < 5; i++) {
                    String loopMsg = "bypass-loop-" + i;
                    out.write(loopMsg.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    byte[] loopBack = readExact(in, loopMsg.getBytes(StandardCharsets.UTF_8).length, 5000);
                    assertEquals(loopMsg, new String(loopBack, StandardCharsets.UTF_8));
                }
            }
        } finally {
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 60)
    void socks5UdpRelay_chained_withUdpCompressAndRedundant_e2e() {
        int proxyAPort = 15320;
        int proxyBPort = 15321;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        configB.setUdpRedundantMultiplier(2);
        configB.setUdpCompressEnabled(true);
        configB.setUdpCompressMinPayloadBytes(1);
        configB.setUdpCompressMinSavingsBytes(1);
        configB.setUdpCompressMinSavingsRatio(0.01D);
        SocksProxyServer proxyB = new SocksProxyServer(configB, null);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpRedundantMultiplier(2);
        configA.setUdpCompressEnabled(true);
        configA.setUdpCompressMinPayloadBytes(1);
        configA.setUdpCompressMinSavingsBytes(1);
        configA.setUdpCompressMinSavingsRatio(0.01D);
        SocksProxyServer proxyA = new SocksProxyServer(configA, null);

        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);

            Socket tcp = new Socket("127.0.0.1", proxyAPort);
            tcp.setSoTimeout(10000);
            OutputStream tcpOut = tcp.getOutputStream();
            InputStream tcpIn = tcp.getInputStream();

            tcpOut.write(new byte[] {0x05, 0x01, 0x00});
            tcpOut.flush();
            readExact(tcpIn, 2, 4000);

            tcpOut.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            tcpOut.flush();
            byte[] response = readAtLeast(tcpIn, 10, 32, 4000);
            int relayPortA = ((response[8] & 0xFF) << 8) | (response[9] & 0xFF);

            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(10000);
            try {
                byte[] payload = new byte[320];
                java.util.Arrays.fill(payload, (byte) 'B');
                ByteBuf header = Unpooled.buffer();
                header.writeZero(3);
                header.writeByte(0x01);
                header.writeBytes(new byte[] {127, 0, 0, 1});
                header.writeShort(UDP_ECHO_PORT);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                clientSock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPortA));

                byte[] resp = new byte[1024];
                java.net.DatagramPacket p = new java.net.DatagramPacket(resp, resp.length);
                clientSock.receive(p);

                assertTrue(p.getLength() >= 10);
                assertEquals(0, resp[0] & 0xFF, "local SOCKS5 client 不应看到 UCMP / RDNT 头");
                assertEquals(0, resp[1] & 0xFF, "local SOCKS5 client 不应看到 UCMP / RDNT 头");
                assertEquals(0, resp[2] & 0xFF, "FRAG must stay 0");
                assertEquals(0x01, resp[3] & 0xFF, "ATYP must remain IPv4");
                int respPort = ((resp[8] & 0xFF) << 8) | (resp[9] & 0xFF);
                assertEquals(UDP_ECHO_PORT, respPort);

                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(resp, 10, echoed, 0, echoed.length);
                assertArrayEquals(payload, echoed);
            } finally {
                clientSock.close();
                tcp.close();
            }
        } finally {
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 40)
    void socks5UdpRelay_chained_withLeasePool_reusesProxyBRelay() {
        int proxyAPort = 15286;
        int proxyBPort = 15287;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB, null);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpLeasePoolEnabled(true);
        configA.setUdpLeasePoolMinSize(1);
        configA.setUdpLeasePoolMaxSize(1);
        configA.setUdpLeasePoolMaxIdleMillis(30_000);
        SocksProxyServer proxyA = new SocksProxyServer(configA, null);

        HashMap<String, String> parameters = new HashMap<>();
        parameters.put("udpRelayIdleSeconds", "120");
        AuthenticEndpoint endpointB = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null, parameters);
        UpstreamSupport supportB = new UpstreamSupport(endpointB, new LocalRpcFacade(proxyB));
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);
            assertTrue(sendUdpViaProxy(proxyAPort, "lease-pool-first", 5), "first pooled UDP send should eventually succeed");
            waitForCondition(() -> proxyB.udpRelayRegistry.size() == 1, 5000, "proxyB relay should stay open after first client closes");
            waitForLeaseAvailable(configA, supportB);
            Integer relayPort = proxyB.udpRelayRegistry.keySet().iterator().next();

            assertTrue(sendUdpViaProxy(proxyAPort, "lease-pool-second", 5), "second pooled UDP send should eventually succeed");
            waitForCondition(() -> proxyB.udpRelayRegistry.size() == 1, 5000, "proxyB relay should be reused");
            assertEquals(relayPort, proxyB.udpRelayRegistry.keySet().iterator().next(), "lease pool should reuse the same relay port");
        } finally {
            proxyA.close();
            proxyB.close();
            Socks5UpstreamPoolManager.INSTANCE.closeAll();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5UdpRelay_udp2raw_chained_e2e() {
        int proxyAPort = 15288;
        int proxyBPort = 15289;

        // 1) Setup Proxy B (udp2raw server)
        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.setEnableUdp2raw(true);
        configB.setDebug(true);
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        // 2) Setup Proxy A (udp2raw client chained to B)
        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.setEnableUdp2raw(true);
        configA.setDebug(true);
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        proxyA.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dstEp = e.getFirstDestination();
            log.info("ProxyA routing UDP(udp2raw) to ProxyB for dst {}", dstEp);
            e.setUpstream(new SocksUdpUpstream(dstEp, configA, supportB));
        });

        try {
            Thread.sleep(1000);

            // 3) Client: UDP_ASSOCIATE to Proxy A
            DatagramSocket clientSock = new DatagramSocket();
            try (Socket tcp = new Socket("127.0.0.1", proxyAPort)) {
                tcp.setSoTimeout(5000);
                OutputStream out = tcp.getOutputStream();
                InputStream in = tcp.getInputStream();

                // Handshake
                out.write(new byte[] {0x05, 0x01, 0x00});
                out.flush();
                readExact(in, 2, 5000);

                // UDP_ASSOCIATE
                byte[] reqUdp = new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
                out.write(reqUdp);
                out.flush();
                byte[] resp = readAtLeast(in, 10, 22, 5000);

                int relayPortA = ((resp[resp.length - 2] & 0xFF) << 8) | (resp[resp.length - 1] & 0xFF);
                log.info("ProxyA relay port: {}", relayPortA);

                // 4) Send UDP echo request through Proxy A
                // packet: [header(10)][payload]
                ByteBuf header = Unpooled.buffer();
                header.writeShort(0); // rsv
                header.writeByte(0); // frag
                header.writeByte(0x01); // ipv4
                header.writeBytes(new byte[] {127, 0, 0, 1});
                header.writeShort(UDP_ECHO_PORT);
                byte[] payload = "udp2raw-chained-test".getBytes(StandardCharsets.UTF_8);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                clientSock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPortA));

                // 5) Receive echo response
                byte[] respBuf = new byte[1024];
                java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                clientSock.setSoTimeout(8000);
                clientSock.receive(p);

                assertTrue(p.getLength() >= 10);
                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(respBuf, 10, echoed, 0, echoed.length);
                assertEquals("udp2raw-chained-test", new String(echoed, StandardCharsets.UTF_8));
                log.info("UDP2RAW Chained UDP relay success!");
            } finally {
                clientSock.close();
            }
        } finally {
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void socks5UdpRelay_udp2rawUpstream_fixedEntry_e2e() {
        String oldToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-upstream-token");
        SocksProxyServer proxyA = null;
        SocksProxyServer proxyB = null;
        try {
            SocksConfig configB = new SocksConfig(Sockets.newLoopbackEndpoint(freeLoopbackTcpUdpPort()));
            configB.setEnableUdp2raw(true);
            configB.setUdp2rawAuthMode(Udp2rawAuthMode.FIRST_PACKET_MAC);
            proxyB = new SocksProxyServer(configB, null);
            int proxyBPort = ((InetSocketAddress) proxyB.tcpChannels.get(0).localAddress()).getPort();

            SocksConfig configA = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            configA.setEnableUdp2raw(false);
            proxyA = new SocksProxyServer(configA, null);
            int proxyAPort = ((InetSocketAddress) proxyA.tcpChannels.get(0).localAddress()).getPort();

            UpstreamSupport supportB = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null),
                    new LocalRpcFacade(proxyB));
            SocksProxyServer finalProxyB = proxyB;
            proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new Udp2rawUpstream(e.getFirstDestination(), configA, supportB)));

            assertTrue(sendUdpViaProxy(proxyAPort, "udp2raw-upstream-fixed-entry", 5));
            assertEquals(0, finalProxyB.udpRelayRegistry.size(),
                    "udp2raw fixed entry must not create standard SOCKS5 UDP relay entries on B");
        } finally {
            if (proxyA != null) {
                proxyA.close();
            }
            if (proxyB != null) {
                proxyB.close();
            }
            RxConfig.INSTANCE.setRtoken(oldToken);
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void socks5UdpRelay_udp2rawUpstream_viaExternalUdpClient_e2e() {
        String oldToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-upstream-external-client-token");
        SocksProxyServer proxyA = null;
        SocksProxyServer proxyB = null;
        Channel udpClient = null;
        try {
            SocksConfig configB = new SocksConfig(Sockets.newLoopbackEndpoint(freeLoopbackTcpUdpPort()));
            configB.setEnableUdp2raw(true);
            configB.setUdp2rawAuthMode(Udp2rawAuthMode.FIRST_PACKET_MAC);
            proxyB = new SocksProxyServer(configB, null);
            int proxyBPort = ((InetSocketAddress) proxyB.tcpChannels.get(0).localAddress()).getPort();
            int proxyBEntryPort = proxyB.getUdp2rawEntryAddress().getPort();
            InetSocketAddress proxyBEntry = new InetSocketAddress("127.0.0.1", proxyBEntryPort);

            AtomicReference<InetSocketAddress> proxyAAddress = new AtomicReference<>();
            udpClient = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(
                    new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                            InetSocketAddress sender = msg.sender();
                            if (sender.getPort() == proxyBEntryPort) {
                                InetSocketAddress client = proxyAAddress.get();
                                if (client != null) {
                                    ctx.writeAndFlush(new DatagramPacket(msg.content().retain(), client));
                                }
                                return;
                            }
                            proxyAAddress.set(sender);
                            ctx.writeAndFlush(new DatagramPacket(msg.content().retain(), proxyBEntry));
                        }
                    })).bind(Sockets.newLoopbackEndpoint(0)).sync().channel();
            InetSocketAddress udpClientAddress = (InetSocketAddress) udpClient.localAddress();

            SocksConfig configA = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            configA.setEnableUdp2raw(false);
            proxyA = new SocksProxyServer(configA, null);
            int proxyAPort = ((InetSocketAddress) proxyA.tcpChannels.get(0).localAddress()).getPort();

            UpstreamSupport supportB = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null),
                    new LocalRpcFacade(proxyB));
            supportB.setUdpClient(udpClientAddress);
            SocksProxyServer finalProxyB = proxyB;
            proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new Udp2rawUpstream(e.getFirstDestination(), configA, supportB)));

            assertTrue(sendUdpViaProxy(proxyAPort, "udp2raw-external-client", 5));
            assertEquals(0, finalProxyB.udpRelayRegistry.size(),
                    "udp2raw via external UDP client must not create standard SOCKS5 UDP relay entries on B");
        } finally {
            if (udpClient != null) {
                udpClient.close();
            }
            if (proxyA != null) {
                proxyA.close();
            }
            if (proxyB != null) {
                proxyB.close();
            }
            RxConfig.INSTANCE.setRtoken(oldToken);
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void socks5UdpRelay_udp2rawUpstream_fixedEntry_compressAndRedundant_e2e() {
        String oldToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-upstream-p6-token");
        SocksProxyServer proxyA = null;
        SocksProxyServer proxyB = null;
        try {
            SocksConfig configB = new SocksConfig(Sockets.newLoopbackEndpoint(freeLoopbackTcpUdpPort()));
            configB.setEnableUdp2raw(true);
            configB.setUdp2rawAuthMode(Udp2rawAuthMode.FIRST_PACKET_MAC);
            configB.setUdpCompressEnabled(true);
            configB.setUdpCompressMinPayloadBytes(1);
            configB.setUdpCompressMinSavingsBytes(1);
            configB.setUdpCompressMinSavingsRatio(0.01D);
            configB.setUdpRedundantMultiplier(2);
            proxyB = new SocksProxyServer(configB, null);
            int proxyBPort = ((InetSocketAddress) proxyB.tcpChannels.get(0).localAddress()).getPort();

            SocksConfig configA = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            configA.setEnableUdp2raw(false);
            configA.setUdpCompressEnabled(true);
            configA.setUdpCompressMinPayloadBytes(1);
            configA.setUdpCompressMinSavingsBytes(1);
            configA.setUdpCompressMinSavingsRatio(0.01D);
            configA.setUdpRedundantMultiplier(2);
            proxyA = new SocksProxyServer(configA, null);
            int proxyAPort = ((InetSocketAddress) proxyA.tcpChannels.get(0).localAddress()).getPort();

            UpstreamSupport supportB = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null),
                    new LocalRpcFacade(proxyB));
            SocksProxyServer finalProxyB = proxyB;
            proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new Udp2rawUpstream(e.getFirstDestination(), configA, supportB)));

            char[] chars = new char[320];
            Arrays.fill(chars, 'D');
            assertTrue(sendUdpViaProxy(proxyAPort, new String(chars), 5));
            assertEquals(0, finalProxyB.udpRelayRegistry.size(),
                    "udp2raw compress/redundant path must not create standard SOCKS5 UDP relay entries on B");
        } finally {
            if (proxyA != null) {
                proxyA.close();
            }
            if (proxyB != null) {
                proxyB.close();
            }
            RxConfig.INSTANCE.setRtoken(oldToken);
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_udp2rawUpstream_fixedEntry_e2e() {
        String oldToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-ss-upstream-token");
        SocksProxyServer proxyB = null;
        ShadowsocksServer ssServer = null;
        DatagramSocket clientSock = null;
        try {
            SocksConfig configB = new SocksConfig(Sockets.newLoopbackEndpoint(freeLoopbackTcpUdpPort()));
            configB.setEnableUdp2raw(true);
            configB.setUdp2rawAuthMode(Udp2rawAuthMode.FIRST_PACKET_MAC);
            proxyB = new SocksProxyServer(configB, null);
            int proxyBPort = ((InetSocketAddress) proxyB.tcpChannels.get(0).localAddress()).getPort();

            ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0),
                    org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "udp2raw-ss-pwd");
            ssServer = new ShadowsocksServer(ssConfig);
            int ssPort = ((InetSocketAddress) ssServer.udpChannels.get(0).localAddress()).getPort();

            SocksConfig tunnelConfig = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            UpstreamSupport supportB = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null),
                    new LocalRpcFacade(proxyB));
            ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new Udp2rawUpstream(e.getFirstDestination(), tunnelConfig, supportB)));

            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(
                    ssConfig.getMethod(), ssConfig.getPassword(), true);
            clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-udp2raw-fixed-entry");
            assertEquals(0, proxyB.udpRelayRegistry.size(),
                    "SS -> udp2raw fixed entry must not create standard SOCKS5 UDP relay entries on B");
        } finally {
            if (clientSock != null) {
                clientSock.close();
            }
            if (ssServer != null) {
                ssServer.close();
            }
            if (proxyB != null) {
                proxyB.close();
            }
            RxConfig.INSTANCE.setRtoken(oldToken);
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_udpClientUpstream_preservesSocks5Header_e2e() {
        Channel udpClient = null;
        ShadowsocksServer ssServer = null;
        DatagramSocket clientSock = null;
        try {
            udpClient = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(
                    new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                            ByteBuf in = msg.content();
                            if (!UdpManager.isValidSocks5UdpPacket(in)) {
                                return;
                            }
                            InetSocketAddress dst = UdpManager.socks5Decode(in);
                            ctx.writeAndFlush(new DatagramPacket(UdpManager.socks5Encode(in.retain(), dst), msg.sender()));
                        }
                    })).bind(Sockets.newLoopbackEndpoint(0)).sync().channel();
            InetSocketAddress udpClientAddress = (InetSocketAddress) udpClient.localAddress();

            ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0),
                    org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "udp-client-ss-pwd");
            ssServer = new ShadowsocksServer(ssConfig);
            int ssPort = ((InetSocketAddress) ssServer.udpChannels.get(0).localAddress()).getPort();

            SocksConfig tunnelConfig = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new UdpClientUpstream(e.getFirstDestination(), tunnelConfig, udpClientAddress)));

            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(
                    ssConfig.getMethod(), ssConfig.getPassword(), true);
            clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-udp-client-upstream");
        } finally {
            if (clientSock != null) {
                clientSock.close();
            }
            if (ssServer != null) {
                ssServer.close();
            }
            if (udpClient != null) {
                udpClient.close();
            }
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_udp2rawUpstream_fixedEntry_compressAndRedundant_e2e() {
        String oldToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-ss-upstream-p6-token");
        SocksProxyServer proxyB = null;
        ShadowsocksServer ssServer = null;
        DatagramSocket clientSock = null;
        try {
            SocksConfig configB = new SocksConfig(Sockets.newLoopbackEndpoint(freeLoopbackTcpUdpPort()));
            configB.setEnableUdp2raw(true);
            configB.setUdp2rawAuthMode(Udp2rawAuthMode.FIRST_PACKET_MAC);
            configB.setUdpCompressEnabled(true);
            configB.setUdpCompressMinPayloadBytes(1);
            configB.setUdpCompressMinSavingsBytes(1);
            configB.setUdpCompressMinSavingsRatio(0.01D);
            configB.setUdpRedundantMultiplier(2);
            proxyB = new SocksProxyServer(configB, null);
            int proxyBPort = ((InetSocketAddress) proxyB.tcpChannels.get(0).localAddress()).getPort();

            ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0),
                    org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "udp2raw-ss-p6-pwd");
            ssServer = new ShadowsocksServer(ssConfig);
            int ssPort = ((InetSocketAddress) ssServer.udpChannels.get(0).localAddress()).getPort();

            SocksConfig tunnelConfig = new SocksConfig(Sockets.newLoopbackEndpoint(0));
            tunnelConfig.setUdpCompressEnabled(true);
            tunnelConfig.setUdpCompressMinPayloadBytes(1);
            tunnelConfig.setUdpCompressMinSavingsBytes(1);
            tunnelConfig.setUdpCompressMinSavingsRatio(0.01D);
            tunnelConfig.setUdpRedundantMultiplier(2);
            UpstreamSupport supportB = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null),
                    new LocalRpcFacade(proxyB));
            ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(
                    new Udp2rawUpstream(e.getFirstDestination(), tunnelConfig, supportB)));

            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(
                    ssConfig.getMethod(), ssConfig.getPassword(), true);
            clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            char[] chars = new char[320];
            Arrays.fill(chars, 'S');
            assertShadowsocksUdpEcho(clientSock, ssPort, crypto, new String(chars));
            assertEquals(0, proxyB.udpRelayRegistry.size(),
                    "SS -> udp2raw compress/redundant path must not create standard SOCKS5 UDP relay entries on B");
        } finally {
            if (clientSock != null) {
                clientSock.close();
            }
            if (ssServer != null) {
                ssServer.close();
            }
            if (proxyB != null) {
                proxyB.close();
            }
            RxConfig.INSTANCE.setRtoken(oldToken);
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void shadowsocksUdpRelay_socks5_chained_e2e() {
        int proxyBPort = 15291;
        int proxyAPort = 15292;
        int ssPort = 15293;

        // 1) SocksProxy B (Target gateway)
        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        // 2) SocksProxy A (Intermediate proxy)
        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        // 3) Shadowsocks Server
        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort), org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "testpwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        // Setup upstreams: SS -> ProxyA -> ProxyB
        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);

        ssServer.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dstEp = e.getFirstDestination();
            SocksConfig aConf = new SocksConfig(proxyAPort);
            e.setUpstream(new SocksUdpUpstream(dstEp, aConf, supportA));
        });

        proxyA.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dstEp = e.getFirstDestination();
            SocksConfig bConf = new SocksConfig(proxyBPort);
            e.setUpstream(new SocksUdpUpstream(dstEp, bConf, supportB));
        });

        try {
            Thread.sleep(1000);

            // 4) Shadowsocks Client (Raw UDP send)
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);

            try {
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);

                boolean ok = false;
                for (int i = 0; i < 15; i++) {
                    // Pack UDP Echo Request
                    ByteBuf addrBuf = Unpooled.buffer(64);
                    byte[] encrypted;
                    try {
                        UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
                        byte[] payload = "ss-to-socks-chained".getBytes(StandardCharsets.UTF_8);
                        addrBuf.writeBytes(payload);

                        ByteBuf encryptedBuf = crypto.encrypt(addrBuf);
                        encrypted = toBytes(encryptedBuf);
                    } finally {
                        addrBuf.release();
                    }

                    clientSock.send(new java.net.DatagramPacket(encrypted, encrypted.length, InetAddress.getByName("127.0.0.1"), ssPort));

                    // 5) Receive and Decrypt response
                    byte[] respBuf = new byte[1024];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                    try {
                        clientSock.receive(p);
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }

                    byte[] receivedEncrypted = new byte[p.getLength()];
                    System.arraycopy(respBuf, 0, receivedEncrypted, 0, p.getLength());

                    ByteBuf encIn = Unpooled.wrappedBuffer(receivedEncrypted);
                    ByteBuf decBuf = null;
                    try {
                        decBuf = crypto.decrypt(encIn);
                        InetSocketAddress srcEp = UdpManager.decode(decBuf); // The real sender!

                        byte[] echoed = new byte[decBuf.readableBytes()];
                        decBuf.readBytes(echoed);
                        assertEquals("ss-to-socks-chained", new String(echoed, StandardCharsets.UTF_8));
                        assertEquals(UDP_ECHO_PORT, srcEp.getPort());

                        log.info("Shadowsocks chained UDP relay success: src={}", srcEp);
                    } finally {
                        encIn.release();
                        if (decBuf != null) {
                            decBuf.release();
                        }
                    }
                    ok = true;
                    break;
                }
                assertTrue(ok, "Did not receive UDP chain relay echo within max attempts.");
            } finally {
                clientSock.close();
            }

        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 25)
    void shadowsocksUdpRelay_socks5_chained_withPortHopping_e2e() {
        int proxyBPort = 15460;
        int proxyAPort = 15461;
        int ssPort = 15462;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "port-hop-pwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);

        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> {
            SocksConfig bConf = new SocksConfig(proxyBPort);
            bConf.setUdpPortHoppingEnabled(true);
            bConf.setUdpPortHoppingHopCount(3);
            bConf.setUdpPortHoppingMinActiveHops(3);
            e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), bConf, supportB));
        });

        try {
            Thread.sleep(1000);
            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            try {
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-port-hop-1");
                waitForCondition(() -> proxyB.udpRelayRegistry.size() >= 3, 5000,
                        "proxyB should allocate multiple UDP relay ports for port hopping");
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-port-hop-2");
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-port-hop-3");
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 25)
    void shadowsocksUdpRelay_socks5_chained_withRpcRelayGroup_e2e() {
        rpcRelayGroupEcho(false);
    }

    @Test
    @Timeout(value = 25)
    void dailyUdp_chainedRpcEcho() throws Exception {
        rpcRelayGroupEcho(true);
    }

    private void rpcRelayGroupEcho(boolean daily) throws Exception {
        int proxyBPort = daily ? 15763 : 15463;
        int proxyAPort = proxyBPort + 1;
        int ssPort = proxyBPort + 2;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.setDailyUdpFeatures(daily ? 7 : 0);
        if (daily) {
            configB.setUdpHop(true);
        }
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "rpc-port-hop-pwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), new LocalRpcFacade(proxyB));

        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> {
            SocksConfig bConf = new SocksConfig(proxyBPort);
            bConf.setDailyUdpFeatures(daily ? 4 : 0);
            if (daily) {
                bConf.setUdpHop(true);
            }
            bConf.setUdpPortHoppingEnabled(!daily);
            bConf.setUdpPortHoppingHopCount(3);
            bConf.setUdpPortHoppingMinActiveHops(3);
            bConf.setUdpRelayControlMode(UdpRelayControlMode.AUTO);
            e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), bConf, supportB));
        });

        try {
            Thread.sleep(1000);
            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            try {
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-rpc-port-hop-1");
                waitForCondition(() -> proxyB.udpRelayRegistry.size() == (daily ? 2 : 3), 5000,
                        "proxyB should allocate RPC managed UDP relay group");
                if (daily) {
                    assertTrue(proxyB.udpRelayRegistry.values().stream()
                            .anyMatch(ch -> ch.pipeline().get(org.rx.net.rss.udp.RssDatagramHandler.class) != null));
                }
                assertEquals(0, proxyB.activeChannelCount(), "RPC relay group must not create standard SOCKS5 TCP control channels on proxyB");
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-rpc-port-hop-2");
                assertShadowsocksUdpEcho(clientSock, ssPort, crypto, "ss-rpc-port-hop-3");
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_sameDestinationDifferentClientPorts_e2e() {
        int proxyBPort = 15320;
        int proxyAPort = 15321;
        int ssPort = 15322;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "same-dst-pwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);
        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);
            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
            DatagramSocket firstClient = new DatagramSocket();
            DatagramSocket secondClient = new DatagramSocket();
            firstClient.setSoTimeout(5000);
            secondClient.setSoTimeout(5000);
            try {
                assertNotEquals(firstClient.getLocalPort(), secondClient.getLocalPort(), "test requires different SS UDP client ports");
                assertShadowsocksUdpEcho(firstClient, ssPort, crypto, "ss-first-port");
                assertShadowsocksUdpEcho(secondClient, ssPort, crypto, "ss-second-port");
            } finally {
                firstClient.close();
                secondClient.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5UdpRelay_respectsAlternateDirectUpstream_e2e() {
        int proxyPort = 15317;
        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList();
        SocksProxyServer proxy = new SocksProxyServer(config, null);
        proxy.onUdpRoute.replace((s, e) -> e.setUpstream(new Upstream(org.rx.net.Sockets.newUnresolvedEndpoint("127.0.0.1", UDP_ECHO_PORT))));

        try {
            Thread.sleep(1000);

            Socket tcp = new Socket("127.0.0.1", proxyPort);
            tcp.setSoTimeout(4000);
            OutputStream tcpOut = tcp.getOutputStream();
            InputStream tcpIn = tcp.getInputStream();

            tcpOut.write(new byte[] {0x05, 0x01, 0x00});
            tcpOut.flush();
            assertArrayEquals(new byte[] {0x05, 0x00}, readExact(tcpIn, 2, 4000));

            tcpOut.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            tcpOut.flush();
            byte[] response = readAtLeast(tcpIn, 10, 32, 4000);
            int relayPort = ((response[8] & 0xFF) << 8) | (response[9] & 0xFF);

            DatagramSocket sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            sock.setSoTimeout(4000);
            try {
                byte[] payload = "udp-reroute".getBytes(StandardCharsets.UTF_8);
                ByteBuf header = Unpooled.buffer();
                header.writeShort(0);
                header.writeByte(0);
                header.writeByte(0x01);
                header.writeBytes(new byte[] {1, 1, 1, 1});
                header.writeShort(53);
                header.writeBytes(payload);
                byte[] req = toBytes(header);

                sock.send(new java.net.DatagramPacket(req, req.length,
                        InetAddress.getByName("127.0.0.1"), relayPort));

                byte[] resp = new byte[256];
                java.net.DatagramPacket p = new java.net.DatagramPacket(resp, resp.length);
                sock.receive(p);

                assertTrue(p.getLength() >= 10, "response too short");
                assertEquals(0, resp[0]);
                assertEquals(0, resp[1]);
                assertEquals(0, resp[2]);
                assertEquals(0x01, resp[3] & 0xFF);
                assertEquals(127, resp[4] & 0xFF);
                assertEquals(0, resp[5] & 0xFF);
                assertEquals(0, resp[6] & 0xFF);
                assertEquals(1, resp[7] & 0xFF);
                int respPort = ((resp[8] & 0xFF) << 8) | (resp[9] & 0xFF);
                assertEquals(UDP_ECHO_PORT, respPort);

                byte[] echoed = new byte[p.getLength() - 10];
                System.arraycopy(resp, 10, echoed, 0, echoed.length);
                assertArrayEquals(payload, echoed);
            } finally {
                sock.close();
                tcp.close();
            }
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_socks5_chained_withUdpRedundantOnProxyA_e2e() {
        int proxyBPort = 15314;
        int proxyAPort = 15315;
        int ssPort = 15316;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        configB.setUdpRedundantMultiplier(2);
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpRedundantMultiplier(2);
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "testpwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);

        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            try {
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
                boolean ok = false;
                for (int i = 0; i < 15; i++) {
                    ByteBuf addrBuf = Unpooled.buffer(64);
                    UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
                    byte[] payload = "ss-to-socks-redundant".getBytes(StandardCharsets.UTF_8);
                    addrBuf.writeBytes(payload);

                    byte[] encrypted = toBytes(crypto.encrypt(addrBuf));
                    clientSock.send(new java.net.DatagramPacket(encrypted, encrypted.length, InetAddress.getByName("127.0.0.1"), ssPort));

                    byte[] respBuf = new byte[1024];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                    try {
                        clientSock.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }

                    ByteBuf decBuf = crypto.decrypt(Unpooled.wrappedBuffer(respBuf, 0, p.getLength()));
                    try {
                        InetSocketAddress srcEp = UdpManager.decode(decBuf);
                        byte[] echoed = new byte[decBuf.readableBytes()];
                        decBuf.readBytes(echoed);
                        assertEquals("ss-to-socks-redundant", new String(echoed, StandardCharsets.UTF_8));
                        assertEquals(UDP_ECHO_PORT, srcEp.getPort());
                        ok = true;
                        break;
                    } finally {
                        decBuf.release();
                    }
                }
                assertTrue(ok, "redundant proxyA Shadowsocks chain should receive UDP echo");
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 20)
    void shadowsocksUdpRelay_socks5_chained_withUdpCompressAndRedundantOnProxyAB_e2e() {
        int proxyBPort = 15317;
        int proxyAPort = 15318;
        int ssPort = 15319;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        configB.setUdpRedundantMultiplier(2);
        configB.setUdpCompressEnabled(true);
        configB.setUdpCompressMinPayloadBytes(1);
        configB.setUdpCompressMinSavingsBytes(1);
        configB.setUdpCompressMinSavingsRatio(0.01D);
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpRedundantMultiplier(2);
        configA.setUdpCompressEnabled(true);
        configA.setUdpCompressMinPayloadBytes(1);
        configA.setUdpCompressMinSavingsBytes(1);
        configA.setUdpCompressMinSavingsRatio(0.01D);
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "testpwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null), null);

        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            try {
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
                boolean ok = false;
                for (int i = 0; i < 15; i++) {
                    ByteBuf addrBuf = Unpooled.buffer(512);
                    UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
                    byte[] payload = new byte[320];
                    Arrays.fill(payload, (byte) 'C');
                    addrBuf.writeBytes(payload);

                    byte[] encrypted = toBytes(crypto.encrypt(addrBuf));
                    clientSock.send(new java.net.DatagramPacket(encrypted, encrypted.length,
                            InetAddress.getByName("127.0.0.1"), ssPort));

                    byte[] respBuf = new byte[1024];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                    try {
                        clientSock.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }

                    ByteBuf decBuf = crypto.decrypt(Unpooled.wrappedBuffer(respBuf, 0, p.getLength()));
                    try {
                        InetSocketAddress srcEp = UdpManager.decode(decBuf);
                        byte[] echoed = new byte[decBuf.readableBytes()];
                        decBuf.readBytes(echoed);
                        assertArrayEquals(payload, echoed);
                        assertEquals(UDP_ECHO_PORT, srcEp.getPort());
                        ok = true;
                        break;
                    } finally {
                        decBuf.release();
                    }
                }
                assertTrue(ok, "udp compress + redundant Shadowsocks chain should receive UDP echo");
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 40)
    void shadowsocksUdpRelay_socks5_chained_withLeasePool_e2e() {
        int proxyBPort = 15294;
        int proxyAPort = 15295;
        int ssPort = 15296;

        SocksConfig configB = new SocksConfig(proxyBPort);
        configB.getWhiteList();
        SocksProxyServer proxyB = new SocksProxyServer(configB);

        SocksConfig configA = new SocksConfig(proxyAPort);
        configA.getWhiteList();
        configA.setUdpLeasePoolEnabled(true);
        configA.setUdpLeasePoolMinSize(1);
        configA.setUdpLeasePoolMaxSize(1);
        configA.setUdpLeasePoolMaxIdleMillis(30_000);
        SocksProxyServer proxyA = new SocksProxyServer(configA);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort), org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "testpwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);

        UpstreamSupport supportA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAPort), null, null), null);
        HashMap<String, String> parameters = new HashMap<>();
        parameters.put("udpRelayIdleSeconds", "120");
        UpstreamSupport supportB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyBPort), null, null, parameters),
                new LocalRpcFacade(proxyB));

        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyAPort), supportA)));
        proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), configA, supportB)));

        try {
            Thread.sleep(1000);
            DatagramSocket clientSock = new DatagramSocket();
            clientSock.setSoTimeout(5000);
            try {
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
                boolean ok = false;
                for (int i = 0; i < 8; i++) {
                    ByteBuf addrBuf = Unpooled.buffer(64);
                    UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
                    byte[] payload = "ss-to-socks-pooled".getBytes(StandardCharsets.UTF_8);
                    addrBuf.writeBytes(payload);
                    byte[] encrypted = toBytes(crypto.encrypt(addrBuf));

                    clientSock.send(new java.net.DatagramPacket(encrypted, encrypted.length, InetAddress.getByName("127.0.0.1"), ssPort));

                    byte[] respBuf = new byte[1024];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                    try {
                        clientSock.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }

                    ByteBuf decBuf = crypto.decrypt(Unpooled.wrappedBuffer(respBuf, 0, p.getLength()));
                    try {
                        InetSocketAddress srcEp = UdpManager.decode(decBuf);
                        byte[] echoed = new byte[decBuf.readableBytes()];
                        decBuf.readBytes(echoed);
                        assertEquals("ss-to-socks-pooled", new String(echoed, StandardCharsets.UTF_8));
                        assertEquals(UDP_ECHO_PORT, srcEp.getPort());
                        ok = true;
                        break;
                    } finally {
                        decBuf.release();
                    }
                }
                assertTrue(ok, "pooled Shadowsocks chain should eventually receive UDP echo");
                waitForCondition(() -> proxyB.udpRelayRegistry.size() == 1, 5000, "proxyB relay should stay open for pooled shadowsocks chain");
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxyA.close();
            proxyB.close();
            Socks5UpstreamPoolManager.INSTANCE.closeAll();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void shadowsocksTcpConnect_socks5_localChannel_preservesOrigin_e2e() {
        int proxyPort = 15310;
        int ssPort = 15311;

        SocksConfig proxyConfig = new SocksConfig(new LocalAddress("SS_TCP_LOCAL_PROXY"));
        proxyConfig.getWhiteList();
        SocksProxyServer proxy = new SocksProxyServer(proxyConfig, null);
        AtomicReference<InetSocketAddress> routedSource = new AtomicReference<>();
        proxy.onTcpRoute.replace((s, e) -> routedSource.set(e.getSource()), SocksProxyServer.DIRECT_ROUTER);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "tcp-local-pwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);
        AuthenticEndpoint proxyEndpoint = new AuthenticEndpoint(proxyConfig.getListenAddress(), null, null);
        ssServer.onTcpRoute.replace((s, e) -> e.setUpstream(new SocksTcpUpstream(e.getFirstDestination(), new SocksConfig(proxyPort), new UpstreamSupport(proxyEndpoint, null))));

        try {
            Thread.sleep(300);
            InetAddress bindAddr = Sockets.getLocalAddress();
            try (Socket s = new Socket()) {
                s.bind(new InetSocketAddress(bindAddr, 0));
                s.connect(new InetSocketAddress(bindAddr, ssPort));
                s.setSoTimeout(4000);

                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword());
                crypto.setForUdp(false);

                ByteBuf buf = Unpooled.buffer();
                UdpManager.encode(buf, "127.0.0.1", TCP_ECHO_PORT);
                String message = "ss-local-tcp-origin";
                buf.writeBytes(message.getBytes(StandardCharsets.UTF_8));
                out.write(toBytes(crypto.encrypt(buf)));
                out.flush();

                ByteBuf decrypted = crypto.decrypt(Unpooled.wrappedBuffer(readAtLeast(in, 1, 1024, 3000)));
                try {
                    assertEquals(message, decrypted.toString(StandardCharsets.UTF_8));
                } finally {
                    decrypted.release();
                }

                waitForCondition(() -> routedSource.get() != null, 3000, "proxy should capture TCP source");
                InetSocketAddress captured = routedSource.get();
                assertNotNull(captured);
                assertEquals(s.getLocalAddress(), captured.getAddress());
                assertEquals(s.getLocalPort(), captured.getPort());
            }
        } finally {
            ssServer.close();
            proxy.close();
        }
    }

    @Test
    @Timeout(value = 40)
    void shadowsocksTcpAdaptiveHopSurvivesUdpOutage() throws Exception {
        verifyAdaptiveHop(EgressCodec.NONE, false, 15796);
    }

    @Test
    @Timeout(40)
    void pskAdaptiveHopSurvivesUdpOutage() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(org.rx.net.transport.core.TransportCoreCarrier.isRssTcpPskConfigured());
        verifyAdaptiveHop(EgressCodec.NONE, true, 15795);
    }

    @Test
    @Timeout(40)
    void storedEgressAdaptiveHopSurvivesUdpOutage() throws Exception {
        verifyAdaptiveHop(EgressCodec.ZLIB_STORED, false, 15797);
    }

    @Test
    @Timeout(40)
    void storedEgressPskAdaptiveHopSurvivesUdpOutage() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(org.rx.net.transport.core.TransportCoreCarrier.isRssTcpPskConfigured());
        verifyAdaptiveHop(EgressCodec.ZLIB_STORED, true, 15798);
    }

    private void verifyAdaptiveHop(EgressCodec egress, boolean psk, int port) throws Exception {
        String prevDeadTimeout = System.setProperty("app.rss.udp.deadTimeoutMillis", "10000");
        try {
        SocksConfig cfg = new SocksConfig(port);
        cfg.setRequiredTcpCipherPorts(new int[0]);
        cfg.setEgressCodec(egress);
        cfg.setAdaptiveTcp(true);
        cfg.setUdpHop(true);
        cfg.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        SocksConfig uplink = new SocksConfig();
        uplink.setAdaptiveTcp(true);
        uplink.setAdaptiveProfile(psk ? SocksConfig.ADAPTIVE_WEAK : SocksConfig.ADAPTIVE_DAILY);
        uplink.setUdpHop(true);
        uplink.setEgressCodec(egress);
        uplink.setTransportFlags(cfg.getTransportFlags());
        if (psk) {
            cfg.setRequiredTcpCipherPorts(new int[]{TCP_ECHO_PORT});
            uplink.setTransportFlags(TransportFlags.RSS_PSK_AES.flags(TransportFlags.COMPRESS_BOTH));
        }
        ShadowsocksConfig ss = new ShadowsocksConfig(Sockets.newAnyEndpoint(0),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "external-ss");
        SocksUser user = new SocksUser("rss");
        user.setPassword("hop-test");
        try (SocksProxyServer remote = new SocksProxyServer(cfg, new SocksAuthenticator(Collections.singletonList(user)));
             ShadowsocksServer local = new ShadowsocksServer(ss);
             Socket app = new Socket("127.0.0.1", ((InetSocketAddress) local.tcpChannels.get(0).localAddress()).getPort())) {
            int remotePort = ((InetSocketAddress) remote.tcpChannels.get(0).localAddress()).getPort();
            assertNotNull(remote.adaptivePort);
            if (psk) {
                checkProtectedWarmConnection(remotePort, uplink, true, "localhost", TCP_ECHO_PORT);
                SocksConfig unprotected = new SocksConfig();
                unprotected.setRssPrivateTransport(true);
                unprotected.setEgressCodec(egress);
                checkProtectedWarmConnection(remotePort, unprotected, false, "localhost", TCP_ECHO_PORT);
            }
            UpstreamSupport endpoint = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("localhost", remotePort),
                    "rss", "hop-test"), null);
            AtomicReference<Channel> hop = new AtomicReference<>();
            local.onTcpRoute.replace((server, route) -> route.setUpstream(new SocksTcpUpstream(route.getFirstDestination(), uplink, endpoint) {
                @Override public void initChannel(Channel ch) {
                    super.initChannel(ch);
                    hop.set(ch);
                }
            }));
            app.setSoTimeout(18000);
            org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ss.getMethod(), ss.getPassword());
            for (int i = 0; i < 3; i++) {
                if (i == 1) {
                    waitForCondition(() -> hop.get() != null && hop.get().pipeline().get(AdaptiveTcpHandler.class) != null
                            && hop.get().pipeline().get(AdaptiveTcpHandler.class).usingUdp(), 5000, "bidirectional UDP probe");
                    assertEquals(uplink.getAdaptiveProfile(), hop.get().pipeline().get(AdaptiveTcpHandler.class).profile());
                }
                if (i == 2) remote.adaptivePort.close();
                ByteBuf plain = Unpooled.buffer();
                if (i == 0) UdpManager.encode(plain, "127.0.0.1", TCP_ECHO_PORT);
                String payload = "external-ss-echo-" + i;
                plain.writeBytes(payload.getBytes(StandardCharsets.UTF_8));
                try {
                    app.getOutputStream().write(toBytes(crypto.encrypt(plain)));
                } finally {
                    plain.release();
                }
                StringBuilder echoed = new StringBuilder();
                while (echoed.length() < payload.length()) {
                    ByteBuf encrypted = Unpooled.wrappedBuffer(readAtLeast(app.getInputStream(), 1, 2048, 18000));
                    try {
                        ByteBuf clear = crypto.decrypt(encrypted);
                        try {
                            echoed.append(clear.toString(StandardCharsets.UTF_8));
                        } finally {
                            clear.release();
                        }
                    } finally {
                        encrypted.release();
                    }
                }
                assertEquals(payload, echoed.toString());
            }
        }
        } finally {
            if (prevDeadTimeout == null) {
                System.clearProperty("app.rss.udp.deadTimeoutMillis");
            } else {
                System.setProperty("app.rss.udp.deadTimeoutMillis", prevDeadTimeout);
            }
        }
    }

    private static void checkProtectedWarmConnection(int remotePort, SocksConfig config, boolean success, String peer, int target) throws Exception {
        InetSocketAddress address = new InetSocketAddress(peer, remotePort);
        Socks5WarmupHandler warm = new Socks5WarmupHandler(address, "rss", "hop-test", 3000);
        Channel ch = Sockets.bootstrap(config, address, c -> {
            Sockets.addTcpClientHandler(c, config, address);
            c.pipeline().addLast(warm);
        }).connect(address).sync().channel();
        try {
            warm.readyFuture().get(4, TimeUnit.SECONDS);
            ChannelFuture command = ch.eventLoop().submit(() -> warm.connect(new InetSocketAddress("127.0.0.1", target))).get();
            if (success) {
                command.sync();
                assertEquals(config.getTransportFlags().has(TransportFlags.COMPRESS_BOTH), Sockets.hasTcpCompressionHandlers(ch));
                assertEquals(config.getEgressCodec() != EgressCodec.NONE,
                        ch.pipeline().context(EgressCodec.INNER_ANCHOR) != null);
            } else {
                assertThrows(ProxyConnectException.class, command::sync);
            }
        } finally {
            ch.close().sync();
        }
    }

    @Test
    @Timeout(value = 15)
    void adaptiveWarmChannelNegotiatesWithNewAndLegacyServers() throws Exception {
        for (boolean modern : new boolean[]{true, false}) {
            // The adaptive listener needs the same available port for both TCP and UDP.
            SocksConfig cfg = new SocksConfig(modern ? 15798 : 15799);
            cfg.setRssPrivateTransport(true);
            cfg.setAdaptiveTcp(modern);
            SocksUser user = new SocksUser("warm");
            user.setPassword("test-pass");
            try (SocksProxyServer server = new SocksProxyServer(cfg, new SocksAuthenticator(Collections.singletonList(user)))) {
                int port = ((InetSocketAddress) server.tcpChannels.get(0).localAddress()).getPort();
                InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
                for (int profile = 1; profile <= 4; profile++) {
                    SocksConfig clientCfg = new SocksConfig();
                    clientCfg.setRssPrivateTransport(true);
                    clientCfg.setAdaptiveTcp(true);
                    clientCfg.setAdaptiveProfile(profile);
                    Socks5WarmupHandler warm = new Socks5WarmupHandler(address, "warm", "test-pass", 4000);
                    warm.setAdaptiveTcp(true);
                    warm.setAdaptiveProfile(profile);
                    Channel ch = Sockets.bootstrap(clientCfg, address, c -> {
                        Sockets.addTcpClientHandler(c, clientCfg, address);
                        c.pipeline().addLast(warm);
                    }).connect(address).sync().channel();
                    try {
                        warm.readyFuture().get(4, java.util.concurrent.TimeUnit.SECONDS);
                        AdaptiveTcpHandler handler = ch.pipeline().get(AdaptiveTcpHandler.class);
                        if (modern) {
                            assertNotNull(handler);
                            assertEquals(profile, handler.profile());
                        } else {
                            assertNull(handler);
                        }
                        ch.eventLoop().submit(() -> warm.connect(new InetSocketAddress("127.0.0.1", TCP_ECHO_PORT))).get().sync();
                    } finally {
                        ch.close().sync();
                    }
                }
            }
        }
    }

    private static SocksProxyServer hoppingServer(SocksConfig cfg, SocksUser user) throws Exception {
        SocksAuthenticator auth = new SocksAuthenticator(Collections.singletonList(user));
        for (int i = 0; i < 8; i++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(1024, 65535);
            try (DatagramSocket first = new DatagramSocket(new InetSocketAddress("127.0.0.1", port));
                 DatagramSocket second = new DatagramSocket(new InetSocketAddress("127.0.0.1", port + 1))) {
                cfg.setDailyPortRange(first.getLocalPort() + "-" + second.getLocalPort());
            } catch (java.net.BindException busy) {
                continue;
            }
            SocksProxyServer server = new SocksProxyServer(cfg, auth);
            if (server.adaptivePort != null) {
                return server;
            }
            // The server logs listener failures and continues over TCP. Retry only a proven conflict.
            server.close();
            try (DatagramSocket first = new DatagramSocket(port);
                 DatagramSocket second = new DatagramSocket(port + 1)) {
                throw new AssertionError("Adaptive listener unavailable on free UDP pair " + port);
            } catch (java.net.BindException busy) {
                // Another process won the bind race.
            }
        }
        throw new java.net.BindException("No available UDP pair after eight attempts");
    }

    @Test
    void adaptiveNoHopWithoutPortRange() throws Exception {
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setUdpHop(true);
        SocksUser user = new SocksUser("warm");
        user.setPassword("test-pass");
        try (SocksProxyServer server = new SocksProxyServer(cfg, new SocksAuthenticator(Collections.singletonList(user)))) {
            assertFalse(server.adaptivePort.isHopping());
        }
    }

    @Test
    @Timeout(value = 15)
    void adaptiveNoHopStreamCoexistsWithHoppingStreamOnSameServer() throws Exception {
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setUdpHop(true);
        cfg.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        SocksUser user = new SocksUser("warm");
        user.setPassword("test-pass");
        try (SocksProxyServer server = hoppingServer(cfg, user)) {
            assertTrue(server.adaptivePort.isHopping());
            assertNotEquals(server.adaptivePort.port(), server.adaptivePort.aliasPort());
            int port = ((InetSocketAddress) server.tcpChannels.get(0).localAddress()).getPort();
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
            for (boolean udpHop : new boolean[]{false, true}) {
                SocksConfig uplink = new SocksConfig();
                uplink.setAdaptiveTcp(true);
                uplink.setUdpHop(udpHop);
                uplink.setTransportFlags(cfg.getTransportFlags());
                Socks5WarmupHandler warm = new Socks5WarmupHandler(address, "warm", "test-pass", 4000);
                warm.setAdaptiveTcp(true);
                warm.setUdpHop(udpHop);
                Channel ch = Sockets.bootstrap(uplink, address, c -> {
                    Sockets.addTcpClientHandler(c, uplink, address);
                    c.pipeline().addLast(warm);
                }).connect(address).sync().channel();
                try {
                    warm.readyFuture().get(4, TimeUnit.SECONDS);
                    AdaptiveTcpHandler handler = ch.pipeline().get(AdaptiveTcpHandler.class);
                    assertNotNull(handler);
                    assertEquals(udpHop, handler.isUdpHopping());
                    ch.eventLoop().submit(() -> warm.connect(new InetSocketAddress("127.0.0.1", TCP_ECHO_PORT))).get().sync();
                    assertTrue(Sockets.hasTcpCompressionHandlers(ch));
                    java.util.concurrent.BlockingQueue<String> echoed = new java.util.concurrent.LinkedBlockingQueue<>();
                    ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                        @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                            echoed.add(msg.toString(StandardCharsets.UTF_8));
                        }
                    });
                    ch.writeAndFlush(Unpooled.copiedBuffer("probe-" + udpHop, StandardCharsets.UTF_8)).sync();
                    assertEquals("probe-" + udpHop, echoed.poll(4, TimeUnit.SECONDS));
                    waitForCondition(handler::usingUdp, 4000, "adaptive UDP active for udpHop=" + udpHop);
                    ch.writeAndFlush(Unpooled.copiedBuffer("udp-payload-" + udpHop, StandardCharsets.UTF_8)).sync();
                    assertEquals("udp-payload-" + udpHop, echoed.poll(4, TimeUnit.SECONDS));
                } finally {
                    ch.close().sync();
                }
            }
        }
    }

    @Test
    @Timeout(value = 15)
    void adaptiveNoHopHonorsNegotiatedMtuThroughForwarderWhileHoppingCoexists() throws Exception {
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setUdpHop(true);
        cfg.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        SocksUser user = new SocksUser("warm");
        user.setPassword("test-pass");
        int clientMtu = 512;
        java.util.concurrent.atomic.AtomicInteger largestUplink = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger largestDownlink = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rawC2S = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rawS2C = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (SocksProxyServer server = hoppingServer(cfg, user);
             DatagramSocket rawClientSide = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
             DatagramSocket rawServerSide = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            assertTrue(server.adaptivePort.isHopping());
            rawClientSide.setSoTimeout(200);
            rawServerSide.setSoTimeout(200);
            InetSocketAddress rawEntry = (InetSocketAddress) rawClientSide.getLocalSocketAddress();
            InetSocketAddress serverAdaptiveUdp = new InetSocketAddress("127.0.0.1", server.adaptivePort.port());
            java.util.concurrent.atomic.AtomicReference<InetSocketAddress> lastClientPeer = new java.util.concurrent.atomic.AtomicReference<>();
            Thread t1 = new Thread(() -> {
                byte[] buf = new byte[2048];
                while (running.get()) {
                    try {
                        java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                        rawClientSide.receive(p);
                        lastClientPeer.set((InetSocketAddress) p.getSocketAddress());
                        largestUplink.accumulateAndGet(p.getLength(), Math::max);
                        rawC2S.incrementAndGet();
                        rawServerSide.send(new java.net.DatagramPacket(p.getData(), p.getLength(), serverAdaptiveUdp));
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        if (running.get()) break;
                    }
                }
            });
            Thread t2 = new Thread(() -> {
                byte[] buf = new byte[2048];
                while (running.get()) {
                    try {
                        java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                        rawServerSide.receive(p);
                        InetSocketAddress cli = lastClientPeer.get();
                        if (cli != null) {
                            largestDownlink.accumulateAndGet(p.getLength(), Math::max);
                            rawS2C.incrementAndGet();
                            rawClientSide.send(new java.net.DatagramPacket(p.getData(), p.getLength(), cli));
                        }
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        if (running.get()) break;
                    }
                }
            });
            t1.setDaemon(true);
            t2.setDaemon(true);
            t1.start();
            t2.start();

            int port = ((InetSocketAddress) server.tcpChannels.get(0).localAddress()).getPort();
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);

            // The fixed forwarder records complete authenticated UDP datagrams in both directions.
            SocksConfig noHopCfg = new SocksConfig();
            noHopCfg.setAdaptiveTcp(true);
            noHopCfg.setUdpHop(false);
            noHopCfg.setTransportFlags(cfg.getTransportFlags());
            Socks5WarmupHandler noHopWarm = new Socks5WarmupHandler(address, "warm", "test-pass", 4000);
            noHopWarm.setAdaptiveTcp(true);
            noHopWarm.setUdpHop(false);
            noHopWarm.setAdaptiveUdpAddress(rawEntry);
            noHopWarm.setAdaptiveUdpMtu(clientMtu);
            Channel chNoHop = Sockets.bootstrap(noHopCfg, address, c -> {
                Sockets.addTcpClientHandler(c, noHopCfg, address);
                c.pipeline().addLast(noHopWarm);
            }).connect(address).sync().channel();
            try {
                noHopWarm.readyFuture().get(4, TimeUnit.SECONDS);
                AdaptiveTcpHandler handler = chNoHop.pipeline().get(AdaptiveTcpHandler.class);
                assertNotNull(handler);
                assertFalse(handler.isUdpHopping());
                assertEquals(rawEntry, handler.udpPeerAddress());
                chNoHop.eventLoop().submit(() -> noHopWarm.connect(new InetSocketAddress("127.0.0.1", TCP_ECHO_PORT))).get().sync();
                java.util.concurrent.BlockingQueue<String> echoed = new java.util.concurrent.LinkedBlockingQueue<>();
                chNoHop.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                        echoed.add(msg.toString(StandardCharsets.UTF_8));
                    }
                });
                chNoHop.writeAndFlush(Unpooled.copiedBuffer("probe-raw", StandardCharsets.UTF_8)).sync();
                assertEquals("probe-raw", echoed.poll(4, TimeUnit.SECONDS));
                waitForCondition(handler::usingUdp, 4000, "no-hop adaptive UDP via udp2raw forwarder must activate");
                chNoHop.writeAndFlush(Unpooled.copiedBuffer("data-over-udp2raw", StandardCharsets.UTF_8)).sync();
                assertEquals("data-over-udp2raw", echoed.poll(4, TimeUnit.SECONDS));
                byte[] randomData = new byte[4096];
                new java.util.Random(147).nextBytes(randomData);
                String payload = java.util.Base64.getEncoder().encodeToString(randomData);
                chNoHop.writeAndFlush(Unpooled.copiedBuffer(payload, StandardCharsets.US_ASCII)).sync();
                StringBuilder response = new StringBuilder();
                while (response.length() < payload.length()) {
                    String part = echoed.poll(4, TimeUnit.SECONDS);
                    assertNotNull(part);
                    response.append(part);
                }
                assertEquals(payload, response.toString());
                assertTrue(largestUplink.get() <= clientMtu && largestUplink.get() >= clientMtu - 8,
                        "uplink=" + largestUplink.get());
                assertTrue(largestDownlink.get() <= clientMtu, "downlink=" + largestDownlink.get());
                assertTrue(rawC2S.get() > 0 && rawS2C.get() > 0,
                        "adaptive UDP must traverse udp2raw forwarder c2s=" + rawC2S.get() + " s2c=" + rawS2C.get());
            } finally {
                chNoHop.close().sync();
            }
            // Allow the asynchronous UDP forwarder thread to drain any final in-flight datagram from chNoHop.
            int c2sBefore = rawC2S.get();
            for (int i = 0; i < 10; i++) {
                Thread.sleep(25);
                int cur = rawC2S.get();
                if (cur == c2sBefore) {
                    break;
                }
                c2sBefore = cur;
            }

            // 2. 6898-like hopping stream on the same server stays direct and does not touch the udp2raw forwarder.
            SocksConfig hopCfg = new SocksConfig();
            hopCfg.setAdaptiveTcp(true);
            hopCfg.setUdpHop(true);
            hopCfg.setTransportFlags(cfg.getTransportFlags());
            Socks5WarmupHandler hopWarm = new Socks5WarmupHandler(address, "warm", "test-pass", 4000);
            hopWarm.setAdaptiveTcp(true);
            hopWarm.setUdpHop(true);
            Channel chHop = Sockets.bootstrap(hopCfg, address, c -> {
                Sockets.addTcpClientHandler(c, hopCfg, address);
                c.pipeline().addLast(hopWarm);
            }).connect(address).sync().channel();
            try {
                hopWarm.readyFuture().get(4, TimeUnit.SECONDS);
                AdaptiveTcpHandler handler = chHop.pipeline().get(AdaptiveTcpHandler.class);
                assertNotNull(handler);
                assertTrue(handler.isUdpHopping());
                chHop.eventLoop().submit(() -> hopWarm.connect(new InetSocketAddress("127.0.0.1", TCP_ECHO_PORT))).get().sync();
                java.util.concurrent.BlockingQueue<String> echoed = new java.util.concurrent.LinkedBlockingQueue<>();
                chHop.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                        echoed.add(msg.toString(StandardCharsets.UTF_8));
                    }
                });
                chHop.writeAndFlush(Unpooled.copiedBuffer("probe-hop", StandardCharsets.UTF_8)).sync();
                assertEquals("probe-hop", echoed.poll(4, TimeUnit.SECONDS));
                waitForCondition(handler::usingUdp, 4000, "hopping adaptive UDP must activate");
                chHop.writeAndFlush(Unpooled.copiedBuffer("data-hop", StandardCharsets.UTF_8)).sync();
                assertEquals("data-hop", echoed.poll(4, TimeUnit.SECONDS));
                assertEquals(c2sBefore, rawC2S.get(), "hopping stream must not route through udp2raw forwarder");
            } finally {
                chHop.close().sync();
                running.set(false);
            }
        }
    }

    @Test
    @Timeout(value = 15)
    void udp2rawServerEntrySocketSurvivesIdleTimeoutWithoutClosing() throws Exception {
        String prevRtoken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken("udp2raw-idle-entry-token");
        SocksConfig serverCfg = new SocksConfig(15815);
        serverCfg.setEnableUdp2raw(true);
        serverCfg.setUdpReadTimeoutSeconds(1);
        serverCfg.setUdpWriteTimeoutSeconds(1);
        try (SocksProxyServer serverB = new SocksProxyServer(serverCfg)) {
            // Wait past the 1s udpReadTimeoutSeconds: fixed entry socket must stay open.
            Thread.sleep(1500);
            SocksRpcContract facade = new SocksRpcContract() {
                @Override public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) { return true; }
                @Override public void addWhiteList(InetAddress endpoint, String token) {}
                @Override public java.util.List<InetAddress> resolveHost(InetAddress srcIp, String host) { return Collections.emptyList(); }
                @Override public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) { return null; }
                @Override public SocksRpcCapabilities capabilities(String token) { return serverB.socksRpcCapabilities(token); }
                @Override public Udp2rawOpenResult openUdp2rawTunnel(Udp2rawOpenRequest request, String token) { return serverB.openUdp2rawTunnel(request, token); }
                @Override public boolean heartbeatUdp2rawTunnel(String tunnelId, String token) { return serverB.heartbeatUdp2rawTunnel(tunnelId, token); }
                @Override public boolean closeUdp2rawTunnel(String tunnelId, String token) { return serverB.closeUdp2rawTunnel(tunnelId, token); }
            };
            SocksConfig proxyACfg = new SocksConfig(15816);
            try (SocksProxyServer proxyA = new SocksProxyServer(proxyACfg)) {
                UpstreamSupport support = new UpstreamSupport(
                        new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 15815), null, null), facade);
                support.setUdp2raw(true);
                SocksConfig routeCfg = new SocksConfig();
                routeCfg.setUdpMtu(1300);
                proxyA.onUdpRoute.replace((s, e) -> e.setUpstream(new org.rx.net.socks.upstream.Udp2rawUpstream(e.getFirstDestination(), routeCfg, support)));
                assertTrue(sendUdpViaProxy(15816, "udp2raw-entry-still-open", 5));
            }
        } finally {
            RxConfig.INSTANCE.setRtoken(prevRtoken);
        }
    }

    @Test
    @Timeout(value = 15)
    void plainUdpPassthroughAllowsLargeDatagramsWhileExplicitMtuStillGuards() throws Exception {
        SocksConfig upstreamCfg = new SocksConfig(0);
        try (SocksProxyServer upstreamProxy = new SocksProxyServer(upstreamCfg);
             DatagramSocket app = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            app.setSoTimeout(4000);
            int upstreamPort = ((InetSocketAddress) upstreamProxy.tcpChannels.get(0).localAddress()).getPort();
            UpstreamSupport support = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", upstreamPort), null, null), null);

            // 1. Default plain (udpMtu = 0): 2048B datagram passes end-to-end without artificial 1300B drop.
            ShadowsocksConfig ssPlain = new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0),
                    org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "plain-mtu-pwd");
            SocksConfig plainRoute = new SocksConfig();
            assertEquals(0, plainRoute.getUdpMtu());
            try (ShadowsocksServer ssServer = new ShadowsocksServer(ssPlain)) {
                ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), plainRoute, support)));
                int ssPort = ((InetSocketAddress) ssServer.udpChannels.get(0).localAddress()).getPort();
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(
                        ssPlain.getMethod(), ssPlain.getPassword(), true);
                try {
                    byte[] large = new byte[8192];
                    new java.util.Random(12).nextBytes(large);
                    ByteBuf req = Unpooled.buffer();
                    UdpManager.encode(req, "127.0.0.1", UDP_ECHO_PORT);
                    req.writeBytes(large);
                    byte[] encrypted = toBytes(crypto.encrypt(req));
                    app.send(new java.net.DatagramPacket(encrypted, encrypted.length, InetAddress.getByName("127.0.0.1"), ssPort));
                    byte[] respBuf = new byte[16384];
                    java.net.DatagramPacket resp = new java.net.DatagramPacket(respBuf, respBuf.length);
                    app.receive(resp);
                    ByteBuf clear = crypto.decrypt(Unpooled.wrappedBuffer(resp.getData(), 0, resp.getLength()));
                    try {
                        UdpManager.decode(clear);
                        byte[] echoed = new byte[clear.readableBytes()];
                        clear.readBytes(echoed);
                        assertArrayEquals(large, echoed);
                    } finally {
                        clear.release();
                    }
                } finally {
                    ((AutoCloseable) crypto).close();
                }
            }

            // 2. Explicit udpMtu = 1200 on upstream relay: 2048B datagram is dropped by final egress guard while 512B succeeds.
            SocksConfig cappedCfg = new SocksConfig(0);
            cappedCfg.setUdpMtu(1200);
            try (SocksProxyServer cappedProxy = new SocksProxyServer(cappedCfg)) {
                int cappedPort = ((InetSocketAddress) cappedProxy.tcpChannels.get(0).localAddress()).getPort();
                UpstreamSupport cappedSupport = new UpstreamSupport(
                        new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", cappedPort), null, null), null);
                ShadowsocksConfig ssCapped = new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0),
                        org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "capped-mtu-pwd");
                try (ShadowsocksServer ssServer = new ShadowsocksServer(ssCapped)) {
                    ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), plainRoute, cappedSupport)));
                    int ssPort = ((InetSocketAddress) ssServer.udpChannels.get(0).localAddress()).getPort();
                    org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(
                            ssCapped.getMethod(), ssCapped.getPassword(), true);
                    try {
                        byte[] over = new byte[2048];
                        new java.util.Random(13).nextBytes(over);
                        ByteBuf req = Unpooled.buffer();
                        UdpManager.encode(req, "127.0.0.1", UDP_ECHO_PORT);
                        req.writeBytes(over);
                        byte[] encrypted = toBytes(crypto.encrypt(req));
                        app.send(new java.net.DatagramPacket(encrypted, encrypted.length, InetAddress.getByName("127.0.0.1"), ssPort));
                        app.setSoTimeout(400);
                        byte[] respBuf = new byte[4096];
                        assertThrows(java.net.SocketTimeoutException.class,
                                () -> app.receive(new java.net.DatagramPacket(respBuf, respBuf.length)));

                        app.setSoTimeout(4000);
                        byte[] small = "small-under-1200".getBytes(StandardCharsets.UTF_8);
                        ByteBuf smallReq = Unpooled.buffer();
                        UdpManager.encode(smallReq, "127.0.0.1", UDP_ECHO_PORT);
                        smallReq.writeBytes(small);
                        byte[] smallEnc = toBytes(crypto.encrypt(smallReq));
                        app.send(new java.net.DatagramPacket(smallEnc, smallEnc.length, InetAddress.getByName("127.0.0.1"), ssPort));
                        java.net.DatagramPacket smallResp = new java.net.DatagramPacket(respBuf, respBuf.length);
                        app.receive(smallResp);
                        ByteBuf clear = crypto.decrypt(Unpooled.wrappedBuffer(smallResp.getData(), 0, smallResp.getLength()));
                        try {
                            UdpManager.decode(clear);
                            byte[] echoed = new byte[clear.readableBytes()];
                            clear.readBytes(echoed);
                            assertArrayEquals(small, echoed);
                        } finally {
                            clear.release();
                        }
                    } finally {
                        ((AutoCloseable) crypto).close();
                    }
                }
            }
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void shadowsocksUdpRelay_socks5_localChannel_preservesOrigin_e2e() {
        int proxyPort = 15312;
        int ssPort = 15313;

        SocksConfig proxyConfig = new SocksConfig(new LocalAddress("SS_UDP_LOCAL_PROXY"));
        proxyConfig.getWhiteList();
        SocksProxyServer proxy = new SocksProxyServer(proxyConfig, null);

        ShadowsocksConfig ssConfig = new ShadowsocksConfig(Sockets.newAnyEndpoint(ssPort),
                org.rx.net.socks.encryption.CipherKind.AES_256_GCM.getCipherName(), "udp-local-pwd");
        ShadowsocksServer ssServer = new ShadowsocksServer(ssConfig);
        AuthenticEndpoint proxyEndpoint = new AuthenticEndpoint(proxyConfig.getListenAddress(), null, null);
        ssServer.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), new SocksConfig(proxyPort), new UpstreamSupport(proxyEndpoint, null))));

        try {
            Thread.sleep(300);
            // LocalAddress SOCKS 控制面为 loopback，UDP relay 上 ATTR_CLIENT_ORIGIN_ADDR 与 TCP 控制端一致；
            // 若绑定 LAN IP 则与上游 SS 看到的 sender 不一致，断言会失败。
            InetAddress loop = InetAddress.getLoopbackAddress();
            DatagramSocket clientSock = new DatagramSocket(new InetSocketAddress(loop, 0));
            clientSock.setSoTimeout(4000);
            try {
                org.rx.net.socks.encryption.ICrypto crypto = org.rx.net.socks.encryption.ICrypto.get(ssConfig.getMethod(), ssConfig.getPassword(), true);
                ByteBuf addrBuf = Unpooled.buffer(64);
                UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
                byte[] payload = "ss-local-udp-origin".getBytes(StandardCharsets.UTF_8);
                addrBuf.writeBytes(payload);
                byte[] encrypted = toBytes(crypto.encrypt(addrBuf));

                clientSock.send(new java.net.DatagramPacket(encrypted, encrypted.length, loop, ssPort));
                byte[] respBuf = new byte[1024];
                java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                clientSock.receive(p);

                ByteBuf decBuf = crypto.decrypt(Unpooled.wrappedBuffer(respBuf, 0, p.getLength()));
                try {
                    InetSocketAddress srcEp = UdpManager.decode(decBuf);
                    byte[] echoed = new byte[decBuf.readableBytes()];
                    decBuf.readBytes(echoed);
                    assertEquals(UDP_ECHO_PORT, srcEp.getPort());
                    assertArrayEquals(payload, echoed);
                } finally {
                    decBuf.release();
                }

                waitForCondition(() -> !proxy.udpRelayRegistry.isEmpty(), 3000, "proxy relay should be created");
                Channel relay = proxy.udpRelayRegistry.values().iterator().next();
                InetSocketAddress originAttr = relay.attr(UdpRelayAttributes.ATTR_CLIENT_ORIGIN_ADDR).get();
                assertNotNull(originAttr);
                assertEquals(clientSock.getLocalAddress(), originAttr.getAddress());
                assertEquals(clientSock.getLocalPort(), originAttr.getPort());

                ConcurrentMap<InetSocketAddress, SocksContext> routeMap = relay.attr(SocksUdpRelayHandler.ATTR_ROUTE_MAP).get();
                assertNotNull(routeMap);
                SocksContext sc = routeMap.get(org.rx.net.Sockets.newUnresolvedEndpoint("127.0.0.1", UDP_ECHO_PORT));
                assertNotNull(sc);
                InetSocketAddress captured = sc.getSource();
                assertNotNull(captured);
                assertEquals(clientSock.getLocalAddress(), captured.getAddress());
                assertEquals(clientSock.getLocalPort(), captured.getPort());
            } finally {
                clientSock.close();
            }
        } finally {
            ssServer.close();
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5AnonymousLogin_e2e() {
        int proxyPort = 15282;
        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList(); // Trigger lazy init in calling thread
        SocksProxyServer proxy = new SocksProxyServer(config, null);

        try {
            Thread.sleep(1000);
            try (Socket s = new Socket("127.0.0.1", proxyPort)) {
                s.setSoTimeout(4000);
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();

                // 1) Greeting: No auth (0x00)
                log.info("Anon Client sending greeting...");
                out.write(new byte[] {0x05, 0x01, 0x00});
                out.flush();
                byte[] hs = readExact(in, 2, 8000);
                assertArrayEquals(new byte[] {0x05, 0x00}, hs);
                log.info("Anon Client received handshake response");

                // 2) Connect to tcp echo server
                out.write(buildSocks5ConnectReqIpv4("127.0.0.1", TCP_ECHO_PORT));
                out.flush();
                byte[] conn = readAtLeast(in, 4, 10, 3000);
                assertEquals(0x05, conn[0] & 0xFF);
                assertEquals(0x00, conn[1] & 0xFF);

                // 3) Payload
                String message = "anonymous-tcp-e2e";
                out.write(message.getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] back = readExact(in, message.getBytes(StandardCharsets.UTF_8).length, 5000);
                assertEquals(message, new String(back, StandardCharsets.UTF_8));

                // 4) Additional rounds
                for (int i = 0; i < 10; i++) {
                    String loopMsg = "loop-msg-anon-" + i;
                    out.write(loopMsg.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    byte[] loopBack = readExact(in, loopMsg.getBytes(StandardCharsets.UTF_8).length, 5000);
                    assertEquals(loopMsg, new String(loopBack, StandardCharsets.UTF_8));
                }
            }
        } finally {
            proxy.close();
        }
    }

    @Test
    @SneakyThrows
    @Timeout(value = 15)
    void socks5TrafficShaping_e2e() {
        int proxyPort = 15283;
        SocksConfig config = new SocksConfig(proxyPort);
        config.getWhiteList(); // Trigger lazy init in calling thread
        config.setTrafficShapingInterval(100);
        SocksUser usr = new SocksUser("u_shaping");
        usr.setPassword("p_shaping");

        SocksProxyServer proxy = new SocksProxyServer(config, new SocksAuthenticator(Collections.singletonList(usr)));

        try {
            Thread.sleep(1000);
            byte[] payload;
            try (Socket s = new Socket("127.0.0.1", proxyPort)) {
                s.setSoTimeout(4000);
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();

                // Handshake
                out.write(new byte[] {0x05, 0x01, 0x02});
                out.flush();
                readExact(in, 2, 5000);

                // Auth
                byte[] u = "u_shaping".getBytes();
                byte[] p = "p_shaping".getBytes();
                ByteBuf auth = Unpooled.buffer();
                auth.writeByte(0x01);
                auth.writeByte(u.length);
                auth.writeBytes(u);
                auth.writeByte(p.length);
                auth.writeBytes(p);
                out.write(toBytes(auth));
                out.flush();
                readExact(in, 2, 5000);

                // Connect
                out.write(buildSocks5ConnectReqIpv4("127.0.0.1", TCP_ECHO_PORT));
                out.flush();
                readAtLeast(in, 4, 10, 3000);

                // Send 10KB payload
                payload = new byte[1024 * 10];
                for (int i = 0; i < payload.length; i++)
                    payload[i] = (byte) (i % 256);
                out.write(payload);
                out.flush();

                // Receive 10KB echo
                byte[] back = new byte[payload.length];
                int totalRead = 0;
                while (totalRead < back.length) {
                    int n = in.read(back, totalRead, back.length - totalRead);
                    if (n == -1)
                        break;
                    totalRead += n;
                }
                assertEquals(payload.length, totalRead);
            }

            Thread.sleep(500);
        } finally {
            proxy.close();
        }
    }

    static byte[] buildSocks5ConnectReqIpv4(String host, int port) {
        byte[] req = new byte[10];
        req[0] = 0x05;
        req[1] = 0x01;
        req[2] = 0x00;
        req[3] = 0x01;
        req[4] = 127;
        req[5] = 0;
        req[6] = 0;
        req[7] = 1;
        req[8] = (byte) ((port >> 8) & 0xFF);
        req[9] = (byte) (port & 0xFF);
        return req;
    }

    static byte[] readExact(InputStream in, int len, int timeoutMs) throws Exception {
        byte[] buf = new byte[len];
        int read = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (read < len && System.currentTimeMillis() < deadline) {
            int n = in.read(buf, read, len - read);
            if (n == -1)
                break;
            read += n;
        }
        assertEquals(len, read, "short read after " + (System.currentTimeMillis() - (deadline - timeoutMs)) + "ms");
        return buf;
    }

    static byte[] readAtLeast(InputStream in, int minLen, int maxLen, int timeoutMs) throws Exception {
        byte[] buf = new byte[maxLen];
        int read = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (read < minLen && System.currentTimeMillis() < deadline) {
            int n = in.read(buf, read, maxLen - read);
            if (n == -1)
                break;
            read += n;
        }
        assertTrue(read >= minLen, "short read");
        byte[] out = new byte[read];
        System.arraycopy(buf, 0, out, 0, read);
        return out;
    }

    static int freeLoopbackTcpUdpPort() throws Exception {
        for (int i = 0; i < 64; i++) {
            try (ServerSocket tcp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                int port = tcp.getLocalPort();
                DatagramSocket udp = new DatagramSocket(null);
                try {
                    udp.setReuseAddress(false);
                    udp.bind(new InetSocketAddress("127.0.0.1", port));
                    return port;
                } catch (java.net.SocketException busy) {
                    // Retry if Windows already has a UDP socket bound to this port.
                } finally {
                    udp.close();
                }
            }
        }
        try (ServerSocket tcp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return tcp.getLocalPort();
        }
    }

    static byte[] toBytes(ByteBuf buf) {
        byte[] b = new byte[buf.readableBytes()];
        buf.readBytes(b);
        buf.release();
        return b;
    }

    static void assertShadowsocksUdpEcho(DatagramSocket clientSock, int ssPort,
            org.rx.net.socks.encryption.ICrypto crypto, String message) throws Exception {
        ByteBuf addrBuf = Unpooled.buffer(64);
        UdpManager.encode(addrBuf, new InetSocketAddress("127.0.0.1", UDP_ECHO_PORT));
        byte[] payload = message.getBytes(StandardCharsets.UTF_8);
        addrBuf.writeBytes(payload);
        byte[] encrypted;
        try {
            encrypted = toBytes(crypto.encrypt(addrBuf));
        } finally {
            addrBuf.release();
        }

        java.net.DatagramPacket request = new java.net.DatagramPacket(encrypted, encrypted.length,
                InetAddress.getByName("127.0.0.1"), ssPort);

        int originalTimeout = clientSock.getSoTimeout();
        int timeoutMillis = originalTimeout > 0 ? originalTimeout : 5000;
        long deadline = System.currentTimeMillis() + timeoutMillis;
        AssertionError lastMismatch = null;
        byte[] respBuf = new byte[1024];
        int attempts = 0;
        try {
            for (;;) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    if (lastMismatch != null) {
                        throw lastMismatch;
                    }
                    fail("Did not receive Shadowsocks UDP echo within " + timeoutMillis + "ms");
                }
                clientSock.send(request);
                attempts++;
                clientSock.setSoTimeout((int) Math.min(500L, Math.max(1L, remaining)));
                java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                try {
                    clientSock.receive(p);
                } catch (SocketTimeoutException e) {
                    if (System.currentTimeMillis() >= deadline && lastMismatch != null) {
                        throw lastMismatch;
                    }
                    continue;
                }

                ByteBuf decBuf = null;
                try {
                    decBuf = crypto.decrypt(Unpooled.wrappedBuffer(respBuf, 0, p.getLength()));
                    InetSocketAddress srcEp = UdpManager.decode(decBuf);
                    byte[] echoed = new byte[decBuf.readableBytes()];
                    decBuf.readBytes(echoed);
                    if (srcEp.getPort() == UDP_ECHO_PORT && Arrays.equals(payload, echoed)) {
                        return;
                    }
                    lastMismatch = new AssertionError("Shadowsocks UDP echo mismatch expectedPort="
                            + UDP_ECHO_PORT + " actualPort=" + srcEp.getPort()
                            + " expectedLen=" + payload.length + " actualLen=" + echoed.length
                            + " attempts=" + attempts);
                } catch (Exception e) {
                    lastMismatch = new AssertionError("Shadowsocks UDP echo decode failed length="
                            + p.getLength() + " attempts=" + attempts, e);
                } finally {
                    if (decBuf != null) {
                        decBuf.release();
                    }
                }
            }
        } finally {
            clientSock.setSoTimeout(originalTimeout);
        }
    }

    @SneakyThrows
    static boolean sendUdpViaProxy(int proxyPort, String message, int attempts) {
        try (Socket tcp = new Socket("127.0.0.1", proxyPort);
                DatagramSocket clientSock = new DatagramSocket()) {
            tcp.setSoTimeout(5000);
            clientSock.setSoTimeout(5000);

            OutputStream out = tcp.getOutputStream();
            InputStream in = tcp.getInputStream();

            out.write(new byte[] {0x05, 0x01, 0x00});
            out.flush();
            readExact(in, 2, 4000);

            out.write(new byte[] {0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            out.flush();
            byte[] response = readAtLeast(in, 10, 32, 4000);
            int relayPort = ((response[8] & 0xFF) << 8) | (response[9] & 0xFF);

            ByteBuf header = Unpooled.buffer();
            header.writeZero(3);
            header.writeByte(0x01);
            header.writeBytes(new byte[] {127, 0, 0, 1});
            header.writeShort(UDP_ECHO_PORT);
            header.writeBytes(message.getBytes(StandardCharsets.UTF_8));
            byte[] req = toBytes(header);

            for (int i = 0; i < attempts; i++) {
                try {
                    clientSock.send(new java.net.DatagramPacket(req, req.length, InetAddress.getByName("127.0.0.1"), relayPort));

                    byte[] respBuf = new byte[512];
                    java.net.DatagramPacket p = new java.net.DatagramPacket(respBuf, respBuf.length);
                    clientSock.receive(p);
                    byte[] echoed = new byte[p.getLength() - 10];
                    System.arraycopy(respBuf, 10, echoed, 0, echoed.length);
                    assertEquals(message, new String(echoed, StandardCharsets.UTF_8));
                    return true;
                } catch (SocketTimeoutException e) {
                    // retry on the same UDP_ASSOCIATE session to tolerate upstream bootstrap jitter
                }
            }
            return false;
        }
    }

    @SneakyThrows
    static void waitForLeaseAvailable(SocksConfig config, UpstreamSupport support) {
        SocksUdpUpstream probe = new SocksUdpUpstream(org.rx.net.Sockets.newUnresolvedEndpoint("127.0.0.1", UDP_ECHO_PORT), config, support);
        waitForCondition(() -> {
            Socks5UpstreamPoolManager.UdpLeasePool pool = Socks5UpstreamPoolManager.INSTANCE.udpPool(probe);
            if (pool == null) {
                return false;
            }
            org.rx.core.ObjectPool.Lease<Socks5Client.Socks5UdpLease> lease = pool.borrowLease();
            if (lease == null) {
                return false;
            }
            lease.recycle();
            return true;
        }, 5000, "udp lease should be recycled back into pool");
    }

    @SneakyThrows
    static void waitForCondition(CheckFn condition, long timeoutMs, String message) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return;
            }
            Thread.sleep(100);
        }
        fail(message);
    }

    @FunctionalInterface
    interface CheckFn {
        boolean get() throws Exception;
    }
}
