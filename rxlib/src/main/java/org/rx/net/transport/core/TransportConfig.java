package org.rx.net.transport.core;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.rss.RssUdpMtuBudget;
import org.rx.net.transport.TcpClientConfig;
import org.rx.net.transport.TcpServerConfig;
import org.rx.net.transport.core.multiplex.MultiplexCarrierAdapter;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.io.Serializable;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Shared transport configuration for raw {@link io.netty.buffer.ByteBuf} reliable streams.
 * Pure TCP mode ({@code enableAdaptiveUdp = false}) creates zero UDP sockets.
 */
@Getter
@Setter
@ToString(exclude = {"authSecret"})
public final class TransportConfig implements Serializable {
    private static final long serialVersionUID = 2L;
    public static final int DEFAULT_UDP_MTU = 1200;
    public static final int DEFAULT_MAX_FRAME_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_HANDSHAKE_TIMEOUT_MILLIS = 5000;
    public static final int DEFAULT_COMPRESSION_LEVEL = 3;
    public static final int DEFAULT_MAX_BUSINESS_INFLATE_BYTES = 4 * 1024 * 1024;

    private TcpClientConfig tcpClientConfig = new TcpClientConfig();
    private TcpServerConfig tcpServerConfig;
    /** Physical TCP egress framing (client explicit NONE/ZLIB_STORED/HTTP; server may use AUTO + allowedCodecs). */
    private EgressConfig egressConfig = EgressConfig.none();
    private boolean egressConfigExplicit;
    /** Unified security mode: FAST (default, AES-128-GCM + HMAC-SHA256) or NONE. */
    private org.rx.net.SecurityMode securityMode = org.rx.net.SecurityMode.FAST;
    /** Handshake mode (Transport Core streams always use CORE). */
    private org.rx.net.HandshakeMode handshakeMode = org.rx.net.HandshakeMode.CORE;
    /** Independent decompression budget for business zlib (decoupled from EgressConfig.maxInflateBytes). */
    private int maxBusinessInflateBytes = DEFAULT_MAX_BUSINESS_INFLATE_BYTES;
    /** Enables single-port daily AdaptiveTcpStream UDP fast path with TCP repair; false creates zero UDP sockets. */
    private boolean enableAdaptiveUdp = true;
    /** Server-side single UDP port for daily adaptive mode (0 = ephemeral). Port hopping is never enabled here. */
    private int udpBindPort;
    /** Net RSS UDP payload budget (0 or 256..65507). */
    private int udpMtu = DEFAULT_UDP_MTU;
    private int maxFrameBytes = DEFAULT_MAX_FRAME_BYTES;
    private int handshakeTimeoutMillis = DEFAULT_HANDSHAKE_TIMEOUT_MILLIS;
    /** Optional post-handshake business zlib compression (installed strictly after authenticated handshake). */
    private boolean enableCompression;
    private int compressionLevel = DEFAULT_COMPRESSION_LEVEL;
    /** Optional post-handshake AES-128-GCM AEAD stream encryption (requires non-empty authSecret and FAST securityMode). */
    private boolean enableEncryption;
    /** Shared secret for handshake HMAC, per-session AEAD key derivation, and AdaptiveUdpPort HMAC-SHA256. */
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
    private String authSecret;
    private String peerId;

    // ---- Native v4 ("RXU4") universal reliable-stream configuration ----
    private boolean reliableNative;
    private String serviceId;
    private InetSocketAddress udpEndpoint;
    private boolean udpCarrierDisabled;
    private boolean fixedUdpTarget = true;
    private int maxSessionsPerKey = 1;
    private int maxStreamsPerSession = NativeProtocol.DEFAULT_MAX_STREAMS_PER_SESSION;
    private int serverMaxParentSessions = 32;
    private int serverMaxActiveStreams = 128;
    private ControlTimingPolicy controlTimingPolicy;
    private String roleTag;
    private String routeId;
    private long configGeneration;

    // Transient runtime handles injected by owner / TransportClientFactory (never serialized by Sys.deepClone).
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient MultiplexSessionPool parentSessionPool;
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient MultiplexCarrierAdapter carrierAdapter;
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient RecoveryMemoryBudget recoveryMemoryBudget;
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient FrameMemoryBudget outboundFrameBudget;
    @com.alibaba.fastjson2.annotation.JSONField(serialize = false, deserialize = false)
    private transient FrameMemoryBudget inboundFrameBudget;

