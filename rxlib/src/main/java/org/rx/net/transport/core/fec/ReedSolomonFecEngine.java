package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * Unified Reed-Solomon {@link FecEngine} for {@code weak} (20:10 / 10:5 / adaptive / 8ms)
 * and {@code game-fec} (2:4 / 2:2 / 1ms) profiles.
 */
public final class ReedSolomonFecEngine implements FecEngine {
    private final RsFecProfile profile;
    private final FecStats stats = new FecStats();
    private final RecoveryMemoryBudget.Slice memorySlice;
    private final FecGroupEncoder encoder;
    private final FecGroupDecoder decoder;
    private int lastFeedbackSeq;
    private int cleanWindows;
    private boolean closed;

    public ReedSolomonFecEngine(ByteBufAllocator alloc, RsFecProfile profile,
                                LongSupplier clockMillis, RecoveryMemoryBudget globalBudget) {
        this(alloc, profile, clockMillis, globalBudget, 2L * 1024L * 1024L);
    }

    public ReedSolomonFecEngine(ByteBufAllocator alloc, RsFecProfile profile,
                                LongSupplier clockMillis, RecoveryMemoryBudget globalBudget,
                                long perSessionDecodeCapBytes) {
        if (profile == null) {
            throw new NullPointerException("profile");
        }
        ByteBufAllocator a = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        LongSupplier clk = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        this.profile = profile;
        this.memorySlice = new RecoveryMemoryBudget.Slice(globalBudget, perSessionDecodeCapBytes);
        this.encoder = new FecGroupEncoder(a, profile, clk, stats, this.memorySlice);
        this.decoder = new FecGroupDecoder(a, profile, clk, stats, this.memorySlice);
    }

    public RsFecProfile profile() {
        return profile;
    }

    public FecGroupEncoder encoder() {
        return encoder;
    }

    public FecGroupDecoder decoder() {
        return decoder;
    }

    @Override
    public void setWireHeadroom(int wireHeadroom) {
        encoder.setWireHeadroom(wireHeadroom);
    }

    @Override
    public void setParityAcceptGate(IntPredicate gate) {
        encoder.setParityAcceptGate(gate);
    }

    @Override
    public int maxOverheadBytes() {
        // 10B FEC header + 2B embedded length inside parity shard
        return FecGroupEncoder.HEADER_BYTES + 2;
    }

    @Override
    public boolean isParityOrExtraCopy(ByteBuf wirePayload) {
        return wirePayload != null && wirePayload.isReadable()
                && (wirePayload.getUnsignedByte(wirePayload.readerIndex()) & FecGroupEncoder.FLAG_PARITY) != 0;
    }

