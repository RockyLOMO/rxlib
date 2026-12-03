package org.rx.util.rss;

import org.rx.net.rss.profile.RssProfile;
import org.rx.net.rss.udp.RssDatagramHandler;
import org.rx.net.transport.core.path.UdpCarrierMode;

import java.io.Serializable;

/** Per-user policy for the native RSS hop. Fields omitted in YAML inherit the selected profile. */
public final class RssTransport implements Serializable {
    private static final long serialVersionUID = 2L;
    static final RssTransport DEFAULT = new RssTransport();
    public String profile = "plain";
    public Integer fec, tcp, udp;
    public Integer tcpCompressionLevel;
    /** Optional UDP port hopping (mutually exclusive with {@link #udp2raw}; defaults to {@code false}). */
    public Boolean udpHop;
    /** Optional external udp2raw carrier mapping (mutually exclusive with {@link #udpHop}; defaults to {@code false}). */
    public Boolean udp2raw;
    public Integer udpMtu;
    public String handshakeMode;
    public String securityMode;
    /** Business protocol for internal RSS enhanced hop: auto (default), native, or socks5. */
    public String protocol;
    /** Enable 0-RTT warm grant OPEN on enhanced Native protocol (default true; forbidden on plain). */
    public Boolean zeroRtt;
    public RssClientConf.Egress egress;

    boolean udpHop() {
        RssProfile selected = RssProfile.named(profile);
        return selected != null && selected.allowUdpHop && Boolean.TRUE.equals(udpHop);
    }

    boolean udp2raw() {
        RssProfile selected = RssProfile.named(profile);
        return selected != null && selected.allowUdp2raw && Boolean.TRUE.equals(udp2raw);
    }

    UdpCarrierMode carrierMode() {
        RssProfile selected = RssProfile.named(profile);
        if (selected == null) {
            throw new IllegalArgumentException(validationError(null));
        }
        return UdpCarrierMode.resolve(selected == RssProfile.PLAIN,
                Boolean.TRUE.equals(udpHop), Boolean.TRUE.equals(udp2raw));
    }

    static boolean validUdpMtu(Integer mtu) {
        return mtu == null || mtu == 0 || (mtu >= 256 && mtu <= 65507);
    }

    boolean valid() {
        return valid(null);
    }

    boolean valid(org.rx.net.EgressConfig globalEgress) {
        return validationError(globalEgress) == null;
    }

    public String validationError(org.rx.net.EgressConfig globalEgress) {
        if (RssProfile.isLegacyGameName(profile)) {
            return "Legacy profile 'game' has been replaced by 'game-replication' (adaptive copies) "
                    + "and 'game-fec' (RS 2:4); please migrate configuration explicitly";
        }
        RssProfile selected = RssProfile.named(profile);
        if (selected == null) {
            return "Unknown RSS profile '" + profile
                    + "'; allowed values are plain, daily, weak, game-fec, game-replication";
        }
        if (fec != null && fec != selected.fecMask) {
            return "fec mask must match profile " + selected.configName;
        }
        boolean wantHop = Boolean.TRUE.equals(udpHop);
        boolean wantUdp2raw = Boolean.TRUE.equals(udp2raw);
        if (wantHop && wantUdp2raw) {
            return "udpHop and udp2raw are mutually exclusive and cannot both be enabled";
        }
        if (selected == RssProfile.PLAIN && (wantHop || wantUdp2raw)) {
            return "plain profile does not support udpHop or udp2raw";
        }
        String protoNorm = normalizedProtocol();
        if (protoNorm == null) {
            return "Invalid protocol '" + protocol + "'; allowed values are auto, native, socks5";
        }
        if (selected == RssProfile.PLAIN) {
            if ("native".equals(protoNorm)) {
                return "plain profile does not support protocol=native";
            }
            if (Boolean.TRUE.equals(zeroRtt)) {
                return "plain profile does not support zeroRtt=true";
            }
        }
        if (handshakeMode != null) {
            try {
                org.rx.net.HandshakeMode.parse(handshakeMode);
            } catch (IllegalArgumentException e) {
                return "Invalid handshakeMode: " + e.getMessage();
            }
        }
        if (securityMode != null) {
            try {
                org.rx.net.SecurityMode.parse(securityMode);
            } catch (IllegalArgumentException e) {
                return "Invalid securityMode: " + e.getMessage();
            }
        }
        if (egress != null) {
            try {
                egress.toClientEgressConfig(globalEgress);
            } catch (IllegalArgumentException e) {
                return "Invalid egress: " + e.getMessage();
            }
        }
        boolean plain = selected == RssProfile.PLAIN;
        if (!(plain ? inRange(tcp, 3) : tcp == null || tcp == selected.tcpMask)) {
            return "tcp mask is incompatible with profile " + selected.configName;
        }
        if (tcpCompressionLevel != null && (tcpCompressionLevel < 1 || tcpCompressionLevel > 9)) {
            return "tcpCompressionLevel must be 1..9";
        }
        if (!validUdpMtu(udpMtu)) {
            return "udpMtu must be 0 or 256..65507";
        }
        if (!inRange(udp, plain ? 0 : RssDatagramHandler.LZ4)) {
            return "udp must be 0 for plain or 0..1 (LZ4) for enhanced profiles";
        }
        return null;
    }

