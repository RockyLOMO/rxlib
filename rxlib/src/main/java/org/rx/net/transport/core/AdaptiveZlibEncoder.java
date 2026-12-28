package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.compression.ZlibEncoder;

import java.util.zip.Deflater;

/**
 * RFC 1950 standard ZLIB stream encoder with adaptive entropy bypass (P05b/P05c).
 *
 * <p>Starts at the configured {@code baseLevel} so compressible text/JSON/HTML/RPC payloads retain
 * full compression ratio from byte 0. When consecutive probe windows show {@code >= 96%} compressed-to-raw
 * ratio (TLS, media, random, already-compressed traffic), switches the live {@link Deflater} to
 * {@link Deflater#NO_COMPRESSION} (standard RFC 1951 stored blocks, 100% compatible with unmodified
 * {@code JdkZlibDecoder} / {@code Inflater} peers) and periodically re-probes every 512 KiB so mixed
 * streams automatically re-engage compression if compressible data resumes.</p>
 */
public final class AdaptiveZlibEncoder extends ZlibEncoder {
    private static final int PROBE_WINDOW_BYTES = 8 * 1024;
    private static final int REPROBE_INTERVAL_BYTES = 512 * 1024;
    private static final long MAX_REPROBE_INTERVAL_BYTES = 32L * 1024 * 1024;
    private static final int INCOMPRESSIBLE_STRIKES_TO_BYPASS = 2;
    private static final int INCOMPRESSIBLE_RATIO_PCT = 96;
    private static final int REENGAGE_RATIO_PCT = 88;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final int baseLevel;
    private final Deflater deflater;
    private volatile ChannelHandlerContext ctx;
    private volatile boolean finished;
    private boolean ended;

    private int currentLevel;
    private boolean levelSwitchPending;
    private boolean reprobing;
    private long probeRawBytes;
    private long probeCompBytes;
    private int incompressibleStrikes;
    private long storedBytesSinceReprobe;
    private long currentReprobeIntervalBytes = REPROBE_INTERVAL_BYTES;
    private byte[] inputScratch;

    public AdaptiveZlibEncoder(int compressionLevel) {
        int lvl = compressionLevel < 0 ? Deflater.DEFAULT_COMPRESSION : Math.max(1, Math.min(9, compressionLevel));
        this.baseLevel = lvl;
        this.currentLevel = lvl;
        this.deflater = new Deflater(lvl, false);
    }

    public int currentLevel() {
        return currentLevel;
    }

    public boolean isStoredMode() {
        return currentLevel == Deflater.NO_COMPRESSION;
    }

    @Override
    public boolean isClosed() {
        return finished;
    }

    @Override
    public ChannelFuture close() {
        ChannelHandlerContext c = ctx;
        if (c == null) {
            throw new IllegalStateException("not added to a pipeline");
        }
        return close(c.newPromise());
    }

    @Override
    public ChannelFuture close(final ChannelPromise promise) {
        final ChannelHandlerContext c = ctx;
        if (c == null) {
            throw new IllegalStateException("not added to a pipeline");
        }
        if (c.executor().inEventLoop()) {
            return finishEncode(c, promise);
        }
        c.executor().execute(() -> finishEncode(c, promise));
        return promise;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        endDeflater();
    }

    @Override
    protected ByteBuf allocateBuffer(ChannelHandlerContext ctx, ByteBuf msg, boolean preferDirect) {
        int readable = msg.readableBytes();
        int sizeEstimate = (int) Math.ceil(readable * 1.001) + 24;
        // Heap buffer allows Deflater.deflate() to write directly into out.array() without extra scratch copies.
        return ctx.alloc().heapBuffer(Math.max(64, sizeEstimate));
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf uncompressed, ByteBuf out) {
        if (finished || ended) {
            return;
        }
        int len = uncompressed.readableBytes();
        if (len == 0) {
            return;
        }
        int outStart = out.writerIndex();
        if (levelSwitchPending) {
            // zlib deflateParams() compresses any available input with the OLD level before switching;
            // invoke once with empty input after prior SYNC_FLUSH so the new level applies immediately!
            levelSwitchPending = false;
            deflater.setInput(EMPTY_BYTES, 0, 0);
            int writerIndex = out.writerIndex();
            int n = deflater.deflate(out.array(), out.arrayOffset() + writerIndex, out.writableBytes(), Deflater.NO_FLUSH);
            if (n > 0) {
                out.writerIndex(writerIndex + n);
            }
            outStart = out.writerIndex();
        }
        if (uncompressed.hasArray()) {
            deflater.setInput(uncompressed.array(), uncompressed.arrayOffset() + uncompressed.readerIndex(), len);
            uncompressed.skipBytes(len);
        } else {
            if (inputScratch == null || inputScratch.length < len) {
                int cap = Math.min(Math.max(len, 8192), 65536);
                if (len <= cap) {
                    inputScratch = new byte[cap];
                } else {
                    inputScratch = new byte[len];
                }
            }
            uncompressed.readBytes(inputScratch, 0, len);
            deflater.setInput(inputScratch, 0, len);
        }
        deflateSyncFlush(out);
        int compLen = out.writerIndex() - outStart;
        updateAdaptiveLevel(len, compLen);
    }

