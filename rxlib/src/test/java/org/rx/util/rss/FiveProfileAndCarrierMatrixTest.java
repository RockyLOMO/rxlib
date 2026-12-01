package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.rx.exception.InvalidException;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.rss.udp.RssDatagramHandler;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.TcpWarmPoolKey;
import org.rx.net.socks.UdpLeasePoolKey;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.KcpProfileParams;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the P1-3 five-profile contract and independent mutually-exclusive udpHop / udp2raw carrier matrix.
 */
class FiveProfileAndCarrierMatrixTest {

    private static RssClientConf baseConf(RssTransport transport, RssClientConf.SocksServer... servers) {
        RssClientConf conf = new RssClientConf();
        conf.socksPwd = "test-socks-pwd";
        conf.tcpCipherPorts = new int[0];
        conf.udpCipherPorts = new int[0];
        conf.udpMtu = null;
        conf.socksServers = Arrays.asList(servers);

        ShadowUser user = new ShadowUser();
        user.setUsername("u1");
        user.setSsPort(18388);
        user.setSsPwd("pass123456");
        user.setSocksUser("rss-user");
        user.transport = transport;
        conf.shadowUsers = Collections.singletonList(user);
        return conf;
    }

    private static RssClientConf.SocksServer rssDirectServer(String id) {
        RssClientConf.SocksServer s = new RssClientConf.SocksServer();
        s.setId(id);
        s.setWeight(1);
        s.type = RssClientConf.UpstreamType.RSS;
        s.setEndpoint(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 17000), "rss-user", "rss-pass"));
        return s;
    }

    private static RssClientConf.SocksServer udp2rawServer(String id) {
        RssClientConf.SocksServer s = new RssClientConf.SocksServer();
        s.setId(id);
        s.setWeight(1);
        s.type = RssClientConf.UpstreamType.UDPCLIENT;
        s.setEndpoint(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 17000), "rss-user", "rss-pass"));
        s.setTcpClient(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 17000), "rss-user", "rss-pass"));
        s.setUdpClient(new InetSocketAddress("127.0.0.1", 17100));
        s.setAdaptiveUdpClient(new InetSocketAddress("127.0.0.1", 17101));
        return s;
    }

    @Test
    void allThirteenLegalProfileAndCarrierCombinationsValidate() {
        int legalCount = 0;

        // 1) plain + direct only
        RssTransport plain = new RssTransport();
        plain.profile = "plain";
        assertNull(plain.validationError(null));
        assertFalse(plain.udpHop());
        assertFalse(plain.udp2raw());
        assertEquals(UdpCarrierMode.DIRECT, plain.carrierMode());
        assertTrue(RssClient.validateForRuntime(baseConf(plain, rssDirectServer("rss-1"))));
        legalCount++;

        // 2) four enhanced profiles x {direct, udpHop, udp2raw} = 12 combinations
        String[] enhanced = {"daily", "weak", "game-fec", "game-replication"};
        for (String profileName : enhanced) {
            // direct (both default false)
            RssTransport direct = new RssTransport();
            direct.profile = profileName;
            assertNull(direct.validationError(null), profileName + " direct");
            assertFalse(direct.udpHop(), profileName + " default udpHop must be false");
            assertFalse(direct.udp2raw(), profileName + " default udp2raw must be false");
            assertEquals(UdpCarrierMode.DIRECT, direct.carrierMode());
            assertTrue(RssClient.validateForRuntime(baseConf(direct, rssDirectServer("rss-1"))),
                    profileName + " direct runtime validation");
            legalCount++;

            // udpHop
            RssTransport hop = new RssTransport();
            hop.profile = profileName;
            hop.udpHop = Boolean.TRUE;
            assertNull(hop.validationError(null), profileName + " udpHop");
            assertTrue(hop.udpHop());
            assertFalse(hop.udp2raw());
            assertEquals(UdpCarrierMode.UDP_HOP, hop.carrierMode());
            assertTrue(RssClient.validateForRuntime(baseConf(hop, rssDirectServer("rss-1"))),
                    profileName + " udpHop runtime validation");
            legalCount++;

            // udp2raw (requires explicit udpMtu + UDPCLIENT upstream)
            RssTransport raw = new RssTransport();
            raw.profile = profileName;
            raw.udp2raw = Boolean.TRUE;
            raw.udpMtu = 1280;
            assertNull(raw.validationError(null), profileName + " udp2raw");
            assertFalse(raw.udpHop());
            assertTrue(raw.udp2raw());
            assertEquals(UdpCarrierMode.UDP2RAW, raw.carrierMode());
            assertTrue(RssClient.validateForRuntime(baseConf(raw, udp2rawServer("raw-1"))),
                    profileName + " udp2raw runtime validation");
            legalCount++;
        }

        assertEquals(13, legalCount);
    }

    @Test
    void legacyGameAndIllegalCarrierCombinationsAreRejectedExplicitly() {
        // Legacy "game" must fail with explicit migration error
        RssTransport legacyGame = new RssTransport();
        legacyGame.profile = "game";
        String legacyErr = legacyGame.validationError(null);
        assertNotNull(legacyErr);
        assertTrue(legacyErr.contains("game-replication") && legacyErr.contains("game-fec"),
                "Migration error should guide users to game-replication / game-fec, got: " + legacyErr);
        assertFalse(RssClient.validateForRuntime(baseConf(legacyGame, rssDirectServer("rss-1"))));

        // plain + udpHop / plain + udp2raw forbidden
        RssTransport plainHop = new RssTransport();
        plainHop.profile = "plain";
        plainHop.udpHop = Boolean.TRUE;
        assertNotNull(plainHop.validationError(null));
        assertFalse(RssClient.validateForRuntime(baseConf(plainHop, rssDirectServer("rss-1"))));

        RssTransport plainRaw = new RssTransport();
        plainRaw.profile = "plain";
        plainRaw.udp2raw = Boolean.TRUE;
        plainRaw.udpMtu = 1280;
        assertNotNull(plainRaw.validationError(null));
        assertFalse(RssClient.validateForRuntime(baseConf(plainRaw, udp2rawServer("raw-1"))));

        // udpHop + udp2raw mutually exclusive on every enhanced profile
        for (String p : new String[]{"daily", "weak", "game-fec", "game-replication"}) {
            RssTransport both = new RssTransport();
            both.profile = p;
            both.udpHop = Boolean.TRUE;
            both.udp2raw = Boolean.TRUE;
            both.udpMtu = 1280;
            String err = both.validationError(null);
            assertNotNull(err);
            assertTrue(err.contains("mutually exclusive"), err);
            assertFalse(RssClient.validateForRuntime(baseConf(both, udp2rawServer("raw-1"))));
        }

        // udp2raw without explicit udpMtu must fail
        RssTransport rawNoMtu = new RssTransport();
        rawNoMtu.profile = "weak";
        rawNoMtu.udp2raw = Boolean.TRUE;
        assertFalse(RssClient.validateForRuntime(baseConf(rawNoMtu, udp2rawServer("raw-1"))));

        // udp2raw with direct RSS upstream (or mixed upstreams) must fail so it can never bypass udp2raw
        RssTransport rawDirectUpstream = new RssTransport();
        rawDirectUpstream.profile = "game-fec";
        rawDirectUpstream.udp2raw = Boolean.TRUE;
        rawDirectUpstream.udpMtu = 1280;
        assertFalse(RssClient.validateForRuntime(baseConf(rawDirectUpstream, rssDirectServer("rss-1"))));
        assertFalse(RssClient.validateForRuntime(baseConf(rawDirectUpstream,
                udp2rawServer("raw-1"), rssDirectServer("rss-1"))));

        // udpHop with UDPCLIENT mapping must fail
        RssTransport hopOnFixed = new RssTransport();
        hopOnFixed.profile = "daily";
        hopOnFixed.udpHop = Boolean.TRUE;
        hopOnFixed.udpMtu = 1280;
        assertFalse(RssClient.validateForRuntime(baseConf(hopOnFixed, udp2rawServer("raw-1"))));
    }

    @Test
    void policyAndPoolKeysIsolateAllFiveProfilesAndThreeCarriers() {
        RssClientConf conf = new RssClientConf();
        conf.udpMtu = 1280;
        conf.socksServers = Arrays.asList(rssDirectServer("rss-1"), udp2rawServer("raw-1"));

        String[] profiles = {"plain", "daily", "weak", "game-fec", "game-replication"};
        java.util.List<ShadowUser> users = new java.util.ArrayList<>();
        int ssPort = 20000;
        for (String p : profiles) {
            boolean isPlain = "plain".equals(p);
            for (int carrier = 0; carrier < (isPlain ? 1 : 3); carrier++) {
                ShadowUser u = new ShadowUser();
                u.setUsername(p + "-" + carrier);
                u.setSsPort(ssPort++);
                u.setSsPwd("pwd");
                u.setSocksUser("rss-user");
                RssTransport t = new RssTransport();
                t.profile = p;
                if (carrier == 1) {
                    t.udpHop = Boolean.TRUE;
                } else if (carrier == 2) {
                    t.udp2raw = Boolean.TRUE;
                    t.udpMtu = 1280;
                }
                u.transport = t;
                users.add(u);
            }
        }
        conf.shadowUsers = users;

        SocksConfig inbound = new SocksConfig(1080);
        RssTransportPolicy policy = new RssTransportPolicy(conf, inbound);

        Set<SocksConfig> distinctTcp = new HashSet<>();
        Set<SocksConfig> distinctUdp = new HashSet<>();
        for (ShadowUser u : users) {
            SocksConfig tcpCfg = policy.tcp(u, 443);
            SocksConfig udpCfg = policy.udp(u, 443);
            assertTrue(distinctTcp.add(tcpCfg), "TCP SocksConfig collision for " + u.getUsername());
            assertTrue(distinctUdp.add(udpCfg), "UDP SocksConfig collision for " + u.getUsername());

            RssProfile expected = RssProfile.named(u.transport.profile);
            if (expected == RssProfile.PLAIN) {
                assertFalse(tcpCfg.isAdaptiveTcp());
                assertEquals(0, udpCfg.getDailyUdpFeatures());
            } else {
                assertTrue(tcpCfg.isAdaptiveTcp());
                assertEquals(expected.adaptiveId, tcpCfg.getAdaptiveProfile());
                assertEquals(u.transport.udpHop(), tcpCfg.isUdpHop());
                assertEquals(u.transport.udp2raw(), tcpCfg.isUdp2raw());
                assertEquals(u.transport.udpHop(), udpCfg.isUdpHop());
                assertEquals(u.transport.udp2raw(), udpCfg.isUdp2raw());
                assertEquals(u.transport.carrierMode(), tcpCfg.resolveUdpCarrierMode());
                assertEquals(u.transport.carrierMode(), udpCfg.resolveUdpCarrierMode());
                assertNotNull(KcpProfileParams.forProfile(expected));
            }
        }
        assertEquals(13, distinctTcp.size());
        assertEquals(13, distinctUdp.size());

        // Check feature bit separation across enhanced UDP profiles
        RssTransport dailyT = new RssTransport();
        dailyT.profile = "daily";
        RssTransport weakT = new RssTransport();
        weakT.profile = "weak";
        RssTransport gameFecT = new RssTransport();
        gameFecT.profile = "game-fec";
        RssTransport gameRepT = new RssTransport();
        gameRepT.profile = "game-replication";
        assertEquals(RssDatagramHandler.LZ4 | RssDatagramHandler.FEC, dailyT.udpFeatures());
        assertEquals(RssDatagramHandler.LZ4 | RssDatagramHandler.FEC | RssDatagramHandler.WEAK, weakT.udpFeatures());
        assertEquals(RssDatagramHandler.LZ4 | RssDatagramHandler.GAME_FEC, gameFecT.udpFeatures());
        assertEquals(RssDatagramHandler.LZ4 | RssDatagramHandler.GAME, gameRepT.udpFeatures());

        // Check warm pool & lease pool key separation between direct / udpHop / udp2raw and all 4 enhanced profiles
        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 17000), "u", "p");
        Set<TcpWarmPoolKey> warmKeys = new HashSet<>();
        Set<UdpLeasePoolKey> leaseKeys = new HashSet<>();
        for (int profileId = 1; profileId <= 4; profileId++) {
            for (int c = 0; c < 3; c++) {
                boolean hop = c == 1;
                boolean raw = c == 2;
                SocksConfig cfg = new SocksConfig(1080);
                cfg.setAdaptiveTcp(true);
                cfg.setAdaptiveProfile(profileId);
                cfg.setDailyUdpFeatures(1 << profileId);
                cfg.setUdpHop(hop);
                cfg.setUdp2raw(raw);
                cfg.setDailyUdpMtu(1280);
                assertTrue(warmKeys.add(TcpWarmPoolKey.from(ep, cfg, "rss")));
                assertTrue(leaseKeys.add(UdpLeasePoolKey.from(ep, cfg, "rss")));
            }
        }
        assertEquals(12, warmKeys.size());
        assertEquals(12, leaseKeys.size());

        // Verify UpstreamManager enforces udp2raw vs direct compatibility
        SocksConfig directWeak = policy.tcp(users.get(4), 443); // weak-0 (direct)
        SocksConfig rawWeak = policy.tcp(users.get(6), 443);    // weak-2 (udp2raw)
        assertNotEquals(
                RssUpstreamManager.compatibleCapabilityKey(directWeak, true),
                RssUpstreamManager.compatibleCapabilityKey(rawWeak, true));

        UpstreamSupport directUpstream = new UpstreamSupport(ep, null);
        assertTrue(RssUpstreamManager.isCompatibleUpstream(directWeak, directUpstream, true));
        assertFalse(RssUpstreamManager.isCompatibleUpstream(rawWeak, directUpstream, true));
        assertThrows(InvalidException.class, () ->
                RssUpstreamManager.outboundForRoute(rawWeak, inbound, directUpstream, true));

        UpstreamSupport fixedUpstream = new UpstreamSupport(ep, null);
        fixedUpstream.setUdpClient(new InetSocketAddress("127.0.0.1", 17100));
        fixedUpstream.setAdaptiveUdpClient(new InetSocketAddress("127.0.0.1", 17101));
        assertTrue(RssUpstreamManager.isCompatibleUpstream(rawWeak, fixedUpstream, true));
        assertFalse(RssUpstreamManager.isCompatibleUpstream(policy.tcp(users.get(5), 443), fixedUpstream, true)); // weak-1 (udpHop)
    }
}
