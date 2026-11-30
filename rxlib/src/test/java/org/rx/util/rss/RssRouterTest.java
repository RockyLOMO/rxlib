package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.rx.exception.InvalidException;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksContext;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.support.UpstreamSupport;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RssRouterTest {

    @Test
    void shadowIngressPreservesDirectFastPathBlocksAndRoutesPort53ToLocalSocks() {
        RssClientConf conf = new RssClientConf();
        conf.socksPwd = "inner-pwd";
        conf.defaultRoute = new UserRule();
        conf.defaultRoute.setEnabled(Boolean.TRUE);
        conf.defaultRoute.setRules(Arrays.asList(
                "srcip:10.0.0.99/32 block",
                "domain:direct.example.invalid direct",
                "ip:198.51.100.53/32 direct",
                "default proxy"));
        conf.defaultRouteMatcher = UserRuleMatcher.compileDefaultRoute(conf.defaultRoute, null);

        RssClientConf prevConf = RssClient.rssConf;
        RssClient.rssConf = conf;
        try {
            UpstreamSupport local = RssRuntime.ShadowServerRef.newLocalUpstream(
                    AuthenticEndpoint.valueOf("u1:pwd@127.0.0.1:1080"));
            RssRuntime.ShadowServerRef ref = new RssRuntime.ShadowServerRef(
                    "u1", 8388, "p", "aes-128-gcm", local, "sig", null, null, null);
            SocksConfig toIn = new SocksConfig();
            InetSocketAddress allowedSrc = new InetSocketAddress("10.0.0.5", 40000);
            InetSocketAddress blockedSrc = new InetSocketAddress("10.0.0.99", 40001);

            // Non-53 DIRECT uses SS direct fast-path (plain Upstream, not SocksTcpUpstream/SocksUdpUpstream)
            SocksContext directTcp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            RssRouter.routeShadow(null, ref, toIn, directTcp, true);
            assertNotNull(directTcp.getUpstream());
            assertEquals(Upstream.class, directTcp.getUpstream().getClass());

            SocksContext directUdp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            RssRouter.routeShadow(null, ref, toIn, directUdp, false);
            assertNotNull(directUdp.getUpstream());
            assertEquals(Upstream.class, directUdp.getUpstream().getClass());

            // Port 53 even when destination IP matches DIRECT MUST still go through local RSS SOCKS for DNS AOP!
            SocksContext dnsTcp = SocksContext.getCtx(allowedSrc, new InetSocketAddress("198.51.100.53", 53));
            RssRouter.routeShadow(null, ref, toIn, dnsTcp, true);
            assertTrue(dnsTcp.getUpstream() instanceof SocksTcpUpstream);

            SocksContext dnsUdp = SocksContext.getCtx(allowedSrc, new InetSocketAddress("198.51.100.53", 53));
            RssRouter.routeShadow(null, ref, toIn, dnsUdp, false);
            assertTrue(dnsUdp.getUpstream() instanceof SocksUdpUpstream);

            // PROXY forwards to local RSS SOCKS
            SocksContext proxyTcp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("proxy.example.invalid", 443));
            RssRouter.routeShadow(null, ref, toIn, proxyTcp, true);
            assertTrue(proxyTcp.getUpstream() instanceof SocksTcpUpstream);

            // Source-IP BLOCK rejects both TCP and UDP
            SocksContext blockedTcp = SocksContext.getCtx(blockedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            assertThrows(InvalidException.class, () -> RssRouter.routeShadow(null, ref, toIn, blockedTcp, true));
            SocksContext blockedUdp = SocksContext.getCtx(blockedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            assertThrows(InvalidException.class, () -> RssRouter.routeShadow(null, ref, toIn, blockedUdp, false));
        } finally {
            RssClient.rssConf = prevConf;
        }
    }

    @Test
    void socksIngressEnforcesBlockBeforeFirstRouteAndRoutesDirectProxyConsistently() throws Throwable {
        RssClientConf conf = new RssClientConf();
        conf.socksBindPort = true;
        conf.socksPwd = "inner-pwd";
        conf.defaultRoute = new UserRule();
        conf.defaultRoute.setEnabled(Boolean.TRUE);
        conf.defaultRoute.setRules(Arrays.asList(
                "ip:198.51.100.99/32 block",
                "srcip:10.0.0.99/32 block",
                "domain:direct.example.invalid direct",
                "default proxy"));
        conf.tcpCipherPorts = new int[0];
        conf.udpCipherPorts = new int[0];
        RssClientConf.SocksServer std = new RssClientConf.SocksServer("std-1", 10,
                AuthenticEndpoint.valueOf("127.0.0.1:10880"));
        std.type = RssClientConf.UpstreamType.SOCKS5;
        conf.socksServers = Collections.singletonList(std);
        ShadowUser u = new ShadowUser();
        u.setUsername("u1");
        u.setSocksUser("u1");
        u.setSsPort(18388);
        u.setSsPwd("p1");
        conf.shadowUsers = Collections.singletonList(u);
        assertTrue(RssClient.normalizeAndValidateRssConfig(conf));

        SocksConfig inConf = new SocksConfig();
        RssClient.OutboundProfiles profiles = new RssClient.OutboundProfiles(conf, inConf);
        SocksConfig standardConf = RssClient.standardSocksConfig(conf);
        RssUpstreamManager manager = RssUpstreamManager.build(conf);
        RssRuntime.RuntimeGeneration gen = new RssRuntime.RuntimeGeneration(conf, manager, null, profiles, standardConf);
        AtomicReference<RssClient.OutboundProfiles> outRef = new AtomicReference<>(profiles);
        AtomicReference<SocksConfig> stdRef = new AtomicReference<>(standardConf);
        AtomicBoolean steering = new AtomicBoolean(true);

        try {
            InetSocketAddress allowedSrc = new InetSocketAddress("10.0.0.5", 40000);
            InetSocketAddress blockedSrc = new InetSocketAddress("10.0.0.99", 40001);

            // Destination-level BLOCK on port 53 MUST reject BEFORE firstRoute runs!
            AtomicInteger firstRouteCalls = new AtomicInteger();
            SocksContext blockedDnsTcp = SocksContext.getCtx(allowedSrc, new InetSocketAddress("198.51.100.99", 53));
            assertThrows(InvalidException.class, () -> RssRouter.routeSocks(null, blockedDnsTcp, true,
                    (s, ctx) -> firstRouteCalls.incrementAndGet(), () -> gen, outRef, stdRef, steering));
            assertEquals(0, firstRouteCalls.get(), "BLOCK must execute before firstRoute");

            // Anonymous external SOCKS caller matching source-IP BLOCK cannot bypass ACL
            SocksContext anonBlockedUdp = SocksContext.getCtx(blockedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            assertThrows(InvalidException.class, () -> RssRouter.routeSocks(null, anonBlockedUdp, false,
                    (s, ctx) -> firstRouteCalls.incrementAndGet(), () -> gen, outRef, stdRef, steering));
            assertEquals(0, firstRouteCalls.get());

            // Non-blocked port 53 lets firstRoute intercept and short-circuit
            SocksContext allowedDns = SocksContext.getCtx(allowedSrc, new InetSocketAddress("198.51.100.53", 53));
            Upstream fakeDnsUpstream = new Upstream(allowedDns.getFirstDestination());
            RssRouter.routeSocks(null, allowedDns, false, (s, ctx) -> {
                firstRouteCalls.incrementAndGet();
                ctx.setUpstream(fakeDnsUpstream);
            }, () -> gen, outRef, stdRef, steering);
            assertEquals(1, firstRouteCalls.get());
            assertSame(fakeDnsUpstream, allowedDns.getUpstream());

            // DIRECT rule creates direct Upstream
            SocksContext directTcp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("direct.example.invalid", 443));
            RssRouter.routeSocks(null, directTcp, true, (s, ctx) -> {
            }, () -> gen, outRef, stdRef, steering);
            assertEquals(Upstream.class, directTcp.getUpstream().getClass());

            // PROXY rule selects external upstream for TCP and UDP
            SocksContext proxyTcp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("proxy.example.invalid", 443));
            RssRouter.routeSocks(null, proxyTcp, true, (s, ctx) -> {
            }, () -> gen, outRef, stdRef, steering);
            assertTrue(proxyTcp.getUpstream() instanceof SocksTcpUpstream);

            SocksContext proxyUdp = SocksContext.getCtx(allowedSrc, InetSocketAddress.createUnresolved("proxy.example.invalid", 443));
            RssRouter.routeSocks(null, proxyUdp, false, (s, ctx) -> {
            }, () -> gen, outRef, stdRef, steering);
            assertTrue(proxyUdp.getUpstream() instanceof SocksUdpUpstream);
        } finally {
            manager.closeQuietly();
        }
    }
}
