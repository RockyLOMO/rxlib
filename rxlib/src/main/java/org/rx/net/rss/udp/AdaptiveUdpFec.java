package org.rx.net.rss.udp;

import org.rx.net.udp.UdpSequenceWindow;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One negotiated bidirectional link, confined to its owning event loop. Input buffers are borrowed.
 * Each callback takes ownership of the supplied reference. Call tick while the session is active
 * and close when the link is released. Peer validation and port selection belong to the caller.
 */
public final class AdaptiveUdpFec implements AutoCloseable {
    static final int DATA = 0, SHARD = 1, PARITY = 2, REPORT = 3;
    public static final int MAX_OVERHEAD = 8; // parity: type, first sequence, count, XOR of lengths
    public static final int WIRE_HEADROOM = 20;
    public static final int MAX_PAYLOAD = 65507 - WIRE_HEADROOM - 5;
    static final int MAX_SHARDS = 16, MIN_SHARDS = 2, MAX_SHARD_BYTES = 1500;
    private static final long FLUSH = TimeUnit.MILLISECONDS.toNanos(15);
    private static final long MAX_FLUSH = TimeUnit.MILLISECONDS.toNanos(180);
    private static final long EXPIRE = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long REPORT_TIMEOUT = TimeUnit.SECONDS.toNanos(5);
    private static final AtomicLong TOTAL_SESSIONS = new AtomicLong();
    private static final AtomicLong ACTIVE_SESSIONS = new AtomicLong();
    private static final AtomicLong CACHED_XOR_BYTES = new AtomicLong();
    private static final AtomicLong PEAK_CACHED_XOR_BYTES = new AtomicLong();

    private final ByteBufAllocator alloc;
    private final LongSupplier clock;
    private final UdpSequenceWindow delivered = new UdpSequenceWindow(UdpSequenceWindow.FEC_SIZE);
    private final boolean weak;
    private final int wireOverhead;
    // Sixteenths of an encoded UDP payload byte. K=4,8,16 all accrue exact credit.
    private long parityByteCredit;
    public long parityBytes, dataBytes;
    // Bounded per-session XOR accumulators reused across active groups.
    private final Group sending = new Group();
    private boolean containsTailProbe;
    private long probeGroupParityBytes;

    /** Full encoded parity bytes from groups containing at least one retransmitted stream frame. */
    public long probeGroupParityBytes() {
        return probeGroupParityBytes;
    }
    private Group[] receiving = new Group[4];
    private int nextSeq, target, cleanSampled, reportSeq, parityCredit;
    private int highestRaw, nextReport, lastObservedReportSeq;
    private long rawMask, recoveredMask, lastReportTime, lastObservedReportTime, lastObservedRxTime, lastWrite, lastRx, packetInterval, flushAfter;
    long sentData, protectedData, paritySent, skippedSmallGroups, unprotectedTxGroups;
    long sampledData, missingData, recoveredData, evictedGroups, unprotectedRxGroups;
    private boolean observing, hasReport, hadClosePair, closed;

    public AdaptiveUdpFec(ByteBufAllocator allocator) {
        this(allocator, System::nanoTime);
    }

    public AdaptiveUdpFec(ByteBufAllocator allocator, LongSupplier clock) {
        this(allocator, clock, false, 0);
    }

    public AdaptiveUdpFec(ByteBufAllocator allocator, LongSupplier clock, boolean weak, int wireOverheadBytes) {
        if (wireOverheadBytes < 0 || wireOverheadBytes > 65507) throw new IllegalArgumentException("wire overhead");
        this.weak = weak;
        this.wireOverhead = wireOverheadBytes;
        this.alloc = allocator;
        this.clock = clock;
        TOTAL_SESSIONS.incrementAndGet();
        ACTIVE_SESSIONS.incrementAndGet();
    }

    public static long totalSessions() {
        return TOTAL_SESSIONS.get();
    }

    public static long activeSessions() {
        return ACTIVE_SESSIONS.get();
    }

