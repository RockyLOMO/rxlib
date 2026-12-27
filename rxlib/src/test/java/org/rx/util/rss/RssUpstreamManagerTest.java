package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.rx.bean.RandomList;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.TransportFlags;
import org.rx.net.dns.DnsResolveInterceptor;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.support.UpstreamSupport;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RssUpstreamManagerTest {

    private static SocksRpcContract dummyRpc() {
        return (SocksRpcContract) Proxy.newProxyInstance(
                SocksRpcContract.class.getClassLoader(),
                new Class<?>[]{SocksRpcContract.class},
                (proxy, method, args) -> null);
    }

    @Test
    void standardSocks5NeverReportsRpcHealthyAndActiveRefreshSkipsFacadeLessPeers() {
        UpstreamSupport std = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10801)), null);
        std.setRouteId("std-1");
        std.setStandardSocks5(true);
        std.setConfiguredWeight(10);

        assertFalse(std.isCapabilityHealthy(UpstreamSupport.Capability.RPC),
                "Standard SOCKS5 without RPC facade must never be RPC-healthy");
        assertTrue(std.isCapabilityHealthy(UpstreamSupport.Capability.DNS_UDP));
        assertTrue(std.isCapabilityHealthy(UpstreamSupport.Capability.DNS_TCP));
        assertTrue(std.isDnsCapable());

        RandomList<UpstreamSupport> servers = new RandomList<>();
        servers.add(std, 10);
        RssUpstreamManager manager = new RssUpstreamManager(servers, new RandomList<DnsResolveInterceptor>(), null, null);
        manager.refreshHealth();

        assertEquals(10, servers.getWeight(std));
        assertFalse(std.isCapabilityHealthy(UpstreamSupport.Capability.RPC));
        assertEquals(0, std.capabilityFailureCount(UpstreamSupport.Capability.RPC));
    }

    @Test
    void updateHealthSynchronizesGlobalUserFilteredAndDnsIndicesTogether() {
        RssClientConf oldConf = RssClient.rssConf;
        try {
            RssClientConf conf = new RssClientConf();
            conf.upstreamHealthFailureThreshold = 1;
            RssClient.rssConf = conf;

            SocksRpcContract rpc = dummyRpc();
            UpstreamSupport rssPeer = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10802)), rpc);
            rssPeer.setRouteId("rss-1");
            rssPeer.setConfiguredWeight(7);

            UpstreamSupport stdPeer = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10803)), null);
            stdPeer.setRouteId("std-1");
            stdPeer.setStandardSocks5(true);
            stdPeer.setConfiguredWeight(5);

            RandomList<UpstreamSupport> global = new RandomList<>();
            global.add(rssPeer, 7);
            global.add(stdPeer, 5);

            RandomList<DnsResolveInterceptor> dnsList = new RandomList<>();
            RssUpstreamManager.addDnsInterceptorWeight(dnsList, rpc, 7);

            RandomList<UpstreamSupport> userList = new RandomList<>();
            userList.add(rssPeer, 7);
            Map<String, RandomList<UpstreamSupport>> userMap = Collections.singletonMap("alice", userList);

            RssUpstreamManager manager = new RssUpstreamManager(global, dnsList, userMap, null);

            // Populate compatibility index before health change.
            SocksConfig protectedTcp = new SocksConfig();
            protectedTcp.setTransportFlags(TransportFlags.RSS_PSK_AES.flags());
            RandomList<UpstreamSupport> filtered = manager.compatibleUpstreams(global, "", protectedTcp, true);
            assertEquals(7, filtered.getWeight(rssPeer));

            // Mark DOWN via single manager entry -> all 4 indices drop to 0 atomically.
            manager.updateHealth(global, rssPeer, false, true);
            assertFalse(rssPeer.isHealthy());
            assertEquals(0, global.getWeight(rssPeer));
            assertEquals(0, userList.getWeight(rssPeer));
            assertEquals(0, filtered.getWeight(rssPeer));
            assertEquals(0, dnsList.getWeight(rpc));

            // Mark UP -> all 4 indices recover to configured weight 7.
            manager.updateHealth(global, rssPeer, true, true);
            assertTrue(rssPeer.isHealthy());
            assertEquals(7, global.getWeight(rssPeer));
            assertEquals(7, userList.getWeight(rssPeer));
            assertEquals(7, filtered.getWeight(rssPeer));
            assertEquals(7, dnsList.getWeight(rpc));
        } finally {
            RssClient.rssConf = oldConf;
        }
    }

    @Test
    void selectDnsCandidatesEnforcesUserWhitelistCapabilityIsolationAndWeights() {
        SocksRpcContract rpc = dummyRpc();
        UpstreamSupport rssPeer = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10810)), rpc);
        rssPeer.setRouteId("rss");
        rssPeer.setConfiguredWeight(10);

        UpstreamSupport stdA = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10811)), null);
        stdA.setRouteId("std-a");
        stdA.setStandardSocks5(true);
        stdA.setConfiguredWeight(10);

        UpstreamSupport stdB = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10812)), null);
        stdB.setRouteId("std-b");
        stdB.setStandardSocks5(true);
        stdB.setConfiguredWeight(10);

        UpstreamSupport disabled = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 10813)), null);
        disabled.setRouteId("std-disabled");
        disabled.setStandardSocks5(true);
        disabled.setConfiguredWeight(0);

        RandomList<UpstreamSupport> global = new RandomList<>();
        global.add(rssPeer, 10);
        global.add(stdA, 10);
        global.add(stdB, 10);
        global.add(disabled, 0);

        RandomList<UpstreamSupport> stdOnlyList = new RandomList<>();
        stdOnlyList.add(stdA, 10);
        stdOnlyList.add(stdB, 10);

        ShadowUser stdUser = new ShadowUser();
        stdUser.setUsername("u-std");

        RssUpstreamManager manager = new RssUpstreamManager(global, new RandomList<DnsResolveInterceptor>(),
                Collections.singletonMap("u-std", stdOnlyList), null);

        // 1. User scoped to [std-a, std-b] never selects rssPeer or disabled peer.
        for (int i = 0; i < 30; i++) {
            List<UpstreamSupport> candidates = manager.selectDnsCandidates(stdUser, false, 3, null);
            assertEquals(2, candidates.size());
            assertTrue(candidates.contains(stdA));
            assertTrue(candidates.contains(stdB));
            assertFalse(candidates.contains(rssPeer));
            assertFalse(candidates.contains(disabled));
        }

        // 2. Degrading DNS_UDP on stdA puts stdB first for UDP DNS, while stdA stays eligible via DNS_TCP fallback!
        for (int i = 0; i < 3; i++) {
            stdA.recordFailure(UpstreamSupport.Capability.DNS_UDP, 3, 60_000L);
        }
        assertFalse(stdA.isCapabilityHealthy(UpstreamSupport.Capability.DNS_UDP));
        assertTrue(stdA.isCapabilityHealthy(UpstreamSupport.Capability.DNS_TCP));
        assertTrue(stdA.isCapabilityHealthy(UpstreamSupport.Capability.TCP));

        for (int i = 0; i < 20; i++) {
            List<UpstreamSupport> udpCandidates = manager.selectDnsCandidates(stdUser, false, 2, null);
            assertEquals(2, udpCandidates.size());
            assertSame(stdB, udpCandidates.get(0), "Healthy DNS_UDP peer must precede DNS_UDP-degraded peer");
            assertSame(stdA, udpCandidates.get(1), "DNS_TCP-healthy peer remains alternate fallback");
        }

        // 3. Degrading DNS_TCP on stdA too excludes stdA completely from DNS until cooldown expires, without affecting TCP data.
        for (int i = 0; i < 3; i++) {
            stdA.recordFailure(UpstreamSupport.Capability.DNS_TCP, 3, 60_000L);
        }
        assertTrue(stdA.isCapabilityHealthy(UpstreamSupport.Capability.TCP));
        List<UpstreamSupport> remaining = manager.selectDnsCandidates(stdUser, false, 2, null);
        assertEquals(Collections.singletonList(stdB), remaining);
        assertTrue(manager.selectDnsCandidates(stdUser, false, 2, "std-a").isEmpty());
        assertEquals(Collections.singletonList(stdB), manager.selectDnsCandidates(stdUser, false, 2, "std-b"));

        // 4. Global anonymous mixed scope includes both RSS and healthy standard SOCKS5 peers.
        List<UpstreamSupport> mixed = manager.selectDnsCandidates(null, true, 3, null);
        assertEquals(2, mixed.size());
        assertTrue(mixed.contains(rssPeer));
        assertTrue(mixed.contains(stdB));
        assertFalse(mixed.contains(stdA));
        assertFalse(mixed.contains(disabled));
    }
}
