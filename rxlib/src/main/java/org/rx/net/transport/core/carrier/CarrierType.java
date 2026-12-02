package org.rx.net.transport.core.carrier;

/**
 * Underlying UDP carrier types managed by {@link TransportCarrierManager} (C1–C5).
 */
public enum CarrierType {
    DIRECT("direct"),
    PORT_HOPPING("port-hopping"),
    EXTERNAL_UDP2RAW("external-udp2raw");

    public final String wireName;

    CarrierType(String wireName) {
        this.wireName = wireName;
    }

    public static CarrierType parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return DIRECT;
        }
        String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("direct".equals(norm)) {
            return DIRECT;
        }
        if ("port-hopping".equals(norm) || "udp-hop".equals(norm) || "udphop".equals(norm)) {
            return PORT_HOPPING;
        }
        if ("external-udp2raw".equals(norm) || "udp2raw".equals(norm)) {
            return EXTERNAL_UDP2RAW;
        }
        throw new IllegalArgumentException("Unknown CarrierType: " + raw);
    }
}
