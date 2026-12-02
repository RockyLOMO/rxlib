package org.rx.util.rss;

import org.rx.net.OptimalSettings;
import org.rx.net.http.HttpClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public final class RssSupport {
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
}
