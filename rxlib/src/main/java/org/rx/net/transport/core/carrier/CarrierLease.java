package org.rx.net.transport.core.carrier;

import java.io.Serializable;

/**
 * Authenticated lease DTO issued by the server's {@link TransportCarrierManager} over encrypted FAST RPC (C2/C5).
 *
 * <p>{@link #carrierKey} is transmitted strictly over authenticated encrypted FAST RPC and is NEVER included
 * in {@link #toString()} or log output; on disk it is written only to an owner-only ({@code 0600}) temp config
 * file that is deleted when the managed carrier stops.</p>
 */
public final class CarrierLease implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final String FORCED_CIPHER_MODE = "none";

    private final String leaseId;
    private final String carrierType;
    private final String remoteHost;
    private final int remotePort;
    private final int hopPortFirst;
    private final int hopPortLast;
    private final String rawMode;
    private final String cipherMode;
    private final String authMode;
    private final long issuedAtEpochSec;
    private final long expiresAtEpochSec;
    private final int generation;
    private final long serverInstanceId;
    private String carrierKey;

    public CarrierLease(String leaseId, String carrierType, String remoteHost, int remotePort,
                        int hopPortFirst, int hopPortLast, String rawMode, String cipherMode, String authMode,
                        long issuedAtEpochSec, long expiresAtEpochSec, int generation, long serverInstanceId,
                        String carrierKey) {
        if (cipherMode != null && !FORCED_CIPHER_MODE.equalsIgnoreCase(cipherMode)) {
            throw new IllegalArgumentException("Managed external udp2raw carrier MUST use cipherMode=none");
        }
        this.leaseId = leaseId;
        this.carrierType = carrierType;
        this.remoteHost = remoteHost;
        this.remotePort = remotePort;
        this.hopPortFirst = hopPortFirst;
        this.hopPortLast = hopPortLast;
        this.rawMode = rawMode;
        this.cipherMode = FORCED_CIPHER_MODE;
        this.authMode = authMode;
        this.issuedAtEpochSec = issuedAtEpochSec;
        this.expiresAtEpochSec = expiresAtEpochSec;
        this.generation = generation;
        this.serverInstanceId = serverInstanceId;
        this.carrierKey = carrierKey;
    }

    public String getLeaseId() {
        return leaseId;
    }

    public String getCarrierType() {
        return carrierType;
    }

    public String getRemoteHost() {
        return remoteHost;
    }

    public int getRemotePort() {
        return remotePort;
    }

    public int getHopPortFirst() {
        return hopPortFirst;
    }

    public int getHopPortLast() {
        return hopPortLast;
    }

    public String getRawMode() {
        return rawMode;
    }

    public String getCipherMode() {
        return FORCED_CIPHER_MODE;
    }

    public String getAuthMode() {
        return authMode;
    }

    public long getIssuedAtEpochSec() {
        return issuedAtEpochSec;
    }

    public long getExpiresAtEpochSec() {
        return expiresAtEpochSec;
    }

    public int getGeneration() {
        return generation;
    }

    public long getServerInstanceId() {
        return serverInstanceId;
    }

    public String getCarrierKey() {
        return carrierKey;
    }

    public boolean isExpired(long nowEpochSec) {
        return nowEpochSec >= expiresAtEpochSec;
    }

    public void wipeSecret() {
        this.carrierKey = null;
    }

    @Override
    public String toString() {
        return "CarrierLease{leaseId='" + leaseId + "', type=" + carrierType
                + ", remotePort=" + remotePort
                + ", hop=" + hopPortFirst + "-" + hopPortLast
                + ", rawMode=" + rawMode + ", cipherMode=" + cipherMode
                + ", authMode=" + authMode + ", exp=" + expiresAtEpochSec
                + ", gen=" + generation + '}';
    }
}
