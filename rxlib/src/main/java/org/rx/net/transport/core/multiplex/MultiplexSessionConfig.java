package org.rx.net.transport.core.multiplex;

import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable effective session configuration and isolated {@link SessionPoolKey} for Scheme B multiplexing (N6.1).
 *
 * <p>Guarantees sessions are NEVER shared across different authenticated peers/users, credentials,
 * config generations, routes/carriers, profiles, effective MTUs, security modes, compression levels,
 * egress codecs, or wire versions.</p>
 */
public final class MultiplexSessionConfig {
    public static final long DEFAULT_UDP_HOP_INTERVAL_MILLIS = 30_000L;

    public final InetSocketAddress tcpServerEndpoint;
    public final InetSocketAddress udpTargetEndpoint;
    public final boolean fixedUdpTarget;
    public final int hopPortFirst;
    public final int hopPortLast;
    public final long hopIntervalMillis;
    public final String peerId;
    public final String routeId;
    public final long configGeneration;
    public final int profileId;
    public final String profileName;
    public final UdpCarrierMode carrierMode;
    public final int requestedMtu;
    public final SecurityMode securityMode;
    public final boolean aead;
    public final int compressionLevel;
    public final int maxBusinessInflateBytes;
    public final EgressConfig egressConfig;
    public final int wireVersion;
    public final int maxStreamsPerSession;
    public final int maxFlowsPerSession;
    public final long idleTimeoutMillis;
    public final int connectTimeoutMillis;
    public final boolean zeroRttEnabled;
    public final ControlTimingPolicy controlTimingPolicy;
    public final String roleTag;
    public final boolean udpCarrierDisabled;
    public final String carrierIdentityKey;
    public final int maxSessionsPerKey;
    private final byte[] authSecret;
    private final byte[] credentialHash;

    public MultiplexSessionConfig(InetSocketAddress tcpServerEndpoint,
                                  InetSocketAddress udpTargetEndpoint,
                                  boolean fixedUdpTarget,
                                  String peerId,
                                  byte[] authSecret,
                                  String routeId,
                                  long configGeneration,
                                  int profileId,
                                  String profileName,
                                  UdpCarrierMode carrierMode,
                                  int requestedMtu,
                                  SecurityMode securityMode,
                                  boolean aead,
                                  int compressionLevel,
                                  int maxBusinessInflateBytes,
                                  EgressConfig egressConfig,
                                  int maxStreamsPerSession,
                                  int maxFlowsPerSession,
                                  long idleTimeoutMillis,
                                  int connectTimeoutMillis,
                                  boolean zeroRttEnabled) {
        this(tcpServerEndpoint, udpTargetEndpoint, fixedUdpTarget, peerId, authSecret, routeId, configGeneration,
                profileId, profileName, carrierMode, requestedMtu, securityMode, aead, compressionLevel,
                maxBusinessInflateBytes, egressConfig, maxStreamsPerSession, maxFlowsPerSession,
                idleTimeoutMillis, connectTimeoutMillis, zeroRttEnabled, 0, 0, DEFAULT_UDP_HOP_INTERVAL_MILLIS,
                null, "", false, "", 0);
    }

    public MultiplexSessionConfig(InetSocketAddress tcpServerEndpoint,
                                  InetSocketAddress udpTargetEndpoint,
                                  boolean fixedUdpTarget,
                                  String peerId,
                                  byte[] authSecret,
                                  String routeId,
                                  long configGeneration,
                                  int profileId,
                                  String profileName,
                                  UdpCarrierMode carrierMode,
                                  int requestedMtu,
                                  SecurityMode securityMode,
                                  boolean aead,
                                  int compressionLevel,
                                  int maxBusinessInflateBytes,
                                  EgressConfig egressConfig,
                                  int maxStreamsPerSession,
                                  int maxFlowsPerSession,
                                  long idleTimeoutMillis,
                                  int connectTimeoutMillis,
                                  boolean zeroRttEnabled,
                                  int hopPortFirst,
                                  int hopPortLast,
                                  long hopIntervalMillis) {
        this(tcpServerEndpoint, udpTargetEndpoint, fixedUdpTarget, peerId, authSecret, routeId, configGeneration,
                profileId, profileName, carrierMode, requestedMtu, securityMode, aead, compressionLevel,
                maxBusinessInflateBytes, egressConfig, maxStreamsPerSession, maxFlowsPerSession,
                idleTimeoutMillis, connectTimeoutMillis, zeroRttEnabled, hopPortFirst, hopPortLast, hopIntervalMillis,
                null, "", false, "", 0);
    }

