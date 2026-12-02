package org.rx.net.rss.tcp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the P2 UDP-first KCP + FEC + mutually exclusive path state machine in {@link AdaptiveTcpStream}.
 */
class AdaptiveTcpStreamTest {

    private static final byte[] TEST_KEY = new byte[32];
    static {
        for (int i = 0; i < TEST_KEY.length; i++) {
            TEST_KEY[i] = (byte) (0x31 + i);
        }
    }

    private static final class InFlightPacket {
        final ByteBuf buf;
        final long deliverAtMillis;

        InFlightPacket(ByteBuf buf, long deliverAtMillis) {
            this.buf = buf;
            this.deliverAtMillis = deliverAtMillis;
        }
    }

    private static final class Endpoint implements AutoCloseable {
        final AdaptiveTcpStream stream;
        final Deque<ByteBuf> tcpOut = new ArrayDeque<>();
        final Deque<ByteBuf> udpOut = new ArrayDeque<>();
        final ByteArrayOutputStream received = new ByteArrayOutputStream();

        Endpoint(AtomicLong clockNanos, int profile, boolean serverRole, boolean deferredTcp, long deadTimeoutMs) {
            PathHealthMonitor health = new PathHealthMonitor(deadTimeoutMs, 1_500L, new Random(serverRole ? 7L : 11L));
            this.stream = new AdaptiveTcpStream(
                    UnpooledByteBufAllocator.DEFAULT,
                    tcpOut::addLast,
                    frame -> {
                        assertTrue(frame.readableBytes() <= AdaptiveTcpStream.MAX_UDP_FRAME,
                                "UDP frame exceeded MAX_UDP_FRAME: " + frame.readableBytes());
                        udpOut.addLast(frame);
                    },
                    bytes -> {
                        try {
                            byte[] copy = new byte[bytes.readableBytes()];
                            bytes.readBytes(copy);
                            received.write(copy, 0, copy.length);
                        } finally {
                            bytes.release();
                        }
                    },
                    clockNanos::get,
                    profile,
                    AdaptiveTcpStream.MAX_UDP_FRAME,
                    serverRole,
                    123456789L + profile,
                    TEST_KEY,
                    UdpCarrierMode.DIRECT,
                    deferredTcp,
                    health,
                    null,
                    null
            );
        }

        @Override
        public void close() {
            stream.close();
            while (!tcpOut.isEmpty()) tcpOut.pollFirst().release();
            while (!udpOut.isEmpty()) udpOut.pollFirst().release();
        }
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] randomPayload(int size, long seed) {
        byte[] out = new byte[size];
        new Random(seed).nextBytes(out);
        return out;
    }

    private static void drainTcp(Endpoint from, Endpoint to) {
        ByteBuf f;
        while ((f = from.tcpOut.pollFirst()) != null) {
            try {
                to.stream.tcp(f);
            } finally {
                f.release();
            }
        }
    }

    private static void pumpUdpWithLossAndDelay(Endpoint from, Deque<InFlightPacket> wire, Endpoint to,
                                                long nowMillis, int oneWayDelayMs, double lossRate,
                                                boolean blackhole, Random rng) {
        ByteBuf f;
        while ((f = from.udpOut.pollFirst()) != null) {
            if (blackhole || (lossRate > 0.0 && rng.nextDouble() < lossRate)) {
                f.release();
                continue;
            }
            int jitter = oneWayDelayMs > 0 ? rng.nextInt(Math.max(1, oneWayDelayMs / 4)) : 0;
            wire.addLast(new InFlightPacket(f, nowMillis + oneWayDelayMs + jitter));
        }
        int size = wire.size();
        for (int i = 0; i < size; i++) {
            InFlightPacket pkt = wire.pollFirst();
            if (pkt.deliverAtMillis <= nowMillis) {
                try {
                    if (!blackhole) {
                        to.stream.udp(pkt.buf);
                    }
                } finally {
                    pkt.buf.release();
                }
            } else {
                wire.addLast(pkt);
            }
        }
    }

