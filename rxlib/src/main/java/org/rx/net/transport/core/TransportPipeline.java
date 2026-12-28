package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.compression.JdkZlibDecoder;
import io.netty.handler.codec.compression.ZlibWrapper;
import org.rx.net.CipherDecoder;
import org.rx.net.CipherEncoder;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.Sockets;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Single Transport Core owner for physical TCP egress framing and logical stream codecs
 * (bounded zlib stream compression &amp; FAST AEAD), enforcing idempotency and preventing
 * accidental double-compression or double-encryption across TransportClient/Server,
 * TransportCoreCarrier, RssUdpFirstSession, Native v4 streams, and Sockets delegates (T04).
 */
public final class TransportPipeline {
    public static final String CORE_AEAD = "coreAead";
    public static final String CORE_ZIP_DECODER = "coreZipDecoder";
    public static final String CORE_ZIP_ENCODER = "coreZipEncoder";

    private TransportPipeline() {
    }

    // ---- Physical TCP Egress (installed strictly once per physical TCP channel) ----

    public static void installPhysicalClientEgress(ChannelPipeline pipeline, EgressConfig egress) {
        if (pipeline == null || egress == null) {
            return;
        }
        Channel ch = pipeline.channel();
        if (ch.attr(EgressCodec.ATTR_SELECTED).get() != null) {
            return;
        }
        EgressCodec.installClient(pipeline, egress);
    }

    public static void installPhysicalServerEgress(ChannelPipeline pipeline, EgressConfig egress,
                                                   EgressCodec.InnerProtocol innerProtocol) {
        if (pipeline == null || egress == null) {
            return;
        }
        Channel ch = pipeline.channel();
        if (ch.attr(EgressCodec.ATTR_SELECTED).get() != null
                || pipeline.get(EgressCodec.AUTO_DETECTOR_NAME) != null) {
            return;
        }
        EgressCodec.installServer(pipeline, egress, innerProtocol);
    }

    static void installSessionCodecs(ChannelPipeline pipeline, boolean clientRole, TransportConfig config,
                                     long sessionId, byte[] clientNonce, byte[] serverNonce,
                                     boolean useAead, boolean useCompress, int negotiatedCompLevel) {
        if (useAead) {
            byte[] material = TransportProtocol.deriveAeadKeyMaterial(config.getAuthSecret(), sessionId, clientNonce, serverNonce);
            try {
                installStreamAead(pipeline, null, CORE_AEAD, clientRole, material);
            } finally {
                Arrays.fill(material, (byte) 0);
            }
        }
        if (useCompress) {
            int maxInflate = Math.max(config.getMaxFrameBytes() + 64 * 1024, config.getMaxBusinessInflateBytes());
            installStreamCompression(pipeline, null, CORE_ZIP_DECODER, CORE_ZIP_ENCODER,
                    true, true, negotiatedCompLevel, maxInflate, false);
        }
    }

    // ---- Logical Stream AEAD (installed strictly once per logical stream) ----

    public static void installStreamAead(ChannelPipeline pipeline, String beforeName, String handlerName,
                                         boolean clientRole, byte[] keyMaterial) {
        if (pipeline == null) {
            return;
        }
        String name = handlerName == null ? CORE_AEAD : handlerName;
        if (pipeline.get(name) != null) {
            return;
        }
        if (hasStreamAead(pipeline) || hasLegacyCipher(pipeline)) {
            throw new IllegalStateException("Duplicate stream encryption detected on pipeline: " + pipeline.names());
        }
        addBeforeOrLast(pipeline, beforeName, name, new TransportAeadCodec(clientRole, keyMaterial));
    }

    private static void addBeforeOrLast(ChannelPipeline pipeline, String beforeName, String name, ChannelHandler handler) {
        if (beforeName != null && pipeline.context(beforeName) != null) {
            pipeline.addBefore(beforeName, name, handler);
        } else {
            pipeline.addLast(name, handler);
        }
    }