    public static long cachedXorBytes() {
        return CACHED_XOR_BYTES.get();
    }

    public static long peakCachedXorBytes() {
        return PEAK_CACHED_XOR_BYTES.get();
    }

    static void resetTelemetryForTest() {
        PEAK_CACHED_XOR_BYTES.set(CACHED_XOR_BYTES.get());
    }

    private static void addCachedBytes(int bytes) {
        if (bytes <= 0) return;
        long current = CACHED_XOR_BYTES.addAndGet(bytes);
        while (true) {
            long peak = PEAK_CACHED_XOR_BYTES.get();
            if (current <= peak || PEAK_CACHED_XOR_BYTES.compareAndSet(peak, current)) {
                break;
            }
        }
    }

    private static void removeCachedBytes(int bytes) {
        if (bytes > 0) {
            CACHED_XOR_BYTES.addAndGet(-bytes);
        }
    }

    int cachedBufferCount() {
        int count = sending.xor != null ? 1 : 0;
        for (Group g : receiving) {
            if (g != null && g.xor != null) count++;
        }
        return count;
    }

    public int cachedCapacityBytes() {
        int bytes = sending.trackedCapacity;
        for (Group g : receiving) {
            if (g != null) bytes += g.trackedCapacity;
        }
        return bytes;
    }

    public long recoveredDataCount() {
        return recoveredData;
    }

    int currentTarget() {
        return target;
    }

    public void write(ByteBuf payload, Consumer<ByteBuf> wire) {
        write(payload, wire, false);
    }

    public void writeTailProbe(ByteBuf payload, Consumer<ByteBuf> wire) {
        write(payload, wire, true);
    }

    private void write(ByteBuf payload, Consumer<ByteBuf> wire, boolean probe) {
        if (closed) {
            throw new IllegalStateException("FEC session closed");
        }
        int bytes = payload.readableBytes();
        if (bytes > MAX_PAYLOAD) {
            throw new IllegalArgumentException("daily UDP payload exceeds maximum datagram size");
        }
        long now = clock.getAsLong();
        expireSender(now, wire);
        if (nextSeq != 0) {
            long interval = Math.min(MAX_FLUSH, Math.max(0L, now - lastWrite));
            packetInterval += (interval - packetInterval) / 4;
        }
        lastWrite = now;
        int seq = nextSeq++;
        sentData++;
        if (target == 0 || bytes > MAX_SHARD_BYTES) {
            flush(wire);
            dataBytes += wireOverhead + 5 + bytes;
            wire.accept(newFrame(5 + bytes).writeByte(DATA).writeInt(seq)
                    .writeBytes(payload, payload.readerIndex(), bytes));
            return;
        }
        if (!sending.active) {
            // A sparse group often expires before earning a parity packet. Reuse one bounded
            // accumulator and skip intermediate staging buffer allocations.
            sending.begin(seq, now, alloc, bytes);
            // Data always leaves immediately. Give sparse flows time to collect a useful XOR group.
            flushAfter = Math.min(MAX_FLUSH, Math.max(FLUSH, packetInterval * target + FLUSH));
        }
        containsTailProbe |= probe;
        int encoded = wireOverhead + 6 + bytes;
        dataBytes += encoded;
        if (weak) {
            long cap = 32L * (wireOverhead + MAX_OVERHEAD + MAX_SHARD_BYTES);
            parityByteCredit = Math.min(cap, parityByteCredit + (long) encoded * (MAX_SHARDS / target));
        } else {
            parityCredit = Math.min(target, parityCredit + 1);
        }
        int index = Integer.bitCount(sending.mask);
        sending.add(payload, payload.readerIndex(), bytes);
        sending.mask |= 1 << index;
        wire.accept(newFrame(6 + bytes).writeByte(SHARD).writeInt(seq).writeByte(index)
                .writeBytes(payload, payload.readerIndex(), bytes));
        if (index + 1 >= target) {
            flush(wire);
        }
    }

