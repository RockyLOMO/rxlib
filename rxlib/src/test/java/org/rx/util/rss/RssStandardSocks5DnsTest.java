package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DefaultDnsResponse;
import io.netty.handler.codec.dns.DnsOpCode;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import org.junit.jupiter.api.Test;
import org.rx.core.RxConfig;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.dns.DnsQueryUpstream;
import org.rx.net.dns.DoHMessageCodec;
import org.rx.net.nameserver.NameserverConfig;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.UdpManager;
import org.rx.net.socks.encryption.CipherKind;
import org.rx.net.socks.encryption.ICrypto;
import org.rx.net.socks.upstream.Upstream;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification of standard SOCKS5 DNS routing (explicit TCP/UDP 53 and built-in DnsServer),
 * fail-closed PROXY semantics, UDP->TCP fallback, TC upgrade, half-packet TCP decoding, EDNS/DO/CD flags,
 * NXDOMAIN vs NODATA preservation, multi-peer failover, and hot-reload isolation.
 */
class RssStandardSocks5DnsTest {

    @Test
    void standardSocks5OnlyExplicitUdpTcpAndBuiltInDnsFullRecordTypesAndFailClosed() throws Exception {
        int[] ports = freePorts(8);
        int stdPort = ports[0], inPort = ports[1], dnsPort = ports[2], nsReg = ports[3], ssPort = ports[4];

        FakeDnsServer fakeRemoteDns = new FakeDnsServer();
        FakeDnsServer fakeDirectDns = new FakeDnsServer();
        fakeDirectDns.fixedIpv4 = "192.0.2.200";
        SocksProxyServer stdSocks = new SocksProxyServer(stdConfig(stdPort));
        // Standard SOCKS5 proxy forwards port 53 to our local fake remote DNS server.
        stdSocks.onTcpRoute.replace((s, e) -> {
            InetSocketAddress dst = e.getFirstDestination();
            e.setUpstream(new Upstream(dst.getPort() == 53 ? fakeRemoteDns.tcpAddress() : dst));
        });
        stdSocks.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dst = e.getFirstDestination();
            if (dst.getPort() == 53) {
                e.setUpstream(fakeRemoteDns.asDirectUpstream(dst));
                return;
            }
            e.setUpstream(new Upstream(dst));
        });

        List<String> prevDirect = new ArrayList<>(RxConfig.INSTANCE.getNet().getDns().getDirectServers());
        List<String> prevRemote = new ArrayList<>(RxConfig.INSTANCE.getNet().getDns().getRemoteServers());
        RssClientConf prevConf = RssClient.rssConf;
        RssRuntime runtime = null;
        try {
            RxConfig.INSTANCE.getNet().getDns().getDirectServers().clear();
            RxConfig.INSTANCE.getNet().getDns().getDirectServers().add("127.0.0.1:" + fakeDirectDns.udpPort());
            RxConfig.INSTANCE.getNet().getDns().getRemoteServers().clear();
            // Include self built-in DNS port to verify recursion guard strips it out automatically!
            RxConfig.INSTANCE.getNet().getDns().getRemoteServers().add("127.0.0.1:" + dnsPort);
            RxConfig.INSTANCE.getNet().getDns().getRemoteServers().add("127.0.0.1:" + fakeRemoteDns.udpPort());

            RssClientConf conf = buildConf(stdPort, inPort, dnsPort, nsReg, ssPort, Arrays.asList(
                    "domain:blocked.example.invalid block",
                    "domain:direct.example.invalid direct",
                    "default proxy"));
            runtime = new RssRuntime(inPort, conf);
            // Add blocked.example.invalid to hosts to verify ACL BLOCK still wins over hosts!
            runtime.dnsSvr.addHosts("blocked.example.invalid", "192.0.2.9");
            runtime.dnsSvr.addHosts("local-host.example.invalid", "192.0.2.88");

            // 1. Explicit UDP 53 & TCP 53 over SS for A, AAAA, TXT, MX, SRV, CNAME, HTTPS -> goes via standard SOCKS5, 0 local direct calls!
            byte[] aReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x1101, "app.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(0x1101, readId(aReply));
            assertEquals(DnsResponseCode.NOERROR.intValue(), aReply[3] & 0x0f);
            assertEquals("203.0.113.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(aReply), 0x1101).get(0).getHostAddress());
            int remoteCallsAfterFirstA = fakeRemoteDns.totalQueries();
            assertEquals(1, remoteCallsAfterFirstA);
            assertEquals(0, fakeDirectDns.totalQueries(), "PROXY DNS must never touch local direct resolver");

            // Second identical query hits per-generation wire cache (0 extra remote DNS calls, preserves new TXID!).
            byte[] aReplyCached = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x1102, "app.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(0x1102, readId(aReplyCached));
            assertEquals("203.0.113.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(aReplyCached), 0x1102).get(0).getHostAddress());
            assertEquals(remoteCallsAfterFirstA, fakeRemoteDns.totalQueries(), "Cache hit must not send another upstream DNS query");

            // Verify CD/DO flags partition cache cleanly and are preserved to remote resolver.
            byte[] cdDoReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x1103, "app.example.invalid", DnsRecordType.A, 0x0110, 1232, true));
            assertEquals(0x1103, readId(cdDoReply));
            assertEquals(remoteCallsAfterFirstA + 1, fakeRemoteDns.totalQueries(), "Distinct CD/DO flags must not reuse non-DNSSEC cache entry");
            assertTrue(fakeRemoteDns.lastSawCd.get(), "CD bit must be forwarded to upstream resolver");
            assertTrue(fakeRemoteDns.lastSawDo.get(), "EDNS0 DO bit must be forwarded to upstream resolver");

            // Non-A/AAAA records (AAAA, TXT, MX, SRV, CNAME, HTTPS=65) over explicit TCP 53
            for (DnsRecordType type : Arrays.asList(
                    DnsRecordType.AAAA, DnsRecordType.TXT, DnsRecordType.MX,
                    DnsRecordType.SRV, DnsRecordType.CNAME, DnsRecordType.valueOf(65))) {
                byte[] reply = sendSsTcpDns(ssPort, "pwd-1", "198.51.100.53",
                        encodeQuery(0x2000 + type.intValue(), "records.example.invalid", type, 0x0100, 1232, false));
                assertEquals(0x2000 + type.intValue(), readId(reply));
                assertEquals(DnsResponseCode.NOERROR.intValue(), reply[3] & 0x0f, "Type " + type + " should succeed");
                assertTrue(readAnCount(reply) >= 1, "Type " + type + " should carry answer record");
            }
            assertEquals(0, fakeDirectDns.totalQueries(), "Non-A/AAAA PROXY queries must never bypass to direct resolver");

            // 2. Preserve NXDOMAIN vs NODATA distinction and NEVER cache SERVFAIL as NXDOMAIN!
            byte[] nxReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x2101, "nxdomain.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NXDOMAIN.intValue(), nxReply[3] & 0x0f);

            byte[] nodataReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x2102, "nodata.example.invalid", DnsRecordType.AAAA, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NOERROR.intValue(), nodataReply[3] & 0x0f, "NODATA must stay NOERROR, not NXDOMAIN");
            assertEquals(0, readAnCount(nodataReply));

            fakeRemoteDns.forceServfail.set(true);
            byte[] sfReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x2103, "transient.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.SERVFAIL.intValue(), sfReply[3] & 0x0f);
            fakeRemoteDns.forceServfail.set(false);
            byte[] recoveredReply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x2104, "transient.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NOERROR.intValue(), recoveredReply[3] & 0x0f, "SERVFAIL must never be cached");
            assertEquals("203.0.113.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(recoveredReply), 0x2104).get(0).getHostAddress());

            // 3. Built-in DnsServer (standard SOCKS5 ONLY, 0 RPC peers!): A, AAAA, TXT, CNAME(compressed), BLOCK, hosts, DIRECT
            // Note: built-in DnsServer targets fakeRemoteDns.udpPort() directly via stdSocks!
            byte[] builtInA = sendDirectUdpDns(dnsPort, encodeQuery(0x3101, "builtin.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NOERROR.intValue(), builtInA[3] & 0x0f);
            assertEquals("203.0.113.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(builtInA), 0x3101).get(0).getHostAddress());

            byte[] builtInTxt = sendDirectUdpDns(dnsPort, encodeQuery(0x3102, "builtin.example.invalid", DnsRecordType.TXT, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NOERROR.intValue(), builtInTxt[3] & 0x0f);
            assertTrue(new String(builtInTxt, StandardCharsets.US_ASCII).contains("v=std-socks5"));

            // CNAME with compressed RDATA pointer must decode & re-encode cleanly on built-in DnsServer!
            byte[] builtInCname = sendDirectTcpDns(dnsPort, encodeQuery(0x3103, "records.example.invalid", DnsRecordType.CNAME, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.NOERROR.intValue(), builtInCname[3] & 0x0f);
            assertTrue(readAnCount(builtInCname) >= 1);

            assertEquals(0, fakeDirectDns.totalQueries(), "Built-in DNS PROXY (A/TXT/CNAME) with std-only SOCKS5 must have 0 direct resolver calls");

            // ACL BLOCK takes precedence over hosts on built-in DnsServer!
            byte[] builtInBlocked = sendDirectUdpDns(dnsPort, encodeQuery(0x3104, "blocked.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.REFUSED.intValue(), builtInBlocked[3] & 0x0f);

            // Non-blocked hosts entry still works on built-in DnsServer.
            byte[] builtInHost = sendDirectUdpDns(dnsPort, encodeQuery(0x3105, "local-host.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals("192.0.2.88", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(builtInHost), 0x3105).get(0).getHostAddress());

            // Explicit DIRECT rule resolves via directServers.
            byte[] builtInDirect = sendDirectUdpDns(dnsPort, encodeQuery(0x3106, "direct.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals("192.0.2.200", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(builtInDirect), 0x3106).get(0).getHostAddress());
            assertTrue(fakeDirectDns.totalQueries() >= 1);

            // 4. Built-in DnsServer and explicit 53 fail closed (SERVFAIL, 0 direct calls) when remote SOCKS5 path goes down
            //    (while fakeDirectDns remains running and reachable). Close both stdSocks and fakeRemoteDns so no
            //    already-pooled TCP relay channel kept alive by SocksProxyServer.close() can answer on Linux Epoll.
            stdSocks.close();
            fakeRemoteDns.close();
            int directBeforeFail = fakeDirectDns.totalQueries();
            byte[] builtInDown = sendDirectUdpDns(dnsPort, encodeQuery(0x3107, "down.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.SERVFAIL.intValue(), builtInDown[3] & 0x0f,
                    "Built-in DNS must fail closed with SERVFAIL when all SOCKS5 upstreams fail");
            byte[] explicitDown = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x3108, "down-explicit.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(DnsResponseCode.SERVFAIL.intValue(), explicitDown[3] & 0x0f,
                    "Explicit UDP 53 must fail closed with SERVFAIL when all SOCKS5 upstreams fail");
            assertEquals(directBeforeFail, fakeDirectDns.totalQueries(),
                    "PROXY DNS must NEVER fall back to directServers when all SOCKS5 upstreams fail");
        } finally {
            if (runtime != null) runtime.close();
            RssClient.rssConf = prevConf;
            RxConfig.INSTANCE.getNet().getDns().getDirectServers().clear();
            RxConfig.INSTANCE.getNet().getDns().getDirectServers().addAll(prevDirect);
            RxConfig.INSTANCE.getNet().getDns().getRemoteServers().clear();
            RxConfig.INSTANCE.getNet().getDns().getRemoteServers().addAll(prevRemote);
            stdSocks.close();
            fakeRemoteDns.close();
            fakeDirectDns.close();
        }
    }

    @Test
    void standardSocks5UdpUnsupportedFallsBackToTcpAndHandlesTcAndFragmentedTcp() throws Exception {
        int[] ports = freePorts(6);
        int stdPort = ports[0], inPort = ports[1], dnsPort = ports[2], nsReg = ports[3], ssPort = ports[4];

        FakeDnsServer fakeRemoteDns = new FakeDnsServer();
        fakeRemoteDns.fragmentTcpReplies.set(true); // Split TCP 2-byte length + body across tiny segments!

        // Start a SOCKS5 proxy whose UDP_ASSOCIATE is explicitly unsupported (returns COMMAND_NOT_SUPPORTED)!
        TcpOnlySocks5Server tcpOnlySocks = new TcpOnlySocks5Server(stdPort, fakeRemoteDns.tcpAddress());

        RssClientConf prevConf = RssClient.rssConf;
        RssRuntime runtime = null;
        try {
            RssClientConf conf = buildConf(stdPort, inPort, dnsPort, nsReg, ssPort, Collections.singletonList("default proxy"));
            runtime = new RssRuntime(inPort, conf);

            // Client sends UDP 53 -> SOCKS5 rejects UDP_ASSOCIATE -> automatic same-peer TCP 53 fallback + fragmented TCP decode!
            byte[] reply = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x4101, "udp-fallback.example.invalid", DnsRecordType.A, 0x0100, 1232, false));
            assertEquals(0x4101, readId(reply));
            assertEquals(DnsResponseCode.NOERROR.intValue(), reply[3] & 0x0f);
            assertEquals("203.0.113.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(reply), 0x4101).get(0).getHostAddress());
            assertTrue(tcpOnlySocks.udpRejectCount.get() >= 1, "UDP_ASSOCIATE should have been attempted and rejected");
            assertTrue(fakeRemoteDns.tcpQueries.get() >= 1, "Fallback must complete over TCP 53 on same peer");
        } finally {
            if (runtime != null) runtime.close();
            RssClient.rssConf = prevConf;
            tcpOnlySocks.close();
            fakeRemoteDns.close();
        }
    }

    @Test
    void standardSocks5UdpTruncationUpgradesToTcpAndMultiPeerFailoverHonorsWeightZeroAndReload() throws Exception {
        int[] ports = freePorts(9);
        int brokenStdPort = ports[0], goodStdPort = ports[1], disabledStdPort = ports[2];
        int inPort = ports[3], dnsPort = ports[4], nsReg = ports[5], ssPort = ports[6];

        FakeDnsServer fakeRemoteDns = new FakeDnsServer();
        fakeRemoteDns.truncateUdpLargeTxt.set(true);

        SocksProxyServer goodSocks = new SocksProxyServer(stdConfig(goodStdPort));
        goodSocks.onTcpRoute.replace((s, e) -> e.setUpstream(new Upstream(
                e.getFirstDestination().getPort() == 53 ? fakeRemoteDns.tcpAddress() : e.getFirstDestination())));
        goodSocks.onUdpRoute.replace((s, e) -> {
            InetSocketAddress dst = e.getFirstDestination();
            e.setUpstream(dst.getPort() == 53 ? fakeRemoteDns.asDirectUpstream(dst) : new Upstream(dst));
        });

        AtomicInteger disabledHits = new AtomicInteger();
        SocksProxyServer disabledSocks = new SocksProxyServer(stdConfig(disabledStdPort));
        disabledSocks.onTcpRoute.replace((s, e) -> {
            disabledHits.incrementAndGet();
            e.setUpstream(new Upstream(e.getFirstDestination()));
        });
        disabledSocks.onUdpRoute.replace((s, e) -> {
            disabledHits.incrementAndGet();
            e.setUpstream(new Upstream(e.getFirstDestination()));
        });

        RssClientConf prevConf = RssClient.rssConf;
        RssRuntime runtime = null;
        try {
            // brokenStdPort has NO listening server (immediate connection refused), goodStdPort works, disabledStdPort has weight=0!
            RssClientConf conf = buildMultiStdConf(brokenStdPort, 10, goodStdPort, 10, disabledStdPort, 0,
                    dnsPort, nsReg, ssPort);
            runtime = new RssRuntime(inPort, conf);

            // 1. Multi-peer failover: even if brokenStdPort is picked first, bounded failover reaches goodStdPort!
            // Also tests UDP TC=1 -> same-peer TCP 53 upgrade returning a >512B TXT record (fits within 1232B EDNS!).
            byte[] largeTxt = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x5101, "large-tc.example.invalid", DnsRecordType.TXT, 0x0100, 1232, false));
            assertEquals(0x5101, readId(largeTxt));
            assertEquals(DnsResponseCode.NOERROR.intValue(), largeTxt[3] & 0x0f);
            assertEquals(0, largeTxt[2] & 0x02, "Upgraded TCP answer fits client EDNS 1232 so TC must be 0");
            assertTrue(largeTxt.length > 520, "Upgraded TCP answer must carry full >512B TXT payload");
            assertTrue(fakeRemoteDns.tcpQueries.get() >= 1, "TC=1 UDP reply must trigger same-peer TCP upgrade");
            assertEquals(0, disabledHits.get(), "weight=0 peer must never be selected");

            // Non-EDNS UDP client (512B cap) receives TC=1 for >512B answer, then TCP retry succeeds from cache!
            byte[] legacyUdp = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x5102, "large-tc.example.invalid", DnsRecordType.TXT, 0x0100, 0, false));
            assertEquals(0x5102, readId(legacyUdp));
            assertNotEquals(0, legacyUdp[2] & 0x02, "Non-EDNS UDP client must receive TC=1 when reply exceeds 512 bytes");
            byte[] tcpRetry = sendSsTcpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x5103, "large-tc.example.invalid", DnsRecordType.TXT, 0x0100, 0, false));
            assertEquals(0x5103, readId(tcpRetry));
            assertEquals(DnsResponseCode.NOERROR.intValue(), tcpRetry[3] & 0x0f);
            assertTrue(tcpRetry.length > 520);

            // 2. Hot reload switches generation cleanly and isolates per-generation wire cache.
            RssUpstreamManager oldManager = runtime.currentGeneration().upstreamManager;
            RssClientConf conf2 = buildMultiStdConf(brokenStdPort, 0, goodStdPort, 10, disabledStdPort, 0,
                    dnsPort, nsReg, ssPort);
            runtime.reload(conf, conf2);
            assertNotSame(oldManager, runtime.currentGeneration().upstreamManager);
            int remoteBeforeAfterReload = fakeRemoteDns.totalQueries();
            byte[] postReload = sendSsUdpDns(ssPort, "pwd-1", "198.51.100.53",
                    encodeQuery(0x5104, "large-tc.example.invalid", DnsRecordType.TXT, 0x0100, 1232, false));
            assertEquals(0x5104, readId(postReload));
            assertTrue(fakeRemoteDns.totalQueries() > remoteBeforeAfterReload,
                    "New generation must not reuse stale previous-generation cache");
            assertEquals(0, disabledHits.get());
        } finally {
            if (runtime != null) runtime.close();
            RssClient.rssConf = prevConf;
            goodSocks.close();
            disabledSocks.close();
            fakeRemoteDns.close();
        }
    }

    @Test
    void pinnedProxyDnsIsolatedAcrossPeersFailuresAndReload() throws Exception {
        int[] p = freePorts(7);
        RssClientConf previous = RssClient.rssConf;
        try (FakeDnsServer first = new FakeDnsServer(); FakeDnsServer second = new FakeDnsServer();
             SocksProxyServer a = new SocksProxyServer(stdConfig(p[0]));
             SocksProxyServer b = new SocksProxyServer(stdConfig(p[1]))) {
            a.onUdpRoute.replace((s, e) -> e.setUpstream(first.asDirectUpstream(e.getFirstDestination())));
            b.onUdpRoute.replace((s, e) -> e.setUpstream(second.asDirectUpstream(e.getFirstDestination())));
            a.onTcpRoute.replace((s, e) -> e.setUpstream(new Upstream(first.tcpAddress())));
            b.onTcpRoute.replace((s, e) -> e.setUpstream(new Upstream(second.tcpAddress())));
            RssClientConf c = buildMultiStdConf(p[0], 1, p[1], 99, p[2], 0, p[4], p[5], p[6]);
            c.defaultRoute.rules = Arrays.asList("first.invalid proxy:std-a", "second.invalid proxy:std-b");
            assertTrue(RssClient.normalizeAndValidateRssConfig(c));
            try (RssRuntime runtime = new RssRuntime(p[3], c)) {
                byte[] q = encodeQuery(0x6111, "api.first.invalid", DnsRecordType.A, 0x0100, 1232, false);
                assertEquals(0, sendSsUdpDns(p[6], "pwd-1", "198.51.100.53", q)[3] & 15);
                assertEquals(1, first.totalQueries());
                assertEquals(0, second.totalQueries());
                assertEquals(0, sendSsTcpDns(p[6], "pwd-1", "198.51.100.53",
                        encodeQuery(0x6112, "second.invalid", DnsRecordType.A, 0x0100, 1232, false))[3] & 15);
                assertEquals(1, second.totalQueries());
                first.forceServfail.set(true);
                assertEquals(2, sendSsUdpDns(p[6], "pwd-1", "198.51.100.53",
                        encodeQuery(0x6113, "fail.first.invalid", DnsRecordType.A, 0x0100, 1232, false))[3] & 15);
                assertEquals(1, second.totalQueries(), "Pinned failure must not fall through to another peer");
                RssClientConf next = buildMultiStdConf(p[0], 1, p[1], 99, p[2], 0, p[4], p[5], p[6]);
                next.defaultRoute.rules = Collections.singletonList("first.invalid proxy:std-b");
                assertTrue(RssClient.normalizeAndValidateRssConfig(next));
                runtime.reload(c, next);
                assertEquals(0, sendSsUdpDns(p[6], "pwd-1", "198.51.100.53", q)[3] & 15);
                assertEquals(2, second.totalQueries(), "Reload must not reuse the previous target's answer");
            }
        } finally {
            RssClient.rssConf = previous;
        }
    }

    private static SocksConfig stdConfig(int port) {
        SocksConfig c = new SocksConfig(port);
        c.setWhiteListEnabled(false);
        return c;
    }

    private static RssClientConf buildConf(int stdPort, int inPort, int dnsPort, int nsReg, int ssPort, List<String> rules) {
        RssClientConf conf = new RssClientConf();
        conf.socksBindPort = true;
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
        conf.defaultRoute.setRules(rules);

        RssClientConf.SocksServer std = new RssClientConf.SocksServer("std-1", 10,
                AuthenticEndpoint.valueOf("127.0.0.1:" + stdPort));
        std.type = RssClientConf.UpstreamType.SOCKS5;
        conf.socksServers = Collections.singletonList(std);

        ShadowUser u = new ShadowUser();
        u.setUsername("u-1");
        u.setSocksUser("u-1");
        u.setSsPort(ssPort);
        u.setSsPwd("pwd-1");
        u.setSsCipher(CipherKind.AES_128_GCM.getCipherName());
        conf.shadowUsers = Collections.singletonList(u);
        assertTrue(RssClient.normalizeAndValidateRssConfig(conf));
        return conf;
    }

    private static RssClientConf buildMultiStdConf(int portA, int wA, int portB, int wB, int portC, int wC,
                                                   int dnsPort, int nsReg, int ssPort) {
        RssClientConf conf = new RssClientConf();
        conf.socksBindPort = true;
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
        conf.defaultRoute.setRules(Collections.singletonList("default proxy"));

        RssClientConf.SocksServer a = new RssClientConf.SocksServer("std-a", wA, AuthenticEndpoint.valueOf("127.0.0.1:" + portA));
        a.type = RssClientConf.UpstreamType.SOCKS5;
        RssClientConf.SocksServer b = new RssClientConf.SocksServer("std-b", wB, AuthenticEndpoint.valueOf("127.0.0.1:" + portB));
        b.type = RssClientConf.UpstreamType.SOCKS5;
        RssClientConf.SocksServer c = new RssClientConf.SocksServer("std-c", wC, AuthenticEndpoint.valueOf("127.0.0.1:" + portC));
        c.type = RssClientConf.UpstreamType.SOCKS5;
        conf.socksServers = Arrays.asList(a, b, c);

        ShadowUser u = new ShadowUser();
        u.setUsername("u-1");
        u.setSocksUser("u-1");
        u.setSsPort(ssPort);
        u.setSsPwd("pwd-1");
        u.setSsCipher(CipherKind.AES_128_GCM.getCipherName());
        conf.shadowUsers = Collections.singletonList(u);
        assertTrue(RssClient.normalizeAndValidateRssConfig(conf));
        return conf;
    }

    private static byte[] encodeQuery(int id, String domain, DnsRecordType type, int flags, int ednsSize, boolean dnssecOk) {
        ByteBuf buf = Unpooled.buffer(128);
        try {
            DoHMessageCodec.encodeQuery(buf, id, domain, type, DnsRecord.CLASS_IN, flags, ednsSize, dnssecOk);
            return ByteBufUtil.getBytes(buf);
        } finally {
            buf.release();
        }
    }

    private static int readId(byte[] msg) {
        return ((msg[0] & 0xff) << 8) | (msg[1] & 0xff);
    }

    private static int readAnCount(byte[] msg) {
        return ((msg[6] & 0xff) << 8) | (msg[7] & 0xff);
    }

    private static byte[] sendDirectUdpDns(int port, byte[] query) throws Exception {
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setSoTimeout(5000);
            ds.send(new DatagramPacket(query, query.length, InetAddress.getLoopbackAddress(), port));
            byte[] buf = new byte[2048];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            ds.receive(pkt);
            return Arrays.copyOf(pkt.getData(), pkt.getLength());
        }
    }

    private static byte[] sendDirectTcpDns(int port, byte[] query) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(s.getInputStream());
            int len = in.readUnsignedShort();
            byte[] resp = new byte[len];
            in.readFully(resp);
            return resp;
        }
    }

    private static byte[] sendSsUdpDns(int ssPort, String pwd, String dstIp, byte[] query) throws Exception {
        ICrypto udp = ICrypto.get(CipherKind.AES_128_GCM.getCipherName(), pwd, true);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(6000);
            ByteBuf payload = Unpooled.buffer();
            UdpManager.encode(payload, dstIp, 53);
            payload.writeBytes(query);
            byte[] wire = drainBuf(udp.encrypt(payload));
            socket.send(new DatagramPacket(wire, wire.length, InetAddress.getLoopbackAddress(), ssPort));
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            socket.receive(packet);
            ByteBuf reply = udp.decrypt(Unpooled.wrappedBuffer(packet.getData(), 0, packet.getLength()));
            try {
                UdpManager.decode(reply);
                return ByteBufUtil.getBytes(reply);
            } finally {
                reply.release();
            }
        } finally {
            if (udp instanceof AutoCloseable) ((AutoCloseable) udp).close();
        }
    }

    private static byte[] sendSsTcpDns(int ssPort, String pwd, String dstIp, byte[] query) throws Exception {
        ICrypto tcp = ICrypto.get(CipherKind.AES_128_GCM.getCipherName(), pwd);
        try (Socket socket = new Socket("127.0.0.1", ssPort)) {
            socket.setSoTimeout(6000);
            ByteBuf payload = Unpooled.buffer();
            UdpManager.encode(payload, dstIp, 53);
            payload.writeShort(query.length).writeBytes(query);
            socket.getOutputStream().write(drainBuf(tcp.encrypt(payload)));
            socket.getOutputStream().flush();
            ByteBuf reply = Unpooled.buffer();
            try {
                byte[] buf = new byte[1024];
                while (reply.readableBytes() < 2 || reply.readableBytes() < 2 + reply.getUnsignedShort(0)) {
                    int n = socket.getInputStream().read(buf);
                    assertTrue(n > 0);
                    ByteBuf dec = tcp.decrypt(Unpooled.wrappedBuffer(buf, 0, n));
                    try {
                        reply.writeBytes(dec);
                    } finally {
                        dec.release();
                    }
                }
                int len = reply.readUnsignedShort();
                byte[] out = new byte[len];
                reply.readBytes(out);
                return out;
            } finally {
                reply.release();
            }
        } finally {
            if (tcp instanceof AutoCloseable) ((AutoCloseable) tcp).close();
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

    /** Controllable local UDP + TCP DNS responder with compressed CNAME, TC=1, SERVFAIL, and fragmented TCP modes. */
    private static final class FakeDnsServer implements AutoCloseable {
        final DatagramSocket udpSocket;
        final ServerSocket tcpSocket;
        final java.util.concurrent.CopyOnWriteArrayList<Socket> activeTcpSockets = new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicInteger udpQueries = new AtomicInteger();
        final AtomicInteger tcpQueries = new AtomicInteger();
        final AtomicBoolean forceServfail = new AtomicBoolean();
        final AtomicBoolean truncateUdpLargeTxt = new AtomicBoolean();
        final AtomicBoolean fragmentTcpReplies = new AtomicBoolean();
        final AtomicBoolean lastSawCd = new AtomicBoolean();
        final AtomicBoolean lastSawDo = new AtomicBoolean();
        volatile String fixedIpv4 = "203.0.113.10";

        FakeDnsServer() throws Exception {
            DatagramSocket udp = null;
            ServerSocket tcp = null;
            for (int attempt = 0; attempt < 32; attempt++) {
                ServerSocket candidateTcp = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
                int port = candidateTcp.getLocalPort();
                try {
                    udp = new DatagramSocket(new InetSocketAddress("127.0.0.1", port));
                    tcp = candidateTcp;
                    break;
                } catch (IOException busy) {
                    candidateTcp.close();
                }
            }
            if (udp == null || tcp == null) {
                throw new IOException("Could not allocate paired TCP/UDP port for FakeDnsServer");
            }
            this.udpSocket = udp;
            this.tcpSocket = tcp;
            startUdpLoop();
            startTcpLoop();
        }

        int udpPort() {
            return udpSocket.getLocalPort();
        }

        InetSocketAddress tcpAddress() {
            return new InetSocketAddress("127.0.0.1", tcpSocket.getLocalPort());
        }

        int totalQueries() {
            return udpQueries.get() + tcpQueries.get();
        }

        DnsQueryUpstream asDirectUpstream(InetSocketAddress dst) {
            return new DnsQueryUpstream(dst) {
                @Override
                protected byte[] answer(io.netty.handler.codec.dns.DefaultDnsQuery query, boolean tcp) throws Exception {
                    ByteBuf buf = Unpooled.buffer(128);
                    try {
                        DefaultDnsQuestion q = query.recordAt(DnsSection.QUESTION);
                        int flags = (query.isRecursionDesired() ? 0x0100 : 0) | ((query.z() & 0x07) << 4);
                        int edns = DoHMessageCodec.extractEdnsUdpPayloadSize(query);
                        boolean dnssecOk = DoHMessageCodec.extractEdnsDnssecOk(query);
                        DoHMessageCodec.encodeQuery(buf, query.id(), q.name(), q.type(), q.dnsClass(), flags, edns, dnssecOk);
                        return handleWire(ByteBufUtil.getBytes(buf), tcp);
                    } finally {
                        buf.release();
                    }
                }
            };
        }

        private void startUdpLoop() {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[2048];
                while (running.get()) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        udpSocket.receive(pkt);
                        byte[] req = Arrays.copyOf(pkt.getData(), pkt.getLength());
                        byte[] resp = handleWire(req, false);
                        udpSocket.send(new DatagramPacket(resp, resp.length, pkt.getSocketAddress()));
                    } catch (Exception ignored) {
                        if (!running.get()) break;
                    }
                }
            }, "fake-dns-udp");
            t.setDaemon(true);
            t.start();
        }

        private void startTcpLoop() {
            Thread t = new Thread(() -> {
                while (running.get()) {
                    try {
                        Socket s = tcpSocket.accept();
                        Thread w = new Thread(() -> handleTcpConn(s), "fake-dns-tcp-worker");
                        w.setDaemon(true);
                        w.start();
                    } catch (Exception ignored) {
                        if (!running.get()) break;
                    }
                }
            }, "fake-dns-tcp");
            t.setDaemon(true);
            t.start();
        }

        private void handleTcpConn(Socket s) {
            activeTcpSockets.add(s);
            try (Socket sock = s) {
                sock.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(sock.getInputStream());
                OutputStream out = sock.getOutputStream();
                while (running.get()) {
                    int len;
                    try {
                        len = in.readUnsignedShort();
                    } catch (IOException eof) {
                        break;
                    }
                    byte[] req = new byte[len];
                    in.readFully(req);
                    byte[] resp = handleWire(req, true);
                    if (fragmentTcpReplies.get()) {
                        // Send length prefix 1 byte at a time and body in tiny chunks to test half-packet framing!
                        out.write((resp.length >>> 8) & 0xff);
                        out.flush();
                        Thread.sleep(5);
                        out.write(resp.length & 0xff);
                        out.flush();
                        int off = 0;
                        while (off < resp.length) {
                            int chunk = Math.min(7, resp.length - off);
                            out.write(resp, off, chunk);
                            out.flush();
                            off += chunk;
                        }
                    } else {
                        out.write((resp.length >>> 8) & 0xff);
                        out.write(resp.length & 0xff);
                        out.write(resp);
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                activeTcpSockets.remove(s);
            }
        }

        byte[] handleWire(byte[] req, boolean tcp) throws Exception {
            if (tcp) {
                tcpQueries.incrementAndGet();
            } else {
                udpQueries.incrementAndGet();
            }
            ByteBuf in = Unpooled.wrappedBuffer(req);
            io.netty.handler.codec.dns.DefaultDnsQuery query;
            try {
                query = DoHMessageCodec.decodeQuery(in);
            } finally {
                in.release();
            }
            try {
                lastSawCd.set((query.z() & 0x01) != 0);
                lastSawDo.set(DoHMessageCodec.extractEdnsDnssecOk(query));
                DefaultDnsQuestion q = query.recordAt(DnsSection.QUESTION);
                String raw = q.name().toLowerCase(Locale.ROOT);
                String domain = raw.endsWith(".") ? raw.substring(0, raw.length() - 1) : raw;
                int qType = q.type().intValue();

                if (forceServfail.get()) {
                    return encodeError(query, DnsResponseCode.SERVFAIL, false);
                }
                if ("nxdomain.example.invalid".equals(domain)) {
                    return encodeError(query, DnsResponseCode.NXDOMAIN, false);
                }
                if ("nodata.example.invalid".equals(domain)) {
                    return encodeError(query, DnsResponseCode.NOERROR, false);
                }
                if ("large-tc.example.invalid".equals(domain) && qType == DnsRecordType.TXT.intValue()) {
                    if (!tcp && truncateUdpLargeTxt.get()) {
                        return encodeError(query, DnsResponseCode.NOERROR, true);
                    }
                    return encodeLargeTxt(query, q);
                }
                if (qType == DnsRecordType.A.intValue()) {
                    return encodeResponse(query, q, DnsRecordType.A, InetAddress.getByName(fixedIpv4).getAddress());
                }
                if (qType == DnsRecordType.AAAA.intValue()) {
                    return encodeResponse(query, q, DnsRecordType.AAAA, InetAddress.getByName("2001:db8::10").getAddress());
                }
                if (qType == DnsRecordType.TXT.intValue()) {
                    byte[] txt = "v=std-socks5".getBytes(StandardCharsets.US_ASCII);
                    byte[] rdata = new byte[1 + txt.length];
                    rdata[0] = (byte) txt.length;
                    System.arraycopy(txt, 0, rdata, 1, txt.length);
                    return encodeResponse(query, q, DnsRecordType.TXT, rdata);
                }
                if (qType == DnsRecordType.CNAME.intValue()) {
                    // Build a wire response with a COMPRESSED CNAME target pointing to offset 12 ("records.example.invalid")!
                    return encodeCompressedCname(query, q);
                }
                if (qType == DnsRecordType.MX.intValue()) {
                    ByteBuf rdata = Unpooled.buffer(32);
                    try {
                        rdata.writeShort(10);
                        writeUncompressedName(rdata, "mail.example.invalid");
                        return encodeResponse(query, q, DnsRecordType.MX, ByteBufUtil.getBytes(rdata));
                    } finally {
                        rdata.release();
                    }
                }
                if (qType == DnsRecordType.SRV.intValue()) {
                    ByteBuf rdata = Unpooled.buffer(32);
                    try {
                        rdata.writeShort(10).writeShort(20).writeShort(443);
                        writeUncompressedName(rdata, "svc.example.invalid");
                        return encodeResponse(query, q, DnsRecordType.SRV, ByteBufUtil.getBytes(rdata));
                    } finally {
                        rdata.release();
                    }
                }
                if (qType == 65) { // HTTPS RR
                    byte[] rdata = new byte[]{0, 1, 0}; // SvcPriority=1, TargetName=.
                    return encodeResponse(query, q, DnsRecordType.valueOf(65), rdata);
                }
                return encodeError(query, DnsResponseCode.NXDOMAIN, false);
            } finally {
                query.release();
            }
        }

        private static byte[] encodeError(io.netty.handler.codec.dns.DefaultDnsQuery query, DnsResponseCode code, boolean tc) {
            DefaultDnsResponse resp = new DefaultDnsResponse(query.id(), DnsOpCode.QUERY, code);
            resp.setRecursionDesired(query.isRecursionDesired());
            resp.setRecursionAvailable(true);
            resp.setTruncated(tc);
            resp.addRecord(DnsSection.QUESTION, query.recordAt(DnsSection.QUESTION));
            ByteBuf out = Unpooled.buffer(128);
            try {
                DoHMessageCodec.encodeResponse(out, resp);
                return ByteBufUtil.getBytes(out);
            } finally {
                out.release();
                resp.release();
            }
        }

        private static byte[] encodeResponse(io.netty.handler.codec.dns.DefaultDnsQuery query,
                                             DefaultDnsQuestion q, DnsRecordType type, byte[] rdata) {
            DefaultDnsResponse resp = new DefaultDnsResponse(query.id(), DnsOpCode.QUERY, DnsResponseCode.NOERROR);
            resp.setRecursionDesired(query.isRecursionDesired());
            resp.setRecursionAvailable(true);
            resp.addRecord(DnsSection.QUESTION, q);
            resp.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(q.name(), type, 60, Unpooled.wrappedBuffer(rdata)));
            ByteBuf out = Unpooled.buffer(256);
            try {
                DoHMessageCodec.encodeResponse(out, resp);
                return ByteBufUtil.getBytes(out);
            } finally {
                out.release();
                resp.release();
            }
        }

        private static byte[] encodeLargeTxt(io.netty.handler.codec.dns.DefaultDnsQuery query, DefaultDnsQuestion q) {
            DefaultDnsResponse resp = new DefaultDnsResponse(query.id(), DnsOpCode.QUERY, DnsResponseCode.NOERROR);
            resp.setRecursionDesired(query.isRecursionDesired());
            resp.setRecursionAvailable(true);
            resp.addRecord(DnsSection.QUESTION, q);
            ByteBuf rdata = Unpooled.buffer(650);
            for (int i = 0; i < 3; i++) {
                byte[] chunk = new byte[200];
                Arrays.fill(chunk, (byte) ('a' + i));
                rdata.writeByte(chunk.length).writeBytes(chunk);
            }
            resp.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(q.name(), DnsRecordType.TXT, 60, rdata));
            ByteBuf out = Unpooled.buffer(768);
            try {
                DoHMessageCodec.encodeResponse(out, resp);
                return ByteBufUtil.getBytes(out);
            } finally {
                out.release();
                resp.release();
            }
        }

        private static byte[] encodeCompressedCname(io.netty.handler.codec.dns.DefaultDnsQuery query, DefaultDnsQuestion q) {
            ByteBuf out = Unpooled.buffer(128);
            try {
                out.writeShort(query.id() & 0xffff);
                out.writeShort(0x8180); // QR=1, RD=1, RA=1, NOERROR
                out.writeShort(1).writeShort(1).writeShort(0).writeShort(0);
                writeUncompressedName(out, q.name());
                out.writeShort(DnsRecordType.CNAME.intValue()).writeShort(DnsRecord.CLASS_IN);
                // Answer: pointer to question name at offset 12, CNAME target = "cdn." + pointer to offset 12!
                out.writeShort(0xc00c);
                out.writeShort(DnsRecordType.CNAME.intValue()).writeShort(DnsRecord.CLASS_IN);
                out.writeInt(60);
                out.writeShort(6); // 1+3 ("cdn") + 2 (pointer 0xc00c)
                out.writeByte(3).writeBytes("cdn".getBytes(StandardCharsets.US_ASCII));
                out.writeShort(0xc00c);
                return ByteBufUtil.getBytes(out);
            } finally {
                out.release();
            }
        }

        private static void writeUncompressedName(ByteBuf out, String name) {
            String n = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
            for (String label : n.split("\\.")) {
                out.writeByte(label.length());
                out.writeBytes(label.getBytes(StandardCharsets.US_ASCII));
            }
            out.writeByte(0);
        }

        @Override
        public void close() {
            running.set(false);
            udpSocket.close();
            try { tcpSocket.close(); } catch (Exception ignored) {}
            for (Socket s : activeTcpSockets) {
                try { s.close(); } catch (Exception ignored) {}
            }
            activeTcpSockets.clear();
        }
    }

    /** Minimal standard SOCKS5 proxy that supports CONNECT (TCP) and rejects UDP_ASSOCIATE with COMMAND_NOT_SUPPORTED (0x07). */
    private static final class TcpOnlySocks5Server implements AutoCloseable {
        final ServerSocket server;
        final InetSocketAddress dnsForwardTarget;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicInteger udpRejectCount = new AtomicInteger();

        TcpOnlySocks5Server(int port, InetSocketAddress dnsForwardTarget) throws Exception {
            this.server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
            this.dnsForwardTarget = dnsForwardTarget;
            Thread t = new Thread(() -> {
                while (running.get()) {
                    try {
                        Socket s = server.accept();
                        Thread w = new Thread(() -> handleClient(s), "tcp-only-socks5");
                        w.setDaemon(true);
                        w.start();
                    } catch (Exception ignored) {
                        if (!running.get()) break;
                    }
                }
            }, "tcp-only-socks5-accept");
            t.setDaemon(true);
            t.start();
        }

        private void handleClient(Socket client) {
            try (Socket c = client) {
                c.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(c.getInputStream());
                OutputStream out = c.getOutputStream();
                int ver = in.readUnsignedByte();
                if (ver != 5) return;
                int nMethods = in.readUnsignedByte();
                byte[] methods = new byte[nMethods];
                in.readFully(methods);
                out.write(new byte[]{5, 0}); // NO_AUTH
                out.flush();

                int reqVer = in.readUnsignedByte();
                int cmd = in.readUnsignedByte();
                in.readUnsignedByte(); // rsv
                int atyp = in.readUnsignedByte();
                if (atyp == 1) {
                    byte[] ip = new byte[4];
                    in.readFully(ip);
                } else if (atyp == 3) {
                    int len = in.readUnsignedByte();
                    byte[] host = new byte[len];
                    in.readFully(host);
                } else if (atyp == 4) {
                    byte[] ip = new byte[16];
                    in.readFully(ip);
                }
                int dstPort = in.readUnsignedShort();

                if (cmd == 3) { // UDP_ASSOCIATE -> reject with COMMAND_NOT_SUPPORTED (0x07)
                    udpRejectCount.incrementAndGet();
                    out.write(new byte[]{5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                if (cmd != 1) {
                    out.write(new byte[]{5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                try (Socket remote = new Socket(dnsForwardTarget.getAddress(), dnsForwardTarget.getPort())) {
                    remote.setSoTimeout(5000);
                    out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                    out.flush();
                    Thread pump = new Thread(() -> copyStream(remote, c));
                    pump.setDaemon(true);
                    pump.start();
                    copyStream(c, remote);
                    pump.join(2000);
                }
            } catch (Exception ignored) {
            }
        }

        private static void copyStream(Socket from, Socket to) {
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                }
                to.shutdownOutput();
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            running.set(false);
            try { server.close(); } catch (Exception ignored) {}
        }
    }
}
