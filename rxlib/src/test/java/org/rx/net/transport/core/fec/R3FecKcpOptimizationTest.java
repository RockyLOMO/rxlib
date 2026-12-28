package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.internal.vendor.rs.InputOutputByteTableCodingLoop;
import org.rx.net.transport.core.internal.vendor.rs.OutputInputByteTableCodingLoop;
import org.rx.net.transport.core.internal.vendor.rs.ReedSolomon;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R3 (P03) deterministic verification:
 * <ol>
 *   <li>Pure KCP retransmissions are flagged by {@link KcpCore#isLastOutputRetransmitOnly()} while initial
 *       and mixed packets retain RS FEC protection.</li>
 *   <li>Local FEC decoder memory exhaustion and capacity eviction do not poison wire loss feedback.</li>
 *   <li>Pure out-of-order bypass packets do not leave bogus burst loss in {@code VER_FEEDBACK}.</li>
 *   <li>{@link InputOutputByteTableCodingLoop} matches {@link OutputInputByteTableCodingLoop} bit-for-bit across
 *       all weak/game (k, m) pairs and odd/unaligned offsets/lengths, with lock-free bounded {@link ReedSolomon#cached}.</li>
 *   <li>{@code weak} diagnostic {@code kcp-only} mode is wire-compatible with an unmodified adaptive {@code weak} decoder
 *       and never alters {@link RsFecProfile#weakDatagramAdaptive()} normal UDP protection.</li>
 * </ol>
 */
public class R3FecKcpOptimizationTest {

    @Test
    public void p03_kcpRetransmitOnlyFlagDistinguishesInitialMixedAndPureRetransmit() {
        List<Boolean> retxFlags = new ArrayList<>();
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(1024 * 1024);
        FecEngine fec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), () -> 0L, budget);
        KcpCore kcp = new KcpCore(101, (buf, core) -> {
            try {
                boolean bypass = core.isLastOutputRetransmitOnly();
                retxFlags.add(bypass);
                assertEquals(FecGroupEncoder.HEADER_BYTES, buf.readerIndex());
                fec.encodeKcp(buf, bypass, packet -> {
                    try {
                        assertEquals(2, buf.refCnt());
                        assertEquals(bypass ? FecGroupEncoder.VER_BYPASS : FecGroupEncoder.VER_DATA,
                                packet.readUnsignedByte());
                    } finally {
                        packet.release();
                    }
                });
                assertEquals(1, buf.refCnt());
                assertEquals(FecGroupEncoder.HEADER_BYTES, buf.readerIndex());
            } finally {
                buf.release();
            }
        }, ByteBufAllocator.DEFAULT);
        try {
            kcp.setWireHeadroom(fec.kcpHeadroomBytes());
            kcp.nodelay(1, 10, 2, 1);
            kcp.setMtu(1200);
            kcp.wndSize(64, 64);

            // 1. Initial transmission -> NOT retransmit-only
            ByteBuf data = Unpooled.wrappedBuffer(new byte[500]);
            try {
                assertEquals(500, kcp.send(data));
            } finally {
                data.release();
            }
            kcp.update(1000);
            kcp.flush();
            assertEquals(1, retxFlags.size());
            assertFalse(retxFlags.get(0), "Initial KCP packet must keep RS FEC protection");

            // 2. RTO expires with NO new initial data -> pure retransmit -> bypass RS FEC
            kcp.update(2000);
            kcp.flush();
            assertEquals(2, retxFlags.size());
            assertTrue(retxFlags.get(1), "Pure KCP retransmit packet must be marked retransmit-only");

            // 3. Mixed packet (retransmit of sn=0 + brand-new small sn=1 coalesced into same MTU) -> conservative keep FEC
            ByteBuf data2 = Unpooled.wrappedBuffer(new byte[200]);
            try {
                assertEquals(200, kcp.send(data2));
            } finally {
                data2.release();
            }
            kcp.update(3500);
            kcp.flush();
            assertEquals(3, retxFlags.size());
            assertFalse(retxFlags.get(2), "Mixed initial+retransmit KCP packet must conservatively retain RS FEC");
        } finally {
            kcp.release();
            fec.close();
        }
        assertEquals(0, budget.usedBytes());
    }

    @Test
    public void queuedKcpViewsPreserveOuterPrefixAndMatchCopiedDataParityAndBypass() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(1024 * 1024);
        List<ByteBuf> copied = new ArrayList<>(), queued = new ArrayList<>();
        try (ReedSolomonFecEngine ref = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), () -> 0L, budget);
             ReedSolomonFecEngine fec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), () -> 0L, budget)) {
            int outer = 4;
            ref.setWireHeadroom(outer);
            fec.setWireHeadroom(outer);
            int prefix = fec.kcpHeadroomBytes();
            assertEquals(outer + FecGroupEncoder.HEADER_BYTES, prefix);
            for (int i = 0; i < 21; i++) {
                ByteBuf payload = ByteBufAllocator.DEFAULT.directBuffer(256);
                try {
                    payload.writeInt(12345).writeZero(prefix - outer).writeInt(i).writeZero(120 + i).readerIndex(prefix);
                    int end = payload.writerIndex();
                    boolean bypass = i == 10;
                    ref.encode(payload, bypass, copied::add);
                    assertEquals(1, payload.refCnt());
                    assertEquals(0, payload.getLong(outer), "borrowed encode must not stamp a header");
                    assertEquals(0, payload.getShort(prefix - 2));
                    fec.encodeKcp(payload, bypass, queued::add);
                    assertEquals(2, payload.refCnt(), "queued wire must share the original storage");
                    assertEquals(12345, payload.getInt(0));
                    assertEquals(prefix, payload.readerIndex());
                    assertEquals(end, payload.writerIndex());
                } finally {
                    payload.release();
                }
            }
            assertEquals(3, fec.stats().parityPackets);
            assertEquals(24, queued.size());
            assertEquals(copied, queued);
            for (ByteBuf packet : queued) {
                assertEquals(outer, packet.readerIndex());
            }
        } finally {
            copied.forEach(ByteBuf::release);
            queued.forEach(ByteBuf::release);
        }
        assertEquals(0, budget.usedBytes());
    }

    @Test
    public void kcpPrefixFallbackCopiesReadOnlyAndShortReservations() {
        try (ReedSolomonFecEngine fec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT,
                RsFecProfile.weakAdaptive(), () -> 0L, new RecoveryMemoryBudget(1024 * 1024))) {
            fec.setWireHeadroom(4);
            for (boolean readOnly : new boolean[]{true, false}) {
                int prefix = fec.kcpHeadroomBytes() - (readOnly ? 0 : 1);
                ByteBuf payload = Unpooled.buffer().writeZero(prefix).writeInt(37).readerIndex(prefix);
                List<ByteBuf> packets = new ArrayList<>();
                try {
                    fec.encodeKcp(readOnly ? payload.asReadOnly() : payload, true, packets::add);
                    assertEquals(1, packets.size());
                    ByteBuf wire = packets.get(0);
                    assertEquals(1, payload.refCnt());
                    assertEquals(4, wire.readerIndex());
                    assertEquals(37, wire.skipBytes(FecGroupEncoder.HEADER_BYTES).readInt());
                    assertEquals(0, payload.getUnsignedByte(prefix - 1));
                } finally {
                    packets.forEach(ByteBuf::release);
                    payload.release();
                }
            }
        }
    }

    @Test
    public void pooledDataLengthsSurviveParityFirstDuplicatesAndReentrantReset() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(1024);
        RsFecProfile profile = RsFecProfile.weak20x10();
        List<ByteBuf> wire = new ArrayList<>();
        List<ByteBuf> out = new ArrayList<>();
        try (ReedSolomonFecEngine enc = new ReedSolomonFecEngine(null, profile, () -> 0, null);
             ReedSolomonFecEngine dec = new ReedSolomonFecEngine(null, profile, () -> 0, budget)) {
            for (int size : new int[]{450, 450, 3, 450}) {
                ByteBuf packet = Unpooled.buffer(size).writeZero(size).setByte(size - 1, size);
                try {
                    enc.encode(packet, false, wire::add);
                } finally {
                    packet.release();
                }
                if (wire.size() == 2 || wire.size() == 5) {
                    enc.encoder().flushParity(false, wire::add);
                }
            }
            for (int i : new int[]{2, 2, 0, 5, 5, 3}) {
                dec.decode(wire.get(i), out::add, ByteBuf::release);
                assertEquals(i == 2 || i == 5 ? 452L : 0L, budget.usedBytes());
            }
            assertEquals(4, out.size());
            assertEquals(2, dec.stats().recoveredPackets);
            assertEquals(out.get(1), out.get(3));
            assertEquals(450, out.get(3).readableBytes());
            assertEquals((byte) 450, out.get(3).getByte(out.get(3).readerIndex() + 449));
            dec.resetEpoch();
            dec.decode(wire.get(0), data -> {
                data.release();
                dec.resetEpoch();
            }, ByteBuf::release);
            assertEquals(0, dec.decoder().activeGroupCount());
            assertEquals(0L, budget.usedBytes());
        } finally {
            out.forEach(ByteBuf::release);
            wire.forEach(ByteBuf::release);
        }
    }

    @Test
    public void p03_localBudgetDegradationAndCapacityEvictionDoNotPoisonFeedback() {
        AtomicLong now = new AtomicLong(1000L);
        // Tiny budget on decoder: allows only ~1 group worth of shards, forcing local budget degradation
        RecoveryMemoryBudget encBudget = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        RecoveryMemoryBudget decBudget = new RecoveryMemoryBudget(1024L);
        RsFecProfile encProfile = RsFecProfile.weak20x10();
        RsFecProfile decProfile = new RsFecProfile("tiny-cap", 20, 10, 20, 10, 8, 500, 8, true, 1, true, false, 4, 16);

        ReedSolomonFecEngine enc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, encProfile, now::get, encBudget);
        ReedSolomonFecEngine dec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, decProfile, now::get, decBudget, 1024L);
        List<ByteBuf> feedbacks = new ArrayList<>();
        try {
            // Send 32 incomplete k=4 groups (deliver only data shard 0 + 1 parity -> total 2 < k=4, never completes)
            // to force BOTH local budget denial & active-group capacity eviction!
            for (int g = 0; g < 32; g++) {
                List<ByteBuf> wire = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    ByteBuf p = Unpooled.wrappedBuffer(new byte[400]);
                    try {
                        enc.encode(p, false, wire::add);
                    } finally {
                        p.release();
                    }
                }
                now.addAndGet(20L);
                enc.tick(now.get(), wire::add, null);
                for (int idx = 0; idx < wire.size(); idx++) {
                    ByteBuf pkt = wire.get(idx);
                    try {
                        if (idx == 0 || idx == wire.size() - 1) {
                            dec.decode(pkt, ByteBuf::release, feedbacks::add);
                        }
                    } finally {
                        pkt.release();
                    }
                }
            }
            // Advance TTL to expire remaining degraded groups
            now.addAndGet(1000L);
            dec.tick(now.get(), ByteBuf::release, feedbacks::add);

            assertTrue(dec.stats().evictedGroups > 0, "Expected local budget/capacity evictions");
            assertEquals(0, feedbacks.size(),
                    "Locally budget-degraded and capacity-evicted groups must NOT emit wire-loss feedback");
        } finally {
            feedbacks.forEach(ByteBuf::release);
            enc.close();
            dec.close();
        }
        assertEquals(0L, encBudget.usedBytes());
        assertEquals(0L, decBudget.usedBytes());
    }

    @Test
    public void p03_bypassReorderingDoesNotReportFalseBurstLoss() {
        AtomicLong now = new AtomicLong(1000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        RsFecProfile profile = RsFecProfile.weakAdaptive();
        profile.setTarget(10, 0); // bypass mode with probe sequence
        ReedSolomonFecEngine enc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, profile, now::get, budget);
        ReedSolomonFecEngine dec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), now::get, budget);
        AtomicInteger reportedBurst = new AtomicInteger(-1);
        AtomicInteger reportedRx = new AtomicInteger(-1);
        AtomicInteger reportedExp = new AtomicInteger(-1);
        try {
            List<ByteBuf> wire = new ArrayList<>();
            for (int i = 0; i < 164; i++) {
                ByteBuf p = Unpooled.wrappedBuffer(("pkt-" + i).getBytes(StandardCharsets.US_ASCII));
                try {
                    enc.encode(p, false, wire::add);
                } finally {
                    p.release();
                }
            }
            // Swap adjacent pairs (pure out-of-order, zero loss!)
            for (int i = 0; i + 1 < wire.size(); i += 2) {
                ByteBuf tmp = wire.get(i);
                wire.set(i, wire.get(i + 1));
                wire.set(i + 1, tmp);
            }
            for (ByteBuf pkt : wire) {
                try {
                    dec.decode(pkt, ByteBuf::release, ctrl -> {
                        try {
                            int pos = ctrl.readerIndex();
                            reportedRx.set(ctrl.getUnsignedShort(pos + 5));
                            reportedExp.set(ctrl.getUnsignedShort(pos + 7));
                            reportedBurst.set(ctrl.getUnsignedByte(pos + 11));
                        } finally {
                            ctrl.release();
                        }
                    });
                } finally {
                    pkt.release();
                }
            }
            assertTrue(reportedExp.get() >= 160, "Expected periodic clean bypass probe feedback");
            assertEquals(reportedExp.get(), reportedRx.get(), "Pure reordering must report 0 net loss");
            assertEquals(0, reportedBurst.get(), "Pure reordering must clear burst loss to 0");
        } finally {
            enc.close();
            dec.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void p03_optimizedCodingLoopMatchesReferenceAndCacheStaysBounded() {
        Random rng = new Random(20261203L);
        int[][] pairs = {{1, 1}, {2, 2}, {2, 4}, {5, 1}, {10, 2}, {10, 3}, {10, 5}, {20, 1}, {20, 2}, {20, 3}, {20, 4}, {20, 6}, {20, 10}};
        int[] lengths = {1, 2, 3, 4, 7, 15, 64, 1199, 1200, 1201};
        for (int[] km : pairs) {
            int k = km[0];
            int m = km[1];
            ReedSolomon rsIo = ReedSolomon.cached(k, m);
            ReedSolomon rsOi = new ReedSolomon(k, m, OutputInputByteTableCodingLoop.INSTANCE);
            for (int len : lengths) {
                int offset = (len % 3);
                int bufLen = offset + len + 2;
                byte[][] a = new byte[k + m][bufLen];
                byte[][] b = new byte[k + m][bufLen];
                for (int i = 0; i < k; i++) {
                    rng.nextBytes(a[i]);
                    System.arraycopy(a[i], 0, b[i], 0, bufLen);
                }
                rsIo.encodeParity(a, offset, len);
                rsOi.encodeParity(b, offset, len);
                for (int i = 0; i < k + m; i++) {
                    assertArrayEquals(b[i], a[i], "Parity mismatch for k=" + k + ", m=" + m + ", len=" + len + ", off=" + offset);
                }
                assertTrue(rsIo.isParityCorrect(a, offset, len));
            }
        }
        // Verify lock-free cache still stays strictly bounded <= 64
        for (int k = 1; k <= 20; k++) {
            for (int m = 1; m <= 5; m++) {
                assertSame(ReedSolomon.cached(k, m), ReedSolomon.cached(k, m));
            }
        }
        assertTrue(ReedSolomon.cacheSize() <= 64, "RS cache must stay bounded <= 64");
    }

    @Test
    public void pairedCodingReusesOnlyRequestedRangesAndChecksCorruption() {
        InputOutputByteTableCodingLoop loop = InputOutputByteTableCodingLoop.INSTANCE;
        byte[][] rows = {{0, 1, -1, -128, 127}, {1, 0, 2, 3, -1}, {-128, 127, 0, 1, -1}};
        int offset = 3, length = 1148, size = offset + length + 2;
        byte[][] inputs = new byte[5][size];
        byte[][] actual = new byte[rows.length + 1][size];
        byte[][] expected = new byte[actual.length][];
        byte[] scratch = new byte[size];
        Random random = new Random(20261228L);
        for (byte[] input : inputs) {
            random.nextBytes(input);
        }
        for (int r = 0; r < actual.length; r++) {
            random.nextBytes(actual[r]);
            expected[r] = actual[r].clone();
        }
        loop.codeSomeShards(rows, inputs, 0, actual, rows.length, offset, length);
        loop.codeSomeShards(rows, inputs, 5, actual, 0, offset, length);
        loop.codeSomeShards(rows, inputs, 5, actual, rows.length, offset, 0);
        assertArrayEquals(expected, actual);
        for (int k = 1; k <= inputs.length; k++) {
            OutputInputByteTableCodingLoop.INSTANCE.codeSomeShards(rows, inputs, k, expected, rows.length, offset, length);
            loop.codeSomeShards(rows, inputs, k, actual, rows.length, offset, length);
            assertArrayEquals(expected, actual, "Reused outputs including guards and spare row, k=" + k);
            Arrays.fill(scratch, (byte) 77);
            for (byte[] temp : new byte[][]{null, scratch}) {
                assertTrue(loop.checkSomeShards(rows, inputs, k, actual, rows.length, offset, length, temp));
                byte[] last = actual[rows.length - 1];
                last[offset + length - 1] ^= 1;
                assertFalse(loop.checkSomeShards(rows, inputs, k, actual, rows.length, offset, length, temp));
                last[offset + length - 1] ^= 1;
            }
            assertEquals(77, scratch[offset - 1]);
            assertEquals(77, scratch[offset + length]);
            assertArrayEquals(expected, actual);
        }
    }

    @Test
    public void p03_weakStreamKcpOnlyDiagnosticIsWireCompatibleAndLeavesDatagramUntouched() {
        String prev = System.getProperty(RsFecProfile.PROP_WEAK_STREAM_FEC_MODE);
        AtomicLong now = new AtomicLong(1000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        try {
            System.setProperty(RsFecProfile.PROP_WEAK_STREAM_FEC_MODE, "kcp-only");
            ReedSolomonFecEngine sender = (ReedSolomonFecEngine) FecEngineFactory.forStream(
                    RssProfile.WEAK, ByteBufAllocator.DEFAULT, now::get, true, budget);
            ReedSolomonFecEngine dgEngine = (ReedSolomonFecEngine) FecEngineFactory.forDatagram(
                    RssProfile.WEAK, ByteBufAllocator.DEFAULT, now::get, true, budget);
            // Unmodified peer using default weakAdaptive()
            ReedSolomonFecEngine unmodifiedReceiver = new ReedSolomonFecEngine(
                    ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), now::get, budget);
            try {
                assertEquals(0, sender.profile().targetM(), "kcp-only mode must emit zero parity");
                assertEquals(10, dgEngine.profile().initialM(),
                        "streamFecMode must NEVER alter weakDatagramAdaptive normal UDP protection");
                assertEquals(20, dgEngine.profile().maxM());

                AtomicBoolean decoded = new AtomicBoolean();
                ByteBuf payload = Unpooled.wrappedBuffer("wire-compat-kcp-only".getBytes(StandardCharsets.US_ASCII));
                List<ByteBuf> wire = new ArrayList<>();
                try {
                    sender.encode(payload, false, wire::add);
                } finally {
                    payload.release();
                }
                assertEquals(1, wire.size());
                for (ByteBuf pkt : wire) {
                    try {
                        unmodifiedReceiver.decode(pkt, app -> {
                            try {
                                assertEquals("wire-compat-kcp-only", app.toString(StandardCharsets.US_ASCII));
                                decoded.set(true);
                            } finally {
                                app.release();
                            }
                        }, ByteBuf::release);
                    } finally {
                        pkt.release();
                    }
                }
                assertTrue(decoded.get(), "Unmodified weak decoder must accept kcp-only VER_BYPASS frame");
                assertEquals(0L, sender.stats().parityPackets);
            } finally {
                sender.close();
                dgEngine.close();
                unmodifiedReceiver.close();
            }

            // Also verify small-group rounding for weakAdaptive (1-2 packets -> 0 parity)
            RsFecProfile weakStream = RsFecProfile.weakAdaptive();
            assertEquals(3, weakStream.initialM());
            assertEquals(0, weakStream.parityForActualK(1));
            assertEquals(0, weakStream.parityForActualK(2));
            assertEquals(2, weakStream.parityForActualK(10));
            assertEquals(3, weakStream.parityForActualK(20));

            // Normal UDP small-group parity still emits 1 parity for single packet
            RsFecProfile weakUdp = RsFecProfile.weakDatagramAdaptive();
            assertEquals(1, weakUdp.parityForActualK(1));
            assertEquals(10, weakUdp.parityForActualK(20));
        } finally {
            if (prev == null) {
                System.clearProperty(RsFecProfile.PROP_WEAK_STREAM_FEC_MODE);
            } else {
                System.setProperty(RsFecProfile.PROP_WEAK_STREAM_FEC_MODE, prev);
            }
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void streamParityAcceptGateSkipsOrScalesBeforeRsEncodeAndLeavesDatagramUntouched() {
        AtomicLong now = new AtomicLong(1000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        List<ByteBuf> wire = new ArrayList<>();
        try (ReedSolomonFecEngine streamReject = new ReedSolomonFecEngine(
                ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), now::get, budget);
             ReedSolomonFecEngine streamOne = new ReedSolomonFecEngine(
                     ByteBufAllocator.DEFAULT, RsFecProfile.weakAdaptive(), now::get, budget);
             ReedSolomonFecEngine dg = new ReedSolomonFecEngine(
                     ByteBufAllocator.DEFAULT, RsFecProfile.weakDatagramAdaptive(), now::get, budget)) {
            streamReject.setParityAcceptGate(bytes -> false);
            streamOne.setParityAcceptGate(bytes -> bytes <= 2000);
            dg.setParityAcceptGate(bytes -> false);

            ByteBuf payload = Unpooled.wrappedBuffer(new byte[1000]);
            try {
                for (int i = 0; i < 20; i++) {
                    streamReject.encode(payload, false, wire::add);
                    streamOne.encode(payload, false, wire::add);
                    dg.encode(payload, false, wire::add);
                }
            } finally {
                payload.release();
            }
            assertEquals(0L, streamReject.stats().parityPackets, "Rejected stream parity must skip RS encode");
            assertEquals(0L, streamReject.stats().encodeNanos, "Rejected stream parity must spend 0 RS encode nanos");
            assertEquals(1L, streamOne.stats().parityPackets, "Partially accepted stream parity must scale down to 1");
            assertEquals(10L, dg.stats().parityPackets, "Datagram lane must ignore stream-lane parity gate");
        } finally {
            wire.forEach(ByteBuf::release);
        }
        assertEquals(0L, budget.usedBytes());
    }
}