    public MultiplexSessionConfig(InetSocketAddress tcpServerEndpoint,
                                  InetSocketAddress udpTargetEndpoint,
                                  boolean fixedUdpTarget,
                                  String peerId,
                                  byte[] authSecret,
                                  String routeId,
                                  long configGeneration,
                                  int profileId,
                                  String profileName,
                                  UdpCarrierMode carrierMode,
                                  int requestedMtu,
                                  SecurityMode securityMode,
                                  boolean aead,
                                  int compressionLevel,
                                  int maxBusinessInflateBytes,
                                  EgressConfig egressConfig,
                                  int maxStreamsPerSession,
                                  int maxFlowsPerSession,
                                  long idleTimeoutMillis,
                                  int connectTimeoutMillis,
                                  boolean zeroRttEnabled,
                                  int hopPortFirst,
                                  int hopPortLast,
                                  long hopIntervalMillis,
                                  ControlTimingPolicy controlTimingPolicy,
                                  String roleTag,
                                  boolean udpCarrierDisabled,
                                  String carrierIdentityKey,
                                  int maxSessionsPerKey) {
        if (tcpServerEndpoint == null || (!udpCarrierDisabled && udpTargetEndpoint == null)) {
            throw new IllegalArgumentException("tcpServerEndpoint and udpTargetEndpoint are required");
        }
        if (authSecret == null || authSecret.length == 0) {
            throw new IllegalArgumentException("Non-empty authSecret is required (fail-closed)");
        }
        if (profileId < 1 || profileId > 4 || carrierMode == null) {
            throw new IllegalArgumentException("Invalid profileId or carrierMode");
        }
        this.tcpServerEndpoint = tcpServerEndpoint;
        this.udpTargetEndpoint = udpTargetEndpoint;
        this.fixedUdpTarget = fixedUdpTarget;
        this.hopPortFirst = hopPortFirst > 0 && hopPortLast > hopPortFirst ? hopPortFirst : 0;
        this.hopPortLast = hopPortFirst > 0 && hopPortLast > hopPortFirst ? hopPortLast : 0;
        this.hopIntervalMillis = hopIntervalMillis > 0L ? Math.max(200L, hopIntervalMillis) : DEFAULT_UDP_HOP_INTERVAL_MILLIS;
        this.peerId = peerId == null ? "" : peerId;
        this.authSecret = Arrays.copyOf(authSecret, authSecret.length);
        this.credentialHash = sha256(this.authSecret);
        this.routeId = routeId == null ? "" : routeId;
        this.configGeneration = configGeneration;
        this.profileId = profileId;
        this.profileName = profileName == null ? ("id" + profileId) : profileName;
        this.carrierMode = carrierMode;
        this.requestedMtu = Math.max(256, Math.min(65507, requestedMtu));
        this.securityMode = securityMode == null ? SecurityMode.FAST : securityMode;
        this.aead = aead;
        this.compressionLevel = Math.max(0, Math.min(9, compressionLevel));
        this.maxBusinessInflateBytes = Math.max(4096, maxBusinessInflateBytes);
        this.egressConfig = egressConfig == null ? EgressConfig.none() : egressConfig.copy();
        this.wireVersion = NativeProtocol.VERSION;
        this.maxStreamsPerSession = Math.max(1, Math.min(65535, maxStreamsPerSession));
        this.maxFlowsPerSession = Math.max(1, Math.min(65535, maxFlowsPerSession));
        this.idleTimeoutMillis = Math.max(1_000L, idleTimeoutMillis);
        this.connectTimeoutMillis = Math.max(controlTimingPolicy != null ? 500 : 1_500, connectTimeoutMillis);
        this.zeroRttEnabled = zeroRttEnabled;
        this.controlTimingPolicy = controlTimingPolicy;
        this.roleTag = roleTag == null ? "" : roleTag;
        this.udpCarrierDisabled = udpCarrierDisabled;
        this.carrierIdentityKey = carrierIdentityKey == null ? "" : carrierIdentityKey;
        this.maxSessionsPerKey = Math.max(0, maxSessionsPerKey);
    }