    public void read(ByteBuf frame, Consumer<ByteBuf> deliver, Consumer<ByteBuf> reply) {
        int pos = frame.readerIndex(), bytes = frame.readableBytes();
        if (closed || bytes < 5 || bytes > MAX_PAYLOAD + 5) {
            return;
        }
        int type = frame.getUnsignedByte(pos), seq = frame.getInt(pos + 1);
        long now = clock.getAsLong();
        if (type == REPORT) {
            if (bytes == (weak ? 8 : 6)) {
                acceptReport(seq, frame.getUnsignedByte(pos + 5), weak ? frame.getUnsignedByte(pos + 6) : 0,
                        weak ? frame.getUnsignedByte(pos + 7) : 0, now);
            }
            return;
        }
        if (lastRx != 0 && now - lastRx >= REPORT_TIMEOUT) {
            releaseInactiveReceivers();
        }
        lastRx = now;
        if (type == PARITY) {
            if (bytes < MAX_OVERHEAD || bytes > MAX_OVERHEAD + MAX_SHARD_BYTES) {
                return;
            }
            int count = frame.getUnsignedByte(pos + 5);
            if (count < MIN_SHARDS || count > MAX_SHARDS) {
                return;
            }
            Group group = group(seq, now, bytes - MAX_OVERHEAD);
            if (group.count != 0 || (group.mask >>> count) != 0) {
                return;
            }
            if (group.mask == (1 << count) - 1) {
                group.clear();
                return;
            }
            group.count = count;
            group.parityBytes = bytes - MAX_OVERHEAD;
            group.add(frame, pos + MAX_OVERHEAD, group.parityBytes);
            // add() included the parity packet length. Substitute the transmitted XOR of data lengths.
            group.lengthXor ^= group.parityBytes ^ frame.getUnsignedShort(pos + 6);
            recover(group, deliver);
            return;
        }
        boolean shard = type == SHARD;
        if (type != DATA && !shard || shard && (bytes < 6 || bytes - 6 > MAX_SHARD_BYTES)) {
            return;
        }
        int index = shard ? frame.getUnsignedByte(pos + 5) : 0;
        if (index >= MAX_SHARDS) {
            return;
        }
        observe(seq, now, reply);
        if (closed || !delivered.acceptSerial(seq)) {
            return;
        }
        int offset = pos + (shard ? 6 : 5), len = frame.writerIndex() - offset;
        Group group = shard ? group(seq - index, now, len) : null;
        if (group != null && (group.count == 0 || index < group.count)) {
            group.mask |= 1 << index;
            group.add(frame, offset, len);
        }
        deliver.accept(frame.retainedSlice(offset, len));
        if (group != null && !closed) {
            recover(group, deliver);
        }
    }

    // Report physical arrivals before recovery. Allow eight subsequent packets for reordering.
    private void observe(int seq, long now, Consumer<ByteBuf> reply) {
        if (!observing) {
            observing = true;
            highestRaw = seq;
            lastObservedReportSeq = seq - 1;
            lastObservedReportTime = lastObservedRxTime = now;
            nextReport = seq + 39;
            rawMask = 1L;
            return;
        }
        if (weak && now - lastObservedRxTime < MAX_FLUSH) {
            hadClosePair = true;
        }
        lastObservedRxTime = now;
        int advance = seq - highestRaw;
        if (advance <= 0) {
            if (advance > -64) {
                rawMask |= 1L << -advance;
            }
            return;
        }
        rawMask = (advance >= 64 ? 0 : rawMask << advance) | 1L;
        if (weak) recoveredMask = advance >= 64 ? 0 : recoveredMask << advance;
        highestRaw = seq;
        int readyCount = (seq - 8) - lastObservedReportSeq;
        boolean fullWindow = seq - nextReport >= 0;
        if (fullWindow || weak && hadClosePair && readyCount >= 4
                && now - lastObservedReportTime >= TimeUnit.SECONDS.toNanos(3)) {
            int window = fullWindow ? 32 : Math.min(32, readyCount);
            int windowMask = window == 32 ? -1 : (1 << window) - 1;
            int gaps = (~(int) (rawMask >>> 8)) & windowMask, missing = Integer.bitCount(gaps);
            sampledData += window;
            missingData += missing;
            lastObservedReportSeq = seq - 8;
            lastObservedReportTime = now;
            hadClosePair = false;
            nextReport = seq + 32;
            ByteBuf report = newFrame(weak ? 8 : 6).writeByte(REPORT).writeInt(seq).writeByte(missing);
            if (weak) {
                int isolated = gaps & ~((gaps << 1 | gaps >>> 1) & windowMask);
                report.writeByte(Integer.bitCount(isolated)).writeByte(Integer.bitCount(gaps & (int) (recoveredMask >>> 8)));
            }
            reply.accept(report);
        }
    }

