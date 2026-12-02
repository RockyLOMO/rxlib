package org.rx.net.transport.core.carrier;

import java.io.Serializable;

/**
 * Serializable status snapshot for {@code carrierStatus} RPC and operational diagnostics (C5).
 */
public final class CarrierStatusSnapshot implements Serializable {
    private static final long serialVersionUID = 1L;

    public final String carrierType;
    public final String state;
    public final int activeLeases;
    public final int processStarts;
    public final int listenPort;
    public final int targetUdpPort;
    public final int hopPortFirst;
    public final int hopPortLast;
    public final String rawMode;
    public final String cipherMode;
    public final String authMode;
    public final String lastError;

    public CarrierStatusSnapshot(String carrierType, String state, int activeLeases, int processStarts,
                                 int listenPort, int targetUdpPort, int hopPortFirst, int hopPortLast,
                                 String rawMode, String cipherMode, String authMode, String lastError) {
        this.carrierType = carrierType;
        this.state = state;
        this.activeLeases = activeLeases;
        this.processStarts = processStarts;
        this.listenPort = listenPort;
        this.targetUdpPort = targetUdpPort;
        this.hopPortFirst = hopPortFirst;
        this.hopPortLast = hopPortLast;
        this.rawMode = rawMode;
        this.cipherMode = cipherMode;
        this.authMode = authMode;
        this.lastError = lastError;
    }

    @Override
    public String toString() {
        return "CarrierStatusSnapshot{type=" + carrierType + ", state=" + state
                + ", activeLeases=" + activeLeases + ", listenPort=" + listenPort
                + ", targetUdpPort=" + targetUdpPort + ", hop=" + hopPortFirst + "-" + hopPortLast
                + ", rawMode=" + rawMode + ", cipherMode=" + cipherMode + ", authMode=" + authMode + '}';
    }
}
