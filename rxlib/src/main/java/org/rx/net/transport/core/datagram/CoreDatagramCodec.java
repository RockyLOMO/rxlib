package org.rx.net.transport.core.datagram;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import net.jpountz.lz4.LZ4Exception;
import org.rx.net.udp.compress.UdpCompressSupport;

import java.util.concurrent.TimeUnit;

/**
 * Business-agnostic, event-loop-confined LZ4 fast datagram codec for Transport Core (T05).
 *
 * <p>Wire framing (unambiguous for arbitrary opaque payloads):
 * <ul>
 *   <li>{@code [0x00][raw payload]} — uncompressed datagram</li>
 *   <li>{@code [0x01][origLen:2][lz4 block]} — LZ4-compressed datagram</li>
 * </ul>
 * Uses adaptive bypass: if 8 consecutive eligible payloads fail to save {@code >= 24 bytes} AND {@code >= 12%},
 * compression pauses for 30 seconds before probing again.</p>
 */
public final class CoreDatagramCodec {
    public static final int MAX_DATAGRAM_BYTES = 65507;
    public static final byte TAG_RAW = 0x00;
    public static final byte TAG_LZ4 = 0x01;
    public static final int RAW_HEADER_BYTES = 1;
    public static final int LZ4_HEADER_BYTES = 3; // tag(1) + origLen(2)

    private static final int MIN_PAYLOAD = 96;
    private static final int MIN_SAVED_BYTES = 24;
    private static final int MIN_SAVED_PERCENT = 12;
    private static final int BYPASS_MISS_THRESHOLD = 8;
    private static final long BYPASS_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final boolean compressionEnabled;
    private int consecutiveLowGain;
    private long bypassStartedNanos;
    private long compressedCount;
    private long rawPassCount;
    private long bypassSkipCount;
    private long decodeErrors;

    public CoreDatagramCodec(boolean compressionEnabled) {
        this.compressionEnabled = compressionEnabled;
    }

    public boolean isCompressionEnabled() {
        return compressionEnabled;
    }

    public long compressedCount() {
        return compressedCount;
    }

    public long rawPassCount() {
        return rawPassCount;
    }

    public long bypassSkipCount() {
        return bypassSkipCount;
    }

    public long decodeErrors() {
        return decodeErrors;
    }

    /**
     * Encodes an application datagram into a framed buffer ({@link #TAG_RAW} or {@link #TAG_LZ4}).
     * Borrows {@code input} (does NOT release it). Caller owns the returned {@link ByteBuf}.
     */
    public ByteBuf encode(ByteBufAllocator alloc, ByteBuf input, long nowNanos) {
        int len = input.readableBytes();
        if (len <= 0 || len > MAX_DATAGRAM_BYTES) {
            throw new IllegalArgumentException("Invalid datagram length: " + len);
        }
        if (compressionEnabled && len >= MIN_PAYLOAD) {
            if (consecutiveLowGain >= BYPASS_MISS_THRESHOLD && (nowNanos - bypassStartedNanos) < BYPASS_NANOS) {
                bypassSkipCount++;
            } else {
                int maxCompressed = UdpCompressSupport.maxCompressedLength(len, 0);
                ByteBuf out = alloc.ioBuffer(LZ4_HEADER_BYTES + maxCompressed, LZ4_HEADER_BYTES + maxCompressed);
                boolean handedOff = false;
                try {
                    int compressed = UdpCompressSupport.compress(
                            input, input.readerIndex(), len, out, LZ4_HEADER_BYTES, maxCompressed, 0);
                    int saved = len - (LZ4_HEADER_BYTES + compressed);
                    if (saved >= MIN_SAVED_BYTES && saved * 100 >= len * MIN_SAVED_PERCENT) {
                        consecutiveLowGain = 0;
                        out.setByte(0, TAG_LZ4);
                        out.setShort(1, len);
                        out.writerIndex(LZ4_HEADER_BYTES + compressed);
                        compressedCount++;
                        handedOff = true;
                        return out;
                    }
                    if (consecutiveLowGain < BYPASS_MISS_THRESHOLD) {
                        consecutiveLowGain++;
                    }
                    if (consecutiveLowGain >= BYPASS_MISS_THRESHOLD) {
                        bypassStartedNanos = nowNanos;
                    }
                } finally {
                    if (!handedOff) {
                        out.release();
                    }
                }
            }
        }
        rawPassCount++;
        ByteBuf raw = alloc.ioBuffer(RAW_HEADER_BYTES + len, RAW_HEADER_BYTES + len);
        raw.writeByte(TAG_RAW);
        raw.writeBytes(input, input.readerIndex(), len);
        return raw;
    }

    /**
     * Decodes a framed buffer ({@link #TAG_RAW} or {@link #TAG_LZ4}) into an owned application datagram.
     * Takes ownership of {@code framed} (always released, even on malformed input).
     * Returns {@code null} if malformed or exceeds {@code maxDatagramBytes}.
     */
    public ByteBuf decode(ByteBufAllocator alloc, ByteBuf framed, int maxDatagramBytes) {
        try {
            int limit = Math.min(MAX_DATAGRAM_BYTES, Math.max(1, maxDatagramBytes));
            int readable = framed.readableBytes();
            if (readable < RAW_HEADER_BYTES + 1) {
                decodeErrors++;
                return null;
            }
            int pos = framed.readerIndex();
            byte tag = framed.getByte(pos);
            if (tag == TAG_RAW) {
                int rawLen = readable - RAW_HEADER_BYTES;
                if (rawLen <= 0 || rawLen > limit) {
                    decodeErrors++;
                    return null;
                }
                return framed.retainedSlice(pos + RAW_HEADER_BYTES, rawLen);
            }
            if (tag == TAG_LZ4) {
                if (readable <= LZ4_HEADER_BYTES) {
                    decodeErrors++;
                    return null;
                }
                int origLen = framed.getUnsignedShort(pos + 1);
                int compLen = readable - LZ4_HEADER_BYTES;
                if (origLen < MIN_PAYLOAD || origLen > limit || compLen >= origLen) {
                    decodeErrors++;
                    return null;
                }
                ByteBuf decoded = alloc.ioBuffer(origLen, origLen);
                boolean ok = false;
                try {
                    int actual = UdpCompressSupport.decompress(
                            framed, pos + LZ4_HEADER_BYTES, compLen, decoded, 0, origLen);
                    if (actual != origLen) {
                        decodeErrors++;
                        return null;
                    }
                    decoded.writerIndex(origLen);
                    ok = true;
                    return decoded;
                } catch (LZ4Exception ignored) {
                    decodeErrors++;
                    return null;
                } finally {
                    if (!ok) {
                        decoded.release();
                    }
                }
            }
            decodeErrors++;
            return null;
        } finally {
            framed.release();
        }
    }
}
