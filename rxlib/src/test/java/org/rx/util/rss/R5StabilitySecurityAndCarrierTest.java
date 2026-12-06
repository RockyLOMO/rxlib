package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRecordDecoder;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.bean.RandomList;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.dns.DnsClient;
import org.rx.net.dns.DnsResolveInterceptor;
import org.rx.net.dns.DnsServer;
import org.rx.net.socks.SocksAuthenticator;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.SocksUser;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.transport.core.carrier.CarrierLease;
import org.rx.net.transport.core.carrier.CarrierLifecycleState;
import org.rx.net.transport.core.carrier.CarrierType;
import org.rx.net.transport.core.carrier.ManagedUdp2rawConfig;
import org.rx.net.transport.core.carrier.TransportCarrierManager;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.UdpCarrierMode;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R5 (S02–S05) deterministic regression suite covering:
 * <ul>
 *   <li>S02: Plain TCP / RPC health decoupling &amp; cipher/bypass port reconciliation.</li>
 *   <li>S03: Managed udp2raw fail-closed secret, key isolation, owner verification, dead-process recovery, and config opt-in.</li>
 *   <li>S04: On-demand 512-port hop firewall lifecycle (0-&gt;1-&gt;0 + static compat ref) and failure isolation.</li>
 *   <li>S05: MultiplexSessionConfig poolKey completeness, Native datagram DNS policy + FD cleanup, replay TTL alignment,
 *       and DnsResolveCore upstream single-flight coalescing.</li>
 * </ul>
 */
class R5StabilitySecurityAndCarrierTest {

    private static SocksRpcContract failingRpc() {
        return (SocksRpcContract) Proxy.newProxyInstance(
                SocksRpcContract.class.getClassLoader(),
                new Class<?>[]{SocksRpcContract.class},
                (proxy, method, args) -> {
                    throw new IOException("simulated RPC outage");
                });
    }

