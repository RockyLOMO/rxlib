package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.fec.XorFecEngine;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class TransportPathManagerTest {

    private static final byte[] TEST_SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @Test
    public void carrierModeMutualExclusionAndV3HandshakeFailClosed() {
        assertEquals(UdpCarrierMode.DIRECT, UdpCarrierMode.resolve(true, false, false));
        assertEquals(UdpCarrierMode.DIRECT, UdpCarrierMode.resolve(false, false, false));
        assertEquals(UdpCarrierMode.UDP_HOP, UdpCarrierMode.resolve(false, true, false));
        assertEquals(UdpCarrierMode.UDP2RAW, UdpCarrierMode.resolve(false, false, true));

        assertThrows(IllegalArgumentException.class, () -> UdpCarrierMode.resolve(false, true, true));
        assertThrows(IllegalArgumentException.class, () -> UdpCarrierMode.resolve(true, true, false));
        assertThrows(IllegalArgumentException.class, () -> UdpCarrierMode.resolve(true, false, true));
        assertThrows(IllegalArgumentException.class, () -> UdpCarrierMode.resolve(true, true, true));

        // Health monitor rejects out-of-range udpDeadTimeoutMillis
        assertThrows(IllegalArgumentException.class, () -> new PathHealthMonitor(5000, 1500, null));
        assertThrows(IllegalArgumentException.class, () -> new PathHealthMonitor(45000, 1500, null));

        // All 4 enhanced profile IDs (1..4) negotiate cleanly; plain (0) and unknown (5) rejected
        byte[] cNonce = new byte[UdpFirstProtocol.CLIENT_NONCE_BYTES];
        byte[] sNonce = new byte[UdpFirstProtocol.SERVER_NONCE_BYTES];
        new Random(1).nextBytes(cNonce);
        new Random(2).nextBytes(sNonce);

        assertThrows(IllegalArgumentException.class,
                () -> new UdpFirstProtocol.Hello(0, UdpCarrierMode.DIRECT, 0, 3, 1280, 1L, 1, cNonce, "alice"));
        assertThrows(IllegalArgumentException.class,
                () -> new UdpFirstProtocol.Hello(5, UdpCarrierMode.DIRECT, 0, 3, 1280, 1L, 1, cNonce, "alice"));

        for (int profileId = 1; profileId <= 4; profileId++) {
            for (UdpCarrierMode carrier : UdpCarrierMode.values()) {
                UdpFirstProtocol.Hello hello = new UdpFirstProtocol.Hello(
                        profileId, carrier, UdpFirstProtocol.FLAG_AEAD, 3, 1280, 100L + profileId, 1, cNonce, "alice");
                ByteBuf wire = UdpFirstProtocol.encodeHello(ByteBufAllocator.DEFAULT, hello, TEST_SECRET);
                try {
                    UdpFirstProtocol.Hello decoded = UdpFirstProtocol.decodeAndVerifyHello(wire, id -> "alice".equals(id) ? TEST_SECRET : null);
                    assertNotNull(decoded);
                    assertEquals(profileId, decoded.profileId);
                    assertEquals(carrier, decoded.carrierMode);
                    assertEquals("alice", decoded.peerId);

                    // Wrong secret fails closed
                    assertNull(UdpFirstProtocol.decodeAndVerifyHello(wire, id -> "wrong-secret".getBytes(StandardCharsets.UTF_8)));
                    // Empty secret fails closed
                    assertNull(UdpFirstProtocol.decodeAndVerifyHello(wire, id -> new byte[0]));
                    // Tampered byte fails closed
                    wire.setByte(6, wire.getByte(6) ^ 0x01);
                    assertNull(UdpFirstProtocol.decodeAndVerifyHello(wire, id -> TEST_SECRET));
                } finally {
                    wire.release();
                }

                UdpFirstProtocol.HelloAck ack = new UdpFirstProtocol.HelloAck(
                        profileId, carrier, UdpFirstProtocol.FLAG_AEAD, 3, 1280, 20000, carrier == UdpCarrierMode.UDP_HOP ? 20001 : 20000,
                        100L + profileId, 1, sNonce);
                ByteBuf ackWire = UdpFirstProtocol.encodeHelloAck(ByteBufAllocator.DEFAULT, ack, cNonce, TEST_SECRET);
                try {
                    UdpFirstProtocol.HelloAck decodedAck = UdpFirstProtocol.decodeAndVerifyHelloAck(ackWire, cNonce, TEST_SECRET);
                    assertNotNull(decodedAck);
                    assertEquals(profileId, decodedAck.profileId);
                    assertEquals(carrier, decodedAck.carrierMode);
                    assertNull(UdpFirstProtocol.decodeAndVerifyHelloAck(ackWire, new byte[20], TEST_SECRET));
                } finally {
                    ackWire.release();
                }
            }
        }
    }

    private static final class SimTcpPath implements TcpPath {
        final Queue<ByteBuf> outbound;
        final AtomicBoolean connected = new AtomicBoolean();
        final AtomicInteger connectCount = new AtomicInteger();

        SimTcpPath(Queue<ByteBuf> outbound) {
            this.outbound = outbound;
        }

        @Override
        public boolean isConnected() {
            return connected.get();
        }

        @Override
        public void connect(ConnectCallback callback) {
            connectCount.incrementAndGet();
            connected.set(true);
            callback.onConnected();
        }

        @Override
        public boolean sendTcpFrame(ByteBuf frame) {
            if (!connected.get()) {
                frame.release();
                return false;
            }
            outbound.add(frame);
            return true;
        }

        @Override
        public void disconnect() {
            connected.set(false);
        }
    }

    private static final class SimUdpPath implements UdpPath {
        final Queue<ByteBuf> outbound;
        final UdpCarrierMode mode;
        final int mtu;
        final AtomicReference<InetSocketAddress> verifiedPeer = new AtomicReference<>();

        SimUdpPath(Queue<ByteBuf> outbound, UdpCarrierMode mode, int mtu) {
            this.outbound = outbound;
            this.mode = mode;
            this.mtu = mtu;
        }

        @Override
        public UdpCarrierMode carrierMode() {
            return mode;
        }

        @Override
        public int wireMtu() {
            return mtu;
        }

        @Override
        public boolean sendUdp(ByteBuf packet) {
            outbound.add(packet);
            return true;
        }

        @Override
        public void updateVerifiedPeer(InetSocketAddress newPeer) {
            verifiedPeer.set(newPeer);
        }
    }

    @Test
    public void highLossDailyXorStaysOnUdpWithZeroTcpBusinessBytes() throws Exception {
        byte[] payload = new byte[512 * 1024];
        new Random(303L).nextBytes(payload);
        MessageDigest expectedSha = MessageDigest.getInstance("SHA-256");
        expectedSha.update(payload);
        MessageDigest actualSha = MessageDigest.getInstance("SHA-256");
        AtomicLong rxBytes = new AtomicLong();
        AtomicBoolean serverSawFin = new AtomicBoolean();

        AtomicLong now = new AtomicLong(1_000L);
        Random netRng = new Random(404L);
        Queue<ByteBuf> udpC2S = new ArrayDeque<>();
        Queue<ByteBuf> udpS2C = new ArrayDeque<>();
        Queue<ByteBuf> tcpC2S = new ArrayDeque<>();
        Queue<ByteBuf> tcpS2C = new ArrayDeque<>();

        byte[] cNonce = new byte[20];
        byte[] sNonce = new byte[16];
        new Random(11).nextBytes(cNonce);
        new Random(12).nextBytes(sNonce);

        SimTcpPath clientTcp = new SimTcpPath(tcpC2S);
        SimTcpPath serverTcp = new SimTcpPath(tcpS2C);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);

        TransportPathManager client = new TransportPathManager(
                false, 1, "daily", UdpCarrierMode.DIRECT, 7001L, 101,
                KcpProfileParams.daily(),
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 7001L, 1, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new SimUdpPath(udpC2S, UdpCarrierMode.DIRECT, 1280),
                clientTcp,
                new PathHealthMonitor(20_000L, 1500L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        data.release();
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(2)
        );

        TransportPathManager server = new TransportPathManager(
                true, 1, "daily", UdpCarrierMode.DIRECT, 7001L, 101,
                KcpProfileParams.daily(),
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 7001L, 1, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new SimUdpPath(udpS2C, UdpCarrierMode.DIRECT, 1280),
                serverTcp,
                new PathHealthMonitor(20_000L, 1500L, new Random(3)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        try {
                            byte[] b = new byte[data.readableBytes()];
                            data.readBytes(b);
                            actualSha.update(b);
                            rxBytes.addAndGet(b.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onStreamRemoteFin() {
                        serverSawFin.set(true);
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(4)
        );

        try {
            // 1. Verify idle session for 60s never triggers TCP fallback
            for (int i = 0; i < 60; i++) {
                now.addAndGet(1000L);
                client.tick(now.get());
                server.tick(now.get());
            }
            assertEquals(PathState.UDP_ACTIVE, client.state());
            assertEquals(0, clientTcp.connectCount.get());

            // 2. Sustained 512 KiB stream over 20% random bidirectional loss stays 100% on UDP!
            int sent = 0;
            boolean finSent = false;
            InetSocketAddress dummy = InetSocketAddress.createUnresolved("127.0.0.1", 10000);
            for (int step = 0; step < 8000; step++) {
                long t = now.addAndGet(10L);
                if (sent < payload.length && client.isWritable()) {
                    int n = Math.min(8192, payload.length - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                } else if (sent == payload.length && !finSent) {
                    client.shutdownStreamOutput();
                    finSent = true;
                }

                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        if (netRng.nextDouble() >= 0.20) {
                            server.onUdpPacket(p, dummy);
                        }
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        if (netRng.nextDouble() >= 0.20) {
                            client.onUdpPacket(p, dummy);
                        }
                    } finally {
                        p.release();
                    }
                }
                if (serverSawFin.get() && client.resumeBuffer().isLocalFinConfirmed()) {
                    break;
                }
            }

            assertEquals(payload.length, rxBytes.get());
            assertTrue(serverSawFin.get());
            assertArrayEquals(expectedSha.digest(), actualSha.digest());
            assertEquals(PathState.UDP_ACTIVE, client.state());
            assertEquals(0L, client.tcpBusinessBytes(), "UDP healthy with 20% loss must have ZERO TCP business bytes");
            assertEquals(0L, client.fallbackCount());
            assertEquals(0, clientTcp.connectCount.get(), "No TCP socket pre-built while UDP healthy");
            assertEquals(0L, client.overlapSendViolations());
        } finally {
            while (!udpC2S.isEmpty()) udpC2S.poll().release();
            while (!udpS2C.isEmpty()) udpS2C.poll().release();
            while (!tcpC2S.isEmpty()) tcpC2S.poll().release();
            while (!tcpS2C.isEmpty()) tcpS2C.poll().release();
            client.close();
            server.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void udpBlackholeFallbacksToTcpPreservesDatagramBoundariesAndRecoversToUdp() throws Exception {
        byte[] payload = new byte[256 * 1024];
        new Random(505L).nextBytes(payload);
        MessageDigest expectedSha = MessageDigest.getInstance("SHA-256");
        expectedSha.update(payload);
        MessageDigest actualSha = MessageDigest.getInstance("SHA-256");
        AtomicLong rxBytes = new AtomicLong();
        AtomicBoolean serverSawFin = new AtomicBoolean();
        List<byte[]> serverDatagrams = new ArrayList<>();
        List<PathState> clientStates = new ArrayList<>();

        AtomicLong now = new AtomicLong(1_000L);
        Queue<ByteBuf> udpC2S = new ArrayDeque<>();
        Queue<ByteBuf> udpS2C = new ArrayDeque<>();
        Queue<ByteBuf> tcpC2S = new ArrayDeque<>();
        Queue<ByteBuf> tcpS2C = new ArrayDeque<>();

        byte[] cNonce = new byte[20];
        byte[] sNonce = new byte[16];
        new Random(21).nextBytes(cNonce);
        new Random(22).nextBytes(sNonce);

        SimTcpPath clientTcp = new SimTcpPath(tcpC2S);
        SimTcpPath serverTcp = new SimTcpPath(tcpS2C);
        SimUdpPath serverUdp = new SimUdpPath(udpS2C, UdpCarrierMode.DIRECT, 1280);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);

        TransportPathManager client = new TransportPathManager(
                false, 1, "daily", UdpCarrierMode.DIRECT, 8001L, 202,
                KcpProfileParams.daily(),
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 8001L, 1, UdpCarrierMode.DIRECT, false, false, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new SimUdpPath(udpC2S, UdpCarrierMode.DIRECT, 1280),
                clientTcp,
                new PathHealthMonitor(15_000L, 1_500L, new Random(10)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        data.release();
                    }

                    @Override
                    public void onStateChanged(PathState prev, PathState cur, int epoch, String reason) {
                        clientStates.add(cur);
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(11)
        );

        TransportPathManager server = new TransportPathManager(
                true, 1, "daily", UdpCarrierMode.DIRECT, 8001L, 202,
                KcpProfileParams.daily(),
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 8001L, 1, UdpCarrierMode.DIRECT, false, true, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                serverUdp,
                serverTcp,
                new PathHealthMonitor(15_000L, 1_500L, new Random(12)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        try {
                            byte[] b = new byte[data.readableBytes()];
                            data.readBytes(b);
                            actualSha.update(b);
                            rxBytes.addAndGet(b.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onStreamRemoteFin() {
                        serverSawFin.set(true);
                    }

                    @Override
                    public void onNativeDatagram(ByteBuf datagram) {
                        try {
                            byte[] b = new byte[datagram.readableBytes()];
                            datagram.readBytes(b);
                            serverDatagrams.add(b);
                        } finally {
                            datagram.release();
                        }
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(13)
        );

        InetSocketAddress peerAddr = InetSocketAddress.createUnresolved("127.0.0.1", 20001);
        ByteBuf savedEpoch1UdpPkt = null;

        try {
            // Phase 1: Stream first 80 KiB over healthy UDP (epoch 1)
            int sent = 0;
            for (int step = 0; step < 300 && sent < 80 * 1024; step++) {
                long t = now.addAndGet(20L);
                if (client.isWritable()) {
                    int n = Math.min(4096, 80 * 1024 - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                }
                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    if (savedEpoch1UdpPkt == null) {
                        savedEpoch1UdpPkt = p.retainedDuplicate();
                    }
                    try {
                        server.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
            }
            assertEquals(PathState.UDP_ACTIVE, client.state());
            assertEquals(1, client.activeEpoch());
            assertTrue(rxBytes.get() > 0);

            // Phase 2: Complete UDP blackhole while actively writing more bytes!
            // Also inject forged unauthenticated UDP packets to prove they do NOT extend UDP liveness.
            boolean droppedOneSwitchReady = false;
            int blackholeTarget = 160 * 1024;
            for (int step = 0; step < 2500; step++) {
                long t = now.addAndGet(20L);
                if (sent < blackholeTarget && client.isWritable()) {
                    int n = Math.min(4096, blackholeTarget - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                }
                // Inject forged/garbage UDP packet every 500ms during blackhole -> must fail auth & not reset timer
                if (step % 25 == 0 && client.state() != PathState.TCP_ACTIVE) {
                    ByteBuf forged = Unpooled.wrappedBuffer(new byte[64]);
                    try {
                        assertFalse(client.onUdpPacket(forged, peerAddr));
                    } finally {
                        forged.release();
                    }
                }

                client.tick(t);
                // Drop ALL UDP packets during blackhole!
                while (!udpC2S.isEmpty()) udpC2S.poll().release();
                while (!udpS2C.isEmpty()) udpS2C.poll().release();

                // Connect serverTcp once client initiates TCP fallback
                if (clientTcp.isConnected() && !serverTcp.isConnected()) {
                    serverTcp.connected.set(true);
                }

                // Pump TCP frames (intentionally drop one SWITCH_READY once to test idempotent retry!)
                while (!tcpC2S.isEmpty()) {
                    ByteBuf f = tcpC2S.poll();
                    try {
                        server.onTcpFrame(f);
                    } finally {
                        f.release();
                    }
                }
                server.tick(t);
                while (!tcpS2C.isEmpty()) {
                    ByteBuf f = tcpS2C.poll();
                    try {
                        if (!droppedOneSwitchReady && client.state() == PathState.TCP_PREPARE) {
                            droppedOneSwitchReady = true; // drop first SWITCH_READY!
                        } else {
                            client.onTcpFrame(f);
                        }
                    } finally {
                        f.release();
                    }
                }

                if (client.state() == PathState.TCP_ACTIVE && server.state() == PathState.TCP_ACTIVE
                        && rxBytes.get() >= blackholeTarget) {
                    break;
                }
            }

            assertEquals(PathState.TCP_ACTIVE, client.state());
            assertEquals(PathState.TCP_ACTIVE, server.state());
            assertEquals(2, client.activeEpoch());
            assertEquals(2, server.activeEpoch());
            assertTrue(client.authFailures() > 0, "forged packets must be counted as auth failures");
            assertTrue(client.fallbackCount() >= 1);
            assertTrue(client.tcpBusinessBytes() > 0);
            assertEquals(0L, client.overlapSendViolations());
            assertEquals(0L, server.overlapSendViolations());

            // Inject stale epoch-1 UDP packet while in epoch-2 TCP_ACTIVE -> must be ignored (replay/epoch barrier)
            assertNotNull(savedEpoch1UdpPkt);
            client.onUdpPacket(savedEpoch1UdpPkt, peerAddr);
            server.onUdpPacket(savedEpoch1UdpPkt, peerAddr);

            // Phase 3: Send 3 distinct native UDP datagrams while in TCP_ACTIVE -> exact boundaries preserved!
            byte[] dg1 = new byte[17];
            byte[] dg2 = new byte[300];
            byte[] dg3 = new byte[1024];
            Arrays.fill(dg1, (byte) 0x11);
            Arrays.fill(dg2, (byte) 0x22);
            Arrays.fill(dg3, (byte) 0x33);
            for (byte[] dg : new byte[][]{dg1, dg2, dg3}) {
                ByteBuf b = Unpooled.wrappedBuffer(dg);
                try {
                    assertTrue(client.sendNativeDatagram(b));
                } finally {
                    b.release();
                }
            }
            while (!tcpC2S.isEmpty()) {
                ByteBuf f = tcpC2S.poll();
                try {
                    server.onTcpFrame(f);
                } finally {
                    f.release();
                }
            }
            assertEquals(3, serverDatagrams.size());
            assertArrayEquals(dg1, serverDatagrams.get(0));
            assertArrayEquals(dg2, serverDatagrams.get(1));
            assertArrayEquals(dg3, serverDatagrams.get(2));

            // Phase 4: Restore UDP -> client sends 2 independent recovery probes -> switches back to UDP (epoch 3)!
            for (int step = 0; step < 3000; step++) {
                long t = now.addAndGet(20L);
                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        server.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
                while (!tcpC2S.isEmpty()) {
                    ByteBuf f = tcpC2S.poll();
                    try {
                        server.onTcpFrame(f);
                    } finally {
                        f.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
                while (!tcpS2C.isEmpty()) {
                    ByteBuf f = tcpS2C.poll();
                    try {
                        client.onTcpFrame(f);
                    } finally {
                        f.release();
                    }
                }
                if (client.state() == PathState.UDP_ACTIVE && server.state() == PathState.UDP_ACTIVE) {
                    break;
                }
            }

            assertEquals(PathState.UDP_ACTIVE, client.state());
            assertEquals(PathState.UDP_ACTIVE, server.state());
            assertEquals(3, client.activeEpoch());
            assertEquals(3, server.activeEpoch());
            assertEquals(1L, client.recoveryCount());
            assertFalse(clientTcp.isConnected(), "temporary TCP fallback channel must close after returning to UDP");

            // Test authenticated NAT rebinding challenge
            InetSocketAddress migrated = InetSocketAddress.createUnresolved("198.51.100.9", 45678);
            server.challengeNatRebind(migrated);
            while (!udpS2C.isEmpty()) {
                ByteBuf p = udpS2C.poll();
                try {
                    client.onUdpPacket(p, peerAddr);
                } finally {
                    p.release();
                }
            }
            while (!udpC2S.isEmpty()) {
                ByteBuf p = udpC2S.poll();
                try {
                    server.onUdpPacket(p, migrated);
                } finally {
                    p.release();
                }
            }
            assertEquals(migrated, serverUdp.verifiedPeer.get());

            // Phase 5: Finish remaining stream bytes + FIN back on UDP (epoch 3)
            boolean finSent = false;
            for (int step = 0; step < 3000; step++) {
                long t = now.addAndGet(15L);
                if (sent < payload.length && client.isWritable()) {
                    int n = Math.min(8192, payload.length - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                } else if (sent == payload.length && !finSent) {
                    client.shutdownStreamOutput();
                    finSent = true;
                }

                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        server.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peerAddr);
                    } finally {
                        p.release();
                    }
                }
                if (serverSawFin.get() && client.resumeBuffer().isLocalFinConfirmed()) {
                    break;
                }
            }

            assertEquals(payload.length, rxBytes.get(), "zero byte loss and zero duplicates across UDP -> TCP -> UDP");
            assertTrue(serverSawFin.get());
            assertArrayEquals(expectedSha.digest(), actualSha.digest(), "SHA-256 across full UDP->TCP->UDP switch");
            assertEquals(0L, client.overlapSendViolations());
            assertEquals(0L, server.overlapSendViolations());
            assertTrue(clientStates.contains(PathState.UDP_SUSPECT));
            assertTrue(clientStates.contains(PathState.TCP_PREPARE));
            assertTrue(clientStates.contains(PathState.TCP_ACTIVE));
            assertTrue(clientStates.contains(PathState.UDP_PREPARE));
        } finally {
            if (savedEpoch1UdpPkt != null) savedEpoch1UdpPkt.release();
            while (!udpC2S.isEmpty()) udpC2S.poll().release();
            while (!udpS2C.isEmpty()) udpS2C.poll().release();
            while (!tcpC2S.isEmpty()) tcpC2S.poll().release();
            while (!tcpS2C.isEmpty()) tcpS2C.poll().release();
            client.close();
            server.close();
        }
        assertEquals(0L, budget.usedBytes());
    }
}
