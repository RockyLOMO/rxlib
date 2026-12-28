package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.rx.exception.InvalidException;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksContext;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.support.UpstreamSupport;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RssPinnedRouteTest {
    private static RssClientConf config() {
        RssClientConf c = new RssClientConf();
        c.socksPwd = "inner";
        ShadowUser u = new ShadowUser();
        u.setUsername("user");
        u.setSocksUser("inner");
        u.setSsPort(18000);
        u.setSsPwd("password");
        c.shadowUsers = Collections.singletonList(u);
        c.socksServers = Arrays.asList(
                new RssClientConf.SocksServer("one", 1, AuthenticEndpoint.valueOf("u:p@127.0.0.1:18001")),
                new RssClientConf.SocksServer("two", 99, AuthenticEndpoint.valueOf("u:p@127.0.0.1:18002")));
        c.defaultRoute = new UserRule();
        c.defaultRoute.srcSteeringTTL = 60;
        c.defaultRoute.rules = Arrays.asList("api.google.com proxy:two", "domain:google.com proxy:one",
                "github.com proxy:two", "default direct");
        return c;
    }

    @Test
    void inheritedPinsRequireEnabledAuthorizedIdsAndUserRulesOverrideDefaults() {
        RssClientConf c = config();
        ShadowUser u = c.shadowUsers.get(0);
        u.setSocksServers(Collections.singletonList("one"));
        assertFalse(RssClient.normalizeAndValidateRssConfig(c));
        u.setRoute(new UserRule());
        for (String id : Arrays.asList("", "missing", "two", "ONE")) {
            u.getRoute().rules = Collections.singletonList("github.com proxy:" + id);
            assertFalse(RssClient.normalizeAndValidateRssConfig(c), id);
        }
        u.getRoute().rules = Collections.singletonList("github.com proxy:one");
        assertTrue(RssClient.normalizeAndValidateRssConfig(c));
        assertEquals("one", RssRouter.decide(u.getRouteMatcher(), c, "github.com", 443, null).upstreamId);
        assertNull(RssRouter.decide(u.getRouteMatcher(), c, "google.com", 443, null).upstreamId);
        c.socksServers.get(1).weight = 0;
        assertFalse(RssClient.normalizeAndValidateRssConfig(c));
    }

    @Test
    void sameSourceRoutesTcpUdpAndDnsByFirstMatchingDomainWithoutCrossPeerFallback() throws Throwable {
        RssClientConf c = config();
        assertTrue(RssClient.normalizeAndValidateRssConfig(c));
        assertEquals(RouteAction.DIRECT, c.defaultRouteMatcher.match("notgoogle.com"));
        RssUpstreamManager manager = RssUpstreamManager.build(c);
        try {
            RssRuntime.RuntimeGeneration gen = new RssRuntime.RuntimeGeneration(c, manager, null,
                    new RssTransportPolicy(c, new SocksConfig()), RssClient.standardSocksConfig(c));
            UpstreamSupport one = manager.socksServers.readOnlySnapshot().get(0);
            for (boolean tcp : new boolean[]{true, false}) {
                assertEquals(18001, route(gen, "google.com", tcp));
                assertEquals(18002, route(gen, "github.com", tcp));
                assertEquals(18001, route(gen, "Mail.Google.COM.", tcp));
                assertEquals(18002, route(gen, "api.google.com", tcp));
                assertEquals(Collections.singletonList(one), manager.selectDnsCandidates(c.shadowUsers.get(0), tcp, 3, "one"));
            }
            one.setHealthy(false);
            assertThrows(InvalidException.class, () -> route(gen, "google.com", true));
            assertThrows(InvalidException.class, () -> route(gen, "google.com", false));
            assertTrue(manager.selectDnsCandidates(null, false, 3, "one").isEmpty());
            assertEquals(18002, route(gen, "github.com", false));
        } finally {
            manager.closeQuietly();
        }
    }

    @Test
    void keywordRuleAndMultiUpstreamSubsetRouteTcpUdpAndDnsWithoutLeak() throws Throwable {
        RssClientConf c = config();
        c.socksServers = Arrays.asList(
                new RssClientConf.SocksServer("v6a", 10, AuthenticEndpoint.valueOf("u:p@127.0.0.1:18001")),
                new RssClientConf.SocksServer("v6b", 10, AuthenticEndpoint.valueOf("u:p@127.0.0.1:18002")),
                new RssClientConf.SocksServer("main", 1, AuthenticEndpoint.valueOf("u:p@127.0.0.1:18003")));
        c.defaultRoute.rules = Arrays.asList(
                "keyword:gemini proxy:main",
                "default proxy:v6a,v6b");

        ShadowUser u = c.shadowUsers.get(0);
        u.setSocksServers(Arrays.asList("v6a", "v6b", "main"));
        assertTrue(RssClient.normalizeAndValidateRssConfig(c));

        // Invalid multi-upstream syntax or unauthorized/duplicate IDs must fail validation.
        u.setRoute(new UserRule());
        for (String bad : Arrays.asList("proxy:v6a,", "proxy:,v6a", "proxy:v6a,v6a", "proxy:v6a,missing")) {
            u.getRoute().rules = Collections.singletonList("default " + bad);
            assertFalse(RssClient.normalizeAndValidateRssConfig(c), bad);
        }
        u.setRoute(null);
        assertTrue(RssClient.normalizeAndValidateRssConfig(c));

        RssUpstreamManager manager = RssUpstreamManager.build(c);
        try {
            RssRuntime.RuntimeGeneration gen = new RssRuntime.RuntimeGeneration(c, manager, null,
                    new RssTransportPolicy(c, new SocksConfig()), RssClient.standardSocksConfig(c));
            UpstreamSupport v6a = manager.socksServers.readOnlySnapshot().get(0);
            UpstreamSupport v6b = manager.socksServers.readOnlySnapshot().get(1);
            UpstreamSupport main = manager.socksServers.readOnlySnapshot().get(2);

            for (boolean tcp : new boolean[]{true, false}) {
                assertEquals(18003, route(gen, "gemini.google.com", tcp));
                assertEquals(18003, route(gen, "My-Gemini-API.example.com", tcp));
                assertEquals(Collections.singletonList(main),
                        manager.selectDnsCandidatesForIds(u, tcp, 3, Collections.singletonList("main")));

                for (int i = 0; i < 20; i++) {
                    int port = route(gen, "sub" + i + ".github.com", tcp);
                    assertTrue(port == 18001 || port == 18002, "Unexpected leak to main port=" + port);
                }
                java.util.List<UpstreamSupport> dnsSubset = manager.selectDnsCandidatesForIds(u, tcp, 3, Arrays.asList("v6a", "v6b"));
                assertEquals(2, dnsSubset.size());
                assertFalse(dnsSubset.contains(main));
            }

            // Failover inside subset (v6a down -> v6b), still never leaking to main.
            v6a.setHealthy(false);
            for (boolean tcp : new boolean[]{true, false}) {
                assertEquals(18002, route(gen, "github.com", tcp));
                assertEquals(Collections.singletonList(v6b),
                        manager.selectDnsCandidatesForIds(u, tcp, 3, Arrays.asList("v6a", "v6b")));
            }

            // Both subset peers down -> fail closed for subset, while gemini still routes to main.
            v6b.setHealthy(false);
            assertThrows(InvalidException.class, () -> route(gen, "github.com", true));
            assertThrows(InvalidException.class, () -> route(gen, "github.com", false));
            assertTrue(manager.selectDnsCandidatesForIds(u, false, 3, Arrays.asList("v6a", "v6b")).isEmpty());
            assertEquals(18003, route(gen, "gemini.google.com", true));
        } finally {
            manager.closeQuietly();
        }
    }

    private static int route(RssRuntime.RuntimeGeneration gen, String domain, boolean tcp) throws Throwable {
        SocksContext ctx = SocksContext.getCtx(new InetSocketAddress("127.0.0.1", 41234),
                InetSocketAddress.createUnresolved(domain, 8443));
        ctx.setUser(gen.conf.shadowUsers.get(0));
        RssRouter.routeSocks(null, ctx, tcp, (s, e) -> { }, () -> gen, null, null, new AtomicBoolean(true));
        assertTrue(ctx.getFirstDestination().isUnresolved());
        AuthenticEndpoint peer = tcp ? ((SocksTcpUpstream) ctx.getUpstream()).getServerEndpoint()
                : ((SocksUdpUpstream) ctx.getUpstream()).getServerEndpoint();
        return peer.getInetEndpoint().getPort();
    }
}