    public void setSecurityMode(org.rx.net.SecurityMode mode) {
        org.rx.net.SecurityMode effective = mode == null ? org.rx.net.SecurityMode.FAST : mode;
        if (effective == org.rx.net.SecurityMode.NONE && enableEncryption) {
            throw new IllegalArgumentException("Cannot set SecurityMode.NONE while enableEncryption=true");
        }
        this.securityMode = effective;
    }

    public void setEnableEncryption(boolean enableEncryption) {
        if (enableEncryption && securityMode == org.rx.net.SecurityMode.NONE) {
            throw new IllegalArgumentException("Cannot enable encryption when SecurityMode is NONE");
        }
        this.enableEncryption = enableEncryption;
    }

    public org.rx.net.SecurityMode effectiveSecurityMode() {
        return securityMode == null ? org.rx.net.SecurityMode.FAST : securityMode;
    }

    public void setMaxBusinessInflateBytes(int bytes) {
        if (bytes < 4096 || bytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("maxBusinessInflateBytes must be in 4096..67108864: " + bytes);
        }
        this.maxBusinessInflateBytes = bytes;
    }

    public static TransportConfig dailyClient(InetSocketAddress serverEndpoint) {
        TransportConfig config = new TransportConfig();
        config.getTcpClientConfig().setServerEndpoint(serverEndpoint);
        config.setEnableAdaptiveUdp(true);
        return config;
    }

    public static TransportConfig pureTcpClient(InetSocketAddress serverEndpoint) {
        TransportConfig config = dailyClient(serverEndpoint);
        config.setEnableAdaptiveUdp(false);
        return config;
    }

    public static TransportConfig dailyServer(int listenPort) {
        TransportConfig config = new TransportConfig();
        config.setTcpServerConfig(new TcpServerConfig(listenPort));
        config.setEnableAdaptiveUdp(true);
        return config;
    }

    public static TransportConfig pureTcpServer(int listenPort) {
        TransportConfig config = dailyServer(listenPort);
        config.setEnableAdaptiveUdp(false);
        return config;
    }

    /** Creates a Native v4 UDP-first / TCP-fallback reliable-stream client config. */
    public static TransportConfig reliableClient(InetSocketAddress serverEndpoint) {
        TransportConfig config = new TransportConfig();
        config.getTcpClientConfig().setServerEndpoint(serverEndpoint);
        config.setReliableNative(true);
        config.setEnableAdaptiveUdp(false);
        config.setSecurityMode(org.rx.net.SecurityMode.FAST);
        config.setEnableEncryption(true);
        config.setEnableCompression(false);
        config.setUdpMtu(DEFAULT_UDP_MTU);
        config.setFixedUdpTarget(true);
        config.setControlTimingPolicy(ControlTimingPolicy.RPC_DEFAULT);
        config.setMaxSessionsPerKey(1);
        config.setMaxStreamsPerSession(NativeProtocol.DEFAULT_MAX_STREAMS_PER_SESSION);
        return config;
    }

    /** Creates a Native v4 UDP-first / TCP-fallback reliable-stream server config binding UDP+TCP on the same port. */
    public static TransportConfig reliableServer(int listenPort) {
        TransportConfig config = new TransportConfig();
        config.setTcpServerConfig(new TcpServerConfig(listenPort));
        config.setReliableNative(true);
        config.setEnableAdaptiveUdp(false);
        config.setSecurityMode(org.rx.net.SecurityMode.FAST);
        config.setEnableEncryption(true);
        config.setEnableCompression(false);
        config.setUdpMtu(DEFAULT_UDP_MTU);
        config.setUdpBindPort(listenPort);
        config.setControlTimingPolicy(ControlTimingPolicy.RPC_DEFAULT);
        config.setServerMaxParentSessions(32);
        config.setServerMaxActiveStreams(128);
        return config;
    }