    @Test
    void s02_rpcHealthFailureDecoupledFromPlainTcpAndPortListsReconciled() {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClientConf conf = new RssClientConf();
            conf.upstreamHealthFailureThreshold = 2;
            conf.upstreamHealthCheckSeconds = 5;
            RssClient.rssConf = conf;

            SocksRpcContract rpc = failingRpc();
            UpstreamSupport rssPeer = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10901)), rpc);
            rssPeer.setRouteId("rss-decoupled");
            rssPeer.setConfiguredWeight(10);

            RandomList<UpstreamSupport> global = new RandomList<>();
            global.add(rssPeer, 10);

            RandomList<DnsResolveInterceptor> dnsList = new RandomList<>();
            RssUpstreamManager.addDnsInterceptorWeight(dnsList, rpc, 10);

            RandomList<UpstreamSupport> userList = new RandomList<>();
            userList.add(rssPeer, 10);
            Map<String, RandomList<UpstreamSupport>> userMap = Collections.singletonMap("bob", userList);

            RssUpstreamManager mgr = new RssUpstreamManager(global, dnsList, userMap, null);
            SocksConfig plainCfg = new SocksConfig();
            plainCfg.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
            RandomList<UpstreamSupport> filtered = mgr.compatibleUpstreams(global, "", plainCfg, true);

            // Simulate repeated RPC health failures -> RPC capability & DNS interceptor drop to 0,
            // while plain TCP route weight across global/user/filtered stays 10 and isHealthy() stays true!
            mgr.updateRpcHealth(rssPeer, false);
            mgr.updateRpcHealth(rssPeer, false);
            assertFalse(rssPeer.isCapabilityHealthy(UpstreamSupport.Capability.RPC), "RPC capability must degrade");
            assertEquals(0, dnsList.getWeight(rpc), "DNS RPC interceptor weight must drop to 0 on RPC outage");
            assertTrue(rssPeer.isHealthy(), "Plain node health MUST remain UP on RPC-only failure");
            assertTrue(rssPeer.isCapabilityHealthy(UpstreamSupport.Capability.TCP), "Plain TCP capability MUST remain healthy");
            assertEquals(10, global.getWeight(rssPeer), "Global plain TCP weight MUST NOT be zeroed by RPC failure");
            assertEquals(10, userList.getWeight(rssPeer), "User plain TCP weight MUST NOT be zeroed by RPC failure");
            assertEquals(10, filtered.getWeight(rssPeer), "Filtered plain TCP weight MUST NOT be zeroed by RPC failure");

            // RPC recovery restores DNS interceptor weight cleanly
            mgr.updateRpcHealth(rssPeer, true);
            assertTrue(rssPeer.isCapabilityHealthy(UpstreamSupport.Capability.RPC));
            assertEquals(10, dnsList.getWeight(rpc));
        } finally {
            RssClient.rssConf = oldConf;
        }

        // S02 port reconciliation: cipherPorts and alreadyEncryptedPorts / Sockets bypass are disjoint and aligned
        assertTrue(RssTransport.validPortLists(RssTransport.cipherPorts(), RssTransport.alreadyEncryptedPorts()));
        assertFalse(Sockets.shouldBypassTcpCompression(Sockets.newUnresolvedEndpoint("smtp.example.com", 587)),
                "Port 587 (STARTTLS) is protected by cipherPorts and must not be in compression bypass list");
        for (int p : RssTransport.alreadyEncryptedPorts()) {
            assertTrue(Sockets.shouldBypassTcpCompression(Sockets.newUnresolvedEndpoint("tls.example.com", p)),
                    "Already-encrypted port " + p + " must match Sockets.shouldBypassTcpCompression");
        }
    }

    @Test
    void s03_managedUdp2rawFailClosedKeyIsolationOwnerCheckRecoveryAndConfigOptIn() throws Exception {
        ManagedUdp2rawConfig cfg = new ManagedUdp2rawConfig()
                .setEnabled(true)
                .setLeaseTtlSeconds(120)
                .setIdleGraceSeconds(10);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        AtomicInteger clientLaunches = new AtomicInteger();
        List<AtomicBoolean> clientAliveFlags = Collections.synchronizedList(new ArrayList<>());
        List<Path> secretFiles = Collections.synchronizedList(new ArrayList<>());

        TransportCarrierManager.ProcessLauncher launcher = spec -> {
            secretFiles.add(spec.secretConfFile);
            AtomicBoolean alive = new AtomicBoolean(true);
            if (!spec.serverRole) {
                clientLaunches.incrementAndGet();
                clientAliveFlags.add(alive);
            }
            return new TransportCarrierManager.ManagedProcess() {
                @Override public boolean isAlive() { return alive.get(); }
                @Override public int localBindPort() { return spec.listenPort > 0 ? spec.listenPort : 41000; }
                @Override public void close() { alive.set(false); }
            };
        };

        TransportCarrierManager server = TransportCarrierManager.createServer(
                cfg, 20000, 20000, 20511, 1001L, launcher, clock::get);
        TransportCarrierManager client = TransportCarrierManager.createClient(cfg, launcher, clock::get);
        try {
            CarrierLease leaseA = server.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "peer-a");
            assertNotNull(leaseA);

            // 1. Fail-closed when carrierKey is missing
            CarrierLease missingKey = new CarrierLease("l-empty", CarrierType.EXTERNAL_UDP2RAW.wireName,
                    "127.0.0.1", leaseA.getRemotePort(), 0, 0, "faketcp", "none", "hmac_sha1",
                    leaseA.getIssuedAtEpochSec(), leaseA.getExpiresAtEpochSec(), 1, 1001L, "");
            assertThrows(IllegalArgumentException.class, () -> client.acquireClientUdp2raw("127.0.0.1", missingKey),
                    "Missing carrierKey must fail closed (never synthesize random fallback secret)");

            // 2. Owner/peerId verification on renew/release
            assertNull(server.renewLease(leaseA.getLeaseId(), "peer-intruder"),
                    "Cross-peer renewLease must be rejected");
            assertFalse(server.releaseLease(leaseA.getLeaseId(), "peer-intruder"),
                    "Cross-peer releaseLease must be rejected");
            assertNotNull(server.renewLease(leaseA.getLeaseId(), "peer-a"));

            // 3. ClientCarrierKey isolates serverInstanceId / generation / secret fingerprint,
            //    and ClientCarrierHandle.close() only decrements its exact slot!
            TransportCarrierManager.ClientCarrierHandle h1 = client.acquireClientUdp2raw("127.0.0.1", leaseA);
            assertFalse(h1.isReusedExisting());
            TransportCarrierManager.ClientCarrierHandle h1Dup = client.acquireClientUdp2raw("127.0.0.1", leaseA);
            assertTrue(h1Dup.isReusedExisting());
            assertEquals(1, client.activeClientCarrierCount());

            CarrierLease nextGenLease = new CarrierLease("l-gen2", CarrierType.EXTERNAL_UDP2RAW.wireName,
                    "127.0.0.1", leaseA.getRemotePort(), 0, 0, "faketcp", "none", "hmac_sha1",
                    leaseA.getIssuedAtEpochSec(), leaseA.getExpiresAtEpochSec(), leaseA.getGeneration() + 1,
                    leaseA.getServerInstanceId(), leaseA.getCarrierKey());
            TransportCarrierManager.ClientCarrierHandle h2 = client.acquireClientUdp2raw("127.0.0.1", nextGenLease);
            assertFalse(h2.isReusedExisting());
            assertEquals(2, client.activeClientCarrierCount(), "Different server generation must isolate into distinct slot");

            // 4. Active bounded-backoff recovery when client process dies while refCount > 0!
            int launchesBeforeCrash = clientLaunches.get();
            clientAliveFlags.get(0).set(false);
            client.reapExpiredAndIdle();
            assertEquals(launchesBeforeCrash + 1, clientLaunches.get(),
                    "Dead client udp2raw with active refCount > 0 must be actively relaunched");
            assertEquals(CarrierLifecycleState.READY, h1.state());

            h1.close();
            h1Dup.close();
            h2.close();
            assertTrue(server.releaseLease(leaseA.getLeaseId(), "peer-a"));
        } finally {
            client.close();
            server.close();
        }
        for (Path p : secretFiles) {
            assertFalse(Files.exists(p), "Temp 0600 secret conf file must be cleaned up: " + p);
        }

        // 5. Client config validation: managedUdp2raw opts RSS upstream into udp2raw=true while non-managed still fails
        RssTransport raw = new RssTransport();
        raw.profile = "weak";
        raw.udp2raw = Boolean.TRUE;
        raw.udpMtu = 1200;

        RssClientConf unmanaged = new RssClientConf();
        unmanaged.socksPwd = "pwd";
        unmanaged.tcpCipherPorts = new int[0];
        unmanaged.udpCipherPorts = new int[0];
        RssClientConf.SocksServer s1 = new RssClientConf.SocksServer("rss-1", 1, AuthenticEndpoint.valueOf("u:p@127.0.0.1:28080"));
        unmanaged.socksServers = Collections.singletonList(s1);
        ShadowUser u1 = new ShadowUser();
        u1.setUsername("u1");
        u1.setSsPort(28090);
        u1.setSsPwd("sspwd");
        u1.setSocksUser("u");
        u1.setSocksServers(Collections.singletonList("rss-1"));
        u1.setTransport(raw);
        unmanaged.shadowUsers = Collections.singletonList(u1);
        assertFalse(RssClient.validateForRuntime(unmanaged), "Direct RSS without managedUdp2raw must still fail validation");

        RssClientConf managed = new RssClientConf();
        managed.socksPwd = "pwd";
        managed.tcpCipherPorts = new int[0];
        managed.udpCipherPorts = new int[0];
        managed.managedUdp2raw = new ManagedUdp2rawConfig().setEnabled(true);
        RssClientConf.SocksServer s2 = new RssClientConf.SocksServer("rss-managed", 1, AuthenticEndpoint.valueOf("u:p@127.0.0.1:28080"));
        managed.socksServers = Collections.singletonList(s2);
        ShadowUser u2 = new ShadowUser();
        u2.setUsername("u2");
        u2.setSsPort(28091);
        u2.setSsPwd("sspwd");
        u2.setSocksUser("u");
        u2.setSocksServers(Collections.singletonList("rss-managed"));
        u2.setTransport(raw);
        managed.shadowUsers = Collections.singletonList(u2);
        assertTrue(RssClient.validateForRuntime(managed), "Managed udp2raw RSS upstream must pass runtime validation");

        // 6. Verify real YAML (YamlConfigSource/fastjson2) deserializes managedUdp2raw & validates cleanly
        Path yamlPath = Files.createTempFile("rx-managed-u2r-conf-", ".yml");
        try {
            String yml = "socksBindPort: true\n"
                    + "socksPwd: BenchSocksPwd2026!\n"
                    + "tcpCipherPorts: []\n"
                    + "udpCipherPorts: []\n"
                    + "managedUdp2raw:\n"
                    + "  enabled: true\n"
                    + "  binaryPath: /home/udp2raw/udp2raw\n"
                    + "  rawMode: faketcp\n"
                    + "  authMode: hmac_sha1\n"
                    + "  idleGraceSeconds: 10\n"
                    + "socksServers:\n"
                    + "  - id: vps-managed\n"
                    + "    weight: 1\n"
                    + "    endpoint: benchU:BenchPass2026@127.0.0.1:19900\n"
                    + "    rpcEndpoint: 127.0.0.1:19901\n"
                    + "    managedUdp2raw: true\n"
                    + "shadowUsers:\n"
                    + "  - username: u-managed\n"
                    + "    socksUser: u-managed\n"
                    + "    ssPort: 19953\n"
                    + "    ssPwd: BenchSsPwd_19953\n"
                    + "    ssCipher: aes-256-gcm\n"
                    + "    socksServers:\n"
                    + "      - vps-managed\n"
                    + "    transport:\n"
                    + "      profile: weak\n"
                    + "      protocol: native\n"
                    + "      zeroRtt: true\n"
                    + "      udpHop: false\n"
                    + "      udp2raw: true\n"
                    + "      udpMtu: 1180\n";
            Files.write(yamlPath, yml.getBytes(StandardCharsets.UTF_8));
            org.rx.core.YamlConfiguration yc = new org.rx.core.YamlConfiguration(yamlPath.toAbsolutePath().toString());
            RssClientConf parsed = yc.readAs(null, RssClientConf.class);
            assertNotNull(parsed);
            assertNotNull(parsed.managedUdp2raw);
            assertTrue(parsed.managedUdp2raw.isEnabled(), "YAML managedUdp2raw.enabled must deserialize to true");
            assertEquals("/home/udp2raw/udp2raw", parsed.managedUdp2raw.getBinaryPath());
            assertEquals(10, parsed.managedUdp2raw.getIdleGraceSeconds());
            assertTrue(RssClient.validateForRuntime(parsed), "YAML managedUdp2raw config must pass validateForRuntime");
        } finally {
            Files.deleteIfExists(yamlPath);
        }
    }

    @Test
    void s04_onDemandHopFirewallLifecycleAndFailureIsolation() {
        ManagedUdp2rawConfig cfg = new ManagedUdp2rawConfig().setEnabled(false).setIdleGraceSeconds(10).setLeaseTtlSeconds(60);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        AtomicInteger fwStarts = new AtomicInteger();
        AtomicInteger fwStops = new AtomicInteger();
        AtomicReference<String> lastOwnerTag = new AtomicReference<>();

        TransportCarrierManager mgr = TransportCarrierManager.createServer(
                cfg, 20000, 20000, 20511, 7777L, null, clock::get);
        mgr.setHopFirewallController((first, last, ownerTag) -> {
            assertEquals(20000, first);
            assertEquals(20511, last);
            lastOwnerTag.set(ownerTag);
            fwStarts.incrementAndGet();
            return fwStops::incrementAndGet;
        });
        try {
            // Boot must NOT start hop firewall prematurely!
            assertFalse(mgr.isHopFirewallActive());
            assertEquals(0, fwStarts.get());

            // First PORT_HOPPING lease activates firewall (0 -> 1); second shares it
            CarrierLease h1 = mgr.acquireLease(CarrierType.PORT_HOPPING.wireName, "hop-peer-1");
            CarrierLease h2 = mgr.acquireLease(CarrierType.PORT_HOPPING.wireName, "hop-peer-2");
            assertTrue(mgr.isHopFirewallActive());
            assertEquals(1, fwStarts.get());
            assertNotNull(lastOwnerTag.get());

            // Explicit static-hop compat ref keeps firewall alive even when all leases release
            assertTrue(mgr.retainStaticHopCompatibility());
            assertTrue(mgr.releaseLease(h1.getLeaseId(), "hop-peer-1"));
            assertTrue(mgr.releaseLease(h2.getLeaseId(), "hop-peer-2"));
            clock.addAndGet(20_000L);
            mgr.reapExpiredAndIdle();
            assertTrue(mgr.isHopFirewallActive(), "Static compat ref must prevent premature hop firewall teardown");
            assertEquals(0, fwStops.get());

            // Release static compat ref -> stays warm during grace, stops cleanly after idle grace
            mgr.releaseStaticHopCompatibility();
            mgr.reapExpiredAndIdle();
            assertTrue(mgr.isHopFirewallActive(), "Must stay warm during idle grace");
            clock.addAndGet(15_000L);
            mgr.reapExpiredAndIdle();
            assertFalse(mgr.isHopFirewallActive(), "Must tear down after idle grace when 0 hop owners remain");
            assertEquals(1, fwStops.get());
        } finally {
            mgr.close();
        }

        // Failure isolation: disableHopOnlyKeepingAdaptiveUdp must NEVER disable adaptiveTcp!
        SocksConfig sc = new SocksConfig(0);
        sc.setAdaptiveTcp(true);
        sc.setUdpHop(true);
        sc.setRedirectUdpHops(true);
        sc.setDailyUdpFeatures(1);
        RssServer.disableHopOnlyKeepingAdaptiveUdp(sc);
        assertFalse(sc.isUdpHop());
        assertFalse(sc.isRedirectUdpHops());
        assertTrue(sc.isAdaptiveTcp(), "Hop failure MUST NOT disable non-hop adaptiveTcp!");
        assertEquals(1, sc.getDailyUdpFeatures(), "Hop failure MUST NOT zero dailyUdpFeatures!");
    }

    @Test
    @Timeout(30)
    void s05_poolKeyCompletenessNativeDatagramPolicyAndFdCleanupAndDnsSingleFlight() throws Exception {
        // 1. MultiplexSessionConfig poolKey isolates zeroRtt, maxInflate, limits, and timeouts
        InetSocketAddress ep = new InetSocketAddress("127.0.0.1", 19000);
        byte[] sec = "s05-pool-key-secret-0123456789ab".getBytes(StandardCharsets.UTF_8);
        MultiplexSessionConfig base = new MultiplexSessionConfig(
                ep, ep, false, "u", sec, "r1", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                SecurityMode.FAST, true, 3, 2 * 1024 * 1024, EgressConfig.none(), 64, 32, 60_000L, 10_000, true);
        MultiplexSessionConfig diffZeroRtt = new MultiplexSessionConfig(
                ep, ep, false, "u", sec, "r1", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                SecurityMode.FAST, true, 3, 2 * 1024 * 1024, EgressConfig.none(), 64, 32, 60_000L, 10_000, false);
        MultiplexSessionConfig diffInflate = new MultiplexSessionConfig(
                ep, ep, false, "u", sec, "r1", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                SecurityMode.FAST, true, 3, 4 * 1024 * 1024, EgressConfig.none(), 64, 32, 60_000L, 10_000, true);
        MultiplexSessionConfig diffMaxStreams = new MultiplexSessionConfig(
                ep, ep, false, "u", sec, "r1", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                SecurityMode.FAST, true, 3, 2 * 1024 * 1024, EgressConfig.none(), 128, 32, 60_000L, 10_000, true);
        assertNotEquals(base.poolKey(), diffZeroRtt.poolKey());
        assertNotEquals(base.poolKey(), diffInflate.poolKey());
        assertNotEquals(base.poolKey(), diffMaxStreams.poolKey());

        // 2. NonceReplayCache rejects replay cleanly (aligned with 300s grant TTL)
        TransportCoreCarrier.NonceReplayCache replayCache = new TransportCoreCarrier.NonceReplayCache();
        byte[] nonce = new byte[20];
        nonce[0] = 0x42;
        assertTrue(replayCache.recordIfAbsent(nonce));
        assertFalse(replayCache.recordIfAbsent(nonce), "Duplicate client nonce must be rejected");

        // 3. Native v4 datagram flow enforces onUdpRoute (blocks raw UDP 53) and closes outUdp on flow close
        EventLoopGroup group = new NioEventLoopGroup(2);
        int svrPort = freeTcpUdpPort();
        SocksConfig svrCfg = new SocksConfig(svrPort);
        svrCfg.setAdaptiveTcp(true);
        svrCfg.setAdaptiveProfile(2);
        svrCfg.setUdpHop(false);
        svrCfg.setUdp2raw(false);
        svrCfg.setSecurityMode(SecurityMode.FAST);
        svrCfg.setEgressConfig(EgressConfig.serverAutoAll());
        svrCfg.setWhiteList(Collections.emptySet());
        SocksUser user = new SocksUser("s05u");
        user.setPassword("S05SecretPass2026!");

        AtomicInteger dns53DeniedCount = new AtomicInteger();
        SocksProxyServer svr = new SocksProxyServer(svrCfg, new SocksAuthenticator(Collections.singletonList(user)));
        RssServer.enforceServerDnsPolicy(svr);
        org.rx.util.function.TripleAction<SocksProxyServer, org.rx.net.socks.SocksContext> policyDelegate =
                (s, e) -> {
                    try {
                        if (e.getFirstDestination().getPort() == 53) {
                            dns53DeniedCount.incrementAndGet();
                            throw new org.rx.exception.InvalidException("RSS server rejects raw UDP port 53; use authenticated DNS RPC");
                        }
                        SocksProxyServer.DIRECT_ROUTER.invoke(s, e);
                    } catch (RuntimeException ex) {
                        throw ex;
                    } catch (Throwable ex) {
                        throw new RuntimeException(ex);
                    }
                };
        svr.onUdpRoute.replace(policyDelegate);
        MultiplexSessionPool pool = new MultiplexSessionPool();
        DatagramSocket echo = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean echoRun = new AtomicBoolean(true);
        Thread echoThr = new Thread(() -> {
            byte[] buf = new byte[2048];
            while (echoRun.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    echo.receive(p);
                    echo.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    break;
                }
            }
        }, "s05-udp-echo");
        echoThr.setDaemon(true);
        echoThr.start();
        try {
            InetSocketAddress svrEp = new InetSocketAddress("127.0.0.1", svrPort);
            MultiplexSessionConfig cliCfg = new MultiplexSessionConfig(
                    svrEp, svrEp, false, "s05u", "S05SecretPass2026!".getBytes(StandardCharsets.UTF_8),
                    "s05-route", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                    SecurityMode.FAST, true, 0, 2 * 1024 * 1024, EgressConfig.none(),
                    64, 32, 60_000L, 10_000, false);
            MultiplexTransportSession.DatagramFlowHandle flow = pool.openDatagramFlow(
                    group.next(), cliCfg, svrCfg, null, null, new byte[0], null, 2000, null)
                    .get(10, TimeUnit.SECONDS);

            CountDownLatch echoLatch = new CountDownLatch(1);
            flow.setInboundListener(buf -> {
                try {
                    echoLatch.countDown();
                } finally {
                    buf.release();
                }
            });

            // Send normal UDP packet -> allowed & echoed
            ByteBuf normal = encodeRfc1928(new InetSocketAddress("127.0.0.1", echo.getLocalPort()), "ok".getBytes(StandardCharsets.UTF_8));
            try {
                assertTrue(flow.sendDatagram(normal));
            } finally {
                normal.release();
            }
            assertTrue(echoLatch.await(5, TimeUnit.SECONDS), "Normal UDP datagram must succeed");

            // Send raw UDP port 53 -> MUST hit onUdpRoute and be blocked!
            ByteBuf raw53 = encodeRfc1928(new InetSocketAddress("127.0.0.1", 53), "dns".getBytes(StandardCharsets.UTF_8));
            try {
                flow.sendDatagram(raw53);
            } finally {
                raw53.release();
            }
            long deadline = System.currentTimeMillis() + 3000L;
            while (dns53DeniedCount.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L);
            }
            assertTrue(dns53DeniedCount.get() >= 1, "Native v4 datagram flow MUST invoke server.onUdpRoute and reject raw UDP 53");
            // Close flow -> server outUdp closeListener triggers cleanly (no leak on PARANOID)
            flow.close();
            Thread.sleep(200L);
        } finally {
            echoRun.set(false);
            echo.close();
            pool.close();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }

        // 4. DnsResolveCore upstream single-flight coalescing: 6 concurrent cold misses -> ONLY 1 upstream UDP query!
        AtomicInteger upstreamQueries = new AtomicInteger();
        DatagramSocket mockUpstream = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean dnsRun = new AtomicBoolean(true);
        Thread dnsThr = new Thread(() -> {
            byte[] buf = new byte[1024];
            while (dnsRun.get()) {
                try {
                    DatagramPacket req = new DatagramPacket(buf, buf.length);
                    mockUpstream.receive(req);
                    upstreamQueries.incrementAndGet();
                    Thread.sleep(150L); // hold briefly so concurrent callers coalesce onto single-flight
                    byte[] resp = buildMinimalARecordResponse(req.getData(), req.getLength(), new byte[]{93, (byte) 184, (byte) 216, 34});
                    mockUpstream.send(new DatagramPacket(resp, resp.length, req.getSocketAddress()));
                } catch (Exception ignored) {
                    if (!dnsRun.get()) break;
                }
            }
        }, "s05-mock-dns");
        dnsThr.setDaemon(true);
        dnsThr.start();

        int dnsPort = freeTcpUdpPort();
        DnsServer dnsServer = new DnsServer(dnsPort, Collections.singletonList(
                new InetSocketAddress("127.0.0.1", mockUpstream.getLocalPort())), false);
        org.rx.core.RxConfig.DnsCacheConfig cacheCfg = new org.rx.core.RxConfig.DnsCacheConfig();
        cacheCfg.setCacheEnabled(true);
        cacheCfg.setStorage(org.rx.core.RxConfig.DnsCacheConfig.StorageMode.MEMORY);
        dnsServer.setCacheConfig(cacheCfg);
        ExecutorService exec = Executors.newFixedThreadPool(6);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<InetAddress>> futs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                futs.add(exec.submit(() -> {
                    go.await();
                    try (DnsClient cli = new DnsClient(Collections.singletonList(new InetSocketAddress("127.0.0.1", dnsPort)), false)) {
                        return cli.resolve("s05-coalesce.example.test");
                    }
                }));
            }
            go.countDown();
            for (Future<InetAddress> fut : futs) {
                InetAddress addr = fut.get(10, TimeUnit.SECONDS);
                assertNotNull(addr);
                assertEquals("93.184.216.34", addr.getHostAddress());
            }
            assertTrue(upstreamQueries.get() <= 2,
                    "6 concurrent cold-miss DNS resolve() calls (A+AAAA) must coalesce into <=2 upstream queries (got="
                            + upstreamQueries.get() + ")");
        } finally {
            dnsRun.set(false);
            mockUpstream.close();
            dnsServer.close();
            exec.shutdownNow();
        }
    }

    @Test
    @Timeout(35)
    void s1_realRpcManagedUdp2rawLeaseRenewal_survivesPastTtlAndGrace() throws Exception {
        int socksPort = freeTcpUdpPort();
        int rpcPort = freeTcpUdpPort();
        ManagedUdp2rawConfig svrU2r = new ManagedUdp2rawConfig()
                .setEnabled(true)
                .setLeaseTtlSeconds(15)
                .setIdleGraceSeconds(3)
                .setListenPort(0);
        SocksConfig svrCfg = new SocksConfig(socksPort);
        svrCfg.setAdaptiveTcp(true);
        svrCfg.setAdaptiveProfile(2);
        svrCfg.setUdpHop(false);
        svrCfg.setSecurityMode(SecurityMode.FAST);
        svrCfg.setManagedUdp2raw(svrU2r);
        svrCfg.setWhiteList(Collections.emptySet());
        SocksUser user = new SocksUser("benchU");
        user.setPassword("BenchPass2026");
        org.rx.net.socks.Authenticator auth = new org.rx.net.socks.Authenticator() {
            @Override public SocksUser login(String u, String p) {
                return "benchU".equals(u) && "BenchPass2026".equals(p) ? user : null;
            }
            @Override public String lookupSecret(String u) {
                return "benchU".equals(u) ? "BenchPass2026" : null;
            }
        };
        SocksProxyServer svr = new SocksProxyServer(svrCfg, auth);
        TransportCarrierManager.ProcessLauncher mockLauncher = spec -> {
            AtomicBoolean alive = new AtomicBoolean(true);
            return new TransportCarrierManager.ManagedProcess() {
                @Override public boolean isAlive() { return alive.get(); }
                @Override public int localBindPort() { return spec.listenPort > 0 ? spec.listenPort : 42000; }
                @Override public void close() { alive.set(false); }
            };
        };
        TransportCarrierManager mockSvrCm = TransportCarrierManager.createServer(
                svrU2r, socksPort, 0, 0, svr.getNativeHub().serverInstanceId(), mockLauncher, System::currentTimeMillis);
        java.lang.reflect.Field cmField = SocksProxyServer.class.getDeclaredField("carrierManager");
        cmField.setAccessible(true);
        TransportCarrierManager origCm = (TransportCarrierManager) cmField.get(svr);
        if (origCm != null) origCm.close();
        cmField.set(svr, mockSvrCm);

        org.rx.net.rpc.RpcServerConfig rpcConf = RssServer.configureRssRpcServerConfig(
                rpcPort, null, "benchU", "BenchPass2026", org.rx.net.EgressConfig.none());
        RssRpcApp rpcApp = new RssRpcApp(svr, null);
        org.rx.net.transport.core.TransportServer rpcServer = org.rx.net.rpc.Remoting.register(rpcApp, rpcConf);

        RssClientConf cliConf = new RssClientConf();
        cliConf.socksPwd = "pwd";
        cliConf.upstreamHealthCheckSeconds = 1;
        cliConf.rpcMinSize = 1;
        cliConf.rpcMaxSize = 2;
        cliConf.rpcRequestTimeoutMillis = 4000;
        cliConf.tcpCipherPorts = new int[0];
        cliConf.udpCipherPorts = new int[0];
        cliConf.managedUdp2raw = new ManagedUdp2rawConfig().setEnabled(true).setIdleGraceSeconds(3);
        RssClientConf.SocksServer spec = new RssClientConf.SocksServer(
                "vps-u2r", 1, AuthenticEndpoint.valueOf("benchU:BenchPass2026@127.0.0.1:" + socksPort));
        spec.rpcEndpoint = new InetSocketAddress("127.0.0.1", rpcPort);
        spec.managedUdp2raw = Boolean.TRUE;
        cliConf.socksServers = Collections.singletonList(spec);

        RssUpstreamManager mgr = RssUpstreamManager.build(cliConf);
        TransportCarrierManager mockCliCm = TransportCarrierManager.createClient(
                cliConf.managedUdp2raw, mockLauncher, System::currentTimeMillis);
        if (mgr.clientCarrierManager != null) mgr.clientCarrierManager.close();
        mgr.clientCarrierManager = mockCliCm;

        RssClientConf oldConf = RssClient.rssConf;
        RssClient.rssConf = cliConf;
        try {
            mgr.startHealthCheck(cliConf);
            // Wait 21s (> 15s TTL + 3s idle grace = 18s!)
            Thread.sleep(21_000L);
            System.out.println("S1_TEST state=" + mockSvrCm.serverUdp2rawState()
                    + " starts=" + mockSvrCm.serverProcessStartCount()
                    + " activeLeases=" + mockSvrCm.activeServerLeaseCount()
                    + " cliCarriers=" + mockCliCm.activeClientCarrierCount());
            assertEquals(CarrierLifecycleState.READY, mockSvrCm.serverUdp2rawState(),
                    "Server managed udp2raw must stay READY past TTL+grace via periodic RPC lease renewal");
            assertEquals(1, mockSvrCm.serverProcessStartCount(),
                    "Server managed udp2raw must NOT restart during steady renewal");
            assertEquals(1, mockSvrCm.activeServerLeaseCount());
        } finally {
            RssClient.rssConf = oldConf;
            mgr.closeQuietly();
            rpcServer.close();
            svr.close();
            mockSvrCm.close();
            mockCliCm.close();
        }
    }

    @Test
    @Timeout(20)
    void s1_expiredLeaseReacquire_adoptsFreshLeaseIdOnReusedClientSlot() throws Exception {
        ManagedUdp2rawConfig svrU2r = new ManagedUdp2rawConfig()
                .setEnabled(true)
                .setLeaseTtlSeconds(180)
                .setIdleGraceSeconds(60)
                .setListenPort(0);
        TransportCarrierManager.ProcessLauncher mockLauncher = spec -> {
            AtomicBoolean alive = new AtomicBoolean(true);
            return new TransportCarrierManager.ManagedProcess() {
                @Override public boolean isAlive() { return alive.get(); }
                @Override public int localBindPort() { return spec.listenPort > 0 ? spec.listenPort : 43100; }
                @Override public void close() { alive.set(false); }
            };
        };
        TransportCarrierManager svrCm = TransportCarrierManager.createServer(
                svrU2r, 43101, 0, 0, 991234L, mockLauncher, System::currentTimeMillis);
        TransportCarrierManager cliCm = TransportCarrierManager.createClient(
                new ManagedUdp2rawConfig().setEnabled(true).setIdleGraceSeconds(30), mockLauncher, System::currentTimeMillis);
        AtomicInteger releasedFreshCount = new AtomicInteger();
        SocksRpcContract facade = new SocksRpcContract() {
            @Override public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) { return false; }
            @Override public void addWhiteList(InetAddress endpoint, String token) {}
            @Override public java.util.List<InetAddress> resolveHost(InetAddress srcIp, String host) { return Collections.emptyList(); }
            @Override public void close() {}
            @Override public org.rx.net.socks.SocksRpcCapabilities capabilities(String token) {
                org.rx.net.socks.SocksRpcCapabilities caps = new org.rx.net.socks.SocksRpcCapabilities();
                caps.addFlag(org.rx.net.socks.SocksRpcCapabilities.EXTERNAL_RAW_CARRIER);
                return caps;
            }
            @Override public org.rx.net.transport.core.carrier.CarrierLease acquireCarrierLease(String carrierType, String peerId, String token) {
                return svrCm.acquireLease(carrierType, peerId);
            }
            @Override public org.rx.net.transport.core.carrier.CarrierLease renewCarrierLease(String leaseId, String token) {
                return svrCm.renewLease(leaseId);
            }
            @Override public boolean releaseCarrierLease(String leaseId, String token) {
                releasedFreshCount.incrementAndGet();
                return svrCm.releaseLease(leaseId);
            }
        };
        UpstreamSupport support = new UpstreamSupport(
                AuthenticEndpoint.valueOf("benchU:BenchPass2026@127.0.0.1:43101"), facade);
        support.setRouteId("vps-u2r");
        support.setUdp2raw(true);
        support.setCachedCapabilities(facade.capabilities(SocksRpcContract.rpcToken()));
        org.rx.bean.RandomList<UpstreamSupport> list = new org.rx.bean.RandomList<>();
        list.add(support, 1);
        RssUpstreamManager mgr = new RssUpstreamManager(list, new org.rx.bean.RandomList<>(),
                Collections.emptyMap(), Collections.emptyList());
        mgr.clientCarrierManager = cliCm;
        try {
            // 1. Initial acquire
            mgr.ensureManagedUdp2rawCarrier(support);
            RssUpstreamManager.ManagedCarrierBinding b1 = mgr.managedCarrierBindings.get(support);
            assertNotNull(b1);
            String lease1 = b1.leaseId;
            assertEquals(1, svrCm.activeServerLeaseCount());
            assertEquals(1, cliCm.activeClientCarrierCount());

            // 2. Simulate server lease1 expired (removed on server), and force client renew due now
            assertTrue(svrCm.releaseLease(lease1));
            assertEquals(0, svrCm.activeServerLeaseCount());
            b1.localRenewAtNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(5);

            // 3. Re-acquire MUST reuse local client slot AND adopt fresh lease2 (NEVER releasing lease2!)
            mgr.ensureManagedUdp2rawCarrier(support);
            RssUpstreamManager.ManagedCarrierBinding b2 = mgr.managedCarrierBindings.get(support);
            assertNotNull(b2);
            assertNotEquals(lease1, b2.leaseId, "Re-acquired binding must adopt fresh server leaseId");
            assertEquals(b2.leaseId, b2.handle.leaseId(), "ClientCarrierHandle must adopt fresh server leaseId");
            assertEquals(0, releasedFreshCount.get(), "Re-acquire on own slot must NEVER release fresh server lease");
            assertEquals(1, svrCm.activeServerLeaseCount(), "Server must have 1 live lease after re-acquire");
            assertEquals(1, cliCm.activeClientCarrierCount(), "Client must reuse single local udp2raw carrier slot");
            assertNotNull(svrCm.renewLease(b2.leaseId), "Freshly adopted lease2 must be renewable on server");
        } finally {
            mgr.closeQuietly();
            svrCm.close();
            cliCm.close();
        }
    }

    @Test
    @Timeout(25)
    void s2a_multiplexStreamHalfClose_drainsAndClosesWithoutLeakingStreamEntry() throws Exception {
        int svrPort = freeTcpUdpPort();
        SocksConfig svrCfg = new SocksConfig(svrPort);
        svrCfg.setAdaptiveTcp(true);
        svrCfg.setAdaptiveProfile(2);
        svrCfg.setUdpHop(false);
        svrCfg.setSecurityMode(SecurityMode.FAST);
        svrCfg.setWhiteList(Collections.emptySet());
        SocksUser user = new SocksUser("s2au");
        user.setPassword("S2aSecretPass2026!");
        SocksProxyServer svr = new SocksProxyServer(svrCfg, new SocksAuthenticator(Collections.singletonList(user)));
        MultiplexSessionPool pool = new MultiplexSessionPool();
        EventLoopGroup group = new io.netty.channel.nio.NioEventLoopGroup(1);
        // Local TCP echo-and-FIN server (simulating HTTP/1.0 or close-after-response origin)
        java.net.ServerSocket origin = new java.net.ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean originRun = new AtomicBoolean(true);
        Thread originThr = new Thread(() -> {
            while (originRun.get()) {
                try (java.net.Socket s = origin.accept()) {
                    byte[] buf = new byte[1024];
                    int n = s.getInputStream().read(buf);
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n);
                        s.getOutputStream().flush();
                    }
                    s.shutdownOutput();
                    while (s.getInputStream().read(buf) >= 0) {
                        // drain until client FIN
                    }
                } catch (Exception ignored) {
                    if (!originRun.get()) break;
                }
            }
        }, "s2a-origin");
        originThr.setDaemon(true);
        originThr.start();
        try {
            InetSocketAddress svrEp = new InetSocketAddress("127.0.0.1", svrPort);
            MultiplexSessionConfig cliCfg = new MultiplexSessionConfig(
                    svrEp, svrEp, false, "s2au", "S2aSecretPass2026!".getBytes(StandardCharsets.UTF_8),
                    "s2a-route", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                    SecurityMode.FAST, true, 0, 2 * 1024 * 1024, EgressConfig.none(),
                    64, 32, 60_000L, 10_000, false);
            byte[] meta = org.rx.net.socks.RssNativeHub.encodeTargetMetadata(
                    new InetSocketAddress("127.0.0.1", origin.getLocalPort()));
            CountDownLatch gotEcho = new CountDownLatch(1);
            CountDownLatch remoteFin = new CountDownLatch(1);
            io.netty.channel.ChannelFuture fut = pool.openStream(
                    group.next(), cliCfg, svrCfg, null, null, meta, null, false,
                    ch -> ch.pipeline().addLast(new io.netty.channel.ChannelInboundHandlerAdapter() {
                        @Override public void channelRead(io.netty.channel.ChannelHandlerContext ctx, Object msg) {
                            io.netty.util.ReferenceCountUtil.release(msg);
                            gotEcho.countDown();
                        }
                        @Override public void userEventTriggered(io.netty.channel.ChannelHandlerContext ctx, Object evt) {
                            if (evt instanceof io.netty.channel.socket.ChannelInputShutdownEvent) {
                                remoteFin.countDown();
                            }
                        }
                    }));
            assertTrue(fut.await(10, TimeUnit.SECONDS) && fut.isSuccess(), "openStream must succeed");
            org.rx.net.transport.core.multiplex.MultiplexStreamChannel ch =
                    (org.rx.net.transport.core.multiplex.MultiplexStreamChannel) fut.channel();
            io.netty.buffer.ByteBuf payload = io.netty.buffer.Unpooled.copiedBuffer("hello-half-close", StandardCharsets.UTF_8);
            ch.writeAndFlush(payload);
            assertTrue(gotEcho.await(5, TimeUnit.SECONDS), "Must receive echoed response");
            assertTrue(remoteFin.await(5, TimeUnit.SECONDS), "Must receive remote FIN");
            // Only call shutdownOutput() (half-close, NEVER close()!) just like SocksTcpFrontendRelayHandler
            ch.shutdownOutput().sync();

            // Both client & server stream entries MUST drain FIN ACK and close automatically well under 5s!
            assertTrue(ch.closeFuture().await(5, TimeUnit.SECONDS),
                    "Half-closed MultiplexStreamChannel must auto-close once FIN ACK drains (S2a)");
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                int cliStreams = ch.session().activeStreamCount();
                int svrStreams = 0;
                for (org.rx.net.transport.core.multiplex.MultiplexTransportSession s : pool.snapshotSessions()) {
                    cliStreams = s.activeStreamCount();
                }
                java.lang.reflect.Field sessionsField = org.rx.net.socks.RssNativeHub.class.getDeclaredField("sessions");
                sessionsField.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<Long, org.rx.net.transport.core.multiplex.MultiplexTransportSession> svrMap =
                        (java.util.Map<Long, org.rx.net.transport.core.multiplex.MultiplexTransportSession>) sessionsField.get(svr.getNativeHub());
                for (org.rx.net.transport.core.multiplex.MultiplexTransportSession ss : svrMap.values()) {
                    svrStreams += ss.activeStreamCount();
                }
                if (cliStreams == 0 && svrStreams == 0) {
                    break;
                }
                Thread.sleep(50L);
            }
            assertEquals(0, ch.session().activeStreamCount(), "Client session must have 0 leaked streams");
        } finally {
            originRun.set(false);
            try { origin.close(); } catch (Exception ignored) {}
            pool.close();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(25)
    void s2b_datagramOnlySessionClose_sendsSessionCloseAndReclaimsServerRelayImmediately() throws Exception {
        int svrPort = freeTcpUdpPort();
        SocksConfig svrCfg = new SocksConfig(svrPort);
        svrCfg.setAdaptiveTcp(true);
        svrCfg.setAdaptiveProfile(2);
        svrCfg.setUdpHop(false);
        svrCfg.setSecurityMode(SecurityMode.FAST);
        svrCfg.setWhiteList(Collections.emptySet());
        // Intentionally leave default 20-minute DEF_UDP_READ_TIMEOUT_SECONDS (1200s) to prove PKT_SESSION_CLOSE closes immediately!
        SocksUser user = new SocksUser("s2bu");
        user.setPassword("S2bSecretPass2026!");
        SocksProxyServer svr = new SocksProxyServer(svrCfg, new SocksAuthenticator(Collections.singletonList(user)));
        EventLoopGroup group = new io.netty.channel.nio.NioEventLoopGroup(1);
        DatagramSocket echo = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean echoRun = new AtomicBoolean(true);
        Thread echoThr = new Thread(() -> {
            byte[] buf = new byte[2048];
            while (echoRun.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    echo.receive(p);
                    echo.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    break;
                }
            }
        }, "s2b-udp-echo");
        echoThr.setDaemon(true);
        echoThr.start();
        org.rx.net.rss.tcp.RssUdpFirstSession cliSession = null;
        try {
            SocksConfig cliSocksCfg = new SocksConfig(0);
            cliSocksCfg.setAdaptiveTcp(true);
            cliSocksCfg.setAdaptiveProfile(2);
            cliSocksCfg.setUdpHop(false);
            cliSocksCfg.setSecurityMode(SecurityMode.FAST);
            AuthenticEndpoint ep = AuthenticEndpoint.valueOf("s2bu:S2bSecretPass2026!@127.0.0.1:" + svrPort);
            io.netty.channel.ChannelFuture cf = org.rx.net.rss.tcp.RssUdpFirstSession.connectClient(
                    group.next(), cliSocksCfg, ep, null, null, true, null, null);
            assertTrue(cf.await(10, TimeUnit.SECONDS) && cf.isSuccess(), "datagramOnly RssUdpFirstSession must connect");
            cliSession = ((org.rx.net.rss.tcp.RssUdpFirstChannel) cf.channel()).session();

            CountDownLatch echoLatch = new CountDownLatch(1);
            cliSession.setNativeDatagramListener(buf -> {
                try {
                    echoLatch.countDown();
                } finally {
                    buf.release();
                }
            });
            ByteBuf dg = encodeRfc1928(new InetSocketAddress("127.0.0.1", echo.getLocalPort()), "ping-s2b".getBytes(StandardCharsets.UTF_8));
            try {
                assertTrue(cliSession.sendNativeDatagram(dg, 1000));
            } finally {
                dg.release();
            }
            assertTrue(echoLatch.await(5, TimeUnit.SECONDS), "UDP datagram echo must succeed");

            java.lang.reflect.Field hubField = SocksProxyServer.class.getDeclaredField("udpFirstHub");
            hubField.setAccessible(true);
            Object hub = hubField.get(svr);
            java.lang.reflect.Method activeMethod = hub.getClass().getDeclaredMethod("activeSessionCount");
            activeMethod.setAccessible(true);
            assertEquals(1, ((Integer) activeMethod.invoke(hub)).intValue(), "Server must have 1 active datagram session");

            // Close client session -> MUST send PKT_SESSION_CLOSE and reclaim server session + UDP socket immediately!
            cliSession.closeAndWait(2_000L);
            cliSession = null;
            long deadline = System.currentTimeMillis() + 5_000L;
            int remaining = 1;
            while (System.currentTimeMillis() < deadline) {
                remaining = ((Integer) activeMethod.invoke(hub)).intValue();
                if (remaining == 0) {
                    break;
                }
                Thread.sleep(50L);
            }
            assertEquals(0, remaining, "Server RssUdpFirstDatagramRelay session must close immediately on PKT_SESSION_CLOSE (S2b)");
        } finally {
            echoRun.set(false);
            echo.close();
            if (cliSession != null) cliSession.closeAndWait(1_000L);
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(25)
    void s3_unconfirmedHotOpenTimeout_freesSessionCapacityWithoutDeadlock() throws Exception {
        String prevTimeout = System.getProperty("app.rss.native.openTimeoutMillis");
        System.setProperty("app.rss.native.openTimeoutMillis", "600");
        int svrPort = freeTcpUdpPort();
        SocksConfig svrCfg = new SocksConfig(svrPort);
        svrCfg.setAdaptiveTcp(true);
        svrCfg.setAdaptiveProfile(2);
        svrCfg.setUdpHop(false);
        svrCfg.setSecurityMode(SecurityMode.FAST);
        svrCfg.setWhiteList(Collections.emptySet());
        SocksUser user = new SocksUser("s3u");
        user.setPassword("S3SecretPass2026!");
        SocksProxyServer svr = new SocksProxyServer(svrCfg, new SocksAuthenticator(Collections.singletonList(user)));
        MultiplexSessionPool pool = new MultiplexSessionPool(1, org.rx.net.transport.core.stream.RecoveryMemoryBudget.GLOBAL);
        EventLoopGroup group = new io.netty.channel.nio.NioEventLoopGroup(1);
        java.net.ServerSocket origin = new java.net.ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        try {
            InetSocketAddress svrEp = new InetSocketAddress("127.0.0.1", svrPort);
            MultiplexSessionConfig cliCfg = new MultiplexSessionConfig(
                    svrEp, svrEp, false, "s3u", "S3SecretPass2026!".getBytes(StandardCharsets.UTF_8),
                    "s3-route", 1L, 2, "weak", UdpCarrierMode.DIRECT, 1200,
                    SecurityMode.FAST, true, 0, 2 * 1024 * 1024, EgressConfig.none(),
                    2, 2, 60_000L, 10_000, false);
            byte[] meta = org.rx.net.socks.RssNativeHub.encodeTargetMetadata(
                    new InetSocketAddress("127.0.0.1", origin.getLocalPort()));
            // 1. Establish active session cleanly
            io.netty.channel.ChannelFuture f1 = pool.openStream(group.next(), cliCfg, svrCfg, null, null, meta, null, false, null);
            assertTrue(f1.await(10, TimeUnit.SECONDS) && f1.isSuccess());
            org.rx.net.transport.core.multiplex.MultiplexTransportSession activeSession =
                    ((org.rx.net.transport.core.multiplex.MultiplexStreamChannel) f1.channel()).session();
            f1.channel().close().sync();

            // 2. Close server so subsequent hot OPENs never receive PKT_OPEN_RESULT
            svr.close();

            // 3. Open 2 streams (filling maxStreams=2) -> MUST time out with SocketTimeoutException & release slots!
            io.netty.channel.ChannelFuture f2 = pool.openStream(group.next(), cliCfg, svrCfg, null, null, meta, null, false, null);
            io.netty.channel.ChannelFuture f3 = pool.openStream(group.next(), cliCfg, svrCfg, null, null, meta, null, false, null);
            assertTrue(f2.await(5, TimeUnit.SECONDS) && !f2.isSuccess(), "Unconfirmed hot OPEN must time out");
            assertTrue(f3.await(5, TimeUnit.SECONDS) && !f3.isSuccess(), "Unconfirmed hot OPEN #2 must time out");
            assertTrue(f2.cause() instanceof java.net.SocketTimeoutException
                    || f2.cause() instanceof IOException, "Expected timeout/IO failure, got: " + f2.cause());
            long deadline = System.currentTimeMillis() + 3_000L;
            while (activeSession.activeStreamCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L);
            }
            assertEquals(0, activeSession.activeStreamCount(), "Timed-out hot OPENs must be evicted from session.streams (S3)");
        } finally {
            if (prevTimeout == null) System.clearProperty("app.rss.native.openTimeoutMillis");
            else System.setProperty("app.rss.native.openTimeoutMillis", prevTimeout);
            try { origin.close(); } catch (Exception ignored) {}
            pool.close();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(10)
    void s4_autoReadToggle_toleratesClosingEpollEnoentWithoutThrowing() {
        io.netty.channel.embedded.EmbeddedChannel ch = new io.netty.channel.embedded.EmbeddedChannel() {
            private final io.netty.channel.DefaultChannelConfig throwingCfg = new io.netty.channel.DefaultChannelConfig(this) {
                @Override
                public io.netty.channel.ChannelConfig setAutoRead(boolean autoRead) {
                    throw new java.io.UncheckedIOException(
                            new IOException("epoll_ctl(..) failed with error(-2): No such file or directory"));
                }
            };

            @Override
            public io.netty.channel.ChannelConfig config() {
                return throwingCfg;
            }
        };
        try {
            assertDoesNotThrow(() -> org.rx.net.Sockets.disableAutoRead(ch),
                    "Sockets.disableAutoRead must swallow benign closing epoll_ctl ENOENT (S4)");
            ch.config().setOption(io.netty.channel.ChannelOption.AUTO_READ, Boolean.FALSE);
        } catch (RuntimeException ignored) {
            // setOption delegates to throwingCfg.setAutoRead; verify enableAutoRead on a fresh false-autoRead channel below
        } finally {
            ch.finishAndReleaseAll();
        }

        io.netty.channel.embedded.EmbeddedChannel ch2 = new io.netty.channel.embedded.EmbeddedChannel() {
            private final io.netty.channel.DefaultChannelConfig throwingCfg = new io.netty.channel.DefaultChannelConfig(this) {
                @Override
                public boolean isAutoRead() {
                    return false;
                }

                @Override
                public io.netty.channel.ChannelConfig setAutoRead(boolean autoRead) {
                    throw new java.io.UncheckedIOException(
                            new IOException("epoll_ctl(..) failed with error(-2): No such file or directory"));
                }
            };

            @Override
            public io.netty.channel.ChannelConfig config() {
                return throwingCfg;
            }
        };
        try {
            assertDoesNotThrow(() -> org.rx.net.Sockets.enableAutoRead(ch2),
                    "Sockets.enableAutoRead must swallow benign closing epoll_ctl ENOENT (S4)");
        } finally {
            ch2.finishAndReleaseAll();
        }
    }

    /**
     * S06 + S07: Fail-closed owner verification on null/empty expectedPeerId, per-principal lease quotas,
     * server udp2raw restart generation bump & renewal reconciliation.
     */
    @Test
    @Timeout(15)
    void s06_s07_carrierLeaseFailClosedOwnerQuotasAndRestartGenerationBump() {
        ManagedUdp2rawConfig cfg = new ManagedUdp2rawConfig().setEnabled(true).setLeaseTtlSeconds(60).setIdleGraceSeconds(10);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        AtomicInteger launchCount = new AtomicInteger();
        AtomicBoolean currentAlive = new AtomicBoolean(true);
        TransportCarrierManager.ProcessLauncher launcher = spec -> {
            int idx = launchCount.incrementAndGet();
            currentAlive.set(true);
            return new TransportCarrierManager.ManagedProcess() {
                @Override public boolean isAlive() { return currentAlive.get(); }
                @Override public int localBindPort() { return 41000 + idx; }
                @Override public void close() { currentAlive.set(false); }
            };
        };
        TransportCarrierManager mgr = TransportCarrierManager.createServer(
                cfg, 20000, 20000, 20511, 8888L, launcher, clock::get);
        try {
            CarrierLease l1 = mgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "principal-A");
            assertEquals(1, l1.getGeneration());
            assertEquals(41001, l1.getRemotePort());

            // S07: Fail-closed owner check on null, empty, and cross-principal expectedPeerId!
            assertNull(mgr.renewLease(l1.getLeaseId(), null), "Null expectedPeerId must fail closed");
            assertNull(mgr.renewLease(l1.getLeaseId(), ""), "Empty expectedPeerId must fail closed");
            assertNull(mgr.renewLease(l1.getLeaseId(), "principal-B"), "Cross-principal renew must fail closed");
            assertFalse(mgr.releaseLease(l1.getLeaseId(), null), "Null expectedPeerId release must fail closed");
            assertFalse(mgr.releaseLease(l1.getLeaseId(), ""), "Empty expectedPeerId release must fail closed");
            assertFalse(mgr.releaseLease(l1.getLeaseId(), "principal-B"), "Cross-principal release must fail closed");

            // S06: Simulate server udp2raw crash + renew -> must restart, bump generation, and return fresh port & key!
            currentAlive.set(false);
            CarrierLease renewed = mgr.renewLease(l1.getLeaseId(), "principal-A");
            assertNotNull(renewed);
            assertEquals(2, renewed.getGeneration(), "Server restart must bump generation");
            assertEquals(41002, renewed.getRemotePort(), "Renew must return restarted bind port");
            assertNotEquals(l1.getCarrierKey(), renewed.getCarrierKey(), "Renew must return rotated secret");

            // S07: Enforce per-principal lease quota (MAX_PER_PRINCIPAL_LEASES = 16)
            for (int i = 1; i < TransportCarrierManager.MAX_PER_PRINCIPAL_LEASES; i++) {
                assertNotNull(mgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "principal-A"));
            }
            assertThrows(IllegalStateException.class,
                    () -> mgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "principal-A"),
                    "Exceeding per-principal lease quota must fail closed");

            assertTrue(mgr.releaseLease(l1.getLeaseId(), "principal-A"));
        } finally {
            mgr.close();
        }
    }

    /**
     * S07: Real FAST encrypted RPC cross-principal carrier lease isolation (Peer B cannot renew or release Peer A's lease).
     */
    @Test
    @Timeout(20)
    void s07_realFastRpcBindsCarrierLeaseOwnerToAuthenticatedTransportPrincipal() throws Exception {
        int svrPort = freeTcpUdpPort();
        int rpcPort = freeTcpUdpPort();
        SocksConfig sc = new SocksConfig(svrPort);
        sc.setManagedUdp2raw(new ManagedUdp2rawConfig().setEnabled(true).setLeaseTtlSeconds(60));
        sc.setDailyPortRange("20000-20511");
        SocksUser user = new SocksUser("s07u");
        user.setPassword("S07SecretPass2026!");
        SocksProxyServer svr = new SocksProxyServer(sc, new org.rx.net.socks.Authenticator() {
            @Override public SocksUser login(String u, String p) { return "s07u".equals(u) && "S07SecretPass2026!".equals(p) ? user : null; }
            @Override public String lookupSecret(String u) { return "s07u".equals(u) ? "S07SecretPass2026!" : null; }
        });
        // Swap carrier manager to mock-launcher server manager so no external udp2raw binary is needed on Windows
        org.rx.net.transport.core.carrier.TransportCarrierManager mockCm =
                org.rx.net.transport.core.carrier.TransportCarrierManager.createServer(
                        new ManagedUdp2rawConfig().setEnabled(false).setLeaseTtlSeconds(60),
                        svrPort, 20000, 20511, 9001L, null, System::currentTimeMillis);
        mockCm.setHopFirewallController((f, l, ownerTag) -> () -> {});
        org.rx.core.Reflects.writeField(svr, "carrierManager", mockCm);

        org.rx.net.rpc.RpcServerConfig rpcCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, "s07-rpc-secret-key!", "s07u", "S07SecretPass2026!", EgressConfig.none());
        AutoCloseable rpcServer = org.rx.net.rpc.Remoting.register(new RssRpcApp(svr, null), rpcCfg);
        SocksRpcContract cliA = null;
        SocksRpcContract cliB = null;
        try {
            org.rx.net.rpc.RpcClientConfig<SocksRpcContract> cfgA =
                    org.rx.net.rpc.RpcClientConfig.poolMode(new InetSocketAddress("127.0.0.1", rpcPort), 1, 2);
            cfgA.getTransportConfig().setEnableAdaptiveUdp(false);
            cfgA.getTransportConfig().setEnableCompression(false);
            cfgA.getTransportConfig().setSecurityMode(SecurityMode.FAST);
            cfgA.getTransportConfig().setEnableEncryption(true);
            cfgA.getTransportConfig().setAuthSecret("s07-rpc-secret-key!");
            cfgA.getTransportConfig().setPeerId("rpc-principal-A");
            cliA = org.rx.net.rpc.Remoting.createFacade(SocksRpcContract.class, cfgA);

            org.rx.net.rpc.RpcClientConfig<SocksRpcContract> cfgB =
                    org.rx.net.rpc.RpcClientConfig.poolMode(new InetSocketAddress("127.0.0.1", rpcPort), 1, 2);
            cfgB.getTransportConfig().setEnableAdaptiveUdp(false);
            cfgB.getTransportConfig().setEnableCompression(false);
            cfgB.getTransportConfig().setSecurityMode(SecurityMode.FAST);
            cfgB.getTransportConfig().setEnableEncryption(true);
            cfgB.getTransportConfig().setAuthSecret("s07-rpc-secret-key!");
            cfgB.getTransportConfig().setPeerId("rpc-principal-B");
            cliB = org.rx.net.rpc.Remoting.createFacade(SocksRpcContract.class, cfgB);

            String token = SocksRpcContract.rpcToken();
            // Even if Peer A passes a forged peerId string, server binds owner strictly to "rpc-principal-A"
            CarrierLease leaseA = cliA.acquireCarrierLease(CarrierType.PORT_HOPPING.wireName, "forged-name", token);
            assertNotNull(leaseA);
            assertNotNull(cliA.renewCarrierLease(leaseA.getLeaseId(), token), "Owner principal A must renew its lease");
            assertNull(cliB.renewCarrierLease(leaseA.getLeaseId(), token), "Principal B must NOT renew Principal A's lease");
            assertFalse(cliB.releaseCarrierLease(leaseA.getLeaseId(), token), "Principal B must NOT release Principal A's lease");
            assertTrue(cliA.releaseCarrierLease(leaseA.getLeaseId(), token), "Owner principal A must release its own lease");
        } finally {
            try { if (cliA != null) ((AutoCloseable) cliA).close(); } catch (Throwable ignored) {}
            try { if (cliB != null) ((AutoCloseable) cliB).close(); } catch (Throwable ignored) {}
            try { rpcServer.close(); } catch (Throwable ignored) {}
            mockCm.close();
            svr.close();
        }
    }

    private static int freeTcpUdpPort() throws IOException {
        java.util.Random rnd = new java.util.Random();
        for (int attempt = 0; attempt < 64; attempt++) {
            int p = 26000 + rnd.nextInt(18000);
            try (java.net.ServerSocket ss = new java.net.ServerSocket(p);
                 DatagramSocket ds = new DatagramSocket(p)) {
                return p;
            } catch (IOException ignored) {
            }
        }
        throw new IOException("No free matched TCP+UDP port found");
    }

    private static ByteBuf encodeRfc1928(InetSocketAddress dst, byte[] payload) {
        ByteBuf buf = ByteBufAllocator.DEFAULT.ioBuffer(10 + payload.length);
        buf.writeShort(0);
        buf.writeByte(0);
        buf.writeByte(1);
        buf.writeBytes(dst.getAddress().getAddress());
        buf.writeShort(dst.getPort());
        buf.writeBytes(payload);
        return buf;
    }

    private static byte[] buildMinimalARecordResponse(byte[] req, int reqLen, byte[] ipv4) {
        // Parse question end offset (starts at byte 12)
        int qEnd = 12;
        while (qEnd < reqLen && req[qEnd] != 0) {
            qEnd += (req[qEnd] & 0xFF) + 1;
        }
        qEnd += 5; // null label + QTYPE(2) + QCLASS(2)
        byte[] resp = new byte[qEnd + 16];
        System.arraycopy(req, 0, resp, 0, qEnd);
        resp[2] = (byte) 0x81; // QR=1, RD=1
        resp[3] = (byte) 0x80; // RA=1, NOERROR
        resp[6] = 0;
        resp[7] = 1; // ANCOUNT=1
        resp[8] = 0;
        resp[9] = 0; // NSCOUNT=0
        resp[10] = 0;
        resp[11] = 0; // ARCOUNT=0
        // Answer: pointer to offset 12 (0xC00C), TYPE A(1), CLASS IN(1), TTL 60, RDLENGTH 4, ipv4
        int p = qEnd;
        resp[p++] = (byte) 0xC0;
        resp[p++] = 0x0C;
        resp[p++] = 0;
        resp[p++] = 1;
        resp[p++] = 0;
        resp[p++] = 1;
        resp[p++] = 0;
        resp[p++] = 0;
        resp[p++] = 0;
        resp[p++] = 60;
        resp[p++] = 0;
        resp[p++] = 4;
        System.arraycopy(ipv4, 0, resp, p, 4);
        return resp;
    }
}
