package org.rx.net.rss.profile;

/**
 * Fixed five-profile RSS transport contract (§2).
 *
 * <ul>
 *   <li>{@code plain} (id 0): native TCP + native UDP, unchanged wire, forbids udpHop and udp2raw.</li>
 *   <li>{@code daily} (id 1): KCP reliable UDP + adaptive XOR FEC.</li>
 *   <li>{@code weak} (id 2): KCP reliable UDP + UDPspeeder RS FEC (20:10 / 10:5 / 8ms).</li>
 *   <li>{@code game-fec} (id 3): KCP low-latency reliable UDP + UDPspeeder RS FEC (2:4 / 1ms).</li>
 *   <li>{@code game-replication} (id 4): KCP low-latency reliable UDP + adaptive 1-3x replication.</li>
 * </ul>
 * Legacy {@code "game"} is intentionally NOT kept as a sixth profile; configs must migrate explicitly
 * to {@code game-replication} or {@code game-fec}.
 */
public enum RssProfile {
    PLAIN(RssProfile.PLAIN_ID, "plain", 0, 0, 64, false, false),
    DAILY(RssProfile.DAILY_ID, "daily", 3, 1, 256, true, true),
    WEAK(RssProfile.WEAK_ID, "weak", 3, 1, 512, true, true),
    GAME_FEC(RssProfile.GAME_FEC_ID, "game-fec", 3, 1, 256, true, true),
    GAME_REPLICATION(RssProfile.GAME_REPLICATION_ID, "game-replication", 2, 1, 256, true, true);

    public static final int PLAIN_ID = 0;
    public static final int DAILY_ID = 1;
    public static final int WEAK_ID = 2;
    public static final int GAME_FEC_ID = 3;
    public static final int GAME_REPLICATION_ID = 4;

    public final int adaptiveId;
    public final String configName;
    public final String metricTag;
    public final int fecMask;
    public final int tcpMask;
    public final int maxWindow;
    public final boolean allowUdpHop;
    public final boolean allowUdp2raw;

    RssProfile(int adaptiveId, String configName, int fecMask, int tcpMask,
               int maxWindow, boolean allowUdpHop, boolean allowUdp2raw) {
        this.adaptiveId = adaptiveId;
        this.configName = configName;
        this.metricTag = "profile=" + configName;
        this.fecMask = fecMask;
        this.tcpMask = tcpMask;
        this.maxWindow = maxWindow;
        this.allowUdpHop = allowUdpHop;
        this.allowUdp2raw = allowUdp2raw;
    }

    public boolean isEnhanced() {
        return this != PLAIN;
    }

    public boolean isGame() {
        return this == GAME_FEC || this == GAME_REPLICATION;
    }

    public static boolean isLegacyGameName(String name) {
        return name != null && "game".equalsIgnoreCase(name.trim());
    }

    public static RssProfile named(String name) {
        if (name == null) {
            return null;
        }
        switch (name) {
            case "plain":
                return PLAIN;
            case "daily":
                return DAILY;
            case "weak":
                return WEAK;
            case "game-fec":
                return GAME_FEC;
            case "game-replication":
                return GAME_REPLICATION;
            default:
                return null;
        }
    }

    public static RssProfile byId(int id) {
        switch (id) {
            case PLAIN_ID:
                return PLAIN;
            case DAILY_ID:
                return DAILY;
            case WEAK_ID:
                return WEAK;
            case GAME_FEC_ID:
                return GAME_FEC;
            case GAME_REPLICATION_ID:
                return GAME_REPLICATION;
            default:
                throw new IllegalArgumentException("Unknown RSS profile ID: " + id);
        }
    }

    public static RssProfile negotiated(int id) {
        switch (id) {
            case DAILY_ID:
                return DAILY;
            case WEAK_ID:
                return WEAK;
            case GAME_FEC_ID:
                return GAME_FEC;
            case GAME_REPLICATION_ID:
                return GAME_REPLICATION;
            default:
                throw new IllegalArgumentException("Unknown or non-negotiable RSS enhanced profile ID: " + id);
        }
    }

    public static String tagForId(int id) {
        switch (id) {
            case PLAIN_ID:
                return PLAIN.metricTag;
            case DAILY_ID:
                return DAILY.metricTag;
            case WEAK_ID:
                return WEAK.metricTag;
            case GAME_FEC_ID:
                return GAME_FEC.metricTag;
            case GAME_REPLICATION_ID:
                return GAME_REPLICATION.metricTag;
            default:
                return "profile=unknown-" + id;
        }
    }
}