    // ---- Unified Bounded Stream Zlib Compression (installed strictly once per logical stream) ----

    public static ChannelHandler newBoundedZlibDecoder(int maxInflateBytes) {
        return new BoundedZlibDecoder(Math.max(4096, maxInflateBytes));
    }

    public static ChannelHandler newStreamZlibEncoder(int level) {
        return new AdaptiveZlibEncoder(level);
    }

    public static ChannelHandler newStreamZlibEncoder(Channel channel, int level, boolean lazyUntilActive) {
        if (!lazyUntilActive || (channel != null && channel.isActive())) {
            return newStreamZlibEncoder(level);
        }
        return new LazyStreamZlibEncoder(level);
    }

    /**
     * Installs bounded zlib stream compression onto {@code pipeline}, verifying no duplicate zlib
     * layer exists under another name.
     */
    public static void installStreamCompression(ChannelPipeline pipeline,
                                                String beforeName,
                                                String decoderName,
                                                String encoderName,
                                                boolean decode,
                                                boolean encode,
                                                int level,
                                                int maxInflateBytes,
                                                boolean lazyEncoder) {
        if (pipeline == null || (!decode && !encode)) {
            return;
        }
        String decName = decoderName == null ? Sockets.ZIP_DECODER : decoderName;
        String encName = encoderName == null ? Sockets.ZIP_ENCODER : encoderName;
        if (decode && pipeline.get(decName) == null) {
            if (countZlibDecoders(pipeline) > 0) {
                throw new IllegalStateException("Duplicate stream zlib decoder detected on pipeline: " + pipeline.names());
            }
            addBeforeOrLast(pipeline, beforeName, decName, newBoundedZlibDecoder(maxInflateBytes));
        }
        if (encode && pipeline.get(encName) == null) {
            if (countZlibEncoders(pipeline) > 0) {
                throw new IllegalStateException("Duplicate stream zlib encoder detected on pipeline: " + pipeline.names());
            }
            addBeforeOrLast(pipeline, beforeName, encName, newStreamZlibEncoder(pipeline.channel(), level, lazyEncoder));
        }
    }

    /**
     * Installs bounded zlib stream compression at the head of a logical channel (e.g. RssUdpFirstChannel).
     */
    public static void installLogicalHeadCompression(ChannelPipeline pipeline, int level, int maxInflateBytes) {
        if (pipeline == null || level <= 0) {
            return;
        }
        if (pipeline.get(Sockets.ZIP_DECODER) != null || pipeline.get(Sockets.ZIP_ENCODER) != null) {
            return;
        }
        if (countZlibDecoders(pipeline) > 0 || countZlibEncoders(pipeline) > 0) {
            throw new IllegalStateException("Duplicate stream zlib compression detected on pipeline: " + pipeline.names());
        }
        pipeline.addFirst(Sockets.ZIP_ENCODER, newStreamZlibEncoder(level));
        pipeline.addFirst(Sockets.ZIP_DECODER, newBoundedZlibDecoder(maxInflateBytes));
    }

    // ---- Pipeline Inspection / Verification (T5.5) ----

    public static boolean hasStreamAead(ChannelPipeline pipeline) {
        return pipeline != null && pipeline.get(TransportAeadCodec.class) != null;
    }

    public static boolean hasLegacyCipher(ChannelPipeline pipeline) {
        return pipeline != null && (pipeline.get(CipherDecoder.class) != null || pipeline.get(CipherEncoder.class) != null);
    }

    public static boolean hasStreamCompression(ChannelPipeline pipeline) {
        return countZlibDecoders(pipeline) > 0 || countZlibEncoders(pipeline) > 0;
    }

    public static int countZlibDecoders(ChannelPipeline pipeline) {
        return countZlib(pipeline, false);
    }

    public static int countZlibEncoders(ChannelPipeline pipeline) {
        return countZlib(pipeline, true);
    }

