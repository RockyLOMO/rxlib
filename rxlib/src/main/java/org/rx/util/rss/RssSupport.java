package org.rx.util.rss;

import io.netty.channel.Channel;
import org.rx.codec.CodecUtil;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressConfig;
import org.rx.net.OptimalSettings;
import org.rx.net.SecurityMode;
import org.rx.net.http.HttpClient;
import org.rx.net.socks.RssSocksCarrier;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.UdpManager;
import org.rx.net.transport.core.FrameMemoryBudget;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.multiplex.MultiplexCarrierAdapter;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import lombok.extern.slf4j.Slf4j;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
public final class RssSupport {
    public static final String RPC_SERVICE_ID = "rpc/1";
    public static final OptimalSettings OUT_OPS = new OptimalSettings((int) (640 * 0.8), 150, 60, 1000, OptimalSettings.Mode.LOW_LATENCY);
    public static final OptimalSettings IN_OPS = null;
    public static final OptimalSettings SS_IN_OPS = new OptimalSettings((int) (1024 * 0.8), 30, 200, 2000, OptimalSettings.Mode.BALANCED);
    public static final int TCP_COMPRESSION_LEVEL = 3;
    public static final String ENV_RSS_RPC_AUTH_SECRET = "RSS_RPC_AUTH_SECRET";

    private static final byte[] RPC_AUTH_DERIVE_DOMAIN = "rxlib-rss-rpc-fast-transport-v1".getBytes(StandardCharsets.UTF_8);

