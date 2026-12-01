package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.bean.RandomList;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.nameserver.NameserverConfig;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.UdpManager;
import org.rx.net.socks.encryption.CipherKind;
import org.rx.net.socks.encryption.ICrypto;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.support.UpstreamSupport;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖 RSS 上游权重与源地址粘滞选择语义。
 */
class RssClientWeightedRoutingTest {
    private static final int SAMPLES = 5_000;

    @Test
    void weightOf_ReadsSocksServerWeightParameter() {
        AuthenticEndpoint primary = AuthenticEndpoint.valueOf("u:p@127.0.0.1:1080?w=9");
        AuthenticEndpoint backup = AuthenticEndpoint.valueOf("u:p@127.0.0.1:1081?w=1");

        assertEquals(9, RssClient.weightOf(primary));
        assertEquals(1, RssClient.weightOf(backup));
    }

    @Test
    void nextUpstream_RespectsWeightsAcrossDifferentSourceIps() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 9);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 1);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);

            int primaryHits = 0;
            int backupHits = 0;
            for (int i = 0; i < SAMPLES; i++) {
                UpstreamSupport selected = RssClient.nextUpstream(servers, sourceAddress(i));
                if (selected == primary) {
                    primaryHits++;
                } else if (selected == backup) {
                    backupHits++;
                }
            }

            assertEquals(SAMPLES, primaryHits + backupHits);
            double primaryRatio = primaryHits / (double) SAMPLES;
            assertTrue(primaryRatio >= 0.84D && primaryRatio <= 0.96D,
                    "不同源 IP 首次选择应接近 9:1，实际 primary=" + primaryHits
                            + ", backup=" + backupHits + ", ratio=" + primaryRatio);
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void nextUpstream_KeepsSameSourceIpPinnedWithinSteeringTtl() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 9);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 1);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);
            InetAddress source = InetAddress.getByName("10.250.0.7");

            UpstreamSupport first = RssClient.nextUpstream(servers, source, null, true, 60);
            for (int i = 0; i < 200; i++) {
                assertSame(first, RssClient.nextUpstream(servers, source, null, true, 60),
                        "同源 IP 在 srcSteeringTTL 内应固定到首次选中的上游");
            }
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void nextUpstream_SkipsSourceSteeringForCommonStatelessPorts() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 1);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 0);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);
            InetAddress source = InetAddress.getByName("10.250.0.8");
            InetSocketAddress https = org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 443);

            assertSame(primary, RssClient.nextUpstream(servers, source, https, true, 60));
            servers.setWeight(primary, 0);
            servers.setWeight(backup, 1);

            assertSame(backup, RssClient.nextUpstream(servers, source, https, true, 60),
                    "443 这类无状态常见端口不应被同源 IP 粘滞缓存固定");
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void nextUpstream_KeepsSourceSteeringForStatefulPorts() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 1);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 0);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);
            InetAddress source = InetAddress.getByName("10.250.0.9");
            InetSocketAddress ssh = org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 22);

            assertSame(primary, RssClient.nextUpstream(servers, source, ssh, true, 60));
            servers.setWeight(primary, 0);
            servers.setWeight(backup, 1);

            assertSame(primary, RssClient.nextUpstream(servers, source, ssh, true, 60),
                    "非无状态端口仍应保留 srcSteeringTTL 粘滞缓存");
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void nextUpstream_DisablesSourceSteeringForClosingOldInstance() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 1);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 0);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);
            InetAddress source = InetAddress.getByName("10.250.0.10");
            InetSocketAddress ssh = org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 22);

            assertSame(primary, RssClient.nextUpstream(servers, source, ssh, true, 60));
            servers.setWeight(primary, 0);
            servers.setWeight(backup, 1);

            assertSame(backup, RssClient.nextUpstream(servers, source, ssh, false, 60),
                    "热加载旧实例关闭 source steering 后不应继续命中同源 IP 粘滞缓存");
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void nextUpstream_FallsBackToWeightedSelectionWhenSourceIpMissing() throws Exception {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClient.rssConf = new RssClientConf();
            UpstreamSupport primary = upstream("127.0.0.1", 1080, 1);
            UpstreamSupport backup = upstream("127.0.0.1", 1081, 0);
            RandomList<UpstreamSupport> servers = weightedServers(primary, backup);
            InetSocketAddress ssh = org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 22);

            assertSame(primary, RssClient.nextUpstream(servers, null, ssh, true, 60));
            servers.setWeight(primary, 0);
            servers.setWeight(backup, 1);

            assertSame(backup, RssClient.nextUpstream(servers, null, ssh, true, 60),
                    "源 IP 缺失时不应用 null key 写入同源 IP 粘滞缓存");
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void shadowIngressUsesOneLocalEndpointBeforeTheUserSelectsAnUpstream() {
        AuthenticEndpoint local = AuthenticEndpoint.valueOf("127.0.0.1:1080");
        UpstreamSupport support = RssRuntime.ShadowServerRef.newLocalUpstream(local);
        assertSame(local, support.getEndpoint());
        assertEquals(1, support.getConfiguredWeight());
        assertEquals(RssRuntime.ShadowServerRef.localRouteSignature(local),
                RssRuntime.ShadowServerRef.localRouteSignature(AuthenticEndpoint.valueOf("127.0.0.1:1080")));
    }

    @Test
    void shadowIngressTcpUdpHotReloadAndExternalMultiUpstreamSourceAffinity() throws Exception {
        int[] ports = freePorts(7);
        int stdPortA = ports[0], stdPortB = ports[1], inPort = ports[2], dnsPort = ports[3], nsReg = ports[4], ssPort = ports[5];

        AtomicInteger tcpHitsA = new AtomicInteger(), tcpHitsB = new AtomicInteger();
        AtomicInteger udpHitsA = new AtomicInteger(), udpHitsB = new AtomicInteger();
        SocksProxyServer stdA = startCountingSocks(stdPortA, tcpHitsA, udpHitsA);
        SocksProxyServer stdB = startCountingSocks(stdPortB, tcpHitsB, udpHitsB);

        ServerSocket tcpEcho = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        DatagramSocket udpEcho = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        AtomicBoolean running = new AtomicBoolean(true);
        startEchoServers(running, tcpEcho, udpEcho);

        RssClientConf previous = RssClient.rssConf;
        RssRuntime runtime = null;
        try {
            RssClientConf conf1 = buildTwoStdUpstreamConf(stdPortA, 1, stdPortB, 1, dnsPort, nsReg, ssPort, 60);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf1));
            runtime = new RssRuntime(inPort, conf1);
            RssRuntime.ShadowServerRef refBefore = runtime.shadowServers.get("u-ss");

            // 1. Multiple SS TCP connections to stateful port stay pinned to one external upstream via RSS SOCKS source steering.
            for (int i = 0; i < 6; i++) {
                assertSsTcpEcho(ssPort, "pwd-ss", tcpEcho.getLocalPort());
            }
            int firstA = tcpHitsA.get();
            int firstB = tcpHitsB.get();
            assertEquals(6, firstA + firstB);
            assertTrue(firstA == 6 || firstB == 6,
                    "SS TCP stateful traffic must preserve external multi-upstream source affinity: A=" + firstA + ", B=" + firstB);

            // 2. SS UDP traffic flows cleanly through single local ingress to external SOCKS5 upstreams.
            assertSsUdpEcho(ssPort, "pwd-ss", udpEcho.getLocalPort());
            assertTrue(udpHitsA.get() + udpHitsB.get() >= 1);

            // 3. Hot reload changing upstream weights preserves SS server instance and switches external selection.
            int nextWeightA = firstA > 0 ? 0 : 10;
            int nextWeightB = firstA > 0 ? 10 : 0;
            RssClientConf conf2 = buildTwoStdUpstreamConf(stdPortA, nextWeightA, stdPortB, nextWeightB, dnsPort, nsReg, ssPort, 60);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf2));
            runtime.reload(conf1, conf2);
            assertSame(refBefore, runtime.shadowServers.get("u-ss"),
                    "unchanged SS local ingress must not rebuild ShadowServerRef across external upstream reload");

            tcpHitsA.set(0);
            tcpHitsB.set(0);
            for (int i = 0; i < 3; i++) {
                assertSsTcpEcho(ssPort, "pwd-ss", tcpEcho.getLocalPort());
            }
            if (nextWeightA > 0) {
                assertEquals(3, tcpHitsA.get());
                assertEquals(0, tcpHitsB.get());
            } else {
                assertEquals(0, tcpHitsA.get());
                assertEquals(3, tcpHitsB.get());
            }
            assertNotEquals(0, tcpHitsA.get() + tcpHitsB.get());
        } finally {
            running.set(false);
            if (runtime != null) runtime.close();
            RssClient.rssConf = previous;
            try { tcpEcho.close(); } catch (Exception ignored) {}
            try { udpEcho.close(); } catch (Exception ignored) {}
            stdA.close();
            stdB.close();
        }
    }

    private static SocksProxyServer startCountingSocks(int port, AtomicInteger tcpHits, AtomicInteger udpHits) {
        SocksConfig cfg = new SocksConfig(port);
        cfg.setWhiteListEnabled(false);
        SocksProxyServer svr = new SocksProxyServer(cfg);
        svr.onTcpRoute.replace((s, e) -> {
            tcpHits.incrementAndGet();
            e.setUpstream(new Upstream(e.getFirstDestination()));
        });
        svr.onUdpRoute.replace((s, e) -> {
            udpHits.incrementAndGet();
            e.setUpstream(new Upstream(e.getFirstDestination()));
        });
        return svr;
    }

    private static RssClientConf buildTwoStdUpstreamConf(int portA, int weightA, int portB, int weightB,
                                                         int dnsPort, int nsReg, int ssPort, int steeringTtl) {
        RssClientConf conf = new RssClientConf();
        conf.socksPwd = "inner-pwd";
        conf.shadowDnsPort = dnsPort;
        conf.publicIpEndpoints = new String[0];
        conf.rpcAutoWhiteListSeconds = 0;
        conf.upstreamHealthCheckSeconds = 60;
        conf.udpLeasePoolEnabled = false;
        conf.tcpCipherPorts = new int[0];
        conf.udpCipherPorts = new int[0];
        conf.nameserver = new NameserverConfig();
        conf.nameserver.setRegisterPort(nsReg);
        conf.defaultRoute = new UserRule();
        conf.defaultRoute.setEnabled(Boolean.TRUE);
        conf.defaultRoute.setSrcSteeringTTL(steeringTtl);
        conf.defaultRoute.setRules(Collections.singletonList("default proxy"));

        RssClientConf.SocksServer a = new RssClientConf.SocksServer("std-a", weightA,
                AuthenticEndpoint.valueOf("127.0.0.1:" + portA));
        a.type = RssClientConf.UpstreamType.SOCKS5;
        RssClientConf.SocksServer b = new RssClientConf.SocksServer("std-b", weightB,
                AuthenticEndpoint.valueOf("127.0.0.1:" + portB));
        b.type = RssClientConf.UpstreamType.SOCKS5;
        conf.socksServers = Arrays.asList(a, b);

        ShadowUser u = new ShadowUser();
        u.setUsername("u-ss");
        u.setSocksUser("u-ss");
        u.setSsPort(ssPort);
        u.setSsPwd("pwd-ss");
        conf.shadowUsers = Collections.singletonList(u);
        return conf;
    }

    private static void startEchoServers(AtomicBoolean running, ServerSocket tcpEcho, DatagramSocket udpEcho) {
        Thread tcpThread = new Thread(() -> {
            while (running.get()) {
                try {
                    Socket s = tcpEcho.accept();
                    Thread w = new Thread(() -> {
                        try (Socket sock = s) {
                            byte[] buf = new byte[256];
                            int n;
                            while ((n = sock.getInputStream().read(buf)) != -1) {
                                sock.getOutputStream().write(buf, 0, n);
                                sock.getOutputStream().flush();
                            }
                        } catch (Exception ignored) {
                        }
                    });
                    w.setDaemon(true);
                    w.start();
                } catch (Exception ignored) {
                    if (!running.get()) break;
                }
            }
        });
        tcpThread.setDaemon(true);
        tcpThread.start();

        Thread udpThread = new Thread(() -> {
            byte[] buf = new byte[512];
            while (running.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpEcho.receive(p);
                    udpEcho.send(new DatagramPacket(p.getData(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    if (!running.get()) break;
                }
            }
        });
        udpThread.setDaemon(true);
        udpThread.start();
    }

    private static void assertSsTcpEcho(int ssPort, String pwd, int targetPort) throws Exception {
        ICrypto crypto = ICrypto.get(CipherKind.AES_256_GCM.getCipherName(), pwd);
        try (Socket s = new Socket("127.0.0.1", ssPort)) {
            s.setSoTimeout(4000);
            ByteBuf req = Unpooled.buffer();
            UdpManager.encode(req, "127.0.0.1", targetPort);
            req.writeBytes("ping".getBytes(StandardCharsets.UTF_8));
            byte[] wire = drainBuf(crypto.encrypt(req));
            s.getOutputStream().write(wire);
            s.getOutputStream().flush();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[256];
            while (out.size() < 4) {
                int n = s.getInputStream().read(buf);
                assertTrue(n > 0);
                ByteBuf dec = crypto.decrypt(Unpooled.wrappedBuffer(buf, 0, n));
                try {
                    byte[] chunk = new byte[dec.readableBytes()];
                    dec.readBytes(chunk);
                    out.write(chunk);
                } finally {
                    dec.release();
                }
            }
            assertEquals("ping", new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            if (crypto instanceof AutoCloseable) ((AutoCloseable) crypto).close();
        }
    }

    private static void assertSsUdpEcho(int ssPort, String pwd, int targetPort) throws Exception {
        ICrypto crypto = ICrypto.get(CipherKind.AES_256_GCM.getCipherName(), pwd, true);
        try (DatagramSocket ds = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            ds.setSoTimeout(4000);
            ByteBuf req = Unpooled.buffer();
            UdpManager.encode(req, "127.0.0.1", targetPort);
            req.writeBytes("uping".getBytes(StandardCharsets.UTF_8));
            byte[] wire = drainBuf(crypto.encrypt(req));
            ds.send(new DatagramPacket(wire, wire.length, InetAddress.getByName("127.0.0.1"), ssPort));
            byte[] resp = new byte[512];
            DatagramPacket pkt = new DatagramPacket(resp, resp.length);
            ds.receive(pkt);
            ByteBuf dec = crypto.decrypt(Unpooled.wrappedBuffer(pkt.getData(), 0, pkt.getLength()));
            try {
                UdpManager.decode(dec);
                assertEquals("uping", dec.toString(StandardCharsets.UTF_8));
            } finally {
                dec.release();
            }
        } finally {
            if (crypto instanceof AutoCloseable) ((AutoCloseable) crypto).close();
        }
    }

    private static byte[] drainBuf(ByteBuf buf) {
        try {
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    private static int[] freePorts(int count) throws Exception {
        ServerSocket[] sockets = new ServerSocket[count];
        int[] ports = new int[count];
        try {
            for (int i = 0; i < count; i++) {
                sockets[i] = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                ports[i] = sockets[i].getLocalPort();
            }
            return ports;
        } finally {
            for (ServerSocket socket : sockets) {
                if (socket != null) socket.close();
            }
        }
    }

    @Test
    void commonStatelessPortList_CoversHttpAndFrequentlyStatelessProtocols() {
        assertTrue(RssClient.isCommonStatelessPort(80));
        assertTrue(RssClient.isCommonStatelessPort(443));
        assertTrue(RssClient.isCommonStatelessPort(53));
        assertTrue(RssClient.isCommonStatelessPort(123));
        assertTrue(!RssClient.isCommonStatelessPort(22));
    }

    private static RandomList<UpstreamSupport> weightedServers(UpstreamSupport primary, UpstreamSupport backup) {
        RandomList<UpstreamSupport> servers = new RandomList<>();
        servers.add(primary, primary.getConfiguredWeight());
        servers.add(backup, backup.getConfiguredWeight());
        return servers;
    }

    private static UpstreamSupport upstream(String host, int port, int weight) {
        UpstreamSupport support = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress(host, port)), null);
        support.setConfiguredWeight(weight);
        return support;
    }

    private static InetAddress sourceAddress(int i) throws Exception {
        return InetAddress.getByAddress(new byte[]{
                10,
                (byte) ((i >>> 16) & 0xff),
                (byte) ((i >>> 8) & 0xff),
                (byte) (i & 0xff)
        });
    }
}