    public byte[] copyAuthSecret() {
        return Arrays.copyOf(authSecret, authSecret.length);
    }

    public MultiplexSessionConfig withUdpHopRange(int hopFirst, int hopLast, long intervalMillis) {
        return new MultiplexSessionConfig(
                tcpServerEndpoint, udpTargetEndpoint, fixedUdpTarget, peerId, authSecret, routeId, configGeneration,
                profileId, profileName, carrierMode, requestedMtu, securityMode, aead, compressionLevel,
                maxBusinessInflateBytes, egressConfig, maxStreamsPerSession, maxFlowsPerSession,
                idleTimeoutMillis, connectTimeoutMillis, zeroRttEnabled,
                hopFirst, hopLast, intervalMillis > 0L ? intervalMillis : hopIntervalMillis,
                controlTimingPolicy, roleTag, udpCarrierDisabled, carrierIdentityKey, maxSessionsPerKey);
    }

    public SessionPoolKey poolKey() {
        return new SessionPoolKey(
                tcpServerEndpoint, udpTargetEndpoint, fixedUdpTarget, hopPortFirst, hopPortLast,
                peerId, credentialHash,
                routeId, configGeneration, profileId, carrierMode, requestedMtu,
                securityMode, aead, compressionLevel, maxBusinessInflateBytes, egressConfig, wireVersion,
                maxStreamsPerSession, maxFlowsPerSession, idleTimeoutMillis, connectTimeoutMillis, zeroRttEnabled,
                controlTimingPolicy, roleTag, udpCarrierDisabled, carrierIdentityKey);
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Strictly isolated pool key for Scheme B session reuse (N6.1 / S05). */
    public static final class SessionPoolKey {
        private final InetSocketAddress tcpServerEndpoint;
        private final InetSocketAddress udpTargetEndpoint;
        private final boolean fixedUdpTarget;
        private final int hopPortFirst;
        private final int hopPortLast;
        private final String peerId;
        private final byte[] credentialHash;
        private final String routeId;
        private final long configGeneration;
        private final int profileId;
        private final UdpCarrierMode carrierMode;
        private final int requestedMtu;
        private final SecurityMode securityMode;
        private final boolean aead;
        private final int compressionLevel;
        private final int maxBusinessInflateBytes;
        private final EgressConfig egressConfig;
        private final int wireVersion;
        private final int maxStreamsPerSession;
        private final int maxFlowsPerSession;
        private final long idleTimeoutMillis;
        private final int connectTimeoutMillis;
        private final boolean zeroRttEnabled;
        private final ControlTimingPolicy controlTimingPolicy;
        private final String roleTag;
        private final boolean udpCarrierDisabled;
        private final String carrierIdentityKey;
        private final int hash;

        SessionPoolKey(InetSocketAddress tcpServerEndpoint, InetSocketAddress udpTargetEndpoint,
                       boolean fixedUdpTarget, int hopPortFirst, int hopPortLast,
                       String peerId, byte[] credentialHash,
                       String routeId, long configGeneration, int profileId,
                       UdpCarrierMode carrierMode, int requestedMtu,
                       SecurityMode securityMode, boolean aead, int compressionLevel,
                       int maxBusinessInflateBytes, EgressConfig egressConfig, int wireVersion,
                       int maxStreamsPerSession, int maxFlowsPerSession,
                       long idleTimeoutMillis, int connectTimeoutMillis, boolean zeroRttEnabled,
                       ControlTimingPolicy controlTimingPolicy, String roleTag,
                       boolean udpCarrierDisabled, String carrierIdentityKey) {
            this.tcpServerEndpoint = tcpServerEndpoint;
            this.udpTargetEndpoint = udpTargetEndpoint;
            this.fixedUdpTarget = fixedUdpTarget;
            this.hopPortFirst = hopPortFirst;
            this.hopPortLast = hopPortLast;
            this.peerId = peerId;
            this.credentialHash = credentialHash;
            this.routeId = routeId;
            this.configGeneration = configGeneration;
            this.profileId = profileId;
            this.carrierMode = carrierMode;
            this.requestedMtu = requestedMtu;
            this.securityMode = securityMode;
            this.aead = aead;
            this.compressionLevel = compressionLevel;
            this.maxBusinessInflateBytes = maxBusinessInflateBytes;
            this.egressConfig = egressConfig;
            this.wireVersion = wireVersion;
            this.maxStreamsPerSession = maxStreamsPerSession;
            this.maxFlowsPerSession = maxFlowsPerSession;
            this.idleTimeoutMillis = idleTimeoutMillis;
            this.connectTimeoutMillis = connectTimeoutMillis;
            this.zeroRttEnabled = zeroRttEnabled;
            this.controlTimingPolicy = controlTimingPolicy;
            this.roleTag = roleTag;
            this.udpCarrierDisabled = udpCarrierDisabled;
            this.carrierIdentityKey = carrierIdentityKey;
            int h = Objects.hash(tcpServerEndpoint, udpTargetEndpoint, fixedUdpTarget, hopPortFirst, hopPortLast,
                    peerId, routeId,
                    configGeneration, profileId, carrierMode, requestedMtu, securityMode, aead,
                    compressionLevel, maxBusinessInflateBytes, egressConfig, wireVersion,
                    maxStreamsPerSession, maxFlowsPerSession, idleTimeoutMillis, connectTimeoutMillis, zeroRttEnabled,
                    controlTimingPolicy, roleTag, udpCarrierDisabled, carrierIdentityKey);
            this.hash = 31 * h + Arrays.hashCode(credentialHash);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof SessionPoolKey)) {
                return false;
            }
            SessionPoolKey k = (SessionPoolKey) o;
            return fixedUdpTarget == k.fixedUdpTarget
                    && hopPortFirst == k.hopPortFirst
                    && hopPortLast == k.hopPortLast
                    && configGeneration == k.configGeneration
                    && profileId == k.profileId
                    && requestedMtu == k.requestedMtu
                    && aead == k.aead
                    && compressionLevel == k.compressionLevel
                    && maxBusinessInflateBytes == k.maxBusinessInflateBytes
                    && wireVersion == k.wireVersion
                    && maxStreamsPerSession == k.maxStreamsPerSession
                    && maxFlowsPerSession == k.maxFlowsPerSession
                    && idleTimeoutMillis == k.idleTimeoutMillis
                    && connectTimeoutMillis == k.connectTimeoutMillis
                    && zeroRttEnabled == k.zeroRttEnabled
                    && udpCarrierDisabled == k.udpCarrierDisabled
                    && Objects.equals(tcpServerEndpoint, k.tcpServerEndpoint)
                    && Objects.equals(udpTargetEndpoint, k.udpTargetEndpoint)
                    && Objects.equals(peerId, k.peerId)
                    && Objects.equals(routeId, k.routeId)
                    && carrierMode == k.carrierMode
                    && securityMode == k.securityMode
                    && Objects.equals(egressConfig, k.egressConfig)
                    && Objects.equals(controlTimingPolicy, k.controlTimingPolicy)
                    && Objects.equals(roleTag, k.roleTag)
                    && Objects.equals(carrierIdentityKey, k.carrierIdentityKey)
                    && MessageDigest.isEqual(credentialHash, k.credentialHash);
        }
    }
}
