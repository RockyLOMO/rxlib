package org.rx.net.transport.core.multiplex;

import org.rx.net.SocketConfig;
import org.rx.net.socks.SocksConfig;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.wire.NativeProtocol;

/**
 * Immutable generic socket/limit snapshot decoupling {@link MultiplexSessionPool} and
 * {@link MultiplexTransportSession} from SOCKS-specific configuration types.
 */
public final class MultiplexSocketSnapshot {
    public static final int DEFAULT_UDP_MTU = 1200;
    public static final int DEFAULT_MAX_BUSINESS_INFLATE_BYTES = 4 * 1024 * 1024;

    public final SocketConfig socketConfig;
    public final int maxUdpMtu;
    public final int compressionLevel;
    public final int maxBusinessInflateBytes;
    public final int maxStreamsPerSession;
    public final int maxFlowsPerSession;

    public MultiplexSocketSnapshot(SocketConfig socketConfig,
                                   int maxUdpMtu,
                                   int compressionLevel,
                                   int maxBusinessInflateBytes,
                                   int maxStreamsPerSession,
                                   int maxFlowsPerSession) {
        this.socketConfig = socketConfig;
        this.maxUdpMtu = maxUdpMtu > 0 ? maxUdpMtu : DEFAULT_UDP_MTU;
        this.compressionLevel = Math.max(0, Math.min(9, compressionLevel));
        this.maxBusinessInflateBytes = maxBusinessInflateBytes > 0
                ? maxBusinessInflateBytes : DEFAULT_MAX_BUSINESS_INFLATE_BYTES;
        this.maxStreamsPerSession = maxStreamsPerSession > 0
                ? Math.min(65535, maxStreamsPerSession) : NativeProtocol.DEFAULT_MAX_STREAMS_PER_SESSION;
        this.maxFlowsPerSession = maxFlowsPerSession > 0
                ? Math.min(65535, maxFlowsPerSession) : NativeProtocol.DEFAULT_MAX_FLOWS_PER_SESSION;
    }

    public static MultiplexSocketSnapshot fromSocksConfig(SocksConfig socksConfig) {
        if (socksConfig == null) {
            return new MultiplexSocketSnapshot(null, DEFAULT_UDP_MTU, 0,
                    DEFAULT_MAX_BUSINESS_INFLATE_BYTES,
                    NativeProtocol.DEFAULT_MAX_STREAMS_PER_SESSION,
                    NativeProtocol.DEFAULT_MAX_FLOWS_PER_SESSION);
        }
        return new MultiplexSocketSnapshot(
                socksConfig,
                socksConfig.resolveDailyUdpMtu(),
                socksConfig.getTcpCompressionLevel(),
                socksConfig.getMaxBusinessInflateBytes(),
                socksConfig.getNativeMaxStreamsPerSession(),
                socksConfig.getNativeMaxFlowsPerSession());
    }

    public static MultiplexSocketSnapshot fromTransportConfig(TransportConfig config, boolean server) {
        if (config == null) {
            return fromSocksConfig(null);
        }
        SocketConfig sc = server ? config.getTcpServerConfig() : config.getTcpClientConfig();
        int comp = config.isEnableCompression() ? config.getCompressionLevel() : 0;
        int maxFlows = config.isReliableNative() ? 1 : NativeProtocol.DEFAULT_MAX_FLOWS_PER_SESSION;
        return new MultiplexSocketSnapshot(
                sc,
                config.getUdpMtu(),
                comp,
                config.getMaxBusinessInflateBytes(),
                config.getMaxStreamsPerSession(),
                maxFlows);
    }
}
