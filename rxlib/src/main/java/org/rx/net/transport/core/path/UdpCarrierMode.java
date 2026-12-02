package org.rx.net.transport.core.path;

/**
 * Outer UDP carrier selection for enhanced RSS profiles (§2.1).
 * {@code UDP_HOP} and {@code UDP2RAW} are strictly mutually exclusive.
 */
public enum UdpCarrierMode {
    DIRECT(0, "direct"),
    UDP_HOP(1, "udp-hop"),
    UDP2RAW(2, "udp2raw");

    public final int wireId;
    public final String tagName;

    UdpCarrierMode(int wireId, String tagName) {
        this.wireId = wireId;
        this.tagName = tagName;
    }

    public static UdpCarrierMode fromWireId(int id) {
        switch (id) {
            case 0:
                return DIRECT;
            case 1:
                return UDP_HOP;
            case 2:
                return UDP2RAW;
            default:
                throw new IllegalArgumentException("Unknown UdpCarrierMode wireId: " + id);
        }
    }

    /**
     * Validates and resolves carrier mode from independent {@code udpHop} and {@code udp2raw} flags.
     *
     * @throws IllegalArgumentException if both flags are true or if {@code plainProfile} enables either.
     */
    public static UdpCarrierMode resolve(boolean plainProfile, boolean udpHop, boolean udp2raw) {
        if (udpHop && udp2raw) {
            throw new IllegalArgumentException("udpHop and udp2raw are mutually exclusive and cannot both be enabled");
        }
        if (plainProfile && (udpHop || udp2raw)) {
            throw new IllegalArgumentException("plain profile does not support udpHop or udp2raw");
        }
        if (udpHop) {
            return UDP_HOP;
        }
        if (udp2raw) {
            return UDP2RAW;
        }
        return DIRECT;
    }
}
