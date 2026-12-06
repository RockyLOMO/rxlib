/*
 * Mode-1 systematic fast-decode FEC manager adapted from wangyu-/UDPspeeder (fec_manager.cpp / fec_manager.h)
 * Upstream commit: 2e39fbc94ec1f54f899801e60d5196c41bc6fa98
 * Upstream license: MIT License
 * Copyright (c) 2017 Yu Wang (wangyucn at gmail.com)
 *
 * Modifications for rxlib:
 * - Strict header validation (version, k/m bounds, shardIdx, MTU, conflicting group metadata,
 *   completed/expired groupId, and RecoveryMemoryBudget) BEFORE allocating group memory.
 * - Uses vendored Backblaze ReedSolomon.decodeMissingDataOnly() to recover only missing data shards.
 * - Emits compact RX loss/recovery/burst observations for adaptive weak throttling.
 */
package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.rx.net.transport.core.internal.vendor.rs.ReedSolomon;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.udp.UdpSequenceWindow;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Systematic mode-1 Reed-Solomon group decoder with strict pre-allocation validation and bounded memory.
 */
public final class FecGroupDecoder implements AutoCloseable {
    private static final int FEEDBACK_GROUP_WINDOW = 8;
    private static final int FAST_LOSS_FEEDBACK_GROUPS = 3;
    /** Factor 4: Bounded per-decoder reusable shard slab pool (~67 KiB max at 1400B MTU) to avoid per-packet byte[] GC churn. */
    private static final int MAX_POOLED_SHARDS = 48;

    private static final class DecodeGroup {
        final int groupId;
        final long createdMillis;
        int k;               // 0 until first parity shard arrives
        int m;
        int shardLen;        // max shard length (includes 2-byte origLen prefix)
        int maxDataShardLen; // max(2 + origLen) among received data shards so far
        int receivedData;
        int receivedParity;
        byte[][] shards;
        int[] shardLens;
        boolean[] present;
        long memoryBytes;
        /** P03: Set when local memory budget refused buffering a shard; excluded from wire loss feedback. */
        boolean localDegraded;

        DecodeGroup(int groupId, long createdMillis) {
            this.groupId = groupId;
            this.createdMillis = createdMillis;
            this.shards = new byte[16][];
            this.shardLens = new int[16];
            this.present = new boolean[16];
        }

        void ensureCapacity(int minSlots) {
            if (shards.length >= minSlots) {
                return;
            }
            int next = Math.max(minSlots, Math.min(128, shards.length * 2));
            shards = Arrays.copyOf(shards, next);
            shardLens = Arrays.copyOf(shardLens, next);
            present = Arrays.copyOf(present, next);
        }
    }

    private final ByteBufAllocator alloc;
    private final RsFecProfile profile;
    private final LongSupplier clockMillis;
    private final FecStats stats;
    private final RecoveryMemoryBudget.Slice memorySlice;
    private final Map<Integer, DecodeGroup> activeGroups = new LinkedHashMap<>();
    private final Deque<byte[]> shardPool = new ArrayDeque<>(MAX_POOLED_SHARDS);

    private UdpSequenceWindow completedGroups = new UdpSequenceWindow(512);
    private int maxPayloadBytes = 1400;
    private long bufferedBytes;
    private boolean closed;

    // Lightweight RX feedback counters
    private int obsGroups;
    private int obsRawReceived;
    private int obsRawExpected;
    private int obsRecovered;
    private int obsMaxBurstLoss;
    private int reportSeq;

    // Bypass-mode probe sequence tracker (so adaptive RS FEC immediately re-engages when loss returns)
    private boolean hasBypassSeq;
    private int lastBypassSeq;
    private int bypassReceived;
    private int bypassExpected;
    private int bypassMaxBurst;