    String normalizedProtocol() {
        if (protocol == null || protocol.trim().isEmpty()) {
            return "auto";
        }
        String p = protocol.trim().toLowerCase(java.util.Locale.ROOT);
        if ("auto".equals(p) || "native".equals(p) || "socks5".equals(p)) {
            return p;
        }
        return null;
    }

    boolean resolvedZeroRtt() {
        RssProfile selected = RssProfile.named(profile);
        if (selected == null || selected == RssProfile.PLAIN) {
            return false;
        }
        return zeroRtt == null || zeroRtt.booleanValue();
    }

    org.rx.net.HandshakeMode resolveHandshakeMode(org.rx.net.HandshakeMode fallback) {
        if (handshakeMode != null && !handshakeMode.trim().isEmpty()) {
            return org.rx.net.HandshakeMode.parse(handshakeMode);
        }
        return fallback == null ? org.rx.net.HandshakeMode.LIGHTWEIGHT : fallback;
    }

    org.rx.net.SecurityMode resolveSecurityMode(org.rx.net.SecurityMode fallback) {
        if (securityMode != null && !securityMode.trim().isEmpty()) {
            return org.rx.net.SecurityMode.parse(securityMode);
        }
        return fallback == null ? org.rx.net.SecurityMode.FAST : fallback;
    }

    org.rx.net.EgressConfig tcpEgressConfig(org.rx.net.EgressConfig fallback) {
        org.rx.net.EgressConfig base = fallback == null ? org.rx.net.EgressConfig.none() : fallback;
        return egress == null ? base.copy() : egress.toClientEgressConfig(base);
    }

    org.rx.net.EgressCodec tcpEgressCodec(org.rx.net.EgressCodec fallback) {
        org.rx.net.EgressConfig base = org.rx.net.EgressConfig.client(fallback == null ? org.rx.net.EgressCodec.NONE : fallback);
        return egress == null ? base.getTcpCodec() : egress.toClientEgressConfig(base).getTcpCodec();
    }

    private static boolean inRange(Integer value, int max) {
        return value == null || value >= 0 && value <= max;
    }

    int adaptiveProfile() {
        return RssProfile.named(profile).adaptiveId;
    }

    int compressionLevel() {
        return tcpCompressionLevel != null ? tcpCompressionLevel : RssSupport.TCP_COMPRESSION_LEVEL;
    }

    int fec() {
        return fec != null ? fec : RssProfile.named(profile).fecMask;
    }

    int tcp() {
        return tcp != null ? tcp : RssProfile.named(profile).tcpMask;
    }

    int udpFeatures() {
        RssProfile policy = RssProfile.named(profile);
        if (policy == RssProfile.PLAIN) {
            return 0;
        }
        int compression = udp == null ? RssDatagramHandler.LZ4 : udp;
        switch (policy) {
            case GAME_REPLICATION:
                return compression | RssDatagramHandler.GAME;
            case GAME_FEC:
                return compression | RssDatagramHandler.GAME_FEC;
            case WEAK:
                return compression | RssDatagramHandler.FEC | RssDatagramHandler.WEAK;
            case DAILY:
            default:
                return compression | RssDatagramHandler.FEC;
        }
    }

    static int[] cipherPorts() {
        return new int[]{21, 23, 25, 80, 110, 143, 389, 587, 1883, 8080};
    }

    static int[] alreadyEncryptedPorts() {
        return new int[]{22, 443, 465, 636, 853, 989, 990, 993, 995, 3389, 8443, 8883, 9443};
    }

    static int[] udpCipherPorts() {
        return new int[0];
    }

    static boolean validPortLists(int[] cipher, int[] encrypted) {
        return RssTransportPolicy.PortPolicy.validPortLists(cipher, encrypted);
    }
}
