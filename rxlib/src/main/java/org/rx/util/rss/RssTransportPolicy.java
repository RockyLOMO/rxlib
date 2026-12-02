package org.rx.util.rss;

import org.rx.core.Sys;
import org.rx.net.EgressConfig;
import org.rx.net.HandshakeMode;
import org.rx.net.SecurityMode;
import org.rx.net.TransportFlags;
import org.rx.net.rss.udp.RssDatagramHandler;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.TrafficUser;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-generation compiled transport and port policy for RSS outbound connections.
 * Consolidates protocol-specific port validation/lookup and shared prebuilt {@link SocksConfig} caches
 * so routing hot paths never allocate, copy, or sort port/config structures.
 */
final class RssTransportPolicy {
    private final Map<String, Routes> users = new LinkedHashMap<>();
    private final Routes defaults;
    private final PortPolicy tcpPorts;
    private final PortPolicy udpPorts;

    RssTransportPolicy(RssClientConf conf, SocksConfig inbound) {
        tcpPorts = new PortPolicy(conf.tcpCipherPorts, conf.tcpCodecBypassPorts);
        udpPorts = new PortPolicy(conf.udpCipherPorts, conf.udpCodecBypassPorts);
        SocksConfig base = RssClient.createOutboundConfig(conf, inbound);
        Map<TcpProfileKey, SocksConfig> tcpCache = new LinkedHashMap<>();
        Map<TcpProfileKey, SocksConfig> udpCache = new LinkedHashMap<>();
        udpCache.put(new TcpProfileKey(udpCacheBits(0, false, 0, false, false,
                base.getUdpMtu(), base.getDailyUdpMtu(), base.effectiveSecurityMode(), "auto", false),
                base.effectiveClientEgressConfig()), base);
        defaults = new Routes(RssTransport.DEFAULT, conf.udpMtu, base, tcpCache, udpCache);
        if (conf.shadowUsers != null) {
            for (ShadowUser u : conf.shadowUsers) {
                if (u.transport != null) {
                    users.put(u.getUsername(), new Routes(u.transport, conf.udpMtu, base, tcpCache, udpCache));
                }
            }
        }
    }

    private Routes routes(TrafficUser user) {
        return user instanceof ShadowUser ? users.getOrDefault(user.getUsername(), defaults) : defaults;
    }

    SocksConfig tcp(TrafficUser user, int port) {
        Routes r = routes(user);
        switch (tcpPorts.select(port)) {
            case PROTECTED:
                return r.protectedTcp;
            case BYPASS:
                return r.passthrough;
            default:
                return r.tcp;
        }
    }

    SocksConfig udp(TrafficUser user, int port) {
        Routes r = routes(user);
        switch (udpPorts.select(port)) {
            case PROTECTED:
                return r.protectedUdp;
            case BYPASS:
                return r.udpPassthrough;
            default:
                return r.udp;
        }
    }

    private static int protocolCode(String mode) {
        if ("native".equalsIgnoreCase(mode)) {
            return 1;
        }
        if ("socks5".equalsIgnoreCase(mode)) {
            return 2;
        }
        return 0;
    }

    private static long udpCacheBits(int features, boolean adaptive, int profile, boolean hop, boolean udp2raw,
                                     int udpMtu, int dailyUdpMtu, SecurityMode sec,
                                     String protocolMode, boolean zeroRtt) {
        return (features & 63L)
                | (hop ? (1L << 6) : 0L)
                | (udp2raw ? (1L << 7) : 0L)
                | ((udpMtu & 0xFFFFL) << 8)
                | ((dailyUdpMtu & 0xFFFFL) << 24)
                | (adaptive ? (1L << 40) : 0L)
                | ((profile & 0xFL) << 41)
                | (((long) (sec == null ? 0 : sec.ordinal()) & 0x7L) << 45)
                | (((long) protocolCode(protocolMode) & 0x3L) << 48)
                | (zeroRtt ? (1L << 50) : 0L);
    }

    /** Immutable, protocol-specific codec selection. Port lookups run only while resolving a route. */
    static final class PortPolicy {
        enum Codec { DEFAULT, PROTECTED, BYPASS }

        private final int[] protectedPorts;
        private final int[] bypassPorts;