    public FecGroupDecoder(ByteBufAllocator alloc, RsFecProfile profile, LongSupplier clockMillis,
                           FecStats stats, RecoveryMemoryBudget.Slice memorySlice) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.profile = profile;
        this.clockMillis = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        this.stats = stats == null ? new FecStats() : stats;
        this.memorySlice = memorySlice;
    }

    public void updateMaxPayloadBytes(int maxPayloadBytes) {
        int next = Math.max(64, maxPayloadBytes);
        if (next != this.maxPayloadBytes) {
            this.maxPayloadBytes = next;
            shardPool.clear();
        }
    }

    private int poolShardSize() {
        return Math.max(256, maxPayloadBytes + 2);
    }

    private byte[] borrowShard(int minLen) {
        int poolSize = poolShardSize();
        if (minLen <= poolSize) {
            byte[] recycled = shardPool.pollFirst();
            if (recycled != null && recycled.length == poolSize) {
                return recycled;
            }
            return new byte[poolSize];
        }
        return new byte[minLen];
    }

    private void recycleShard(byte[] buf) {
        if (buf != null && buf.length == poolShardSize() && shardPool.size() < MAX_POOLED_SHARDS) {
            shardPool.addFirst(buf);
        }
    }

    public long bufferedBytes() {
        return bufferedBytes;
    }

    public int activeGroupCount() {
        return activeGroups.size();
    }

    /**
     * Decodes an authenticated wire packet (borrowed buffer).
     * Performs strict header bounds & budget validation BEFORE any group allocation.
     */
    public boolean decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        if (closed || wirePacket == null || wirePacket.readableBytes() < FecGroupEncoder.HEADER_BYTES) {
            return false;
        }
        int pos = wirePacket.readerIndex();
        int verFlags = wirePacket.getUnsignedByte(pos);
        int version = (verFlags >>> 4) & 0x0F;
        if (version != FecGroupEncoder.VERSION) {
            return false;
        }
        int flags = verFlags & 0x0F;
        int groupId = wirePacket.getInt(pos + 1);
        int k = wirePacket.getUnsignedByte(pos + 5);
        int m = wirePacket.getUnsignedByte(pos + 6);
        int shardIdx = wirePacket.getUnsignedByte(pos + 7);
        int len = wirePacket.getUnsignedShort(pos + 8);
        int bodyLen = wirePacket.readableBytes() - FecGroupEncoder.HEADER_BYTES;

        if (len != bodyLen) {
            return false;
        }

        // Bypass packet (control or clean-link adaptive bypass)
        if (flags == FecGroupEncoder.FLAG_BYPASS) {
            if (len > maxPayloadBytes) {
                return false;
            }
            if (len > 0) {
                deliverDirect(wirePacket, pos + FecGroupEncoder.HEADER_BYTES, len, appOut);
            } else {
                appOut.accept(Unpooled.EMPTY_BUFFER);
            }
            if (groupId != 0) {
                recordBypassProbe(groupId, controlOut);
            }
            return true;
        }

        boolean isParity;
        if (flags == 0) {
            isParity = false;
            if (groupId == 0 || k != 0 || m != 0 || shardIdx >= RsFecProfile.MAX_DATA_SHARDS
                    || len <= 0 || len > maxPayloadBytes) {
                return false;
            }
        } else if (flags == FecGroupEncoder.FLAG_PARITY) {
            isParity = true;
            if (groupId == 0 || k < 1 || k > RsFecProfile.MAX_DATA_SHARDS
                    || m < 1 || m > RsFecProfile.MAX_PARITY_SHARDS
                    || k + m > 128 || shardIdx < k || shardIdx >= k + m
                    || len < 2 || len > maxPayloadBytes + 2) {
                return false;
            }
        } else {
            return false;
        }

        // Drop packets for already-completed or too-old groups with zero allocation (32-bit rollover safe).
        if (completedGroups.isDuplicateSerial(groupId)) {
            stats.lateOrDuplicateShards++;
            return true;
        }

        long now = clockMillis.getAsLong();
        DecodeGroup group = activeGroups.get(groupId);
        boolean newlyCreated = false;
        if (group == null) {
            evictIfAtCapacity(now, controlOut);
            group = new DecodeGroup(groupId, now);
            activeGroups.put(groupId, group);
            newlyCreated = true;
        }

        // Validate against existing group metadata BEFORE copying or allocating.
        if (isParity) {
            if (group.k == 0) {
                if (group.maxDataShardLen > len) {
                    if (newlyCreated) {
                        activeGroups.remove(groupId);
                    }
                    return false; // Malicious or inconsistent parity length smaller than stored data shard
                }
                // Check no already-stored data shard has idx >= k
                for (int i = k; i < group.present.length; i++) {
                    if (group.present[i]) {
                        return false;
                    }
                }
                group.k = k;
                group.m = m;
                group.shardLen = len;
            } else if (group.k != k || group.m != m || group.shardLen != len) {
                return false; // Conflicting group header
            }
        } else {
            if (group.k > 0) {
                if (shardIdx >= group.k || 2 + len > group.shardLen) {
                    if (newlyCreated) {
                        activeGroups.remove(groupId);
                    }
                    return false;
                }
            }
        }

        group.ensureCapacity(Math.max(shardIdx + 1, group.k + group.m));
        if (group.present[shardIdx]) {
            stats.lateOrDuplicateShards++;
            return true;
        }

        if (!isParity) {
            // 1. Systematic fast delivery (0ms added latency, zero extra held memory!)
            deliverDirect(wirePacket, pos + FecGroupEncoder.HEADER_BYTES, len, appOut);

            // 2. Atomically reserve BEFORE allocating shard buffer for RS recovery of missing siblings
            int storedLen = 2 + len;
            int allocLen = Math.max(storedLen, group.shardLen);
            if (memorySlice != null && !memorySlice.tryReserve(allocLen)) {
                stats.evictedGroups++;
                if (newlyCreated) {
                    activeGroups.remove(groupId);
                } else {
                    group.localDegraded = true;
                }
                return true;
            }
            byte[] buf = borrowShard(allocLen);
            buf[0] = (byte) ((len >>> 8) & 0xFF);
            buf[1] = (byte) (len & 0xFF);
            wirePacket.getBytes(pos + FecGroupEncoder.HEADER_BYTES, buf, 2, len);
            group.shards[shardIdx] = buf;
            group.shardLens[shardIdx] = storedLen;
            group.present[shardIdx] = true;
            group.receivedData++;
            if (storedLen > group.maxDataShardLen) {
                group.maxDataShardLen = storedLen;
            }
            recordReservedGroupBytes(group, allocLen);
        } else {
            if (memorySlice != null && !memorySlice.tryReserve(len)) {
                stats.evictedGroups++;
                if (newlyCreated) {
                    activeGroups.remove(groupId);
                } else {
                    group.localDegraded = true;
                }
                return true;
            }
            byte[] buf = borrowShard(len);
            wirePacket.getBytes(pos + FecGroupEncoder.HEADER_BYTES, buf, 0, len);
            group.shards[shardIdx] = buf;
            group.shardLens[shardIdx] = len;
            group.present[shardIdx] = true;
            group.receivedParity++;
            recordReservedGroupBytes(group, len);
        }

        tryCompleteOrRecover(group, appOut, controlOut);
        return true;
    }

    private void deliverDirect(ByteBuf wirePacket, int offset, int len, Consumer<ByteBuf> appOut) {
        // R4.11: Zero-copy retainedSlice instead of allocating & copying a fresh ioBuffer per received shard.
        appOut.accept(wirePacket.retainedSlice(offset, len));
    }

    private void tryCompleteOrRecover(DecodeGroup g, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut) {
        if (g.k <= 0) {
            return;
        }
        if (g.receivedData >= g.k) {
            // All original data shards already arrived; zero RS CPU required!
            if (!g.localDegraded) {
                recordGroupObservation(g.k, g.k, 0, 0, controlOut);
            }
            finishGroup(g);
            return;
        }
        int totalReceived = g.receivedData + g.receivedParity;
        if (totalReceived < g.k) {
            return;
        }

        int k = g.k;
        int m = g.m;
        int total = k + m;
        int shardLen = g.shardLen;

        long startNanos = System.nanoTime();
        byte[][] rsShards = new byte[total][];
        boolean[] present = new boolean[total];
        int maxBurst = 0;
        int curBurst = 0;
        int recovered = 0;
        int deliveredRecovered = 0;
        try {
            for (int i = 0; i < total; i++) {
                present[i] = i < g.present.length && g.present[i];
                if (present[i]) {
                    byte[] existing = g.shards[i];
                    int existingLen = g.shardLens[i];
                    if (existing.length < shardLen) {
                        existing = Arrays.copyOf(existing, shardLen);
                    } else if (existingLen < shardLen) {
                        Arrays.fill(existing, existingLen, shardLen, (byte) 0);
                    }
                    rsShards[i] = existing;
                    if (i < k) {
                        curBurst = 0;
                    }
                } else if (i < k) {
                    rsShards[i] = borrowShard(shardLen);
                    curBurst++;
                    if (curBurst > maxBurst) {
                        maxBurst = curBurst;
                    }
                } else {
                    rsShards[i] = null; // Not needed by decodeMissingDataOnly!
                }
            }

            ReedSolomon rs = ReedSolomon.cached(k, m);
            recovered = rs.decodeMissingDataOnly(rsShards, present, 0, shardLen);
            stats.decodeNanos += Math.max(0L, System.nanoTime() - startNanos);

            for (int i = 0; i < k; i++) {
                if (!present[i]) {
                    byte[] rec = rsShards[i];
                    int origLen = ((rec[0] & 0xFF) << 8) | (rec[1] & 0xFF);
                    if (origLen > 0 && origLen <= shardLen - 2 && origLen <= maxPayloadBytes) {
                        ByteBuf out = alloc.ioBuffer(origLen);
                        out.writeBytes(rec, 2, origLen);
                        stats.recoveredPackets++;
                        stats.recoveredBytes += origLen;
                        deliveredRecovered++;
                        appOut.accept(out);
                    }
                }
            }
        } finally {
            for (int i = 0; i < k; i++) {
                if (!present[i] && rsShards[i] != null) {
                    recycleShard(rsShards[i]);
                }
            }
        }

        if (!g.localDegraded) {
            recordGroupObservation(g.receivedData, k, Math.max(deliveredRecovered, recovered), maxBurst, controlOut);
        }
        finishGroup(g);
    }

    private void recordBypassProbe(int probeSeq, Consumer<ByteBuf> controlOut) {
        if (!hasBypassSeq) {
            hasBypassSeq = true;
            lastBypassSeq = probeSeq;
            bypassReceived = 1;
            bypassExpected = 1;
            bypassMaxBurst = 0;
            return;
        }
        int delta = probeSeq - lastBypassSeq;
        if (delta > 0 && delta <= 1024) {
            lastBypassSeq = probeSeq;
            bypassReceived++;
            bypassExpected += delta;
            if (delta > 1) {
                int missing = delta - 1;
                if (missing > bypassMaxBurst) {
                    bypassMaxBurst = missing;
                }
            }
        } else if (delta < 0 && delta >= -64) {
            if (bypassReceived < bypassExpected) {
                bypassReceived++;
                if (bypassReceived >= bypassExpected) {
                    // Pure out-of-order reordering closed the gap: do not report false burst loss.
                    bypassMaxBurst = 0;
                }
            }
        } else if (delta > 1024) {
            // Large jump (e.g. after long pause/re-sync): reset baseline without bogus overflow
            lastBypassSeq = probeSeq;
            bypassReceived = 1;
            bypassExpected = 1;
            bypassMaxBurst = 0;
            return;
        }
        int netMissing = bypassExpected - bypassReceived;
        boolean confirmedLoss = netMissing >= 2 || (netMissing > 0 && delta == 1 && bypassExpected >= 64);
        boolean periodicDue = bypassExpected >= 160 && (netMissing == 0 || delta == 1 || bypassExpected >= 168);
        if (controlOut != null && ((confirmedLoss && bypassExpected >= 16) || periodicDue)) {
            emitFeedback(bypassReceived, bypassExpected, 0, bypassMaxBurst, controlOut);
            bypassReceived = 0;
            bypassExpected = 0;
            bypassMaxBurst = 0;
        }
    }

    private void emitFeedback(int rawReceived, int rawExpected, int recovered, int maxBurstLoss,
                              Consumer<ByteBuf> controlOut) {
        ByteBuf fb = alloc.ioBuffer(12);
        fb.writeByte(FecGroupEncoder.VER_FEEDBACK);
        fb.writeInt(++reportSeq);
        fb.writeShort(Math.min(65535, rawReceived));
        fb.writeShort(Math.min(65535, rawExpected));
        fb.writeShort(Math.min(65535, recovered));
        fb.writeByte(Math.min(255, maxBurstLoss));
        controlOut.accept(fb);
    }

    private void recordGroupObservation(int rawReceived, int expected, int recovered, int burstLoss,
                                        Consumer<ByteBuf> controlOut) {
        obsGroups++;
        obsRawReceived += rawReceived;
        obsRawExpected += expected;
        obsRecovered += recovered;
        if (burstLoss > obsMaxBurstLoss) {
            obsMaxBurstLoss = burstLoss;
        }
        boolean fastLossEscalation = obsGroups >= FAST_LOSS_FEEDBACK_GROUPS
                && obsRawExpected >= 40
                && (obsRawExpected - obsRawReceived) * 10 >= obsRawExpected;
        if ((obsGroups >= FEEDBACK_GROUP_WINDOW || fastLossEscalation) && controlOut != null) {
            emitFeedback(obsRawReceived, obsRawExpected, obsRecovered, obsMaxBurstLoss, controlOut);
            obsGroups = 0;
            obsRawReceived = 0;
            obsRawExpected = 0;
            obsRecovered = 0;
            obsMaxBurstLoss = 0;
        }
    }

    public void tick(long nowMillis, Consumer<ByteBuf> controlOut) {
        if (closed || activeGroups.isEmpty()) {
            return;
        }
        long ttl = profile.groupTtlMillis();
        Iterator<Map.Entry<Integer, DecodeGroup>> it = activeGroups.entrySet().iterator();
        while (it.hasNext()) {
            DecodeGroup g = it.next().getValue();
            if (nowMillis - g.createdMillis >= ttl) {
                it.remove();
                releaseGroupBytes(g);
                if (g.k > 0 && g.receivedData < g.k) {
                    stats.unrecoverableGroups++;
                    if (!g.localDegraded) {
                        int missing = g.k - g.receivedData;
                        recordGroupObservation(g.receivedData, g.k, 0, missing, controlOut);
                    }
                }
                stats.evictedGroups++;
            } else {
                break; // LinkedHashMap preserves insertion/creation order
            }
        }
    }

    public long nextDelayMillis(long nowMillis) {
        if (closed || activeGroups.isEmpty()) {
            return -1L;
        }
        DecodeGroup oldest = activeGroups.values().iterator().next();
        long due = oldest.createdMillis + profile.groupTtlMillis();
        return Math.max(0L, due - nowMillis);
    }

    private void evictIfAtCapacity(long nowMillis, Consumer<ByteBuf> controlOut) {
        if (activeGroups.size() < profile.maxDecodeGroups()) {
            return;
        }
        Iterator<Map.Entry<Integer, DecodeGroup>> it = activeGroups.entrySet().iterator();
        if (it.hasNext()) {
            DecodeGroup oldest = it.next().getValue();
            it.remove();
            releaseGroupBytes(oldest);
            if (oldest.k > 0 && oldest.receivedData < oldest.k) {
                stats.unrecoverableGroups++;
                // P03: Local decode-group capacity eviction must NOT masquerade as wire loss feedback.
            }
            stats.evictedGroups++;
        }
    }

    private void finishGroup(DecodeGroup g) {
        completedGroups.acceptSerial(g.groupId);
        activeGroups.remove(g.groupId);
        releaseGroupBytes(g);
    }

    private void recordReservedGroupBytes(DecodeGroup g, long delta) {
        g.memoryBytes += delta;
        bufferedBytes += delta;
    }

    private void releaseGroupBytes(DecodeGroup g) {
        if (g.shards != null) {
            for (int i = 0; i < g.shards.length; i++) {
                byte[] shard = g.shards[i];
                if (shard != null) {
                    g.shards[i] = null;
                    recycleShard(shard);
                }
            }
        }
        if (g.memoryBytes > 0) {
            bufferedBytes = Math.max(0L, bufferedBytes - g.memoryBytes);
            if (memorySlice != null) {
                memorySlice.release(g.memoryBytes);
            }
            g.memoryBytes = 0;
        }
        g.shards = null;
        g.present = null;
    }

    public void resetEpoch() {
        for (DecodeGroup g : activeGroups.values()) {
            releaseGroupBytes(g);
        }
        activeGroups.clear();
        shardPool.clear();
        completedGroups = new UdpSequenceWindow(512);
        obsGroups = 0;
        obsRawReceived = 0;
        obsRawExpected = 0;
        obsRecovered = 0;
        obsMaxBurstLoss = 0;
        hasBypassSeq = false;
        lastBypassSeq = 0;
        bypassReceived = 0;
        bypassExpected = 0;
        bypassMaxBurst = 0;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        resetEpoch();
    }
}