    public static final Set<String> RSS_RPC_SENSITIVE_METHODS = Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "observeWowEndpoint",
            "getObservedPublicIp",
            "openUdpRelayGroup",
            "addUdpRelays",
            "removeUdpRelay",
            "heartbeatUdpRelayGroup",
            "closeUdpRelayGroup",
            "resetUdpRelay",
            "claimUdpRelay",
            "fakeEndpoint",
            "addWhiteList",
            "queryDnsRecord",
            "capabilities",
            "openUdp2rawTunnel",
            "heartbeatUdp2rawTunnel",
            "closeUdp2rawTunnel",
            "issueNativeGrant",
            "acquireCarrierLease",
            "renewCarrierLease",
            "releaseCarrierLease",
            "carrierStatus"
    )));

    /** /hf 等复用，避免每次 new HttpClient */
    static final HttpClient MAIN_HTTP_CLIENT = new HttpClient();

    private RssSupport() {
    }

    /**
     * Resolves the non-public FAST transport authSecret for RSS private RPC control plane.
     * Priority: explicit rpcAuthSecret > RSS_RPC_AUTH_SECRET env > domain-separated HMAC-SHA256(username, password).
     * Never falls back to public rx.yml defaults; fails closed when no non-empty secret material is present.
     */
    public static String resolveRpcAuthSecret(String explicitSecret, String shadowUsername, String shadowPassword) {
        if (explicitSecret != null) {
            String trimmed = explicitSecret.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("RSS RPC authSecret cannot be blank");
            }
            return trimmed;
        }
        String envSecret = System.getenv(ENV_RSS_RPC_AUTH_SECRET);
        if (envSecret != null && !envSecret.trim().isEmpty()) {
            return envSecret.trim();
        }
        if (shadowPassword == null || shadowPassword.isEmpty()) {
            throw new IllegalArgumentException(
                    "RSS RPC FAST transport requires non-empty rpcAuthSecret or non-empty upstream/shadowUser password");
        }
        return deriveRpcAuthSecret(shadowUsername, shadowPassword);
    }

    public static boolean hasRpcAuthMaterial(String explicitSecret, String shadowPassword) {
        if (explicitSecret != null) {
            return !explicitSecret.trim().isEmpty();
        }
        String envSecret = System.getenv(ENV_RSS_RPC_AUTH_SECRET);
        if (envSecret != null && !envSecret.trim().isEmpty()) {
            return true;
        }
        return shadowPassword != null && !shadowPassword.isEmpty();
    }

    public static String deriveRpcAuthSecret(String username, String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Cannot derive RSS RPC authSecret from empty password");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(RPC_AUTH_DERIVE_DOMAIN, "HmacSHA256"));
            if (username != null && !username.isEmpty()) {
                mac.update(username.getBytes(StandardCharsets.UTF_8));
            }
            mac.update((byte) 0);
            mac.update(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(mac.doFinal());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to derive RSS RPC transport authSecret", e);
        }
    }

    /** Validates non-blank UTF-8 peerId within 1..64 bytes without truncating distinct identities. */
    public static String validateRpcClientPeerId(String peerId) {
        if (peerId == null || peerId.trim().isEmpty()) {
            throw new IllegalArgumentException("RSS RPC peerId cannot be blank");
        }
        int utf8Len = peerId.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Len < 1 || utf8Len > 64) {
            throw new IllegalArgumentException("RSS RPC peerId UTF-8 length must be 1..64 bytes, got " + utf8Len);
        }
        return peerId;
    }

    /** Builds a Native v4 reliable-stream TransportConfig for RSS RPC server binding UDP+TCP on {@code rpcPort}. */
    public static TransportConfig buildRssRpcServerTransport(int rpcPort, String explicitRpcAuthSecret,
                                                             String shadowUsername, String shadowPassword,
                                                             EgressConfig egressConfig) {
        TransportConfig tc = TransportConfig.reliableServer(rpcPort);
        tc.setServiceId(RPC_SERVICE_ID);
        tc.setPeerId("rss-server:" + rpcPort);
        tc.setAuthSecret(resolveRpcAuthSecret(explicitRpcAuthSecret, shadowUsername, shadowPassword));
        tc.setEgressConfig(egressConfig != null ? egressConfig.copy() : EgressConfig.none());
        tc.setOutboundFrameBudget(FrameMemoryBudget.GLOBAL_OUTBOUND);
        tc.setInboundFrameBudget(FrameMemoryBudget.GLOBAL_INBOUND);
        tc.setRecoveryMemoryBudget(RecoveryMemoryBudget.GLOBAL);
        tc.getTcpServerConfig().setConnectTimeoutMillis(SocksRpcContract.FAKE_RECOVER_RPC_TIMEOUT_MILLIS);
        tc.validateSecurity(true, false);
        return tc;
    }

    /** Convenience builder for direct RSS RPC client tests and standalone callers. */
    public static TransportConfig buildRssRpcClientTransport(InetSocketAddress rpcEndpoint,
                                                             String rpcAuthSecret,
                                                             String clientPeerId) {
        return buildRssRpcClientTransport(rpcEndpoint, null, false, null, rpcAuthSecret,
                EgressConfig.none(), clientPeerId, "pooled", null, 0L, null);
    }

    /** Builds a Native v4 reliable-stream TransportConfig for RSS RPC pooled or stateful event clients. */
    public static TransportConfig buildRssRpcClientTransport(InetSocketAddress rpcEndpoint,
                                                             InetSocketAddress rpcUdpEndpoint,
                                                             boolean udpClientRoute,
                                                             AuthenticEndpoint outer,
                                                             String rpcAuthSecret,
                                                             EgressConfig routeEgress,
                                                             String clientPeerId,
                                                             String roleTag,
                                                             String routeId,
                                                             long configGeneration,
                                                             MultiplexSessionPool parentSessionPool) {
        TransportConfig tc = TransportConfig.reliableClient(rpcEndpoint);
        applyRpcTransport(tc, rpcEndpoint, rpcUdpEndpoint, udpClientRoute, outer, rpcAuthSecret,
                routeEgress, clientPeerId, roleTag, routeId, configGeneration, parentSessionPool);
        return tc;
    }

    /** Applies the unified RSS RPC reliable Native transport policy to {@code tc} and validates fail-closed invariants. */
    public static void applyRpcTransport(TransportConfig tc,
                                         InetSocketAddress rpcEndpoint,
                                         InetSocketAddress rpcUdpEndpoint,
                                         boolean udpClientRoute,
                                         AuthenticEndpoint outer,
                                         String rpcAuthSecret,
                                         EgressConfig routeEgress,
                                         String clientPeerId,
                                         String roleTag,
                                         String routeId,
                                         long configGeneration,
                                         MultiplexSessionPool parentSessionPool) {
        Objects.requireNonNull(tc, "tc");
        tc.setReliableNative(true);
        tc.setEnableAdaptiveUdp(false);
        tc.setEnableCompression(false);
        tc.setSecurityMode(SecurityMode.FAST);
        tc.setEnableEncryption(true);
        tc.setUdpMtu(TransportConfig.DEFAULT_UDP_MTU);
        tc.setFixedUdpTarget(true);
        tc.setControlTimingPolicy(ControlTimingPolicy.RPC_DEFAULT);
        tc.setMaxSessionsPerKey(1);
        tc.setServiceId(RPC_SERVICE_ID);
        tc.setAuthSecret(rpcAuthSecret);
        tc.setPeerId(validateRpcClientPeerId(clientPeerId));
        tc.setEgressConfig(routeEgress != null ? routeEgress.copy() : EgressConfig.none());
        tc.setRoleTag(roleTag);
        tc.setRouteId(routeId);
        tc.setConfigGeneration(configGeneration);
        tc.setParentSessionPool(parentSessionPool);
        tc.setRecoveryMemoryBudget(RecoveryMemoryBudget.GLOBAL);
        tc.setOutboundFrameBudget(FrameMemoryBudget.GLOBAL_OUTBOUND);
        tc.setInboundFrameBudget(FrameMemoryBudget.GLOBAL_INBOUND);
        tc.getTcpClientConfig().setServerEndpoint(rpcEndpoint);
        if (outer != null) {
            tc.setCarrierAdapter(new RssSocksMultiplexCarrierAdapter(outer));
            tc.getTcpClientConfig().setSocksCarrierProxy(outer);
        } else {
            tc.setCarrierAdapter(null);
            tc.getTcpClientConfig().setSocksCarrierProxy(null);
        }
        if (udpClientRoute) {
            if (rpcUdpEndpoint != null) {
                tc.setUdpEndpoint(rpcUdpEndpoint);
                tc.setUdpCarrierDisabled(false);
            } else {
                tc.setUdpEndpoint(null);
                tc.setUdpCarrierDisabled(true);
                log.info("RSS RPC route={} (UDPCLIENT) has no dedicated rpcUdpEndpoint; using Native TCP fallback directly",
                        routeId);
            }
        } else {
            tc.setUdpEndpoint(null);
            tc.setUdpCarrierDisabled(false);
        }
        tc.validateSecurity(false, false);
    }

    /** Outer SOCKS5 carrier adapter keeping UDP_ASSOCIATE and CONNECT aligned for nested RSS RPC sessions. */
    static final class RssSocksMultiplexCarrierAdapter implements MultiplexCarrierAdapter {
        private final AuthenticEndpoint outerProxy;
        private final String identityKey;

        RssSocksMultiplexCarrierAdapter(AuthenticEndpoint outerProxy) {
            this.outerProxy = Objects.requireNonNull(outerProxy, "outerProxy");
            InetSocketAddress ep = outerProxy.requireEndpoint();
            String user = outerProxy.getUsername() == null ? "" : outerProxy.getUsername();
            String pwd = outerProxy.getPassword() == null ? "" : outerProxy.getPassword();
            long pwdHash = CodecUtil.hash64(pwd.getBytes(StandardCharsets.UTF_8));
            this.identityKey = "socks5:" + ep.getHostString().toLowerCase(Locale.ROOT) + ":" + ep.getPort()
                    + ":" + user + ":" + Long.toHexString(pwdHash);
        }

        @Override
        public UdpCarrierHandle prepareUdp(Channel udpChannel, InetSocketAddress targetPeer, int outerMtu, long timeoutMillis) {
            final RssSocksCarrier carrier = new RssSocksCarrier(targetPeer, targetPeer, true, outerMtu);
            udpChannel.pipeline().addFirst("rssOuterSocksUdp", carrier);
            final CompletableFuture<Void> ready = carrier.open(udpChannel, outerProxy, timeoutMillis);
            final AtomicBoolean handleClosed = new AtomicBoolean();
            return new UdpCarrierHandle() {
                @Override
                public CompletableFuture<Void> readyFuture() {
                    return ready;
                }

                @Override
                public void close() {
                    if (handleClosed.compareAndSet(false, true)) {
                        ready.cancel(true);
                        carrier.close();
                    }
                }
            };
        }

        @Override
        public void installTcp(Channel tcpChannel, InetSocketAddress targetPeer, int connectTimeoutMillis) {
            RssSocksCarrier.installTcp(tcpChannel, outerProxy, targetPeer, connectTimeoutMillis, TransportConfig.DEFAULT_UDP_MTU);
        }

        @Override
        public String carrierIdentityKey() {
            return identityKey;
        }

        @Override
        public int outerUdpHeaderBytes(InetSocketAddress targetPeer) {
            return UdpManager.socks5HeaderTemplate(targetPeer).length();
        }
    }
}
