package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.internal.vendor.rs.InputOutputByteTableCodingLoop;
import org.rx.net.transport.core.internal.vendor.rs.OutputInputByteTableCodingLoop;
import org.rx.net.transport.core.internal.vendor.rs.ReedSolomon;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class ReedSolomonAndFecEngineTest {

    @Test
    public void reedSolomonCorrectnessDecodeDataOnlyAndBoundedCache() {
        Random rng = new Random(12345L);
        int[][] configs = {{20, 10}, {10, 5}, {2, 4}, {2, 2}, {1, 1}, {1, 2}};
        for (int[] cfg : configs) {
            int k = cfg[0], m = cfg[1], total = k + m, shardLen = 317;
            byte[][] orig = new byte[total][shardLen];
            for (int i = 0; i < k; i++) {
                rng.nextBytes(orig[i]);
            }
            byte[][] copyIo = deepCopy(orig);
            byte[][] copyOi = deepCopy(orig);

            ReedSolomon rsIo = new ReedSolomon(k, m, InputOutputByteTableCodingLoop.INSTANCE);
            ReedSolomon rsOi = new ReedSolomon(k, m, OutputInputByteTableCodingLoop.INSTANCE);
            rsIo.encodeParity(copyIo, 0, shardLen);
            rsOi.encodeParity(copyOi, 0, shardLen);
            assertTrue(rsIo.isParityCorrect(copyIo, 0, shardLen));
            for (int i = 0; i < total; i++) {
                assertArrayEquals(copyIo[i], copyOi[i], "coding loops must produce identical parity");
            }

            // Erase up to min(k, m) data shards and recover via decodeMissingDataOnly
            int toDrop = Math.min(k, m);
            boolean[] present = new boolean[total];
            Arrays.fill(present, true);
            byte[][] rx = deepCopy(copyIo);
            for (int i = 0; i < toDrop; i++) {
                present[i] = false;
                Arrays.fill(rx[i], (byte) 0);
            }
            // Drop any remaining parity shards to prove decodeMissingDataOnly never needs them
            for (int i = k + toDrop; i < total; i++) {
                present[i] = false;
                rx[i] = null;
            }
            int recovered = rsIo.decodeMissingDataOnly(rx, present, 0, shardLen);
            assertEquals(toDrop, recovered);
            for (int i = 0; i < k; i++) {
                assertArrayEquals(orig[i], rx[i], "data shard " + i + " mismatch for RS " + k + ":" + m);
            }

            // Fast exit when all data shards are present
            Arrays.fill(present, 0, k, true);
            assertEquals(0, rsIo.decodeMissingDataOnly(rx, present, 0, shardLen));
        }

        // Bounded LRU cache never exceeds 64 entries
        for (int k = 1; k <= 20; k++) {
            for (int m = 1; m <= 5; m++) {
                assertNotNull(ReedSolomon.cached(k, m));
            }
        }
        assertTrue(ReedSolomon.cacheSize() <= 64, "RS codec cache must remain bounded at <= 64");
    }

    private static byte[][] deepCopy(byte[][] src) {
        byte[][] out = new byte[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = Arrays.copyOf(src[i], src[i].length);
        }
        return out;
    }

    @Test
    public void rsFecSystematicImmediateDeliverySmallGroupCapAndMaliciousHeaderRejection() {
        AtomicLong now = new AtomicLong(1000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 * 1024 * 1024);

        // 1. Weak 20:10 single-packet timeout must emit ONLY 1 parity (never 10!)
        ReedSolomonFecEngine weakEnc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak20x10(), now::get, budget);
        ReedSolomonFecEngine weakDec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak20x10(), now::get, budget);
        List<ByteBuf> wire = new ArrayList<>();
        List<byte[]> delivered = new ArrayList<>();
        try {
            byte[] single = "hello-single-weak-packet".getBytes(StandardCharsets.UTF_8);
            ByteBuf b = Unpooled.wrappedBuffer(single);
            try {
                weakEnc.encode(b, false, wire::add);
            } finally {
                b.release();
            }
            assertEquals(1, wire.size(), "systematic data packet must leave immediately");
            // Advance 8ms -> timeout flush emits exactly 1 parity
            now.addAndGet(8);
            weakEnc.tick(now.get(), wire::add);
            assertEquals(2, wire.size(), "weak 20:10 partial group k=1 must emit 1 parity, not 10");

            // Drop data packet (index 0), deliver ONLY parity packet (index 1) -> recovers exact original!
            wire.get(0).release();
            weakDec.decode(wire.get(1), out -> {
                try {
                    byte[] arr = new byte[out.readableBytes()];
                    out.readBytes(arr);
                    delivered.add(arr);
                } finally {
                    out.release();
                }
            }, ByteBuf::release);
            wire.get(1).release();
            wire.clear();

            assertEquals(1, delivered.size());
            assertArrayEquals(single, delivered.get(0));
            assertEquals(1L, weakDec.stats().recoveredPackets);

            // 2. Variable-length full 10:5 group with 5 dropped original packets
            ReedSolomonFecEngine weak10Enc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak10x5(), now::get, budget);
            ReedSolomonFecEngine weak10Dec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak10x5(), now::get, budget);
            try {
                Random rng = new Random(55L);
                List<byte[]> originals = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    byte[] pkt = new byte[120 + i * 25];
                    rng.nextBytes(pkt);
                    originals.add(pkt);
                    ByteBuf buf = Unpooled.wrappedBuffer(pkt);
                    try {
                        weak10Enc.encode(buf, false, wire::add);
                    } finally {
                        buf.release();
                    }
                }
                assertEquals(15, wire.size(), "10 data + 5 parity");

                // Deliver odd data packets (5) + all 5 parity packets (dropping 5 data packets!)
                List<byte[]> rxList = new ArrayList<>();
                for (int i = 0; i < 15; i++) {
                    ByteBuf p = wire.get(i);
                    try {
                        if (i < 10 && (i % 2 == 0)) {
                            continue; // drop 5 even data packets!
                        }
                        weak10Dec.decode(p, out -> {
                            try {
                                byte[] arr = new byte[out.readableBytes()];
                                out.readBytes(arr);
                                rxList.add(arr);
                            } finally {
                                out.release();
                            }
                        }, ByteBuf::release);
                    } finally {
                        p.release();
                    }
                }
                wire.clear();
                assertEquals(10, rxList.size(), "all 10 original packets must be delivered (5 direct + 5 recovered)");
                assertEquals(5L, weak10Dec.stats().recoveredPackets);
                for (byte[] orig : originals) {
                    boolean found = false;
                    for (byte[] got : rxList) {
                        if (Arrays.equals(orig, got)) {
                            found = true;
                            break;
                        }
                    }
                    assertTrue(found, "missing recovered variable-length packet");
                }
            } finally {
                weak10Enc.close();
                weak10Dec.close();
            }

            // 3. Malicious FEC headers MUST be rejected BEFORE any memory allocation!
            weakDec.resetEpoch();
            byte[][] badHeaders = {
                    // bad version (2)
                    {0x20, 0, 0, 0, 1, 0, 0, 0, 0, 4, 1, 2, 3, 4},
                    // k=0 on parity
                    {0x11, 0, 0, 0, 2, 0, 2, 0, 0, 4, 1, 2, 3, 4},
                    // k=65 (>64) on parity
                    {0x11, 0, 0, 0, 3, 65, 2, 65, 0, 4, 1, 2, 3, 4},
                    // shardIdx out of bounds on parity
                    {0x11, 0, 0, 0, 4, 2, 2, 4, 0, 4, 1, 2, 3, 4},
                    // truncated body (declared len=100, actual=4)
                    {0x10, 0, 0, 0, 5, 0, 0, 0, 0, 100, 1, 2, 3, 4},
                    // data shard with non-zero k/m
                    {0x10, 0, 0, 0, 6, 2, 1, 0, 0, 4, 1, 2, 3, 4}
            };
            for (byte[] bad : badHeaders) {
                ByteBuf buf = Unpooled.wrappedBuffer(bad);
                try {
                    assertFalse(weakDec.decoder().decode(buf, ByteBuf::release, ByteBuf::release));
                } finally {
                    buf.release();
                }
            }
            assertEquals(0, weakDec.decoder().activeGroupCount(), "malicious headers must allocate ZERO decode groups");
            assertEquals(0L, weakDec.decoder().bufferedBytes());
        } finally {
            for (ByteBuf buf : wire) buf.release();
            weakEnc.close();
            weakDec.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void gameFec2x4AndGameReplicationSpacedCopiesSurviveBurstLoss() {
        AtomicLong now = new AtomicLong(5000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 * 1024 * 1024);

        // game-fec RS 2:4 / 1ms: drops BOTH data packets + 2 of 4 parities -> still recovers BOTH!
        ReedSolomonFecEngine gameEnc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.gameFec2x4(), now::get, budget);
        ReedSolomonFecEngine gameDec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.gameFec2x4(), now::get, budget);
        List<ByteBuf> wire = new ArrayList<>();
        List<byte[]> recovered = new ArrayList<>();
        try {
            byte[] p0 = "game-pkt-0".getBytes(StandardCharsets.UTF_8);
            byte[] p1 = "game-pkt-1-longer".getBytes(StandardCharsets.UTF_8);
            ByteBuf b0 = Unpooled.wrappedBuffer(p0);
            ByteBuf b1 = Unpooled.wrappedBuffer(p1);
            try {
                gameEnc.encode(b0, false, wire::add);
                assertEquals(1, wire.size(), "first game packet leaves immediately without waiting for second");
                gameEnc.encode(b1, false, wire::add);
            } finally {
                b0.release();
                b1.release();
            }
            assertEquals(6, wire.size(), "2 data + 4 parity");
            // Drop both data packets (0, 1) and 2 parities (2, 3), deliver only parities (4, 5)!
            for (int i = 0; i < 6; i++) {
                ByteBuf w = wire.get(i);
                try {
                    if (i >= 4) {
                        gameDec.decode(w, out -> {
                            try {
                                byte[] arr = new byte[out.readableBytes()];
                                out.readBytes(arr);
                                recovered.add(arr);
                            } finally {
                                out.release();
                            }
                        }, ByteBuf::release);
                    }
                } finally {
                    w.release();
                }
            }
            wire.clear();
            assertEquals(2, recovered.size());
            assertArrayEquals(p0, recovered.get(0));
            assertArrayEquals(p1, recovered.get(1));
        } finally {
            for (ByteBuf w : wire) w.release();
            gameEnc.close();
            gameDec.close();
        }

        // game-replication with 2ms inter-copy spacing survives a 1ms micro-burst that drops copy 0
        ReplicationFecEngine repEnc = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, now::get, 38, 2, null);
        ReplicationFecEngine repDec = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, now::get, 38, 2, null);
        List<ByteBuf> repWire = new ArrayList<>();
        List<byte[]> repOut = new ArrayList<>();
        try {
            repEnc.setInitialCopiesForTest(2);
            byte[] g = "player-move-frame".getBytes(StandardCharsets.UTF_8);
            ByteBuf gb = Unpooled.wrappedBuffer(g);
            try {
                repEnc.encode(gb, false, repWire::add);
            } finally {
                gb.release();
            }
            assertEquals(1, repWire.size(), "copy 0 sent immediately; copy 1 spaced 2ms later");
            // Drop copy 0 (simulating burst at t=5000)
            repWire.remove(0).release();

            // Advance 2ms -> copy 1 fires after burst ends
            now.addAndGet(2);
            repEnc.tick(now.get(), repWire::add);
            assertEquals(1, repWire.size());

            ByteBuf copy1 = repWire.remove(0);
            try {
                repDec.decode(copy1, out -> {
                    try {
                        byte[] arr = new byte[out.readableBytes()];
                        out.readBytes(arr);
                        repOut.add(arr);
                    } finally {
                        out.release();
                    }
                }, ByteBuf::release);
            } finally {
                copy1.release();
            }
            assertEquals(1, repOut.size());
            assertArrayEquals(g, repOut.get(0));
            assertEquals(1L, repDec.stats().replicationHits);
        } finally {
            for (ByteBuf w : repWire) w.release();
            repEnc.close();
            repDec.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void weakGameFecAndGameReplicationRunStreamAndNativeUdpConcurrentlyOver20PercentLoss() throws Exception {
        runProfileConcurrently(2, "weak", KcpProfileParams.weak().withUsePacingCc(false), true, RsFecProfile.weak20x10());
        runProfileConcurrently(3, "game-fec", KcpProfileParams.game().withUsePacingCc(false), true, RsFecProfile.gameFec2x4());
        runProfileConcurrently(4, "game-replication", KcpProfileParams.game().withUsePacingCc(false), false, null);
    }

    private void runProfileConcurrently(int profileId, String tag, KcpProfileParams kcpParams,
                                        boolean useRs, RsFecProfile rsProfile) throws Exception {
        byte[] secret = "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[20];
        byte[] sNonce = new byte[16];
        new Random(profileId * 10L).nextBytes(cNonce);
        new Random(profileId * 20L).nextBytes(sNonce);

        byte[] streamData = new byte[256 * 1024];
        new Random(profileId * 30L).nextBytes(streamData);
        MessageDigest expectedSha = MessageDigest.getInstance("SHA-256");
        expectedSha.update(streamData);
        MessageDigest actualSha = MessageDigest.getInstance("SHA-256");

        AtomicLong rxStreamBytes = new AtomicLong();
        AtomicBoolean sawFin = new AtomicBoolean();
        Set<Integer> rxDatagramIds = new HashSet<>();
        AtomicLong now = new AtomicLong(10_000L);
        Random netRng = new Random(profileId * 99L);
        Queue<ByteBuf> c2s = new ArrayDeque<>();
        Queue<ByteBuf> s2c = new ArrayDeque<>();
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);

        FecEngine cStreamFec = useRs
                ? new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, cloneProfile(rsProfile), now::get, budget)
                : createReplication(now);
        FecEngine cDgFec = useRs
                ? new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, cloneProfile(rsProfile), now::get, budget)
                : createReplication(now);
        FecEngine sStreamFec = useRs
                ? new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, cloneProfile(rsProfile), now::get, budget)
                : createReplication(now);
        FecEngine sDgFec = useRs
                ? new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, cloneProfile(rsProfile), now::get, budget)
                : createReplication(now);

        UdpPath cUdp = new UdpPath() {
            @Override
            public UdpCarrierMode carrierMode() {
                return UdpCarrierMode.DIRECT;
            }

            @Override
            public int wireMtu() {
                return 1280;
            }

            @Override
            public boolean sendUdp(ByteBuf packet) {
                c2s.add(packet);
                return true;
            }
        };
        UdpPath sUdp = new UdpPath() {
            @Override
            public UdpCarrierMode carrierMode() {
                return UdpCarrierMode.DIRECT;
            }

            @Override
            public int wireMtu() {
                return 1280;
            }

            @Override
            public boolean sendUdp(ByteBuf packet) {
                s2c.add(packet);
                return true;
            }
        };

        TransportPathManager client = new TransportPathManager(
                false, profileId, tag, UdpCarrierMode.DIRECT, 9000L + profileId, 500 + profileId,
                kcpParams,
                UdpFirstProtocol.PacketAuth.derive(secret, 9000L + profileId, profileId, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce),
                cStreamFec, cDgFec, cUdp, null, new PathHealthMonitor(20_000L, 1500L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        data.release();
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(2));

        TransportPathManager server = new TransportPathManager(
                true, profileId, tag, UdpCarrierMode.DIRECT, 9000L + profileId, 500 + profileId,
                kcpParams,
                UdpFirstProtocol.PacketAuth.derive(secret, 9000L + profileId, profileId, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce),
                sStreamFec, sDgFec, sUdp, null, new PathHealthMonitor(20_000L, 1500L, new Random(3)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        try {
                            byte[] b = new byte[data.readableBytes()];
                            data.readBytes(b);
                            actualSha.update(b);
                            rxStreamBytes.addAndGet(b.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onStreamRemoteFin() {
                        sawFin.set(true);
                    }

                    @Override
                    public void onNativeDatagram(ByteBuf datagram) {
                        try {
                            if (datagram.readableBytes() >= 4) {
                                rxDatagramIds.add(datagram.getInt(datagram.readerIndex()));
                            }
                        } finally {
                            datagram.release();
                        }
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(4));

        InetSocketAddress peer = InetSocketAddress.createUnresolved("127.0.0.1", 21000);
        try {
            int sent = 0;
            boolean finSent = false;
            int dgSent = 0;
            for (int step = 0; step < 6000; step++) {
                long t = now.addAndGet(5L);
                if (sent < streamData.length && client.isWritable()) {
                    int n = Math.min(8192, streamData.length - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(streamData, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                } else if (sent == streamData.length && !finSent) {
                    client.shutdownStreamOutput();
                    finSent = true;
                }

                // Send 100 native UDP datagrams concurrently alongside heavy stream download
                if (dgSent < 100 && step % 3 == 0) {
                    ByteBuf dg = Unpooled.buffer(64);
                    try {
                        dg.writeInt(dgSent++);
                        dg.writeZero(60);
                        client.sendNativeDatagram(dg);
                    } finally {
                        dg.release();
                    }
                }

                client.tick(t);
                while (!c2s.isEmpty()) {
                    ByteBuf p = c2s.poll();
                    try {
                        if (netRng.nextDouble() >= 0.20) {
                            server.onUdpPacket(p, peer);
                        }
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!s2c.isEmpty()) {
                    ByteBuf p = s2c.poll();
                    try {
                        if (netRng.nextDouble() >= 0.20) {
                            client.onUdpPacket(p, peer);
                        }
                    } finally {
                        p.release();
                    }
                }

                if (sawFin.get() && client.resumeBuffer().isLocalFinConfirmed() && dgSent >= 100) {
                    break;
                }
            }

            assertEquals(streamData.length, rxStreamBytes.get(), tag + " stream byte count");
            assertTrue(sawFin.get(), tag + " FIN");
            assertArrayEquals(expectedSha.digest(), actualSha.digest(), tag + " SHA-256");
            assertEquals(PathState.UDP_ACTIVE, client.state());
            assertEquals(0L, client.tcpBusinessBytes());
            assertEquals(0L, client.overlapSendViolations());
            assertTrue(rxDatagramIds.size() >= 90,
                    tag + " native UDP recovery over 20% loss should deliver >=90/100, got " + rxDatagramIds.size());
        } finally {
            while (!c2s.isEmpty()) c2s.poll().release();
            while (!s2c.isEmpty()) s2c.poll().release();
            client.close();
            server.close();
        }
        assertEquals(0L, budget.usedBytes(), tag + " must leak 0 budget bytes");
    }

    private static RsFecProfile cloneProfile(RsFecProfile p) {
        return new RsFecProfile(p.name(), p.maxK(), p.maxM(), p.timeoutMillis(),
                p.groupTtlMillis(), p.maxDecodeGroups(), p.paddingGuard(),
                p.parityForActualK(1), p.isAdaptiveThrottling());
    }

    private static ReplicationFecEngine createReplication(AtomicLong now) {
        ReplicationFecEngine rep = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, now::get, 38, 1, null);
        rep.setInitialCopiesForTest(2);
        return rep;
    }
}
