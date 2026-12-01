/*
 * Derived from skywind3000/kcp (ikcp.h IKCPOPS)
 * Upstream commit: b1a7a2101dcbb96017681a500d6b82bbe5a88766
 * Upstream license: MIT License
 * Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
 *
 * Modifications for rxlib:
 * - Java 8 interface for pluggable KCP congestion control and pacing hooks.
 */
package org.rx.net.transport.core.internal.vendor.kcp;

/**
 * Pluggable congestion control operations matching upstream {@code struct IKCPOPS}.
 */
public interface KcpCongestionControl {
    String name();

    default boolean init(KcpCore kcp) {
        return true;
    }

    default void release(KcpCore kcp) {
    }

    default void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
    }

    default void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {
    }

    default void onTimeout(KcpCore kcp, int priorCwnd) {
    }

    default void onTick(KcpCore kcp) {
    }

    default void onAppLimited(KcpCore kcp, int inflight) {
    }

    default void onRtt(KcpCore kcp, int rtt) {
    }

    default void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
    }

    default void onPacketAcked(KcpCore kcp, int sn, int ts, int len, int rtt, int xmit) {
    }

    /**
     * Returns bytes allowed to send during the current flush, or {@code -1} if pacing is disabled.
     */
    default int pacingBudget(KcpCore kcp) {
        return -1;
    }
}
