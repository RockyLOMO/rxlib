package org.rx.net.transport.core.path;

/**
 * Mutually exclusive transport path state machine (§5).
 */
public enum PathState {
    UDP_CONNECTING,
    UDP_ACTIVE,
    UDP_SUSPECT,
    TCP_PREPARE,
    TCP_ACTIVE,
    UDP_PREPARE,
    CLOSED;

    public boolean isUdpDataPath() {
        return this == UDP_ACTIVE || this == UDP_SUSPECT;
    }

    public boolean isTcpDataPath() {
        return this == TCP_ACTIVE;
    }

    public boolean isSwitching() {
        return this == TCP_PREPARE || this == UDP_PREPARE;
    }
}
