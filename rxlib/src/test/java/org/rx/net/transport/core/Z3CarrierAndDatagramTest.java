package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.socks.RssNativeHub;
import org.rx.net.socks.SocksAuthenticator;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcCapabilities;
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.carrier.CarrierLease;
import org.rx.net.transport.core.carrier.CarrierLifecycleState;
import org.rx.net.transport.core.carrier.CarrierStatusSnapshot;
import org.rx.net.transport.core.carrier.CarrierType;
import org.rx.net.transport.core.carrier.ManagedUdp2rawConfig;
import org.rx.net.transport.core.carrier.TransportCarrierManager;
import org.rx.net.transport.core.datagram.CoreDatagramCodec;
import org.rx.net.transport.core.datagram.CoreDatagramFragmenter;
import org.rx.net.transport.core.datagram.CoreDatagramWireAdapter;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Z3 milestone verification:
 * <ul>
 *   <li>T05: {@link CoreDatagramCodec} (LZ4 + adaptive bypass) and {@link CoreDatagramFragmenter}
 *       (budget-bounded UDP/TCP fragmentation &amp; reassembly for 64B..60KiB datagrams).</li>
 *   <li>C1–C5: Auto shared carrier management ({@link TransportCarrierManager}, forced {@code --cipher-mode none},
 *       single server / per-remote client instance reuse, 180s lease / renew / idle grace teardown,
 *       atomic rollback, 512-port default hop pool {@code 20000-20511}, TCP+UDP conflict check).</li>
 * </ul>
 */