    @Test
    void allFourEnhancedProfilesTransferLosslesslyOnUdpWithZeroTcpBytes() throws Exception {
        int[] profiles = {
                AdaptiveTcpStream.DAILY,
                AdaptiveTcpStream.WEAK,
                AdaptiveTcpStream.GAME_FEC,
                AdaptiveTcpStream.GAME_REPLICATION
        };
        for (int profile : profiles) {
            AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
            Random rng = new Random(100L + profile);
            byte[] payload = randomPayload(128 * 1024, 200L + profile);
            Deque<InFlightPacket> c2sWire = new ArrayDeque<>();
            Deque<InFlightPacket> s2cWire = new ArrayDeque<>();
            try (Endpoint client = new Endpoint(clockNanos, profile, false, false, 20_000L);
                 Endpoint server = new Endpoint(clockNanos, profile, true, false, 20_000L)) {
                assertTrue(client.stream.usingUdp());
                assertTrue(server.stream.usingUdp());

                ByteBuf src = Unpooled.wrappedBuffer(payload);
                try {
                    for (int step = 0; step < 2500 && server.received.size() < payload.length; step++) {
                        if (src.isReadable()) {
                            client.stream.write(src);
                            client.stream.flush();
                        }
                        long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                        pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 15, 0.12, false, rng);
                        pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 15, 0.12, false, rng);
                        client.stream.tick();
                        server.stream.tick();
                        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5));
                    }
                } finally {
                    src.release();
                    while (!c2sWire.isEmpty()) c2sWire.pollFirst().buf.release();
                    while (!s2cWire.isEmpty()) s2cWire.pollFirst().buf.release();
                }

                assertEquals(payload.length, server.received.size(), "profile=" + profile);
                assertArrayEquals(sha256(payload), sha256(server.received.toByteArray()), "profile=" + profile);
                assertEquals(0L, client.stream.pathManager().tcpBusinessBytes(), "zero TCP business bytes for profile=" + profile);
                assertEquals(0L, server.stream.pathManager().tcpBusinessBytes(), "zero TCP business bytes for profile=" + profile);
                assertEquals(0L, client.stream.pathManager().fallbackCount(), "zero fallback for profile=" + profile);
                assertEquals(0L, client.stream.pathManager().overlapSendViolations());
                assertTrue(client.stream.usingUdp());
            }
        }
        assertEquals(0L, RecoveryMemoryBudget.GLOBAL.usedBytes(), "Global recovery budget must drain to 0 after close");
    }

    @Test
    void bulkTransferExceedingOld512KiBLimitStaysOnUdpViaBackpressureNeverFallsBackToTcp() throws Exception {
        // Replaces legacy AdaptiveTcpStreamTest:764 bulk-fallback assertion per plan §1.
        AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
        Random rng = new Random(777L);
        byte[] payload = randomPayload(1536 * 1024, 888L); // 1.5 MiB > old 512 KiB bulk-fallback threshold
        Deque<InFlightPacket> c2sWire = new ArrayDeque<>();
        Deque<InFlightPacket> s2cWire = new ArrayDeque<>();

        try (Endpoint client = new Endpoint(clockNanos, AdaptiveTcpStream.WEAK, false, false, 20_000L);
             Endpoint server = new Endpoint(clockNanos, AdaptiveTcpStream.WEAK, true, false, 20_000L)) {
            boolean sawBackpressure = false;
            ByteBuf src = Unpooled.wrappedBuffer(payload);
            try {
                for (int step = 0; step < 5000 && server.received.size() < payload.length; step++) {
                    if (src.isReadable()) {
                        int before = src.readableBytes();
                        int accepted = client.stream.write(src);
                        if (accepted < before) {
                            sawBackpressure = true;
                        }
                        client.stream.flush();
                    }
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 10, 0.08, false, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 10, 0.08, false, rng);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5));
                }
            } finally {
                src.release();
                while (!c2sWire.isEmpty()) c2sWire.pollFirst().buf.release();
                while (!s2cWire.isEmpty()) s2cWire.pollFirst().buf.release();
            }

            assertTrue(sawBackpressure, "Expected KCP/ResumeBuffer backpressure instead of TCP overflow");
            assertEquals(payload.length, server.received.size());
            assertArrayEquals(sha256(payload), sha256(server.received.toByteArray()));
            assertEquals(0L, client.stream.pathManager().tcpBusinessBytes());
            assertEquals(0L, client.stream.pathManager().tcpControlBytes());
            assertEquals(0L, client.stream.pathManager().fallbackCount());
            assertTrue(client.stream.usingUdp());
            assertTrue(client.tcpOut.isEmpty(), "Bulk transfer must never write a single frame to TCP while UDP is alive");
        }
    }

    @Test
    void highLossAndHighRttExceedingDeadTimeoutNeverTriggersTcpFallback() throws Exception {
        AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
        Random rng = new Random(999L);
        byte[] payload = randomPayload(96 * 1024, 333L);
        Deque<InFlightPacket> c2sWire = new ArrayDeque<>();
        Deque<InFlightPacket> s2cWire = new ArrayDeque<>();

        try (Endpoint client = new Endpoint(clockNanos, AdaptiveTcpStream.WEAK, false, false, 10_000L);
             Endpoint server = new Endpoint(clockNanos, AdaptiveTcpStream.WEAK, true, false, 10_000L)) {
            ByteBuf src = Unpooled.wrappedBuffer(payload);
            try {
                // Run > 15 simulated seconds (> 10s deadTimeout) under 20% loss + 120ms one-way RTT
                for (int step = 0; step < 1600; step++) {
                    if (src.isReadable() && step % 3 == 0) {
                        ByteBuf chunk = src.readSlice(Math.min(1024, src.readableBytes()));
                        int accepted = client.stream.write(chunk);
                        if (chunk.isReadable()) {
                            src.readerIndex(src.readerIndex() - chunk.readableBytes());
                        }
                        if (accepted > 0) {
                            client.stream.flush();
                        }
                    }
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 120, 0.20, false, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 120, 0.20, false, rng);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
                    if (server.received.size() == payload.length && step >= 1200) {
                        break;
                    }
                }
            } finally {
                src.release();
                while (!c2sWire.isEmpty()) c2sWire.pollFirst().buf.release();
                while (!s2cWire.isEmpty()) s2cWire.pollFirst().buf.release();
            }

            assertEquals(payload.length, server.received.size());
            assertArrayEquals(sha256(payload), sha256(server.received.toByteArray()));
            assertEquals(0L, client.stream.pathManager().fallbackCount(), "High loss/RTT with live UDP must never fall back to TCP");
            assertEquals(0L, client.stream.pathManager().tcpBusinessBytes());
            assertTrue(client.stream.usingUdp());
        }
    }

    @Test
    void sustainedUdpBlackholeSwitchesToTcpAndTwoProbesRecoverToUdpLosslessly() throws Exception {
        AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        Random rng = new Random(555L);
        byte[] part1 = randomPayload(32 * 1024, 1L);
        byte[] part2 = randomPayload(32 * 1024, 2L);
        byte[] part3 = randomPayload(32 * 1024, 3L);
        ByteArrayOutputStream expectedAll = new ByteArrayOutputStream();
        expectedAll.write(part1);
        expectedAll.write(part2);
        expectedAll.write(part3);

        Deque<InFlightPacket> c2sWire = new ArrayDeque<>();
        Deque<InFlightPacket> s2cWire = new ArrayDeque<>();

        try (Endpoint client = new Endpoint(clockNanos, AdaptiveTcpStream.DAILY, false, false, 10_000L);
             Endpoint server = new Endpoint(clockNanos, AdaptiveTcpStream.DAILY, true, false, 10_000L)) {
            // Phase 1: Healthy UDP delivery (zero TCP bytes)
            ByteBuf b1 = Unpooled.wrappedBuffer(part1);
            try {
                for (int i = 0; i < 400 && server.received.size() < part1.length; i++) {
                    if (b1.isReadable()) {
                        client.stream.write(b1);
                        client.stream.flush();
                    }
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, false, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, false, rng);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
                }
            } finally {
                b1.release();
            }
            assertEquals(part1.length, server.received.size());
            assertEquals(0L, client.stream.pathManager().tcpBusinessBytes());
            assertEquals(PathState.UDP_ACTIVE, client.stream.pathState());

            // Phase 2: Complete UDP blackhole -> write part2 -> must NOT fall back before 10s, then switch to TCP_ACTIVE
            ByteBuf b2 = Unpooled.wrappedBuffer(part2);
            try {
                client.stream.write(b2);
                client.stream.flush();
                // Advance 9s (below 10s udpDeadTimeoutMillis) -> still on UDP (UDP_SUSPECT), zero TCP business bytes
                for (int i = 0; i < 90; i++) {
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, true, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, true, rng);
                    drainTcp(client, server);
                    drainTcp(server, client);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
                }
                assertTrue(client.stream.usingUdp(), "Must not fall back before udpDeadTimeoutMillis");
                assertEquals(0L, client.stream.pathManager().tcpBusinessBytes());

                // Advance past 10s dead timeout -> epoch switches to TCP_ACTIVE and replays part2 losslessly!
                for (int i = 0; i < 60 && server.received.size() < part1.length + part2.length; i++) {
                    if (b2.isReadable()) {
                        client.stream.write(b2);
                    }
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, true, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, true, rng);
                    drainTcp(client, server);
                    drainTcp(server, client);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
                }
            } finally {
                b2.release();
            }
            assertEquals(PathState.TCP_ACTIVE, client.stream.pathState());
            assertEquals(PathState.TCP_ACTIVE, server.stream.pathState());
            assertEquals(part1.length + part2.length, server.received.size());
            assertEquals(1L, client.stream.pathManager().fallbackCount());

            // Phase 3: Restore UDP -> 2 consecutive independent authenticated probes recover back to UDP_ACTIVE
            long tcpBytesBeforeRecovery = client.stream.pathManager().tcpBusinessBytes();
            for (int i = 0; i < 120 && (client.stream.pathState() != PathState.UDP_ACTIVE
                    || server.stream.pathState() != PathState.UDP_ACTIVE); i++) {
                long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, false, rng);
                pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, false, rng);
                drainTcp(client, server);
                drainTcp(server, client);
                client.stream.tick();
                server.stream.tick();
                clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
            }
            assertEquals(PathState.UDP_ACTIVE, client.stream.pathState());
            assertEquals(PathState.UDP_ACTIVE, server.stream.pathState());
            assertEquals(1L, client.stream.pathManager().recoveryCount());
            assertEquals(3, client.stream.pathManager().activeEpoch());

            // Phase 4: Write part3 over recovered UDP -> zero additional TCP business bytes!
            ByteBuf b3 = Unpooled.wrappedBuffer(part3);
            try {
                for (int i = 0; i < 400 && server.received.size() < expectedAll.size(); i++) {
                    if (b3.isReadable()) {
                        client.stream.write(b3);
                        client.stream.flush();
                    }
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, false, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, false, rng);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
                }
            } finally {
                b3.release();
                while (!c2sWire.isEmpty()) c2sWire.pollFirst().buf.release();
                while (!s2cWire.isEmpty()) s2cWire.pollFirst().buf.release();
            }

            assertArrayEquals(sha256(expectedAll.toByteArray()), sha256(server.received.toByteArray()));
            assertEquals(tcpBytesBeforeRecovery, client.stream.pathManager().tcpBusinessBytes(),
                    "Zero TCP business bytes after recovering to UDP_ACTIVE");
            assertEquals(0L, client.stream.pathManager().overlapSendViolations());
        }
    }

    @Test
    void deferredTcpPromotesToUdpAfterVerifiedPathAttachAndGracefulShutdownDrainsOnUdp() throws Exception {
        AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(50));
        Random rng = new Random(42L);
        byte[] tcpPart = randomPayload(16 * 1024, 10L);
        byte[] udpPart = randomPayload(24 * 1024, 20L);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(tcpPart);
        expected.write(udpPart);

        Deque<InFlightPacket> c2sWire = new ArrayDeque<>();
        Deque<InFlightPacket> s2cWire = new ArrayDeque<>();

        try (Endpoint client = new Endpoint(clockNanos, AdaptiveTcpStream.DAILY, false, true, 15_000L);
             Endpoint server = new Endpoint(clockNanos, AdaptiveTcpStream.DAILY, true, true, 15_000L)) {
            assertEquals(PathState.TCP_ACTIVE, client.stream.pathState());
            assertEquals(PathState.TCP_ACTIVE, server.stream.pathState());

            // 1) Exchange bytes over deferred TCP before UDP attaches
            ByteBuf b1 = Unpooled.wrappedBuffer(tcpPart);
            try {
                client.stream.write(b1);
                drainTcp(client, server);
                drainTcp(server, client);
            } finally {
                b1.release();
            }
            assertEquals(tcpPart.length, server.received.size());

            // 2) Attach verified UDP path -> 2 challenges promote cleanly to UDP_ACTIVE
            client.stream.onUdpPathAttached();
            server.stream.onUdpPathAttached();
            for (int i = 0; i < 40 && (!client.stream.usingUdp() || !server.stream.usingUdp()); i++) {
                long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                client.stream.tick();
                server.stream.tick();
                pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, false, rng);
                pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, false, rng);
                clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
            }
            assertTrue(client.stream.usingUdp());
            assertTrue(server.stream.usingUdp());

            // 3) Write udpPart + graceful shutdownOutput() -> drains purely over UDP (zero additional TCP bytes)
            long tcpBytesBeforeUdp = client.stream.pathManager().tcpBusinessBytes();
            ByteBuf b2 = Unpooled.wrappedBuffer(udpPart);
            try {
                client.stream.write(b2);
                client.stream.shutdownOutput();
                for (int i = 0; i < 300 && !client.stream.isOutputDrained(); i++) {
                    long nowMs = TimeUnit.NANOSECONDS.toMillis(clockNanos.get());
                    pumpUdpWithLossAndDelay(client, c2sWire, server, nowMs, 5, 0.0, false, rng);
                    pumpUdpWithLossAndDelay(server, s2cWire, client, nowMs, 5, 0.0, false, rng);
                    client.stream.tick();
                    server.stream.tick();
                    clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
                }
            } finally {
                b2.release();
                while (!c2sWire.isEmpty()) c2sWire.pollFirst().buf.release();
                while (!s2cWire.isEmpty()) s2cWire.pollFirst().buf.release();
            }

            assertTrue(client.stream.isOutputDrained());
            assertArrayEquals(sha256(expected.toByteArray()), sha256(server.received.toByteArray()));
            assertEquals(tcpBytesBeforeUdp, client.stream.pathManager().tcpBusinessBytes());
        }
    }
}
