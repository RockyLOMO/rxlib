package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.internal.vendor.kcp.KcpOutput;

import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class KcpCoreAndEngineTest {

    @Test
    void fourStreamBacklogTracksAckOnlyDrainReactivationAndCloseBeforeNextTick() {
        AtomicInteger active = new AtomicInteger();
        KcpCore.SendGate gate = new KcpCore.SendGate() {
            @Override public boolean canEmit(int bytes) { return true; }
            @Override public void onBacklogChanged(boolean busy) { active.addAndGet(busy ? 1 : -1); }
        };
        Queue<ByteBuf> wire = new ArrayDeque<>();
        KcpCore[] streams = new KcpCore[4];
        for (int i = 0; i < streams.length; i++) {
            streams[i] = new KcpCore(i, (pkt, k) -> wire.add(pkt), ByteBufAllocator.DEFAULT);
            streams[i].setSendGate(gate);
            streams[i].update(100);
        }
        KcpCore peer = new KcpCore(0, (pkt, k) -> wire.add(pkt), ByteBufAllocator.DEFAULT);
        peer.setSendGate(gate);
        try {
            peer.update(100);
            for (KcpCore stream : streams) {
                assertEquals(1, stream.send(new byte[1], 0, 1));
                assertBacklog(active, streams);
            }
            streams[0].update(200);
            assertEquals(0, peer.input(wire.element()));
            wire.remove().release();
            assertEquals(1, peer.ackCount());
            assertBacklog(active, streams);
            peer.flushAcksNow();
            assertEquals(0, streams[0].input(wire.element()));
            assertEquals(0, streams[0].input(wire.element()));
            assertEquals(0, streams[0].waitSnd());
            assertBacklog(active, streams);
            streams[1].release();
            assertBacklog(active, streams);
            streams[0].send(new byte[1], 0, 1);
            streams[0].send(new byte[1], 0, 1);
            assertBacklog(active, streams);
        } finally {
            for (KcpCore stream : streams) {
                stream.release();
            }
            peer.release();
            wire.forEach(ByteBuf::release);
        }
        assertEquals(0, active.get());
    }

    private static void assertBacklog(AtomicInteger active, KcpCore[] streams) {
        int count = 0;
        for (KcpCore stream : streams) {
            if (stream.waitSnd() > 0) {
                count++;
            }
        }
        assertEquals(count, active.get());
    }

    /**
     * Golden-vector check matching skywind3000/kcp (ikcp.c @ b1a7a210) exact wire layout & ARQ behavior:
     * conv(4 LE), cmd(1), frg(1), wnd(2 LE), ts(4 LE), sn(4 LE), una(4 LE), len(4 LE), payload.
     */
    @Test
    public void kcpCoreWireFormatAndGoldenVectorParity() {
        List<byte[]> wireA = new ArrayList<>();
        KcpCore a = new KcpCore(0x11223344, (pkt, k) -> {
            try {
                byte[] copy = new byte[pkt.readableBytes()];
                pkt.getBytes(pkt.readerIndex(), copy);
                wireA.add(copy);
            } finally {
                pkt.release();
            }
        }, ByteBufAllocator.DEFAULT);

        List<byte[]> wireB = new ArrayList<>();
        KcpCore b = new KcpCore(0x11223344, (pkt, k) -> {
            try {
                byte[] copy = new byte[pkt.readableBytes()];
                pkt.getBytes(pkt.readerIndex(), copy);
                wireB.add(copy);
            } finally {
                pkt.release();
            }
        }, ByteBufAllocator.DEFAULT);

        try {
            a.nodelay(1, 10, 2, 0);
            b.nodelay(1, 10, 2, 0);
            // First update initializes cwnd=1 identically to ikcp.c
            a.update(100);
            b.update(100);
            assertEquals(1, a.cwnd());
            assertEquals(110, a.check(100));

            byte[] payload = new byte[]{0x01, 0x02, 0x03, 0x04, 0x05};
            assertEquals(5, a.send(payload, 0, payload.length));
            a.update(110);
            assertEquals(1, wireA.size());

            byte[] pkt0 = wireA.get(0);
            assertEquals(KcpCore.IKCP_OVERHEAD + 5, pkt0.length);
            ByteBuf wrapped = Unpooled.wrappedBuffer(pkt0);
            try {
                assertEquals(0x11223344, wrapped.readIntLE());
                assertEquals(KcpCore.IKCP_CMD_PUSH, wrapped.readUnsignedByte());
                assertEquals(0, wrapped.readUnsignedByte()); // frg
                assertEquals(KcpCore.IKCP_WND_RCV, wrapped.readUnsignedShortLE());
                assertEquals(110, wrapped.readIntLE()); // ts
                assertEquals(0, wrapped.readIntLE());   // sn
                assertEquals(0, wrapped.readIntLE());   // una
                assertEquals(5, wrapped.readIntLE());   // len
                byte[] body = new byte[5];
                wrapped.readBytes(body);
                assertArrayEquals(payload, body);

                // Feed pkt0 into peer B at t=135 (25ms one-way)
                b.update(135);
                wrapped.readerIndex(0);
                assertEquals(0, b.input(wrapped));
                assertEquals(5, b.peekSize());
                ByteBuf out = Unpooled.buffer(5);
                try {
                    assertEquals(5, b.recv(out));
                    byte[] recvBytes = new byte[5];
                    out.readBytes(recvBytes);
                    assertArrayEquals(payload, recvBytes);
                } finally {
                    out.release();
                }

                // B's tsFlush moved to 145 after update(135); flushes ACK at t=145
                b.update(145);
                assertEquals(1, wireB.size());
                ByteBuf ackBuf = Unpooled.wrappedBuffer(wireB.get(0));
                try {
                    assertEquals(KcpCore.IKCP_OVERHEAD, ackBuf.readableBytes());
                    assertEquals(0x11223344, ackBuf.getIntLE(0));
                    assertEquals(KcpCore.IKCP_CMD_ACK, ackBuf.getUnsignedByte(4));
                    assertEquals(110, ackBuf.getIntLE(8));  // echoed ts
                    assertEquals(0, ackBuf.getIntLE(12));   // acked sn
                    assertEquals(1, ackBuf.getIntLE(16));   // una

                    // Feed ACK back into A at t=160 (RTT = 160 - 110 = 50ms)
                    a.update(160);
                    assertEquals(0, a.input(ackBuf));
                    assertEquals(0, a.waitSnd());
                    assertEquals(50, a.srtt());
                    assertEquals(25, a.rttVar());
                    // rto = 50 + max(10, 4*25) = 150
                    assertEquals(150, a.rto());
                    assertEquals(2, a.cwnd());
                } finally {
                    ackBuf.release();
                }
            } finally {
                wrapped.release();
            }
        } finally {
            a.release();
            b.release();
        }
    }

    @Test
    public void kcpCoreFastRetransmitRtoBackoffAndCcHooks() {
        AtomicInteger onAckCalls = new AtomicInteger();
        AtomicInteger deliveredSegments = new AtomicInteger();
        AtomicInteger deliveredBytes = new AtomicInteger();
        AtomicInteger onFastRetrans = new AtomicInteger();
        AtomicInteger onTimeoutCalls = new AtomicInteger();
        AtomicInteger onPktSent = new AtomicInteger();
        AtomicInteger onPktAcked = new AtomicInteger();
        AtomicInteger pacingLimit = new AtomicInteger(-1);

        KcpCongestionControl cc = new KcpCongestionControl() {
            @Override
            public String name() {
                return "test-cc";
            }

            @Override
            public boolean init(KcpCore kcp) {
                kcp.setCwnd(16);
                return true;
            }

            @Override
            public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
                onAckCalls.incrementAndGet();
                deliveredSegments.addAndGet(ackedSegs);
                deliveredBytes.addAndGet(ackedBytes);
            }

            @Override
            public void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {
                onFastRetrans.addAndGet(fastRetrans);
            }

            @Override
            public void onTimeout(KcpCore kcp, int priorCwnd) {
                onTimeoutCalls.incrementAndGet();
            }

            @Override
            public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
                onPktSent.incrementAndGet();
            }

            @Override
            public void onPacketAcked(KcpCore kcp, int sn, int ts, int len, int rtt, int xmit) {
                onPktAcked.incrementAndGet();
            }

            @Override
            public int pacingBudget(KcpCore kcp) {
                return pacingLimit.get();
            }
        };

        List<ByteBuf> wireA = new ArrayList<>();
        List<ByteBuf> wireB = new ArrayList<>();
        KcpCore a = new KcpCore(7, (pkt, k) -> wireA.add(pkt), ByteBufAllocator.DEFAULT);
        KcpCore b = new KcpCore(7, (pkt, k) -> wireB.add(pkt), ByteBufAllocator.DEFAULT);
        try {
            a.setMtu(124); // mss = 100
            b.setMtu(124);
            a.nodelay(1, 10, 2, 0);
            b.nodelay(1, 10, 2, 0);
            assertTrue(a.setCongestionControl(cc));

            // Test pacing budget stops premature emission without marking segments sent
            pacingLimit.set(100);
            byte[] block = new byte[100];
            for (int i = 0; i < 4; i++) {
                block[0] = (byte) i;
                assertEquals(100, a.send(block, 0, block.length));
            }
            a.update(10);
            assertEquals(1, onPktSent.get(), "pacing budget of 100B should allow only 1 segment");
            assertEquals(1, wireA.size());

            // Release pacing to send remaining 3 segments
            pacingLimit.set(-1);
            a.update(20);
            assertEquals(4, onPktSent.get());
            assertEquals(4, wireA.size());

            // Drop segment 0, deliver segments 1..3 across separate ACK flights -> triggers fast retransmit on A
            // (Per ikcp.c, each ikcp_input() increments fastack once for maxack; fastresend=2 needs 2 ACK flights.)
            wireA.get(0).release(); // lost!
            b.update(30);
            assertEquals(0, b.input(wireA.get(1)));
            wireA.get(1).release();
            b.update(40);
            a.update(45);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                ack.release();
            }
            wireB.clear();

            b.update(50);
            assertEquals(0, b.input(wireA.get(2)));
            wireA.get(2).release();
            assertEquals(0, b.input(wireA.get(3)));
            wireA.get(3).release();
            wireA.clear();
            b.update(60);
            assertFalse(wireB.isEmpty());

            a.update(65);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                ack.release();
            }
            wireB.clear();
            a.update(75);
            assertEquals(1, onFastRetrans.get(), "segment 0 should fast-retransmit after 2 separate ACK flights");
            assertEquals(3, onPktAcked.get());
            assertEquals(1, wireA.size()); // fast-retransmitted segment 0

            // Drop fast-retransmitted segment 0 as well -> verify timeout retransmit
            wireA.get(0).release();
            wireA.clear();
            a.update(300);
            assertTrue(onTimeoutCalls.get() >= 1);
            assertEquals(1, wireA.size());

            // Finally deliver segment 0 -> B delivers all 4 segments in order
            b.update(310);
            assertEquals(0, b.input(wireA.get(0)));
            wireA.get(0).release();
            wireA.clear();

            for (int i = 0; i < 4; i++) {
                ByteBuf out = Unpooled.buffer(100);
                try {
                    assertEquals(100, b.recv(out));
                    assertEquals((byte) i, out.getByte(0));
                } finally {
                    out.release();
                }
            }
            b.update(320);
            a.update(330);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                assertEquals(0, a.input(ack)); // Duplicate cumulative ACK after the SACK gap closes
                ack.release();
            }
            wireB.clear();
            assertEquals(0, a.waitSnd());
            assertTrue(onAckCalls.get() >= 1);
            assertEquals(400, deliveredBytes.get());
            assertEquals(400, a.deliveredBytes());
            assertEquals(100, a.txFastRetransmitBytes());
            assertEquals(100, a.txRetransmitBytes());
            assertEquals(600, a.txDataBytes());
            assertEquals(4, onPktAcked.get());
            assertEquals(4, deliveredSegments.get(), "Cumulative ACK must not re-credit prior SACKs");
        } finally {
            for (ByteBuf buf : wireA) {
                buf.release();
            }
            for (ByteBuf buf : wireB) {
                buf.release();
            }
            a.release();
            b.release();
        }
    }

    @Test
    void outputClassificationMatchesWireAcrossControlAndDataBoundaries() {
        List<String> packets = new ArrayList<>();
        KcpCore kcp = new KcpCore(7, (buf, core) -> {
            try {
                StringBuilder commands = new StringBuilder();
                boolean control = true;
                for (int pos = buf.readerIndex(); pos < buf.writerIndex();) {
                    int cmd = buf.getUnsignedByte(pos + 4);
                    int len = buf.getIntLE(pos + 20);
                    control &= cmd != KcpCore.IKCP_CMD_PUSH && len == 0;
                    commands.append((char) cmd);
                    pos += KcpCore.IKCP_OVERHEAD + len;
                }
                assertEquals(control, core.isLastOutputControlOnly());
                packets.add(commands.toString() + (core.isLastOutputRetransmitOnly() ? "*" : ""));
            } finally {
                buf.release();
            }
        }, ByteBufAllocator.DEFAULT);
        try (AckFlights peer = new AckFlights(1)) {
            kcp.nodelay(1, 10, 2, 1);
            kcp.setMtu(72);
            kcp.setWireHeadroom(10);
            peer.sender.setAdvertisedWndCap(0);
            peer.sender.flushWindowUpdateNow();
            assertEquals(0, kcp.input(peer.packets.get(1)));
            kcp.update(100);
            kcp.flushNow(100 + KcpCore.IKCP_PROBE_INIT);
            for (int i = 0; i < 11; i++) {
                assertEquals(0, kcp.input(peer.packets.get(0)));
                if (i == 6) kcp.flushAcksNow();
            }
            kcp.send(new byte[8], 0, 8);
            kcp.send(new byte[48], 0, 48);
            kcp.flushNow(5200);
            kcp.flushNow(5500);
            // KCP command bytes Q/R/S are PUSH/ACK/WASK. An asterisk marks pure retransmits.
            assertEquals(java.util.Arrays.asList("S", "RRR", "RRR", "R", "RRR", "RQ", "Q", "Q*", "Q*"), packets);
            assertFalse(kcp.isLastOutputControlOnly());
            assertFalse(kcp.isLastOutputRetransmitOnly());
        } finally {
            kcp.release();
        }
    }

    @Test
    void nestedWindowOutputRestoresRetransmitClassificationOnFailure() {
        IllegalStateException failure = new IllegalStateException("nested output");
        AtomicInteger outputs = new AtomicInteger();
        KcpCore kcp = new KcpCore(8, (buf, core) -> {
            try {
                outputs.incrementAndGet();
                if (buf.getUnsignedByte(buf.readerIndex() + 4) == KcpCore.IKCP_CMD_WINS) {
                    assertTrue(core.isLastOutputControlOnly());
                    assertFalse(core.isLastOutputRetransmitOnly());
                    throw failure;
                }
                assertFalse(core.isLastOutputControlOnly());
                if (core.isLastOutputRetransmitOnly()) {
                    core.setAdvertisedWndCap(0);
                    assertSame(failure, assertThrows(IllegalStateException.class, core::flushWindowUpdateNow));
                    assertTrue(core.isLastOutputRetransmitOnly());
                    throw failure;
                }
            } finally {
                buf.release();
            }
        }, ByteBufAllocator.DEFAULT);
        try {
            kcp.nodelay(1, 10, 2, 1);
            kcp.send(new byte[8], 0, 8);
            kcp.update(100);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> kcp.flushNow(400)));
            assertEquals(3, outputs.get());
            assertFalse(kcp.isLastOutputControlOnly());
            assertFalse(kcp.isLastOutputRetransmitOnly());
        } finally {
            kcp.release();
        }
    }

    @Test
    void timeoutConsumesFastAckEvidenceOnlyAfterGateOpens() {
        try (AckFlights flights = new AckFlights(4)) {
            KcpCore sender = flights.sender;
            flights.ack(150, 1);
            flights.ack(180, 2);
            flights.ack(300, 3);
            assertTrue(sender.hasFastRetransmitPending());
            AtomicBoolean open = new AtomicBoolean();
            sender.setSendGate(bytes -> open.get());
            sender.flushNow(300);
            assertTrue(sender.hasFastRetransmitPending());
            assertEquals(0, sender.txRetransmitSegments());
            open.set(true);
            sender.flushNow(301);
            assertEquals(1, sender.txRetransmitSegments());
            sender.flushNow(302);
            assertEquals(0, sender.txFastRetransmitSegments(), "RTO already repaired the same hole");
            assertFalse(sender.hasFastRetransmitPending());
        }
    }

    @Test
    void duplicateHighAckCannotPromoteNewLowerAcksPastFecGroup() {
        try (AckFlights flights = new AckFlights(31)) {
            KcpCore sender = flights.sender;
            flights.ack(150, 30);
            flights.ack(160, 30, 0, 1, 2, 3);
            assertEquals(26, sender.waitSnd());
            sender.flushNow(160);
            assertEquals(0, sender.txFastRetransmitSegments(), "Only the duplicate crossed the hole at sn=4");
            flights.ack(170, 5, 6, 7, 26);
            sender.flushNow(170);
            assertEquals(1, sender.txFastRetransmitSegments(), "Four fresh ACKs with gap 22 must repair sn=4");
        }
    }

    @Test
    void cumulativeCreditCannotTurnOneSackIntoFourGapReports() {
        try (AckFlights flights = new AckFlights(26)) {
            KcpCore sender = flights.sender;
            flights.dropAck = true;
            flights.ack(140, 0, 1, 2);
            flights.dropAck = false;
            flights.ack(150, 25); // UNA=3, sn=25 is the only fresh explicit ACK.
            assertEquals(4L * sender.mss(), sender.deliveredBytes());
            assertEquals(22, sender.waitSnd());
            sender.flushNow(150);
            assertEquals(0, sender.txFastRetransmitSegments());
        }
    }

    @Test
    void pacedUnsentTailKeepsResendDeadlinesButNotRepairedHoles() {
        try (AckFlights flights = new AckFlights(32)) {
            KcpCore sender = flights.sender;
            assertEquals(32, flights.packets.size());
            sender.wndSize(64, 128);
            assertEquals(sender.mss(), sender.send(new byte[sender.mss()], 0, sender.mss()));
            flights.ack(130, 1);
            flights.ack(140, 2);
            flights.ack(150, 3);
            assertTrue(sender.hasFastRetransmitPending());
            AtomicInteger permits = new AtomicInteger(1);
            sender.setSendGate(bytes -> permits.getAndDecrement() > 0);
            sender.flushNow(150);
            assertEquals(1, sender.txFastRetransmitSegments());
            assertTrue(sender.isPacedOut());
            assertTrue(sender.hasUnsentInSndBuf());
            assertFalse(sender.hasFastRetransmitPending(), "Only the never-sent tail was blocked");
            sender.setSendGate(null);
            sender.flushNow(300);
            assertFalse(sender.hasUnsentInSndBuf());
            assertEquals(28, sender.txRetransmitSegments(), "sn=4..31 retain their original RTO");
            assertEquals(1, sender.txFastRetransmitSegments());
        }
    }

    @Test
    void weakBatchedAcksPreserveJitterWithoutDelayingRealLoss() {
        try (AckFlights single = new AckFlights(0); AckFlights batch = new AckFlights(0)) {
            trainWeakRtt(single, 1);
            trainWeakRtt(batch, 16);
            KcpCore sender = batch.sender;
            int now = sender.current();
            // Only the tail was lost. The receiver already has all 16 siblings before feedback stalls.
            long delivered = sender.deliveredBytes();
            sendFlight(batch, 17, 16);
            sender.flushNow(now + 220);
            assertEquals(0, sender.txRetransmitSegments(), "One compressed ACK burst must not erase path jitter");
            sender.setCurrent(now + 228);
            batch.peer.flushAcksNow();
            assertEquals(1, sender.waitSnd());
            sender.flushNow(now + single.sender.rto());
            assertEquals(1, sender.txRetransmitSegments(), "Recover the lost tail by the single-ACK deadline");
            batch.ack(sender.current() + 172, batch.packets.size() - 1);
            assertEquals(0, sender.waitSnd());
            assertEquals(delivered + 17L * sender.mss(), sender.deliveredBytes());
        }
    }

    private static void trainWeakRtt(AckFlights flights, int segments) {
        KcpCore sender = flights.sender;
        KcpProfileParams weak = KcpProfileParams.weak();
        sender.setRtoHeadroom(weak.ackCoalesceMillis * 4, 0);
        sender.seedInitialRtt(172);
        for (int rtt : new int[]{172, 209, 172, 172, 172}) {
            sendFlight(flights, segments, segments);
            sender.setCurrent(sender.current() + rtt);
            flights.peer.flushAcksNow();
            assertEquals(0, sender.waitSnd());
        }
    }

    private static void sendFlight(AckFlights flights, int sent, int received) {
        KcpCore sender = flights.sender;
        int first = flights.packets.size();
        byte[] data = new byte[sent * sender.mss()];
        assertEquals(data.length, sender.send(data, 0, data.length));
        sender.flushNow(sender.current());
        assertEquals(first + sent, flights.packets.size());
        for (int i = first; i < first + received; i++) {
            assertEquals(0, flights.peer.input(flights.packets.get(i)));
        }
    }

    @Test
    void strictRttIsIndependentOfAckDatagramBoundaries() {
        try (AckFlights together = new AckFlights(16)) {
            together.ack(272, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15);
            for (int size : new int[]{4, 1}) {
                try (AckFlights split = new AckFlights(16)) {
                    int[] sns = new int[size];
                    for (int start = 0; start < 16; start += size) {
                        for (int i = 0; i < size; i++) sns[i] = start + i;
                        split.ack(272, sns);
                    }
                    assertEquals(0, split.sender.waitSnd());
                    assertEquals(together.sender.deliveredBytes(), split.sender.deliveredBytes());
                    assertEquals(together.sender.rto(), split.sender.rto(), "ACKs per datagram: " + size);
                }
            }
        }
    }

    @Test
    void strictRttAcceptsZeroAndDistinctReceiveTimesAcrossWrap() {
        try (AckFlights flights = new AckFlights(0)) {
            KcpCore sender = flights.sender;
            assertEquals(0, sender.lastAckedDelay());
            sender.seedInitialRtt(172);
            sender.setCurrent(0);
            sendFlight(flights, 1, 1);
            flights.peer.flushAcksNow();
            assertNotEquals(172, sender.srtt(), "The first (0, 0) observation is valid");

            int start = Integer.MAX_VALUE - 50;
            sender.setCurrent(start);
            sendFlight(flights, 2, 0);
            flights.ack(start + 100, 1);
            assertEquals(100, sender.lastAckedDelay());
            flights.ack(start + 101, 2);
            assertEquals(101, sender.lastAckedDelay(), "Same echo, different receive time");
            int variance = sender.rttVar();
            sendFlight(flights, 1, 0);
            flights.ack(start + 202, 3);
            assertNotEquals(variance, sender.rttVar(), "Equal RTT from a new send and receive pair");
        }
    }

    @Test
    void mixedTimestampAckBatchSamplesOnlyTheFirstTransmission() {
        try (AckFlights single = new AckFlights(1); AckFlights mixed = new AckFlights(1)) {
            single.sender.seedInitialRtt(172);
            single.ack(200, 0);
            assertEquals(1, single.sender.send(new byte[1], 0, 1));
            single.sender.flushNow(220);
            single.ack(300, 1);
            KcpCore sender = mixed.sender;
            sender.seedInitialRtt(172);
            sender.flushNow(300); // sn=0 was sent at 100 and has already timed out.
            assertEquals(1, sender.txRetransmitSegments());
            assertEquals(1, sender.send(new byte[1], 0, 1));
            sender.flushNow(340);
            assertEquals(1, sender.send(new byte[1], 0, 1));
            sender.flushNow(360);
            mixed.ack(440, 2, 0, 3); // Fresh 100 and 80 ms samples around a late original (340 ms).
            assertEquals(0, sender.waitSnd());
            assertEquals(sender.mss() + 2L, sender.deliveredBytes());
            assertEquals(single.sender.srtt(), sender.srtt());
            assertEquals(single.sender.rttVar(), sender.rttVar());
            assertEquals(single.sender.rto(), sender.rto());
        }
    }

    private static final class AckFlights implements AutoCloseable {
        boolean dropAck;
        final List<ByteBuf> packets = new ArrayList<>();
        final KcpCore sender = new KcpCore(7, (pkt, k) -> packets.add(pkt), ByteBufAllocator.DEFAULT);
        final KcpCore peer = new KcpCore(7, (pkt, k) -> {
            try {
                if (!dropAck) {
                    assertEquals(0, sender.input(pkt));
                }
            } finally {
                pkt.release();
            }
        }, ByteBufAllocator.DEFAULT);

        AckFlights(int count) {
            sender.nodelay(1, 10, 3, 1);
            sender.setStrictRttSampling(true);
            byte[] block = new byte[sender.mss()];
            for (int i = 0; i < count; i++) {
                sender.send(block, 0, block.length);
            }
            sender.update(100);
        }

        void ack(int now, int... sns) {
            sender.setCurrent(now);
            for (int sn : sns) {
                assertEquals(0, peer.input(packets.get(sn)));
            }
            peer.flushAcksNow();
        }

        @Override
        public void close() {
            sender.release();
            peer.release();
            packets.forEach(ByteBuf::release);
        }
    }

    @Test
    void pacedFastRepairIgnoresDuplicateAcksUntilTickWithoutBlockingControl() {
        AtomicLong now = new AtomicLong(100);
        RecoveryMemoryBudget memory = new RecoveryMemoryBudget(4 * 1024 * 1024);
        List<ByteBuf> out = new ArrayList<>();
        List<ByteBuf> replies = new ArrayList<>();
        KcpProfileParams weak = KcpProfileParams.weak();
        try (KcpEngine sender = new KcpEngine(7, 1200, weak, (buf, k) -> out.add(buf),
                ByteBuf::release, ByteBufAllocator.DEFAULT, memory, now::get);
             KcpEngine peer = new KcpEngine(7, 1200, weak, (buf, k) -> replies.add(buf),
                     ByteBuf::release, ByteBufAllocator.DEFAULT, memory, now::get)) {
            SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                    new SendBudget(), weak.bdpGain, 8, weak.maxSndWnd, false, now::get, () -> 4);
            sender.setCongestionControl(shared.newStreamAdapter(weak.maxSndWnd));
            sender.kcp().setCwnd(4);
            writeZeros(sender, 4 * sender.kcp().mss());
            assertEquals(4, out.size());
            now.set(150);
            AtomicInteger attempts = new AtomicInteger();
            AtomicBoolean open = new AtomicBoolean();
            for (int sn = 1; sn <= 3; sn++) {
                assertEquals(0, peer.kcp().input(out.get(sn)));
                peer.kcp().flushAcksNow();
                assertEquals(0, sender.inputWire(replies.get(sn - 1)));
                if (sn == 1) {
                    assertEquals(5, out.size(), "Fresh ACK must flush queued data immediately");
                    sender.setSendGate(bytes -> {
                        attempts.incrementAndGet();
                        return open.get();
                    });
                }
            }
            assertTrue(sender.kcp().isPacedOut());
            assertTrue(sender.kcp().hasFastRetransmitPending());
            assertEquals(1, attempts.get());
            for (int i = 0; i < 8; i++) {
                assertEquals(0, sender.inputWire(replies.get(2)));
            }
            assertEquals(1, attempts.get(), "Duplicate ACKs must not retry a paced repair");

            writeZeros(peer, 1);
            for (int i = 0; i < 16; i++) {
                assertEquals(0, sender.inputWire(replies.get(3)));
            }
            assertEquals(16, sender.kcp().txAckCount(), "Control ACKs bypass the data gate");
            assertEquals(1, attempts.get());
            open.set(true);
            long delay = sender.nextDelayMillis(now.get());
            assertTrue(delay > 0 && delay <= weak.intervalMillis);
            sender.tick(now.addAndGet(delay));
            assertEquals(1, sender.kcp().txFastRetransmitSegments());
            assertEquals(0, sender.kcp().txRetransmitSegments());
            assertFalse(sender.kcp().hasFastRetransmitPending());
            assertEquals(2, attempts.get());
        } finally {
            out.forEach(ByteBuf::release);
            replies.forEach(ByteBuf::release);
        }
        assertEquals(0L, memory.usedBytes());
    }

    private static void writeZeros(KcpEngine engine, int length) {
        ByteBuf data = Unpooled.buffer(length).writeZero(length);
        try {
            assertEquals(length, engine.write(data));
        } finally {
            data.release();
        }
    }

    private static final class SimPacket {
        final long deliverAt;
        final boolean toServer;
        final ByteBuf data;

        SimPacket(long deliverAt, boolean toServer, ByteBuf data) {
            this.deliverAt = deliverAt;
            this.toServer = toServer;
            this.data = data;
        }
    }

    @Test
    public void kcpEnginePureUdpSustainedDownloadBackpressureAndBidirectionalFin() throws Exception {
        final int totalBytes = 2 * 1024 * 1024; // 2 MiB continuous transfer over 10% loss + 40ms RTT
        final byte[] sourceData = new byte[totalBytes];
        new Random(20261201L).nextBytes(sourceData);
        final byte[] serverReply = new byte[64 * 1024];
        new Random(20261202L).nextBytes(serverReply);

        final MessageDigest expectedC2S = MessageDigest.getInstance("SHA-256");
        expectedC2S.update(sourceData);
        final MessageDigest expectedS2C = MessageDigest.getInstance("SHA-256");
        expectedS2C.update(serverReply);

        final MessageDigest actualC2S = MessageDigest.getInstance("SHA-256");
        final MessageDigest actualS2C = MessageDigest.getInstance("SHA-256");
        final AtomicLong recvC2S = new AtomicLong();
        final AtomicLong recvS2C = new AtomicLong();
        final AtomicBoolean serverSawFin = new AtomicBoolean();
        final AtomicBoolean clientSawFin = new AtomicBoolean();
        final AtomicInteger backpressureTrips = new AtomicInteger();

        final AtomicLong now = new AtomicLong(1000L);
        final Random netRng = new Random(99L);
        final PriorityQueue<SimPacket> network = new PriorityQueue<>(Comparator.comparingLong(p -> p.deliverAt));
        final RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 * 1024 * 1024);

        KcpProfileParams params = KcpProfileParams.weak()
                .withUsePacingCc(false)
                .withBudgets(64 * 1024, 256 * 1024, 512 * 1024);

        KcpEngine client = new KcpEngine(
                1001,
                1200,
                params,
                (pkt, k) -> {
                    if (netRng.nextDouble() < 0.10) {
                        pkt.release(); // 10% loss
                        return;
                    }
                    long delay = 20 + netRng.nextInt(15); // 20..35ms one-way + reordering
                    network.add(new SimPacket(now.get() + delay, true, pkt));
                },
                new KcpEngine.Listener() {
                    @Override
                    public void onData(ByteBuf data) {
                        try {
                            byte[] tmp = new byte[data.readableBytes()];
                            data.readBytes(tmp);
                            actualS2C.update(tmp);
                            recvS2C.addAndGet(tmp.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onRemoteFin() {
                        clientSawFin.set(true);
                    }

                    @Override
                    public void onWritabilityChanged(boolean writable) {
                        if (!writable) {
                            backpressureTrips.incrementAndGet();
                        }
                    }
                },
                ByteBufAllocator.DEFAULT,
                budget,
                now::get
        );

        KcpEngine server = new KcpEngine(
                1001,
                1200,
                params,
                (pkt, k) -> {
                    if (netRng.nextDouble() < 0.10) {
                        pkt.release(); // 10% loss
                        return;
                    }
                    long delay = 20 + netRng.nextInt(15);
                    network.add(new SimPacket(now.get() + delay, false, pkt));
                },
                new KcpEngine.Listener() {
                    @Override
                    public void onData(ByteBuf data) {
                        try {
                            byte[] tmp = new byte[data.readableBytes()];
                            data.readBytes(tmp);
                            actualC2S.update(tmp);
                            recvC2S.addAndGet(tmp.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onRemoteFin() {
                        serverSawFin.set(true);
                    }
                },
                ByteBufAllocator.DEFAULT,
                budget,
                now::get
        );

        try {
            int c2sOffset = 0;
            boolean clientFinSent = false;
            int s2cOffset = 0;
            boolean serverFinSent = false;

            // Advance virtual time in 5ms steps until both sides finish bidirectional transfer + FIN
            for (int step = 0; step < 30000; step++) {
                long t = now.addAndGet(5);

                // Deliver arrived packets
                while (!network.isEmpty() && network.peek().deliverAt <= t) {
                    SimPacket p = network.poll();
                    try {
                        if (p.toServer) {
                            assertEquals(0, server.inputWire(p.data));
                        } else {
                            assertEquals(0, client.inputWire(p.data));
                        }
                    } finally {
                        p.data.release();
                    }
                }

                // Pump client upload respecting backpressure
                if (c2sOffset < totalBytes && client.isWritable()) {
                    int n = Math.min(16384, totalBytes - c2sOffset);
                    ByteBuf chunk = Unpooled.wrappedBuffer(sourceData, c2sOffset, n);
                    try {
                        int accepted = client.write(chunk);
                        c2sOffset += accepted;
                    } finally {
                        chunk.release();
                    }
                } else if (c2sOffset == totalBytes && !clientFinSent) {
                    client.shutdownOutput();
                    clientFinSent = true;
                }

                // After server sees client FIN, server sends reply and half-closes back (true half-close!)
                if (serverSawFin.get()) {
                    if (s2cOffset < serverReply.length && server.isWritable()) {
                        int n = Math.min(8192, serverReply.length - s2cOffset);
                        ByteBuf chunk = Unpooled.wrappedBuffer(serverReply, s2cOffset, n);
                        try {
                            int accepted = server.write(chunk);
                            s2cOffset += accepted;
                        } finally {
                            chunk.release();
                        }
                    } else if (s2cOffset == serverReply.length && !serverFinSent) {
                        server.shutdownOutput();
                        serverFinSent = true;
                    }
                }

                client.tick(t);
                server.tick(t);

                assertTrue(budget.usedBytes() <= budget.limitBytes(), "global recovery budget exceeded");

                if (clientSawFin.get() && serverSawFin.get()
                        && client.resumeBuffer().isLocalFinConfirmed()
                        && server.resumeBuffer().isLocalFinConfirmed()) {
                    break;
                }
            }

            assertEquals(totalBytes, recvC2S.get());
            assertEquals(serverReply.length, recvS2C.get());
            assertTrue(serverSawFin.get(), "server should observe client FIN");
            assertTrue(clientSawFin.get(), "client should observe server FIN");
            assertArrayEquals(expectedC2S.digest(), actualC2S.digest(), "C2S SHA-256 mismatch");
            assertArrayEquals(expectedS2C.digest(), actualS2C.digest(), "S2C SHA-256 mismatch");
            assertTrue(backpressureTrips.get() > 0, "backpressure must engage during sustained upload");
            assertTrue(client.kcp().txRetransmitSegments() + client.kcp().txFastRetransmitSegments() > 0);
        } finally {
            while (!network.isEmpty()) {
                network.poll().data.release();
            }
            client.close();
            server.close();
        }

        // Verify zero memory leak in RecoveryMemoryBudget after close
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void kcpEngineEpochResumeHasZeroLossAndZeroDuplicates() throws Exception {
        byte[] payload = new byte[128 * 1024];
        new Random(777L).nextBytes(payload);
        MessageDigest expected = MessageDigest.getInstance("SHA-256");
        expected.update(payload);

        MessageDigest actual = MessageDigest.getInstance("SHA-256");
        AtomicLong rxCount = new AtomicLong();
        AtomicBoolean sawFin = new AtomicBoolean();
        AtomicLong now = new AtomicLong(100L);
        Queue<ByteBuf> c2s = new ArrayDeque<>();
        Queue<ByteBuf> s2c = new ArrayDeque<>();

        KcpProfileParams params = KcpProfileParams.daily();
        KcpEngine client = new KcpEngine(42, 1200, params,
                (pkt, k) -> c2s.add(pkt),
                new KcpEngine.Listener() {
                    @Override
                    public void onData(ByteBuf data) {
                        data.release();
                    }
                }, ByteBufAllocator.DEFAULT, RecoveryMemoryBudget.GLOBAL, now::get);

        KcpEngine server = new KcpEngine(42, 1200, params,
                (pkt, k) -> s2c.add(pkt),
                new KcpEngine.Listener() {
                    @Override
                    public void onData(ByteBuf data) {
                        try {
                            byte[] b = new byte[data.readableBytes()];
                            data.readBytes(b);
                            actual.update(b);
                            rxCount.addAndGet(b.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onRemoteFin() {
                        sawFin.set(true);
                    }
                }, ByteBufAllocator.DEFAULT, RecoveryMemoryBudget.GLOBAL, now::get);

        try {
            // Send first 64 KiB, deliver half of packets, then simulate abrupt epoch switch!
            ByteBuf firstHalf = Unpooled.wrappedBuffer(payload, 0, 65536);
            try {
                assertEquals(65536, client.write(firstHalf));
            } finally {
                firstHalf.release();
            }
            client.tick(now.addAndGet(20));
            // Deliver only the first 10 wire packets and drop the rest (mid-flight switch!)
            int delivered = 0;
            while (!c2s.isEmpty()) {
                ByteBuf p = c2s.poll();
                try {
                    if (delivered++ < 10) {
                        server.inputWire(p);
                    }
                } finally {
                    p.release();
                }
            }
            while (!s2c.isEmpty()) {
                s2c.poll().release();
            }

            long serverDeliveredBeforeSwitch = server.resumeBuffer().rxDeliveredOffset();
            assertTrue(serverDeliveredBeforeSwitch > 0 && serverDeliveredBeforeSwitch < 65536);

            // Both endpoints cut to new epoch with confirmed delivered offsets
            long switchTime = now.addAndGet(50);
            server.resetForNewUdpEpoch(client.resumeBuffer().rxDeliveredOffset(), switchTime);
            client.resetForNewUdpEpoch(serverDeliveredBeforeSwitch, switchTime);

            // Send second half + FIN in new epoch
            ByteBuf secondHalf = Unpooled.wrappedBuffer(payload, 65536, 65536);
            try {
                assertEquals(65536, client.write(secondHalf));
            } finally {
                secondHalf.release();
            }
            client.shutdownOutput();

            for (int i = 0; i < 200; i++) {
                long t = now.addAndGet(20);
                client.tick(t);
                while (!c2s.isEmpty()) {
                    ByteBuf p = c2s.poll();
                    try {
                        server.inputWire(p);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!s2c.isEmpty()) {
                    ByteBuf p = s2c.poll();
                    try {
                        client.inputWire(p);
                    } finally {
                        p.release();
                    }
                }
                if (sawFin.get() && client.resumeBuffer().isLocalFinConfirmed()) {
                    break;
                }
            }

            assertEquals(payload.length, rxCount.get(), "exact byte count without duplicates or loss");
            assertTrue(sawFin.get());
            assertArrayEquals(expected.digest(), actual.digest());

            // Verify idle timer returns -1 when settled
            long tIdle = now.addAndGet(100);
            client.tick(tIdle);
            server.tick(tIdle);
            while (!c2s.isEmpty()) {
                ByteBuf p = c2s.poll();
                try {
                    server.inputWire(p);
                } finally {
                    p.release();
                }
            }
            while (!s2c.isEmpty()) {
                ByteBuf p = s2c.poll();
                try {
                    client.inputWire(p);
                } finally {
                    p.release();
                }
            }
            client.tick(now.addAndGet(50));
            server.tick(now.addAndGet(50));
            while (!c2s.isEmpty()) {
                c2s.poll().release();
            }
            while (!s2c.isEmpty()) {
                s2c.poll().release();
            }
            assertEquals(-1L, client.nextDelayMillis(now.get()), "idle KcpEngine must schedule zero timers");
        } finally {
            while (!c2s.isEmpty()) {
                c2s.poll().release();
            }
            while (!s2c.isEmpty()) {
                s2c.poll().release();
            }
            client.close();
            server.close();
        }
    }

    @Test
    public void kcpSackAwareFlightControl_continuesSendingPastLostSndUnaWhileHonoringFlowWindow() {
        List<ByteBuf> wireA = new ArrayList<>();
        List<ByteBuf> wireB = new ArrayList<>();
        KcpCore a = new KcpCore(88, (buf, k) -> wireA.add(buf), ByteBufAllocator.DEFAULT);
        KcpCore b = new KcpCore(88, (buf, k) -> wireB.add(buf), ByteBufAllocator.DEFAULT);
        try {
            a.nodelay(1, 10, 4, 0);
            b.nodelay(1, 10, 4, 0);
            a.wndSize(64, 64);
            b.wndSize(64, 64);
            a.setMtu(1200);
            b.setMtu(1200);
            a.setCongestionControl(new KcpCongestionControl() {
                @Override
                public String name() {
                    return "fixed-16-cwnd";
                }

                @Override
                public boolean init(KcpCore kcp) {
                    kcp.setCwnd(16);
                    return true;
                }

                @Override
                public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
                    kcp.setCwnd(16);
                }
            });
            a.setCwnd(16);

            // Queue 40 full segments (sn=0..39)
            byte[] payload = new byte[1000];
            for (int i = 0; i < 40; i++) {
                payload[0] = (byte) i;
                assertEquals(payload.length, a.send(payload, 0, payload.length));
            }
            a.update(10);
            assertEquals(16, wireA.size(), "Initial flight must be bounded by cwnd=16");
            assertEquals(16, a.nsndBuf());

            // Drop sn=0; deliver sn=1..15 to receiver B so B SACKs 1..15 while una stays at 0
            wireA.get(0).release();
            b.update(20);
            for (int i = 1; i < wireA.size(); i++) {
                assertEquals(0, b.input(wireA.get(i)));
                wireA.get(i).release();
            }
            wireA.clear();
            b.update(30);
            assertFalse(wireB.isEmpty(), "B must send SACKs for sn=1..15");

            // Feed B's SACKs back to A -> nsndBuf drops to 1 (sn=0 only), sndUna still 0, sndNxt=16
            a.update(40);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                ack.release();
            }
            wireB.clear();
            assertEquals(1, a.nsndBuf(), "Only lost sn=0 should remain in-flight after sn=1..15 SACKed");

            // R4.10: SACK-aware flight control must emit sn=16..30 (15 new segments -> nsndBuf=16=cwnd)
            // instead of stalling behind lost sndUna=0!
            a.update(50);
            assertEquals(15, wireA.size(), "SACK-aware flight control must keep pipe full (15 new segs up to nsndBuf=16)");
            assertEquals(16, a.nsndBuf(), "In-flight count must strictly respect cwnd=16");
        } finally {
            for (ByteBuf buf : wireA) {
                buf.release();
            }
            for (ByteBuf buf : wireB) {
                buf.release();
            }
            a.release();
            b.release();
        }
    }

    @Test
    public void factor2_strictRttSamplingCapturesInOrderBatchedAcksAndFastackBeyondRsGroup() {
        List<ByteBuf> wireA = new ArrayList<>();
        List<ByteBuf> wireB = new ArrayList<>();
        AtomicInteger ccRttSamples = new AtomicInteger();
        AtomicInteger ccLastRtt = new AtomicInteger(-1);
        KcpCore a = new KcpCore(0x55AA1234, (pkt, k) -> wireA.add(pkt), ByteBufAllocator.DEFAULT);
        KcpCore b = new KcpCore(0x55AA1234, (pkt, k) -> wireB.add(pkt), ByteBufAllocator.DEFAULT);
        try {
            a.setMtu(1200);
            b.setMtu(1200);
            a.wndSize(128, 128);
            b.wndSize(128, 128);
            a.nodelay(1, 10, 3, 1);
            b.nodelay(1, 10, 3, 1);
            a.setStrictRttSampling(true);
            a.setCongestionControl(new KcpCongestionControl() {
                @Override public String name() { return "rtt-spy"; }
                @Override public boolean init(KcpCore kcp) { kcp.setCwnd(64); return true; }
                @Override public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {}
                @Override public void onPacketAcked(KcpCore kcp, int sn, int sentTs, int payloadBytes, int rttMillis, int xmit) {
                    if (rttMillis >= 0) {
                        ccRttSamples.incrementAndGet();
                        ccLastRtt.set(rttMillis);
                    }
                }
                @Override public void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {}
                @Override public void onTimeout(KcpCore kcp, int priorCwnd) {}
            });

            a.update(1000);
            b.update(1000);
            byte[] payload = new byte[1000];
            for (int i = 0; i < 16; i++) {
                assertEquals(payload.length, a.send(payload, 0, payload.length));
            }
            a.update(1010);
            assertEquals(16, wireA.size());

            // Deliver ALL 16 in-order to B at t=1100 (90ms one-way) -> B flushes 1 batched ACK packet with una=16!
            b.update(1100);
            for (ByteBuf pkt : wireA) {
                assertEquals(0, b.input(pkt));
                pkt.release();
            }
            wireA.clear();
            b.flushAcksNow();
            assertEquals(1, wireB.size(), "16 ACKs must batch into 1 KCP wire packet");

            // Feed batched in-order ACK packet back to A at t=1190 (RTT = 180ms)
            a.update(1190);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                ack.release();
            }
            wireB.clear();

            assertEquals(180, a.srtt(), "strictRttSampling must capture exact 180ms SRTT on in-order batched ACKs (parseAck before parseUna)");
            assertEquals(180, a.minRtt(), "minRtt must capture exact 180ms on in-order batched ACKs");
            assertEquals(16, ccRttSamples.get(), "CC must receive exact RTT for all 16 in-order first-tx ACKs");
            assertEquals(180, ccLastRtt.get());

            // Now send 24 more segments (sn=16..39), drop sn=16, deliver sn=17..39 -> 23 ACKs skipped sn=16 (> maxK=20 RS group)
            for (int i = 0; i < 24; i++) {
                assertEquals(payload.length, a.send(payload, 0, payload.length));
            }
            a.update(1200);
            assertEquals(24, wireA.size());
            wireA.get(0).release(); // drop sn=16
            b.update(1290);
            for (int i = 1; i < wireA.size(); i++) {
                assertEquals(0, b.input(wireA.get(i)));
                wireA.get(i).release();
            }
            wireA.clear();
            b.flushAcksNow();
            assertFalse(wireB.isEmpty());

            a.update(1380);
            for (ByteBuf ack : wireB) {
                assertEquals(0, a.input(ack));
                ack.release();
            }
            wireB.clear();
            assertTrue(a.hasFastRetransmitPending(),
                    "Batched ACKs jumping >=22 segments past lost sn=16 must arm fast retransmit immediately");
            a.flushNow(1380);
            assertEquals(1L, a.txFastRetransmitSegments(), "Lost sn=16 must fast-retransmit immediately on flushNow");
        } finally {
            for (ByteBuf buf : wireA) {
                buf.release();
            }
            for (ByteBuf buf : wireB) {
                buf.release();
            }
            a.release();
            b.release();
        }
    }

    @Test
    public void sendFramedInputOwnedAndFrameDecoderCopyOnWritePreserveExactBytesWithZeroLeaks() {
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        List<ByteBuf> wireA = new ArrayList<>();
        KcpCore a = new KcpCore(55, (pkt, k) -> wireA.add(pkt), alloc);
        KcpCore b = new KcpCore(55, (pkt, k) -> pkt.release(), alloc);
        StreamResumeBuffer rb = new StreamResumeBuffer(alloc, 256 * 1024);
        StreamFrameCodec.Decoder dec = new StreamFrameCodec.Decoder(alloc);
        List<ByteBuf> retainedDelivered = new ArrayList<>();
        List<byte[]> expectedChunks = new ArrayList<>();
        try {
            a.nodelay(1, 10, 2, 1);
            b.nodelay(1, 10, 2, 1);
            a.setStream(true);
            b.setStream(true);
            a.setMtu(124); // mss = 100
            b.setMtu(124);
            a.wndSize(128, 128);
            b.wndSize(128, 128);
            a.update(100);
            b.update(100);

            Random rng = new Random(20261228L);
            byte[] hdr = new byte[3];
            int[] sizes = {37, 350, 200, 13, 412, 100, 55};
            for (int sz : sizes) {
                byte[] data = new byte[sz];
                rng.nextBytes(data);
                expectedChunks.add(data);
                ByteBuf src = Unpooled.wrappedBuffer(data);
                try {
                    StreamResumeBuffer.Chunk chunk = rb.appendOutboundChunk(src);
                    assertNotNull(chunk);
                    hdr[0] = (byte) StreamFrameCodec.TYPE_DATA_CONT;
                    hdr[1] = (byte) (sz >>> 8);
                    hdr[2] = (byte) sz;
                    assertEquals(3 + sz, a.sendFramed(hdr, 3, chunk.payload(), chunk.payload().readerIndex(), sz, true));
                    assertEquals(0, chunk.payload().readerIndex(), "sendFramed must not mutate payload readerIndex");
                } finally {
                    src.release();
                }
            }
            a.flushNow(110);
            assertFalse(wireA.isEmpty());
            for (ByteBuf pkt : wireA) {
                try {
                    assertEquals(0, b.inputOwned(pkt));
                } finally {
                    pkt.release();
                }
            }
            wireA.clear();

            // Retain EVERY delivered slice across subsequent StreamFrameCodec.Decoder.feed() calls
            // (including partial frames & acc growth/compaction > 4096B) to verify copy-on-write safety!
            StreamFrameCodec.FrameListener listener = new StreamFrameCodec.FrameListener() {
                @Override
                public void onData(long offset, ByteBuf payload) {
                    ByteBuf delivered = rb.acceptInbound(offset, payload);
                    if (delivered != null) {
                        retainedDelivered.add(delivered);
                    }
                }
                @Override public void onDeliveryAck(long d, boolean f) {}
                @Override public void onFin(long f) {}
                @Override public void onReset(int r) {}
            };
            ByteBuf seg;
            while ((seg = b.pollRecvBuf()) != null) {
                try {
                    // Split into odd 7-byte pieces to heavily exercise acc growth + compaction while slices are held!
                    while (seg.isReadable()) {
                        int step = Math.min(7, seg.readableBytes());
                        ByteBuf piece = seg.readSlice(step);
                        dec.feed(piece, listener);
                    }
                } finally {
                    seg.release();
                }
            }
            // Now verify ALL retained slices STILL match original bytes bit-for-bit!
            assertEquals(expectedChunks.size(), retainedDelivered.size());
            for (int i = 0; i < expectedChunks.size(); i++) {
                ByteBuf got = retainedDelivered.get(i);
                byte[] actual = new byte[got.readableBytes()];
                got.getBytes(got.readerIndex(), actual);
                assertArrayEquals(expectedChunks.get(i), actual, "Retained slice corrupted at chunk " + i);
            }
        } finally {
            retainedDelivered.forEach(ByteBuf::release);
            wireA.forEach(ByteBuf::release);
            dec.close();
            rb.close();
            a.release();
            b.release();
        }
    }
}