    /** Shallow-safe config snapshot preserving transient runtime handles (avoids slow {@code Sys.deepClone}). */
    public TransportConfig copy() {
        TransportConfig c = new TransportConfig();
        if (this.tcpClientConfig != null) {
            c.tcpClientConfig = org.rx.core.Sys.deepClone(this.tcpClientConfig);
        } else {
            c.tcpClientConfig = null;
        }
        if (this.tcpServerConfig != null) {
            c.tcpServerConfig = org.rx.core.Sys.deepClone(this.tcpServerConfig);
        }
        c.egressConfig = this.egressConfig == null ? EgressConfig.none() : this.egressConfig.copy();
        c.egressConfigExplicit = this.egressConfigExplicit;
        c.securityMode = this.securityMode;
        c.handshakeMode = this.handshakeMode;
        c.maxBusinessInflateBytes = this.maxBusinessInflateBytes;
        c.enableAdaptiveUdp = this.enableAdaptiveUdp;
        c.udpBindPort = this.udpBindPort;
        c.udpMtu = this.udpMtu;
        c.maxFrameBytes = this.maxFrameBytes;
        c.handshakeTimeoutMillis = this.handshakeTimeoutMillis;
        c.enableCompression = this.enableCompression;
        c.compressionLevel = this.compressionLevel;
        c.enableEncryption = this.enableEncryption;
        c.authSecret = this.authSecret;
        c.peerId = this.peerId;
        c.reliableNative = this.reliableNative;
        c.serviceId = this.serviceId;
        c.udpEndpoint = this.udpEndpoint;
        c.udpCarrierDisabled = this.udpCarrierDisabled;
        c.fixedUdpTarget = this.fixedUdpTarget;
        c.maxSessionsPerKey = this.maxSessionsPerKey;
        c.maxStreamsPerSession = this.maxStreamsPerSession;
        c.serverMaxParentSessions = this.serverMaxParentSessions;
        c.serverMaxActiveStreams = this.serverMaxActiveStreams;
        c.controlTimingPolicy = this.controlTimingPolicy;
        c.roleTag = this.roleTag;
        c.routeId = this.routeId;
        c.configGeneration = this.configGeneration;
        c.parentSessionPool = this.parentSessionPool;
        c.carrierAdapter = this.carrierAdapter;
        c.recoveryMemoryBudget = this.recoveryMemoryBudget;
        c.outboundFrameBudget = this.outboundFrameBudget;
        c.inboundFrameBudget = this.inboundFrameBudget;
        return c;
    }

    public void setEgressConfig(EgressConfig egressConfig) {
        this.egressConfig = egressConfig == null ? EgressConfig.none() : egressConfig.copy();
        this.egressConfigExplicit = egressConfig != null;
    }

    public EgressCodec getEgressCodec() {
        return effectiveEgressConfig().getTcpCodec();
    }

    public void setEgressCodec(EgressCodec codec) {
        EgressCodec effective = codec == null ? EgressCodec.NONE : codec;
        EgressConfig cur = this.egressConfig;
        if (cur == null) {
            this.egressConfig = effective == EgressCodec.AUTO
                    ? EgressConfig.serverAutoAll()
                    : EgressConfig.client(effective);
        } else {
            EgressConfig next = cur.copy();
            next.setTcpCodec(effective);
            if (effective == EgressCodec.AUTO) {
                if (next.getAllowedCodecs() == null || next.getAllowedCodecs().isEmpty()) {
                    next.setAllowedCodecs(EgressConfig.serverAutoAll().getAllowedCodecs());
                }
            } else {
                next.setAllowedCodecs(null);
            }
            this.egressConfig = next;
        }
        this.egressConfigExplicit = true;
    }

    public EgressConfig effectiveEgressConfig() {
        return egressConfig == null ? EgressConfig.none() : egressConfig;
    }

    public EgressConfig resolveEffectiveEgress(org.rx.net.SocketConfig socketConfig) {
        if (egressConfigExplicit) {
            return effectiveEgressConfig();
        }
        EgressConfig top = effectiveEgressConfig();
        if (top.getTcpCodec() != EgressCodec.NONE) {
            return top;
        }
        if (socketConfig != null && socketConfig.getEgressConfig() != null) {
            return socketConfig.getEgressConfig();
        }
        return top;
    }