    private void acceptReport(int seq, int missing, int isolated, int recovered, long now) {
        if (missing > 32 || isolated > missing || recovered > missing || nextSeq - seq <= 0 || hasReport && seq - reportSeq <= 0) {
            return;
        }
        boolean previousReport = hasReport;
        int delta = previousReport ? seq - reportSeq : 0;
        long elapsed = previousReport ? now - lastReportTime : 0L;
        hasReport = true;
        reportSeq = seq;
        lastReportTime = now;
        if (missing > 0) {
            int requested = missing >= 4 ? 4 : missing >= 2 ? 8 : 16;
            if (weak) {
                // Sustain a small trial for burst losses. Spend more only on evidence that XOR can help.
                if (isolated == 0 && recovered == 0) requested = 16;
                target = target == 0 ? 16 : Math.max(requested, target / 2);
            } else {
                target = requested;
            }
            cleanSampled = 0;
        } else if (target != 0) {
            if (!previousReport) {
                int covered = weak && sentData <= 64 ? Math.min(32, Math.max(1, seq - 7)) : 32;
                cleanSampled += covered;
            } else if (delta > 32) {
                // At least one intermediate report was lost; restart contiguous count conservatively.
                cleanSampled = weak ? 4 : 32;
            } else if (weak && elapsed >= TimeUnit.SECONDS.toNanos(6)) {
                long perWindow = ((long) delta * TimeUnit.SECONDS.toNanos(3)) / Math.max(1L, elapsed);
                cleanSampled = (int) Math.max(4L, Math.min(32L, Math.min(delta, perWindow)));
            } else {
                cleanSampled += Math.max(1, delta);
            }
            if (cleanSampled >= 96) {
                target = 0;
                cancelPendingParity();
            }
        }
    }

    private Group group(int base, long now, int len) {
        int oldest = 0;
        for (int i = 0; i < receiving.length; i++) {
            Group g = receiving[i];
            if (g != null && g.active && g.base == base && now - g.started < EXPIRE) {
                return g;
            }
            Group candidate = receiving[oldest];
            if (g == null || !g.active || candidate != null && candidate.active && g.started < candidate.started) {
                oldest = i;
            }
        }
        Group g = receiving[oldest];
        if (g != null && g.active && now - g.started < EXPIRE) {
            // Late parity competes for slots only when several unfinished groups overlap.
            if (receiving.length < 16) {
                oldest = receiving.length;
                receiving = java.util.Arrays.copyOf(receiving, oldest * 2);
                g = null;
            } else {
                evictedGroups++;
            }
        }
        if (g == null) {
            receiving[oldest] = g = new Group();
        }
        g.begin(base, now, alloc, len);
        return g;
    }

    private void recover(Group g, Consumer<ByteBuf> deliver) {
        if (g.count == 0) {
            return;
        }
        int missing = ((1 << g.count) - 1) & ~g.mask;
        if (Integer.bitCount(missing) == 1 && g.lengthXor <= g.parityBytes
                && g.xor.readableBytes() == g.parityBytes) {
            int seq = g.base + Integer.numberOfTrailingZeros(missing);
            if (delivered.acceptSerial(seq)) {
                recoveredData++;
                int age = highestRaw - seq;
                if (weak && age >= 0 && age < 64) recoveredMask |= 1L << age;
                ByteBuf payload = g.xor.slice(0, g.lengthXor);
                g.detach();
                deliver.accept(payload);
                return;
            }
        }
        if (Integer.bitCount(missing) <= 1) {
            g.clear();
        }
    }

