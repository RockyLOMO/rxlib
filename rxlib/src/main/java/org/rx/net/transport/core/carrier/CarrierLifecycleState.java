package org.rx.net.transport.core.carrier;

/**
 * Explicit lifecycle state machine for managed Transport Core carriers (C4).
 */
public enum CarrierLifecycleState {
    DISABLED,
    STARTING,
    READY,
    RECOVERING,
    DRAINING,
    CLOSED
}