    public void validateSecurity(boolean server, boolean localCarrier) {
        String role = server ? "TransportServer" : "TransportClient";
        if (reliableNative) {
            if (localCarrier) {
                throw new IllegalArgumentException(role + " reliableNative cannot use LocalChannel carrier");
            }
            if (enableAdaptiveUdp) {
                throw new IllegalArgumentException(role + " reliableNative conflicts with legacy enableAdaptiveUdp=true");
            }
            if (effectiveSecurityMode() != org.rx.net.SecurityMode.FAST) {
                throw new IllegalArgumentException(role + " reliableNative requires SecurityMode.FAST");
            }
            if (!enableEncryption) {
                throw new IllegalArgumentException(role + " reliableNative requires enableEncryption=true");
            }
            if (!TransportProtocol.hasAuthSecret(authSecret)) {
                throw new IllegalArgumentException(role + " reliableNative requires non-empty authSecret");
            }
            if (serviceId == null || serviceId.isEmpty()
                    || serviceId.getBytes(StandardCharsets.UTF_8).length > NativeProtocol.MAX_OPEN_METADATA_BYTES) {
                throw new IllegalArgumentException(role + " reliableNative requires valid serviceId (1.."
                        + NativeProtocol.MAX_OPEN_METADATA_BYTES + " UTF-8 bytes)");
            }
            if (peerId != null) {
                int peerBytes = peerId.getBytes(StandardCharsets.UTF_8).length;
                if (peerId.trim().isEmpty() || peerBytes < 1 || peerBytes > NativeProtocol.MAX_PEER_ID_BYTES) {
                    throw new IllegalArgumentException(role + " reliableNative peerId UTF-8 bytes must be 1.."
                            + NativeProtocol.MAX_PEER_ID_BYTES + ": " + peerBytes);
                }
            }
            if (server) {
                if (tcpServerConfig == null) {
                    throw new IllegalArgumentException(role + " reliableNative requires tcpServerConfig");
                }
                int listenPort = tcpServerConfig.getListenPort();
                if (listenPort < 0 || listenPort > 65535) {
                    throw new IllegalArgumentException(role + " reliableNative listenPort out of range: " + listenPort);
                }
            }
        }
        if (enableEncryption) {
            if (effectiveSecurityMode() == org.rx.net.SecurityMode.NONE) {
                throw new IllegalArgumentException(role + " encryption requires SecurityMode.FAST");
            }
            if (!TransportProtocol.hasAuthSecret(authSecret)) {
                throw new IllegalArgumentException(role + " encryption requires non-empty authSecret");
            }
        }
        org.rx.net.SocketConfig sc = server ? tcpServerConfig : tcpClientConfig;
        if (sc != null && sc.getTransportFlags() != null) {
            org.rx.bean.FlagsEnum<org.rx.net.TransportFlags> flags = sc.getTransportFlags();
            org.rx.net.TransportFlags.validateNumericFlags(flags.getValue());
            // T04: explicitly reject legacy + Transport Core double-compression or double-encryption conflicts.
            if (enableCompression && (flags.has(org.rx.net.TransportFlags.COMPRESS_READ)
                    || flags.has(org.rx.net.TransportFlags.COMPRESS_WRITE))) {
                throw new IllegalArgumentException(role
                        + " cannot combine TransportConfig.enableCompression with legacy TransportFlags.COMPRESS_*");
            }
            if (enableEncryption && (flags.has(org.rx.net.TransportFlags.CIPHER_READ)
                    || flags.has(org.rx.net.TransportFlags.CIPHER_WRITE))) {
                throw new IllegalArgumentException(role
                        + " cannot combine TransportConfig.enableEncryption with legacy TransportFlags.CIPHER_*");
            }
        }
        if (!localCarrier && sc != null && egressConfigExplicit && sc.getEgressConfig() != null
                && sc.getEgressConfig().getTcpCodec() != EgressCodec.NONE
                && effectiveEgressConfig().getTcpCodec() != sc.getEgressConfig().getTcpCodec()) {
            throw new IllegalArgumentException(role + " conflicting egressConfig: TransportConfig="
                    + effectiveEgressConfig().getTcpCodec() + ", SocketConfig=" + sc.getEgressConfig().getTcpCodec());
        }
        if (!localCarrier) {
            EgressConfig egress = resolveEffectiveEgress(sc);
            if (server) {
                egress.validateServer();
            } else {
                egress.validateClient();
            }
        }
    }

    public void setCompressionLevel(int level) {
        if (level < 1 || level > 9) {
            throw new IllegalArgumentException("compressionLevel must be 1..9: " + level);
        }
        this.compressionLevel = level;
    }

    public void setUdpMtu(int udpMtu) {
        if (!RssUdpMtuBudget.valid(udpMtu)) {
            throw new IllegalArgumentException("Invalid transport UDP MTU: " + udpMtu);
        }
        this.udpMtu = udpMtu;
    }

    public void setMaxFrameBytes(int maxFrameBytes) {
        if (maxFrameBytes <= 0 || maxFrameBytes > Integer.MAX_VALUE - 5) {
            throw new IllegalArgumentException("maxFrameBytes must be in 1.." + (Integer.MAX_VALUE - 5) + ": " + maxFrameBytes);
        }
        this.maxFrameBytes = maxFrameBytes;
    }
}