    private ByteBuf newFrame(int len) {
        int capacity = WIRE_HEADROOM + len;
        return alloc.ioBuffer(capacity, capacity + 16).setIndex(WIRE_HEADROOM, WIRE_HEADROOM);
    }

    /** Earliest parity flush or receive-buffer expiry. Idle sessions need no scheduled task. */
    public long nextDelayMillis() {
        long now = clock.getAsLong();
        long delay = !sending.active ? Long.MAX_VALUE : flushAfter - (now - sending.started);
        for (Group g : receiving) {
            if (g != null && g.active) {
                delay = Math.min(delay, EXPIRE - (now - g.started));
            }
        }
        return delay == Long.MAX_VALUE ? -1 : Math.max(0, (delay + 999_999L) / 1_000_000L);
    }

    /**
     * One-shot deadline to reclaim inactive cached XOR buffers and stale feedback target after 5s of silence.
     * Returns -1 while an active group owns scheduling or once all idle buffers/targets are already released.
     */
    public long nextIdleCleanupDelayMillis() {
        if (closed || sending.active) {
            return -1;
        }
        long now = clock.getAsLong();
        long latest = Long.MIN_VALUE;
        if (target != 0) {
            latest = Math.max(latest, REPORT_TIMEOUT - (now - lastReportTime));
        }
        if (sending.xor != null) {
            long due = target == 0 || lastWrite == 0 ? 0L : REPORT_TIMEOUT - (now - lastWrite);
            latest = Math.max(latest, due);
        }
        for (int i = 0; i < receiving.length; i++) {
            Group g = receiving[i];
            if (g == null) {
                continue;
            }
            if (g.active) {
                return -1;
            }
            if (g.xor != null) {
                long due = i >= 4 || lastRx == 0 ? 0L : REPORT_TIMEOUT - (now - lastRx);
                latest = Math.max(latest, due);
            }
        }
        return latest == Long.MIN_VALUE ? -1 : Math.max(0L, (latest + 999_999L) / 1_000_000L);
    }

    public void tick(Consumer<ByteBuf> wire) {
        if (closed) {
            return;
        }
        long now = clock.getAsLong();
        expireSender(now, wire);
        for (int i = 0; i < receiving.length; i++) {
            Group g = receiving[i];
            if (g != null) {
                if (g.active && now - g.started >= EXPIRE) {
                    unprotectedRxGroups++;
                    if (i < 4 && now - lastRx < REPORT_TIMEOUT) g.clear();
                    else g.release();
                } else if (!g.active && g.xor != null && (i >= 4 || now - lastRx >= REPORT_TIMEOUT)) {
                    g.release();
                }
            }
        }
    }

    private void releaseInactiveReceivers() {
        for (Group g : receiving) {
            if (g != null && !g.active && g.xor != null) {
                g.release();
            }
        }
    }

    private void expireSender(long now, Consumer<ByteBuf> wire) {
        if (target != 0 && now - lastReportTime >= REPORT_TIMEOUT) {
            target = 0;
            cancelPendingParity();
        } else if (sending.active && now - sending.started >= flushAfter) {
            flush(wire);
        }
        if (!sending.active && sending.xor != null
                && (target == 0 || lastWrite != 0 && now - lastWrite >= REPORT_TIMEOUT)) {
            sending.release();
        }
    }

    public long recoveredPackets() {
        return recoveredData;
    }

    public long paritySent() {
        return paritySent;
    }

    public long unprotectedTxGroups() {
        return unprotectedTxGroups;
    }

    public long sentData() {
        return sentData;
    }

