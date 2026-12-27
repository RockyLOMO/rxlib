package org.rx.net.transport.core.multiplex;

import io.netty.channel.Channel;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;

/**
 * Generic outer carrier adapter for Native v4 multiplexed sessions (e.g., SOCKS5 UDP_ASSOCIATE + CONNECT).
 * Keeps Transport Core free of SOCKS5 or business-specific types while ensuring carrier preparation,
 * cancellation, late-lease cleanup, and TCP fallback tunneling stay strictly aligned.
 */
public interface MultiplexCarrierAdapter {
    interface UdpCarrierHandle {
        /** Completes once the outer UDP carrier is ready to relay packets to {@code targetPeer}. */
        CompletableFuture<Void> readyFuture();

        /** Idempotent cancellation/cleanup; must abort in-flight setup and close any late-arriving lease. */
        void close();
    }

    /**
     * Installs outer UDP encapsulation onto {@code udpChannel} and initiates carrier setup with the given timeout.
     * Implementations must NOT emit packets before {@link UdpCarrierHandle#readyFuture()} completes.
     */
    UdpCarrierHandle prepareUdp(Channel udpChannel, InetSocketAddress targetPeer, int outerMtu, long timeoutMillis);

    /**
     * Installs outer TCP tunneling (e.g., SOCKS5 CONNECT) at the head of {@code tcpChannel}'s pipeline.
     * Applies equally to cold TCP fallback and hot {@code TCP_BIND} reconnects.
     */
    void installTcp(Channel tcpChannel, InetSocketAddress targetPeer, int connectTimeoutMillis);

    /** Non-secret stable identity included in {@link MultiplexSessionConfig.SessionPoolKey}. */
    String carrierIdentityKey();

    /** Outer UDP envelope bytes to deduct ONCE from the configured MTU before deriving KCP/FEC payload sizes. */
    int outerUdpHeaderBytes(InetSocketAddress targetPeer);
}