    @Override
    public void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        if (closed) {
            return;
        }
        encoder.encode(payload, bypassFec, wireOut);
    }

    @Override
    public int kcpHeadroomBytes() {
        return encoder.kcpHeadroomBytes();
    }

    @Override
    public void encodeKcp(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        if (!closed) {
            encoder.encode(payload, bypassFec, wireOut, true);
        }
    }

    @Override
    public void decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        if (closed) {
            return;
        }
        decoder.decode(wirePacket, appOut, controlOut);
    }

    @Override
    public void onControl(ByteBuf controlPacket, Consumer<ByteBuf> wireOut) {
        if (closed || controlPacket == null || controlPacket.readableBytes() < 12) {
            return;
        }
        int pos = controlPacket.readerIndex();
        if (controlPacket.getUnsignedByte(pos) != FecGroupEncoder.VER_FEEDBACK) {
            return;
        }
        int seq = controlPacket.getInt(pos + 1);
        if (seq - lastFeedbackSeq <= 0 && lastFeedbackSeq != 0) {
            return;
        }
        lastFeedbackSeq = seq;
        if (!profile.isAdaptiveThrottling()) {
            return;
        }
        int rawReceived = controlPacket.getUnsignedShort(pos + 5);
        int rawExpected = controlPacket.getUnsignedShort(pos + 7);
        int recovered = controlPacket.getUnsignedShort(pos + 9);
        int maxBurst = controlPacket.getUnsignedByte(pos + 11);
        if (rawExpected <= 0 || rawReceived > rawExpected) {
            return;
        }
        double lossRate = (double) (rawExpected - rawReceived) / (double) rawExpected;
        adaptWeakRedundancy(lossRate, rawExpected, recovered, maxBurst);
    }

    /**
     * Unified adaptive RS redundancy control for {@code weak} (Item 06 &amp; P03):
     * <ul>
     *   <li>Stream lane (KCP ARQ underneath): light-overhead tiers 10:0 (clean bypass with probe seq) /
     *       20:1 / 20:2 / 20:3 / 20:4 / 20:6 / 20:10 (extreme >=28% loss or >6 burst).</li>
     *   <li>Normal UDP lane (no KCP ARQ): higher step-down hysteresis and min sample size, scales up to
     *       20:16 / 20:20 under severe burst or >=28% loss, and steps down cleanly when link recovers.</li>
     * </ul>
     */
    private void adaptWeakRedundancy(double lossRate, int rawExpected, int recovered, int maxBurst) {
        double cleanThreshold = profile.isDatagramLane() ? 0.002 : 0.005;
        if (lossRate <= cleanThreshold && recovered == 0) {
            if (rawExpected >= profile.minSampleForStepDown()) {
                cleanWindows++;
                if (cleanWindows >= profile.cleanWindowsToBypass()) {
                    profile.setTarget(10, 0); // clean-link bypass (keeps bypass probe seq active!)
                } else if (profile.isDatagramLane()) {
                    if (cleanWindows >= 4) {
                        profile.setTarget(10, 1);
                    } else if (cleanWindows >= 2) {
                        profile.setTarget(10, 2);
                    }
                } else if (cleanWindows >= 2) {
                    profile.setTarget(20, 1);
                }
            }
            return;
        }
        cleanWindows = 0;
        if (profile.isDatagramLane()) {
            if (lossRate < 0.02 && maxBurst <= 1) {
                profile.setTarget(10, 2);
            } else if (lossRate < 0.06 && maxBurst <= 2) {
                profile.setTarget(10, 4);
            } else if (lossRate < 0.12 && maxBurst <= 3) {
                profile.setTarget(20, 8);
            } else if (lossRate < 0.20 && maxBurst <= 4) {
                profile.setTarget(20, 12);
            } else if (lossRate < 0.28 && maxBurst <= 6) {
                profile.setTarget(20, 16);
            } else {
                profile.setTarget(profile.maxK(), profile.maxM());
            }
            return;
        }
        // Stream lane has KCP fast-retransmit ARQ underneath: keep low-loss links (<4.5%) from
        // over-escalating to 20:4..20:10 on rare micro-burst outliers while preserving full RS
        // recovery capacity at genuine >=5% high-loss links.
        if (lossRate < 0.02) {
            profile.setTarget(20, maxBurst <= 2 ? 1 : 2);
        } else if (lossRate < 0.045) {
            profile.setTarget(20, maxBurst <= 3 ? 2 : 3);
        } else if (lossRate < 0.11) {
            profile.setTarget(20, maxBurst <= 3 ? 3 : 4);
        } else if (lossRate < 0.17) {
            profile.setTarget(20, maxBurst <= 4 ? 4 : 6);
        } else if (lossRate < 0.22) {
            profile.setTarget(20, maxBurst <= 5 ? 6 : 8);
        } else if (lossRate < 0.28) {
            profile.setTarget(20, maxBurst <= 6 ? 8 : 10);
        } else {
            profile.setTarget(profile.maxK(), profile.maxM());
        }
    }

    @Override
    public void tick(long nowMillis, Consumer<ByteBuf> wireOut) {
        tick(nowMillis, wireOut, null);
    }

    @Override
    public void tick(long nowMillis, Consumer<ByteBuf> wireOut, Consumer<ByteBuf> controlOut) {
        if (closed) {
            return;
        }
        encoder.tick(nowMillis, wireOut);
        decoder.tick(nowMillis, controlOut);
    }

    @Override
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        long enc = encoder.nextDelayMillis(nowMillis);
        long dec = decoder.nextDelayMillis(nowMillis);
        if (enc < 0) {
            return dec;
        }
        return dec < 0 ? enc : Math.min(enc, dec);
    }

    @Override
    public void updateMaxPayloadBytes(int maxPayloadBytes) {
        encoder.updateMaxPayloadBytes(maxPayloadBytes);
        decoder.updateMaxPayloadBytes(maxPayloadBytes);
    }

    @Override
    public void resetEpoch() {
        cleanWindows = 0;
        lastFeedbackSeq = 0;
        profile.resetTarget();
        encoder.resetEpoch();
        decoder.resetEpoch();
    }

    @Override
    public long bufferedBytes() {
        return encoder.bufferedBytes() + decoder.bufferedBytes();
    }

    @Override
    public FecStats stats() {
        return stats;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        encoder.close();
        decoder.close();
        memorySlice.releaseAll();
    }
}