public class Z3CarrierAndDatagramTest {

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] compressibleBytes(int size) {
        byte[] pattern = "{\"event\":\"rxlib-native-datagram\",\"status\":\"ok\",\"payload\":\"0123456789abcdef\"}\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = pattern[i % pattern.length];
        }
        return out;
    }

    private static byte[] randomBytes(int size, long seed) {
        byte[] out = new byte[size];
        new Random(seed).nextBytes(out);
        return out;
    }

    @Test
    void coreDatagramCodecAndFragmenterAllSizesAndAdaptiveBypass() throws Exception {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(2 * 1024 * 1024L);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 512 * 1024L);
        CoreDatagramWireAdapter tx = new CoreDatagramWireAdapter(ByteBufAllocator.DEFAULT, slice, true);
        CoreDatagramWireAdapter rx = new CoreDatagramWireAdapter(ByteBufAllocator.DEFAULT, slice, true);
        try {
            int[] sizes = {64, 256, 1140, 8192, 32768, 60000};
            for (int sz : sizes) {
                // Compressible payload over UDP MTU 1100B
                byte[] comp = compressibleBytes(sz);
                ByteBuf in = Unpooled.wrappedBuffer(comp);
                List<ByteBuf> wireUnits = new ArrayList<>();
                tx.encodeForUdp(in, 1100, wireUnits::add);
                assertFalse(wireUnits.isEmpty());
                if (sz >= 8192) {
                    int totalWire = 0;
                    for (ByteBuf u : wireUnits) {
                        totalWire += u.readableBytes();
                        assertTrue(u.readableBytes() <= 1100, "UDP unit must fit MTU");
                    }
                    assertTrue(totalWire < sz / 3, "LZ4 must strongly compress repetitive " + sz + "B datagram");
                }
                List<byte[]> delivered = new ArrayList<>();
                for (ByteBuf u : wireUnits) {
                    try {
                        rx.decodeFromUdp(u, out -> {
                            try {
                                byte[] b = new byte[out.readableBytes()];
                                out.readBytes(b);
                                delivered.add(b);
                            } finally {
                                out.release();
                            }
                        });
                    } finally {
                        u.release();
                    }
                }
                assertEquals(1, delivered.size());
                assertArrayEquals(sha256(comp), sha256(delivered.get(0)), "Compressible UDP round-trip mismatch size=" + sz);

                // Incompressible random payload over UDP MTU 1100B and TCP 16000B
                byte[] rnd = randomBytes(sz, 1000L + sz);
                ByteBuf inRnd = Unpooled.wrappedBuffer(rnd);
                List<ByteBuf> rndUnits = new ArrayList<>();
                tx.encodeForUdp(inRnd, 1100, rndUnits::add);
                if (sz > 1100) {
                    assertTrue(rndUnits.size() > 1, "Oversized random datagram must fragment");
                }
                delivered.clear();
                for (ByteBuf u : rndUnits) {
                    assertTrue(u.readableBytes() <= 1100);
                    try {
                        rx.decodeFromUdp(u, out -> {
                            try {
                                byte[] b = new byte[out.readableBytes()];
                                out.readBytes(b);
                                delivered.add(b);
                            } finally {
                                out.release();
                            }
                        });
                    } finally {
                        u.release();
                    }
                }
                assertEquals(1, delivered.size());
                assertArrayEquals(sha256(rnd), sha256(delivered.get(0)), "Random UDP round-trip mismatch size=" + sz);

                // TCP fallback 16000B bounded framing (including 60 KiB -> 4 fragments!)
                List<ByteBuf> tcpUnits = new ArrayList<>();
                tx.encodeForTcp(Unpooled.wrappedBuffer(rnd), 16000, tcpUnits::add);
                delivered.clear();
                for (ByteBuf u : tcpUnits) {
                    assertTrue(u.readableBytes() <= 16000);
                    try {
                        rx.decodeFromTcp(u, out -> {
                            try {
                                byte[] b = new byte[out.readableBytes()];
                                out.readBytes(b);
                                delivered.add(b);
                            } finally {
                                out.release();
                            }
                        });
                    } finally {
                        u.release();
                    }
                }
                assertEquals(1, delivered.size());
                assertArrayEquals(sha256(rnd), sha256(delivered.get(0)), "TCP datagram round-trip mismatch size=" + sz);
            }

            // Adaptive bypass after 8 consecutive incompressible datagrams
            CoreDatagramCodec bypassCodec = new CoreDatagramCodec(true);
            long t0 = System.nanoTime();
            for (int i = 0; i < 12; i++) {
                ByteBuf r = Unpooled.wrappedBuffer(randomBytes(512, 9000L + i));
                ByteBuf enc = bypassCodec.encode(ByteBufAllocator.DEFAULT, r, t0 + i * 1_000_000L);
                assertEquals(CoreDatagramCodec.TAG_RAW, enc.getByte(enc.readerIndex()));
                enc.release();
            }
            assertTrue(bypassCodec.bypassSkipCount() >= 4, "Must bypass LZ4 after 8 consecutive incompressible misses");

            // Budget exhaustion & timeout cleanup verification
            RecoveryMemoryBudget tinyBudget = new RecoveryMemoryBudget(4096L);
            RecoveryMemoryBudget.Slice tinySlice = new RecoveryMemoryBudget.Slice(tinyBudget, 4096L);
            CoreDatagramFragmenter frag = new CoreDatagramFragmenter(tinySlice, 4096, TimeUnit.MILLISECONDS.toNanos(100L));
            try {
                byte[] big = randomBytes(10 * 1024, 777L);
                List<ByteBuf> parts = new ArrayList<>();
                assertTrue(frag.fragment(ByteBufAllocator.DEFAULT, Unpooled.wrappedBuffer(big), 1000, (f, last) -> parts.add(f)));
                long now = System.nanoTime();
                // Feed only first few fragments until budget rejects
                for (int i = 0; i < parts.size() - 1; i++) {
                    assertNull(frag.accept(parts.get(i), ByteBufAllocator.DEFAULT, now));
                }
                parts.get(parts.size() - 1).release();
                assertTrue(frag.rxBudgetRejected() > 0, "Tight RecoveryMemoryBudget must bound partial reassembly");
                assertTrue(tinyBudget.usedBytes() > 0);
                // Advance time past timeout -> expires & releases 100% of direct memory + budget
                frag.expire(now + TimeUnit.MILLISECONDS.toNanos(250L));
                assertEquals(0, frag.activeAssemblies());
                assertEquals(0, frag.bufferedBytes());
                assertEquals(0L, tinyBudget.usedBytes());
            } finally {
                frag.close();
                tinySlice.releaseAll();
            }
        } finally {
            tx.close();
            rx.close();
            slice.releaseAll();
            assertEquals(0L, budget.usedBytes(), "All RecoveryMemoryBudget bytes must be released");
        }
    }

    @Test
    @Timeout(30)
    void nativeV4DatagramFlowLargeDatagramsOverUdpAndTcpFallback() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2); // weak
        cfg.setUdpHop(false);
        cfg.setUdp2raw(false);
        cfg.setSecurityMode(SecurityMode.FAST);
        cfg.setEgressConfig(EgressConfig.serverAutoAll());
        cfg.setWhiteList(Collections.emptySet());
        SocksUser u = new SocksUser("z3user");
        u.setPassword("Z3SecretPass2026!");
        SocksProxyServer svr = new SocksProxyServer(cfg, new SocksAuthenticator(Collections.singletonList(u)));

        DatagramSocket udpEcho = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean running = new AtomicBoolean(true);
        Thread echoThread = new Thread(() -> {
            byte[] buf = new byte[65535];
            while (running.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpEcho.receive(p);
                    udpEcho.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    break;
                }
            }
        }, "z3-udp-echo");
        echoThread.setDaemon(true);
        echoThread.start();

        MultiplexSessionPool pool = new MultiplexSessionPool(2, RecoveryMemoryBudget.GLOBAL);
        try {
            int port = svr.getAdaptivePort().port();
            MultiplexSessionConfig mcfg = new MultiplexSessionConfig(
                    new InetSocketAddress("127.0.0.1", port),
                    new InetSocketAddress("127.0.0.1", port),
                    false,
                    "z3user",
                    "Z3SecretPass2026!".getBytes(StandardCharsets.UTF_8),
                    "z3-dg",
                    1L,
                    2, "weak",
                    UdpCarrierMode.DIRECT,
                    1200,
                    SecurityMode.FAST,
                    true, 0,
                    4 * 1024 * 1024,
                    EgressConfig.none(),
                    64, 64, 60_000L, 5_000, false);
            EventLoop loop = group.next();
            CompletableFuture<MultiplexTransportSession.DatagramFlowHandle> f = pool.openDatagramFlow(
                    loop, mcfg, new SocksConfig(0), null, null, new byte[0], null, 1000, null);
            MultiplexTransportSession.DatagramFlowHandle flow = f.get(10, TimeUnit.SECONDS);

            InetSocketAddress echoDst = new InetSocketAddress("127.0.0.1", udpEcho.getLocalPort());
            // Phase 1: 256B, 8KiB compressible, and 16KiB random over UDP_ACTIVE
            verifyDatagramEcho(flow, echoDst, randomBytes(256, 11L));
            verifyDatagramEcho(flow, echoDst, compressibleBytes(8192));
            verifyDatagramEcho(flow, echoDst, randomBytes(16384, 22L));

            // Phase 2: switch SAME session to TCP_ACTIVE -> 24KiB random datagram fragments cleanly over TCP!
            MultiplexTransportSession sess = flow.session();
            sess.forcePathSwitchToTcpForTest("z3-tcp-dg");
            long dl = System.currentTimeMillis() + 8_000L;
            while (sess.pathState() != PathState.TCP_ACTIVE && System.currentTimeMillis() < dl) {
                Thread.sleep(25);
            }
            assertEquals(PathState.TCP_ACTIVE, sess.pathState());
            verifyDatagramEcho(flow, echoDst, randomBytes(24576, 33L));
            flow.close();
        } finally {
            running.set(false);
            udpEcho.close();
            pool.close();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    private static void verifyDatagramEcho(MultiplexTransportSession.DatagramFlowHandle flow,
                                           InetSocketAddress dst, byte[] payload) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<byte[]> received = new AtomicReference<>();
        flow.setInboundListener(buf -> {
            try {
                // Skip 10B RFC1928 IPv4 header
                if (buf.readableBytes() >= 10) {
                    byte[] body = new byte[buf.readableBytes() - 10];
                    buf.getBytes(buf.readerIndex() + 10, body);
                    received.set(body);
                    latch.countDown();
                }
            } finally {
                buf.release();
            }
        });
        ByteBuf rfc = Unpooled.buffer(10 + payload.length);
        try {
            rfc.writeShort(0).writeByte(0).writeByte(1)
                    .writeBytes(dst.getAddress().getAddress())
                    .writeShort(dst.getPort())
                    .writeBytes(payload);
            assertTrue(flow.sendDatagram(rfc));
        } finally {
            rfc.release();
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS), "Timed out waiting for datagram echo len=" + payload.length);
        assertArrayEquals(sha256(payload), sha256(received.get()), "Datagram echo SHA-256 mismatch len=" + payload.length);
    }

    @Test
    @Timeout(20)
    void managedExternalUdp2rawSingleInstanceCipherNoneLeaseLifecycleAndByteTransparency() throws Exception {
        // 1. Hard enforcement of --cipher-mode none
        ManagedUdp2rawConfig cfg = new ManagedUdp2rawConfig().setEnabled(true).setIdleGraceSeconds(10).setLeaseTtlSeconds(60);
        assertEquals("none", cfg.getCipherMode());
        assertThrows(IllegalArgumentException.class, () -> cfg.setCipherMode("aes128cbc"));
        assertThrows(IllegalArgumentException.class, () -> cfg.setCipherMode("xor"));
        assertDoesNotThrow(() -> cfg.setCipherMode("none"));

        // 2. Verify argv never leaks secret and enforces --cipher-mode none
        Path dummyConf = Files.createTempFile("z3-check-", ".conf");
        try {
            List<String> argv = TransportCarrierManager.buildUdp2rawArgv(
                    true, "/usr/local/bin/udp2raw", "0.0.0.0", 29090, "127.0.0.1", 20000,
                    "faketcp", "hmac_sha1", true, dummyConf);
            int ci = argv.indexOf("--cipher-mode");
            assertTrue(ci >= 0 && "none".equals(argv.get(ci + 1)), "Must force --cipher-mode none");
            assertFalse(argv.contains("-k"), "Secret MUST NEVER be passed in CLI argv");
            assertTrue(argv.contains("--conf-file"), "Secret MUST be passed via --conf-file");
            assertEquals("0.0.0.0:29090", argv.get(argv.indexOf("-l") + 1));
            assertEquals("127.0.0.1:20000", argv.get(argv.indexOf("-r") + 1));

            List<String> ipv6 = TransportCarrierManager.buildUdp2rawArgv(
                    false, "/usr/local/bin/udp2raw", "127.0.0.1", 4101,
                    "2607:f130:0:16a::6af5:f8e7", 3491,
                    "faketcp", "hmac_sha1", true, dummyConf);
            assertEquals("127.0.0.1:4101", ipv6.get(ipv6.indexOf("-l") + 1));
            assertEquals("[2607:f130:0:16a::6af5:f8e7]:3491", ipv6.get(ipv6.indexOf("-r") + 1));

            List<String> listenAny = TransportCarrierManager.buildUdp2rawArgv(
                    true, "/usr/local/bin/udp2raw", "::", 3491, "127.0.0.1", 9910,
                    "faketcp", "hmac_sha1", true, dummyConf);
            assertEquals("[::]:3491", listenAny.get(listenAny.indexOf("-l") + 1));
            List<String> alreadyBracketed = TransportCarrierManager.buildUdp2rawArgv(
                    true, "/usr/local/bin/udp2raw", "[::]", 3491, "127.0.0.1", 9910,
                    "faketcp", "hmac_sha1", true, dummyConf);
            assertEquals("[::]:3491", alreadyBracketed.get(alreadyBracketed.indexOf("-l") + 1));
        } finally {
            Files.deleteIfExists(dummyConf);
        }

        // 3. End-to-end byte-transparent UDP forwarding through mock server & client managed carriers!
        DatagramSocket targetEcho = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean echoRun = new AtomicBoolean(true);
        Thread echoThr = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (echoRun.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    targetEcho.receive(p);
                    targetEcho.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    break;
                }
            }
        }, "z3-carrier-echo");
        echoThr.setDaemon(true);
        echoThr.start();

        AtomicLong fakeClock = new AtomicLong(1_700_000_000_000L);
        List<Path> observedSecretFiles = Collections.synchronizedList(new ArrayList<>());
        TransportCarrierManager.ProcessLauncher mockUdpForwarder = spec -> {
            assertEquals("none", spec.cipherMode);
            assertNotNull(spec.secretConfFile);
            assertTrue(Files.exists(spec.secretConfFile));
            observedSecretFiles.add(spec.secretConfFile);
            return new LoopbackUdpForwarder(spec.remoteHost, spec.remotePort);
        };

        TransportCarrierManager serverMgr = TransportCarrierManager.createServer(
                cfg, targetEcho.getLocalPort(), 20000, 20511, 4242L, mockUdpForwarder, fakeClock::get);
        TransportCarrierManager clientMgr = TransportCarrierManager.createClient(
                cfg, mockUdpForwarder, fakeClock::get);
        try {
            // Multiple leases on server -> SINGLE shared process!
            CarrierLease lease1 = serverMgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "peer-a");
            CarrierLease lease2 = serverMgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "peer-b");
            assertNotNull(lease1);
            assertNotNull(lease2);
            assertEquals("none", lease1.getCipherMode());
            assertEquals(lease1.getRemotePort(), lease2.getRemotePort());
            assertEquals(1, serverMgr.serverProcessStartCount(), "Server MUST share a single udp2raw instance");
            assertEquals(CarrierLifecycleState.READY, serverMgr.serverUdp2rawState());
            assertFalse(lease1.toString().contains(lease1.getCarrierKey()), "CarrierLease.toString() must NEVER leak carrierKey");

            // Multiple client acquires for same remote -> SINGLE shared client process!
            TransportCarrierManager.ClientCarrierHandle ch1 = clientMgr.acquireClientUdp2raw("127.0.0.1", lease1);
            TransportCarrierManager.ClientCarrierHandle ch2 = clientMgr.acquireClientUdp2raw("127.0.0.1", lease2);
            assertEquals(ch1.localUdpEndpoint(), ch2.localUdpEndpoint(), "Client MUST share one local udp2raw per remote");
            assertEquals(1, clientMgr.activeClientCarrierCount());

            // Verify byte-transparent datagram delivery across client -> server -> targetEcho!
            try (DatagramSocket probe = new DatagramSocket()) {
                probe.setSoTimeout(5000);
                byte[] msg = randomBytes(512, 5555L);
                probe.send(new DatagramPacket(msg, msg.length, ch1.localUdpEndpoint()));
                byte[] rxBuf = new byte[1024];
                DatagramPacket resp = new DatagramPacket(rxBuf, rxBuf.length);
                probe.receive(resp);
                assertEquals(msg.length, resp.getLength());
                byte[] actual = new byte[resp.getLength()];
                System.arraycopy(resp.getData(), resp.getOffset(), actual, 0, resp.getLength());
                assertArrayEquals(msg, actual, "External carrier with --cipher-mode none must be byte-transparent");
            }

            // Lease renew extends expiry
            fakeClock.addAndGet(30_000L);
            CarrierLease renewed = serverMgr.renewLease(lease1.getLeaseId());
            assertNotNull(renewed);
            assertTrue(renewed.getExpiresAtEpochSec() > lease1.getExpiresAtEpochSec());

            // Status snapshot reflects READY & 2 leases
            CarrierStatusSnapshot snap = serverMgr.statusSnapshot();
            assertEquals("READY", snap.state);
            assertEquals(2, snap.activeLeases);
            assertEquals("none", snap.cipherMode);

            // Release all leases & client handles -> stays alive during idle grace, stops cleanly after grace!
            ch1.close();
            ch2.close();
            assertTrue(serverMgr.releaseLease(lease1.getLeaseId()));
            assertTrue(serverMgr.releaseLease(lease2.getLeaseId()));
            assertEquals(0, serverMgr.activeServerLeaseCount());
            serverMgr.reapExpiredAndIdle();
            clientMgr.reapExpiredAndIdle();
            assertEquals(CarrierLifecycleState.READY, serverMgr.serverUdp2rawState(), "Must stay warm during idle grace");
            assertEquals(1, clientMgr.activeClientCarrierCount());

            // Advance past 10s idle grace -> automatic teardown + secret conf files deleted!
            fakeClock.addAndGet(15_000L);
            serverMgr.reapExpiredAndIdle();
            clientMgr.reapExpiredAndIdle();
            assertEquals(CarrierLifecycleState.DISABLED, serverMgr.serverUdp2rawState());
            assertEquals(0, clientMgr.activeClientCarrierCount());
            for (Path p : observedSecretFiles) {
                assertFalse(Files.exists(p), "Temp 0600 secret conf file must be deleted on carrier stop: " + p);
            }

            // Atomic rollback on launch failure: secret file deleted cleanly
            AtomicReference<Path> failedSecret = new AtomicReference<>();
            TransportCarrierManager failingMgr = TransportCarrierManager.createServer(
                    cfg, targetEcho.getLocalPort(), 20000, 20511, 99L,
                    spec -> {
                        failedSecret.set(spec.secretConfFile);
                        throw new IOException("simulated udp2raw launch failure");
                    }, fakeClock::get);
            try {
                assertThrows(IllegalStateException.class,
                        () -> failingMgr.acquireLease(CarrierType.EXTERNAL_UDP2RAW.wireName, "fail-peer"));
                assertNotNull(failedSecret.get());
                assertFalse(Files.exists(failedSecret.get()), "Atomic rollback must delete temp secret file");
                assertEquals(0, failingMgr.activeServerLeaseCount());
            } finally {
                failingMgr.close();
            }
        } finally {
            echoRun.set(false);
            targetEcho.close();
            clientMgr.close();
            serverMgr.close();
        }
    }

    @Test
    void hopPool512DefaultCapabilitiesAndTcpUdpConflictCheck() throws Exception {
        assertEquals(20000, SocksConfig.DEFAULT_UDP_HOP_PORT_FIRST);
        assertEquals(20511, SocksConfig.DEFAULT_UDP_HOP_PORT_LAST);
        assertEquals(512, SocksConfig.DEFAULT_UDP_HOP_PORT_LAST - SocksConfig.DEFAULT_UDP_HOP_PORT_FIRST + 1);
        assertEquals("20000-20511", SocksConfig.DEFAULT_UDP_HOP_PORT_RANGE);

        // Capability advertisement when managedUdp2raw enabled vs disabled
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2);
        cfg.setUdpHop(false);
        cfg.setManagedUdp2raw(new ManagedUdp2rawConfig().setEnabled(true));
        cfg.setWhiteList(Collections.emptySet());
        SocksUser u = new SocksUser("capuser");
        u.setPassword("CapPass123!");
        try (SocksProxyServer svr = new SocksProxyServer(cfg, new SocksAuthenticator(Collections.singletonList(u)))) {
            SocksRpcCapabilities caps = svr.socksRpcCapabilities();
            assertTrue(caps.has(SocksRpcCapabilities.EXTERNAL_RAW_CARRIER),
                    "Server with managedUdp2raw enabled must advertise EXTERNAL_RAW_CARRIER");
        }

        // Pre-activation TCP + UDP conflict detection
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        try (DatagramSocket busyUdp = new DatagramSocket(0, lo)) {
            int p = busyUdp.getLocalPort();
            assertEquals(p, TransportCarrierManager.findFirstConflictingPort(p, p, lo),
                    "Conflict checker must detect occupied UDP port");
        }
        try (ServerSocket busyTcp = new ServerSocket(0, 1, lo)) {
            int p = busyTcp.getLocalPort();
            assertEquals(p, TransportCarrierManager.findFirstConflictingPort(p, p, lo),
                    "Conflict checker must detect occupied TCP port");
        }
    }

    /** In-process byte-transparent UDP loopback forwarder simulating udp2raw --cipher-mode none. */
    private static final class LoopbackUdpForwarder implements TransportCarrierManager.ManagedProcess {
        private final DatagramSocket localSocket;
        private final InetSocketAddress target;
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicReference<InetSocketAddress> lastClient = new AtomicReference<>();
        private final DatagramSocket upstreamSocket;

        LoopbackUdpForwarder(String remoteHost, int remotePort) throws IOException {
            this.localSocket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            this.upstreamSocket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            this.target = new InetSocketAddress(remoteHost, remotePort);

            Thread c2s = new Thread(() -> {
                byte[] buf = new byte[65535];
                while (alive.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        localSocket.receive(p);
                        lastClient.set((InetSocketAddress) p.getSocketAddress());
                        upstreamSocket.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), target));
                    } catch (Exception ignored) {
                        break;
                    }
                }
            }, "z3-fwd-c2s");
            c2s.setDaemon(true);
            c2s.start();

            Thread s2c = new Thread(() -> {
                byte[] buf = new byte[65535];
                while (alive.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        upstreamSocket.receive(p);
                        InetSocketAddress cli = lastClient.get();
                        if (cli != null) {
                            localSocket.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), cli));
                        }
                    } catch (Exception ignored) {
                        break;
                    }
                }
            }, "z3-fwd-s2c");
            s2c.setDaemon(true);
            s2c.start();
        }

        @Override
        public boolean isAlive() {
            return alive.get() && !localSocket.isClosed();
        }

        @Override
        public int localBindPort() {
            return localSocket.getLocalPort();
        }

        @Override
        public void close() {
            alive.set(false);
            localSocket.close();
            upstreamSocket.close();
        }
    }
}