        PortPolicy(int[] protectedPorts, int[] bypassPorts) {
            this.protectedPorts = sortedDistinct(protectedPorts);
            this.bypassPorts = sortedDistinct(bypassPorts);
            if (Arrays.binarySearch(this.protectedPorts, SocksRpcContract.DNS_PORT) >= 0
                    || Arrays.binarySearch(this.bypassPorts, SocksRpcContract.DNS_PORT) >= 0) {
                throw new IllegalArgumentException("DNS port 53 is reserved for RssDnsInterceptor");
            }
            for (int port : this.protectedPorts) {
                if (Arrays.binarySearch(this.bypassPorts, port) >= 0) {
                    throw new IllegalArgumentException("RSS codec bypass overlaps protected port " + port);
                }
            }
        }

        static boolean validPortLists(int[] protectedPorts, int[] bypassPorts) {
            if (!SocksConfig.validCipherPorts(protectedPorts) || !SocksConfig.validCipherPorts(bypassPorts)) {
                return false;
            }
            int[] sortedProtected = Arrays.stream(protectedPorts).sorted().distinct().toArray();
            int[] sortedBypass = Arrays.stream(bypassPorts).sorted().distinct().toArray();
            if (Arrays.binarySearch(sortedProtected, SocksRpcContract.DNS_PORT) >= 0
                    || Arrays.binarySearch(sortedBypass, SocksRpcContract.DNS_PORT) >= 0) {
                return false;
            }
            for (int port : sortedProtected) {
                if (Arrays.binarySearch(sortedBypass, port) >= 0) {
                    return false;
                }
            }
            return true;
        }

        Codec select(int port) {
            if (Arrays.binarySearch(protectedPorts, port) >= 0) {
                return Codec.PROTECTED;
            }
            return Arrays.binarySearch(bypassPorts, port) >= 0 ? Codec.BYPASS : Codec.DEFAULT;
        }

        private static int[] sortedDistinct(int[] ports) {
            if (!SocksConfig.validCipherPorts(ports)) {
                throw new IllegalArgumentException("RSS ports must be in 1..65535");
            }
            return Arrays.stream(ports).sorted().distinct().toArray();
        }
    }

    private static final class TcpProfileKey {
        final long bits;
        final EgressConfig egress;