    /** Drop outstanding send-side parity on path fallback or local backpressure. */
    public void cancelPendingParity() {
        containsTailProbe = false;
        sending.release();
        parityCredit = 0;
        parityByteCredit = 0;
    }

    private void flush(Consumer<ByteBuf> wire) {
        boolean probeGroup = containsTailProbe;
        containsTailProbe = false;
        int count = Integer.bitCount(sending.mask);
        int xorLen = count == 0 ? 0 : sending.xor.readableBytes();
        int encoded = count == 0 ? 0 : wireOverhead + MAX_OVERHEAD + xorLen;
        // For a full K=8/16 group of equal-size shards, tolerate the 2-byte SHARD(6) vs PARITY(8) header delta
        // so the first full group immediately emits parity without relaxing the 25% hard ceiling at K=4.
        long requiredWeakCredit = target > 4 && count >= target
                ? 16L * (wireOverhead + 6 + xorLen)
                : 16L * encoded;
        if (count >= MIN_SHARDS && (weak ? parityByteCredit >= requiredWeakCredit : parityCredit >= target)) {
            paritySent++;
            parityBytes += encoded;
            if (probeGroup) probeGroupParityBytes += encoded;
            if (weak) parityByteCredit = Math.max(0L, parityByteCredit - 16L * encoded);
            protectedData += count;
            parityCredit = 0;
            int len = sending.xor.readableBytes();
            ByteBuf frame = newFrame(MAX_OVERHEAD + len).writeByte(PARITY).writeInt(sending.base)
                    .writeByte(count).writeShort(sending.lengthXor).writeBytes(sending.xor, 0, len);
            sending.clear();
            wire.accept(frame);
        } else {
            if (count > 0) {
                unprotectedTxGroups++;
                if (count < MIN_SHARDS) skippedSmallGroups++;
            }
            sending.clear();
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            ACTIVE_SESSIONS.decrementAndGet();
        }
        sending.release();
        for (Group g : receiving) {
            if (g != null) {
                g.release();
            }
        }
    }

    private static final class Group {
        ByteBuf xor;
        long started;
        int base, mask, count, parityBytes, lengthXor, trackedCapacity;
        boolean active;

        void begin(int base, long now, ByteBufAllocator alloc, int len) {
            this.base = base;
            started = now;
            active = true;
            mask = count = parityBytes = lengthXor = 0;
            if (xor != null && xor.refCnt() > 1) {
                xor.release();
                xor = null;
                removeCachedBytes(trackedCapacity);
                trackedCapacity = 0;
            }
            if (xor == null) {
                xor = alloc.ioBuffer(Math.max(256, len), MAX_SHARD_BYTES);
                trackedCapacity = xor.maxCapacity();
                addCachedBytes(trackedCapacity);
            } else {
                xor.clear();
            }
        }

        void add(ByteBuf in, int offset, int len) {
            int shared = Math.min(len, xor.writerIndex());
            int i = 0;
            for (; i + 8 <= shared; i += 8) {
                xor.setLongLE(i, xor.getLongLE(i) ^ in.getLongLE(offset + i));
            }
            for (; i < shared; i++) {
                xor.setByte(i, xor.getByte(i) ^ in.getByte(offset + i));
            }
            // Bytes beyond the existing prefix would be XORed with zero.
            if (len > shared) xor.writeBytes(in, offset + shared, len - shared);
            lengthXor ^= len;
        }

        void clear() {
            if (xor != null) xor.clear();
            active = false;
            mask = count = parityBytes = lengthXor = 0;
        }

        void detach() {
            xor = null;
            removeCachedBytes(trackedCapacity);
            trackedCapacity = 0;
            active = false;
            mask = count = parityBytes = lengthXor = 0;
        }

        void release() {
            if (xor != null) {
                xor.release();
                xor = null;
                removeCachedBytes(trackedCapacity);
                trackedCapacity = 0;
            }
            active = false;
            mask = count = parityBytes = lengthXor = 0;
        }
    }
}