    private static int countZlib(ChannelPipeline pipeline, boolean encoder) {
        if (pipeline == null) {
            return 0;
        }
        int count = 0;
        for (Map.Entry<String, ChannelHandler> e : pipeline) {
            // Physical TCP egress ZLIB_STORED framing (rxEgress*) is a separate physical boundary, not business zlib (T5.2).
            if (isPhysicalEgressHandlerName(e.getKey())) {
                continue;
            }
            if (encoder ? isZlibEncoder(e.getValue()) : e.getValue() instanceof JdkZlibDecoder) {
                count++;
            }
        }
        return count;
    }

    private static boolean isZlibEncoder(ChannelHandler handler) {
        return handler instanceof io.netty.handler.codec.compression.ZlibEncoder || handler instanceof LazyStreamZlibEncoder;
    }

    private static boolean isPhysicalEgressHandlerName(String name) {
        return name != null && name.startsWith("rxEgress");
    }

    public static PipelineSnapshot snapshot(ChannelPipeline pipeline) {
        int aead = 0;
        int legacyCipher = 0;
        int zipDec = 0;
        int zipEnc = 0;
        EgressCodec egress = pipeline != null ? pipeline.channel().attr(EgressCodec.ATTR_SELECTED).get() : null;
        if (pipeline != null) {
            for (Map.Entry<String, ChannelHandler> e : pipeline) {
                if (isPhysicalEgressHandlerName(e.getKey())) {
                    continue;
                }
                ChannelHandler h = e.getValue();
                if (h instanceof TransportAeadCodec) {
                    aead++;
                } else if (h instanceof CipherDecoder || h instanceof CipherEncoder) {
                    legacyCipher++;
                } else if (h instanceof JdkZlibDecoder) {
                    zipDec++;
                } else if (isZlibEncoder(h)) {
                    zipEnc++;
                }
            }
        }
        return new PipelineSnapshot(egress, aead, legacyCipher, zipDec, zipEnc);
    }

    public static final class PipelineSnapshot {
        public final EgressCodec egress;
        public final int aeadCount;
        public final int legacyCipherCount;
        public final int zlibDecoderCount;
        public final int zlibEncoderCount;

        PipelineSnapshot(EgressCodec egress, int aeadCount, int legacyCipherCount,
                         int zlibDecoderCount, int zlibEncoderCount) {
            this.egress = egress;
            this.aeadCount = aeadCount;
            this.legacyCipherCount = legacyCipherCount;
            this.zlibDecoderCount = zlibDecoderCount;
            this.zlibEncoderCount = zlibEncoderCount;
        }

        public boolean hasDuplicateCompression() {
            return zlibDecoderCount > 1 || zlibEncoderCount > 1;
        }

        public boolean hasDuplicateEncryption() {
            return aeadCount > 1 || (aeadCount > 0 && legacyCipherCount > 0);
        }
    }

    private static final class BoundedZlibDecoder extends JdkZlibDecoder {
        BoundedZlibDecoder(int maxAllocation) {
            super(ZlibWrapper.ZLIB, maxAllocation);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            try {
                super.decode(ctx, in, out);
            } catch (Exception malformed) {
                in.skipBytes(in.readableBytes());
                ctx.close();
                throw malformed;
            }
        }
    }

    public static boolean isLazyStreamZlibEncoder(ChannelHandler handler) {
        return handler instanceof LazyStreamZlibEncoder;
    }

    /**
     * Defers installing stream ZlibEncoder until channelActive so connect/DNS failure before activation
     * never flushes an unwanted zlib trailer.
     */
    static final class LazyStreamZlibEncoder extends ChannelInboundHandlerAdapter {
        private final int level;

        LazyStreamZlibEncoder(int level) {
            this.level = level;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            ChannelPipeline p = ctx.pipeline();
            ChannelHandlerContext current = p.context(this);
            if (current != null) {
                p.replace(current.name(), current.name(), newStreamZlibEncoder(level));
            }
            ctx.fireChannelActive();
        }
    }
}