    private void deflateSyncFlush(ByteBuf out) {
        while (true) {
            int writerIndex = out.writerIndex();
            int writable = out.writableBytes();
            if (writable < 64) {
                out.ensureWritable(Math.max(256, out.capacity() >>> 1));
                writable = out.writableBytes();
            }
            int numBytes = deflater.deflate(out.array(), out.arrayOffset() + writerIndex, writable, Deflater.SYNC_FLUSH);
            if (numBytes > 0) {
                out.writerIndex(writerIndex + numBytes);
                if (numBytes == writable) {
                    // Output buffer filled completely; grow and keep draining until SYNC_FLUSH finishes.
                    out.ensureWritable(Math.max(256, writable));
                    continue;
                }
            }
            if (deflater.needsInput()) {
                break;
            }
            if (numBytes == 0) {
                out.ensureWritable(Math.max(256, writable));
            }
        }
    }

    private void updateAdaptiveLevel(int rawBytes, int compBytes) {
        if (currentLevel == Deflater.NO_COMPRESSION) {
            storedBytesSinceReprobe += rawBytes;
            if (storedBytesSinceReprobe >= currentReprobeIntervalBytes) {
                storedBytesSinceReprobe = 0L;
                probeRawBytes = 0L;
                probeCompBytes = 0L;
                reprobing = true;
                currentLevel = baseLevel;
                deflater.setLevel(baseLevel);
                levelSwitchPending = true;
            }
            return;
        }
        probeRawBytes += rawBytes;
        probeCompBytes += compBytes;
        if (probeRawBytes < PROBE_WINDOW_BYTES) {
            return;
        }
        long ratioPct = (probeCompBytes * 100L) / Math.max(1L, probeRawBytes);
        probeRawBytes = 0L;
        probeCompBytes = 0L;
        if (reprobing) {
            reprobing = false;
            if (ratioPct < REENGAGE_RATIO_PCT) {
                incompressibleStrikes = 0;
                currentReprobeIntervalBytes = REPROBE_INTERVAL_BYTES;
            } else {
                currentLevel = Deflater.NO_COMPRESSION;
                storedBytesSinceReprobe = 0L;
                currentReprobeIntervalBytes = Math.min(MAX_REPROBE_INTERVAL_BYTES, currentReprobeIntervalBytes << 2);
                deflater.setLevel(Deflater.NO_COMPRESSION);
                levelSwitchPending = true;
            }
            return;
        }
        if (ratioPct >= INCOMPRESSIBLE_RATIO_PCT) {
            incompressibleStrikes++;
            if (incompressibleStrikes >= INCOMPRESSIBLE_STRIKES_TO_BYPASS) {
                currentLevel = Deflater.NO_COMPRESSION;
                storedBytesSinceReprobe = 0L;
                currentReprobeIntervalBytes = REPROBE_INTERVAL_BYTES;
                deflater.setLevel(Deflater.NO_COMPRESSION);
                levelSwitchPending = true;
            }
        } else {
            incompressibleStrikes = 0;
        }
    }

    @Override
    public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) {
        ChannelFuture f = finishEncode(ctx, ctx.newPromise());
        if (!f.isDone()) {
            f.addListener((ChannelFutureListener) future -> ctx.close(promise));
        } else {
            ctx.close(promise);
        }
    }

    private ChannelFuture finishEncode(ChannelHandlerContext ctx, ChannelPromise promise) {
        if (finished || ended) {
            promise.setSuccess();
            return promise;
        }
        finished = true;
        ByteBuf footer = ctx.alloc().heapBuffer(64);
        try {
            deflater.finish();
            while (!deflater.finished()) {
                int writerIndex = footer.writerIndex();
                int writable = footer.writableBytes();
                if (writable < 32) {
                    footer.ensureWritable(64);
                    writable = footer.writableBytes();
                }
                int n = deflater.deflate(footer.array(), footer.arrayOffset() + writerIndex, writable);
                if (n > 0) {
                    footer.writerIndex(writerIndex + n);
                } else if (deflater.needsInput()) {
                    break;
                } else {
                    footer.ensureWritable(64);
                }
            }
        } finally {
            endDeflater();
        }
        if (footer.isReadable()) {
            return ctx.writeAndFlush(footer, promise);
        }
        footer.release();
        promise.setSuccess();
        return promise;
    }

    private void endDeflater() {
        if (!ended) {
            ended = true;
            finished = true;
            inputScratch = null;
            deflater.end();
        }
    }
}