        TcpProfileKey(long bits, EgressConfig egress) {
            this.bits = bits;
            this.egress = egress;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TcpProfileKey)) return false;
            TcpProfileKey that = (TcpProfileKey) o;
            return bits == that.bits && (egress == null ? that.egress == null : egress.equals(that.egress));
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(bits) + (egress == null ? 0 : egress.hashCode());
        }
    }

    private static final class Routes {
        final SocksConfig tcp, protectedTcp, passthrough, udp, protectedUdp, udpPassthrough;

        Routes(RssTransport policy, Integer globalUdpMtu, SocksConfig base,
               Map<TcpProfileKey, SocksConfig> tcpCache, Map<TcpProfileKey, SocksConfig> udpCache) {
            if (!policy.valid()) {
                throw new IllegalArgumentException("Invalid RSS user transport");
            }
            boolean adaptive = (policy.fec() & 2) != 0;
            boolean hop = policy.udpHop();
            boolean udp2raw = policy.udp2raw();
            int mask = policy.tcp();
            Integer explicitMtu = policy.udpMtu != null ? policy.udpMtu : globalUdpMtu;
            int tcpUdpMtu = explicitMtu != null ? explicitMtu : base.getDailyUdpMtu();
            tcp = tcpConfig(base, tcpCache, mask, adaptive, policy, tcpUdpMtu);
            // Protected services may mix secrets and remote input. Compress here only on explicit PSK+zlib policy.
            int protectedMask = policy.tcp != null && mask == 3 ? 3 : 2;
            protectedTcp = tcpConfig(base, tcpCache, protectedMask, adaptive, policy, tcpUdpMtu);
            passthrough = tcpConfig(base, tcpCache, 0, adaptive, policy, tcpUdpMtu);
            int features = policy.udpFeatures();
            udp = udpConfig(base, udpCache, features, adaptive, policy, explicitMtu, false);
            protectedUdp = udpConfig(base, udpCache, features | RssDatagramHandler.AES, adaptive, policy, explicitMtu, true);
            udpPassthrough = udpConfig(base, udpCache,
                    features & ~(RssDatagramHandler.LZ4 | RssDatagramHandler.AES), adaptive, policy, explicitMtu, false);
        }

        private static SocksConfig udpConfig(SocksConfig base, Map<TcpProfileKey, SocksConfig> udpCache,
                                             int features, boolean adaptive, RssTransport policy,
                                             Integer explicitMtu, boolean forceEncrypted) {
            boolean hop = policy.udpHop();
            boolean udp2raw = policy.udp2raw();
            int profile = adaptive ? policy.adaptiveProfile() : 0;
            int passthroughMtu = features == 0 ? (explicitMtu != null ? Math.max(0, explicitMtu) : 0) : 0;
            int tunnelMtu = features != 0
                    ? (explicitMtu != null ? Math.max(0, explicitMtu) : SocksConfig.DEFAULT_DAILY_UDP_MTU)
                    : base.getDailyUdpMtu();
            SecurityMode sec = adaptive ? policy.resolveSecurityMode(base.effectiveSecurityMode()) : base.effectiveSecurityMode();
            if (adaptive && forceEncrypted && sec == SecurityMode.NONE) {
                sec = SecurityMode.FAST;
            }
            EgressConfig egress = adaptive
                    ? policy.tcpEgressConfig(base.effectiveClientEgressConfig())
                    : base.effectiveClientEgressConfig();
            String protoMode = adaptive ? policy.normalizedProtocol() : "socks5";
            boolean zeroRtt = adaptive && policy.resolvedZeroRtt();
            TcpProfileKey key = new TcpProfileKey(
                    udpCacheBits(features, adaptive, profile, hop, udp2raw, passthroughMtu, tunnelMtu, sec, protoMode, zeroRtt),
                    egress);
            SocksConfig cached = udpCache.get(key);
            if (cached == null) {
                SocksConfig c = Sys.deepClone(base);
                c.setDailyUdpFeatures(features);
                c.setAdaptiveTcp(adaptive);
                c.setAdaptiveProfile(profile);
                c.setUdpHop(hop);
                c.setUdp2raw(udp2raw);
                c.setUdpMtu(passthroughMtu);
                c.setDailyUdpMtu(tunnelMtu);
                c.setNativeProtocolMode(protoMode);
                c.setNativeZeroRtt(zeroRtt);
                if (adaptive) {
                    c.setSecurityMode(sec);
                    c.setEgressConfig(egress);
                }
                udpCache.put(key, cached = c);
            }
            return cached;
        }

        private static SocksConfig tcpConfig(SocksConfig base, Map<TcpProfileKey, SocksConfig> cache,
                                             int mask, boolean adaptive, RssTransport policy, int tcpUdpMtu) {
            boolean hop = policy.udpHop();
            boolean udp2raw = policy.udp2raw();
            int profile = adaptive ? policy.adaptiveProfile() : 0;
            int level = (mask & 1) == 0 ? 0 : policy.compressionLevel();
            HandshakeMode handshake = policy.resolveHandshakeMode(base.effectiveHandshakeMode());
            SecurityMode sec = policy.resolveSecurityMode(base.effectiveSecurityMode());
            EgressConfig egress = policy.tcpEgressConfig(base.effectiveClientEgressConfig());
            String protoMode = adaptive ? policy.normalizedProtocol() : "socks5";
            boolean zeroRtt = adaptive && policy.resolvedZeroRtt();
            // 4-bit profile ID (bits 4..7), carrier flags in bits 12..13, protocol/zeroRtt in bits 35..37.
            long bits = (mask & 0x7L)
                    | (adaptive ? (1L << 3) : 0L)
                    | ((profile & 0xFL) << 4)
                    | ((level & 0xFL) << 8)
                    | (hop ? (1L << 12) : 0L)
                    | (udp2raw ? (1L << 13) : 0L)
                    | ((tcpUdpMtu & 0x1FFFFL) << 14)
                    | ((long) handshake.ordinal() << 31)
                    | ((long) sec.ordinal() << 33)
                    | (((long) protocolCode(protoMode) & 0x3L) << 35)
                    | (zeroRtt ? (1L << 37) : 0L);
            TcpProfileKey key = new TcpProfileKey(bits, egress);
            SocksConfig cached = cache.get(key);
            if (cached == null) {
                SocksConfig c = Sys.deepClone(base);
                c.setAdaptiveTcp(adaptive);
                c.setAdaptiveProfile(profile);
                c.setDailyUdpMtu(tcpUdpMtu);
                c.setUdpHop(hop);
                c.setUdp2raw(udp2raw);
                c.setNativeProtocolMode(protoMode);
                c.setNativeZeroRtt(zeroRtt);
                c.setHandshakeMode(handshake);
                c.setSecurityMode(sec);
                c.setEgressConfig(egress);
                if (level != 0) {
                    c.setTcpCompressionLevel(level);
                }
                TransportFlags protection = (mask & 2) != 0 ? TransportFlags.RSS_PSK_AES : TransportFlags.NONE;
                c.setTransportFlags(protection.flags((mask & 1) != 0 ? TransportFlags.COMPRESS_BOTH : TransportFlags.NONE));
                cache.put(key, cached = c);
            }
            return cached;
        }
    }
}
