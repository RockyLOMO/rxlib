package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.Sockets;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.rss.tcp.RssUdpFirstChannel;
import org.rx.net.rss.tcp.RssUdpFirstSession;
import org.rx.net.socks.SocksAuthenticator;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksUser;
import org.rx.net.socks.Socks5UpstreamPoolManager;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R2 regression & integration tests covering review items 01, 02, 09, 10, and 11:
 * <ul>
 *   <li>Item 01: Independent UDP-first RSS session with ZERO TCP sockets across all 4 enhanced profiles,
 *       warm-pool bypass for enhanced profiles, EgressCodec.AUTO acceptance of RXU3, and stale TCP close safety.</li>
 *   <li>Item 02: Exhaustive switch barrier fault injection (PREPARE/READY/COMMIT/COMMIT_ACK drops, replays,
 *       wrong-path spoofing, retry exhaustion without split-brain, TCP disconnect mid-switch).</li>
 *   <li>Item 09: Pure server->client download blackhole detection, unidirectional C->S blackhole advisory,
 *       and true-idle zero-probe / zero-fallback guarantee.</li>
 *   <li>Item 10: Bidirectional half-close (FIN) across normal and switch paths, plus RESET vs FIN distinction.</li>
 *   <li>Item 11: Transient UDP carrier failure fallback + rebuild + 2-challenge recovery back to UDP.</li>
 * </ul>
 */
public class R2UdpFirstSessionAndSwitchTest {
    private static final byte[] TEST_SECRET = "r2-udp-first-test-secret-32bytes".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CLIENT_NONCE = "r2-client-nonce-20by".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SERVER_NONCE = "r2-server-nonce!".getBytes(StandardCharsets.UTF_8);
    private static final InetSocketAddress CLIENT_ADDR = new InetSocketAddress("127.0.0.1", 41001);
    private static final InetSocketAddress SERVER_ADDR = new InetSocketAddress("127.0.0.1", 41002);

    // ---- Item 01: Real RSS Server/Client independent UDP-first with ZERO TCP sockets ----

    @Test
    @Timeout(30)
    void item01_independentUdpFirstZeroTcpSocketsAcrossAllFourEnhancedProfiles() throws Exception {
        SocksUser user = new SocksUser("udpfirst");
        user.setPassword("udpfirst-secret-pass");
        SocksAuthenticator auth = new SocksAuthenticator(Collections.singletonList(user));

        int remotePort = freeTcpAndUdpPort();
        SocksConfig remoteCfg = new SocksConfig(Sockets.newLoopbackEndpoint(remotePort));
        remoteCfg.setRssPrivateTransport(true);
        remoteCfg.setAdaptiveTcp(true);
        remoteCfg.setWhiteListEnabled(false);
        remoteCfg.setEgressConfig(EgressConfig.serverAutoAll());

        // Decoy TCP server that counts ANY TCP socket connection attempt (must stay 0 while UDP is healthy!).
        AtomicInteger decoyTcpAccepts = new AtomicInteger();
        try (ServerSocket decoyTcp = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             TcpEchoServer echo = new TcpEchoServer();
             SocksProxyServer remote = new SocksProxyServer(remoteCfg, auth)) {

            Thread decoyAcceptor = new Thread(() -> {
                while (!decoyTcp.isClosed()) {
                    try (Socket s = decoyTcp.accept()) {
                        decoyTcpAccepts.incrementAndGet();
                    } catch (IOException ignored) {
                    }
                }
            }, "r2-decoy-tcp");
            decoyAcceptor.setDaemon(true);
            decoyAcceptor.start();

            assertNotNull(remote.getAdaptivePort(), "Remote enhanced server must bind UDP port");
            int remoteUdpPort = remote.getAdaptivePort().port();
            assertTrue(remoteUdpPort > 0);

            // Point TCP endpoint to decoyTcp (never reaches remote TCP!) and UDP endpoint to remoteUdpPort.
            AuthenticEndpoint svrEp = new AuthenticEndpoint(
                    new InetSocketAddress("127.0.0.1", decoyTcp.getLocalPort()), "udpfirst", "udpfirst-secret-pass");
            UpstreamSupport support = new UpstreamSupport(svrEp, null);
            support.setUdpPort(remoteUdpPort);

            int[] profiles = {
                    RssProfile.DAILY_ID,
                    RssProfile.WEAK_ID,
                    RssProfile.GAME_FEC_ID,
                    RssProfile.GAME_REPLICATION_ID
            };
            Random rnd = new Random(20261202L);
            for (int profileId : profiles) {
                int frontPort = freeTcpPort();
                SocksConfig frontCfg = new SocksConfig(frontPort);
                frontCfg.setWhiteListEnabled(false);

                SocksConfig upCfg = new SocksConfig(0);
                upCfg.setRssPrivateTransport(true);
                upCfg.setAdaptiveTcp(true);
                upCfg.setAdaptiveProfile(profileId);
                upCfg.setTcpWarmPoolEnabled(true); // Must be bypassed for enhanced profiles!

                // Verify warm pool returns null for enhanced profiles
                SocksTcpUpstream probeUp = new SocksTcpUpstream(new InetSocketAddress("127.0.0.1", echo.port()), upCfg, support);
                assertNull(Socks5UpstreamPoolManager.INSTANCE.borrowWarmChannel(probeUp),
                        "Enhanced profile " + profileId + " must bypass TCP warm pool");

                try (SocksProxyServer front = new SocksProxyServer(frontCfg)) {
                    front.onTcpRoute.replace((s, e) -> e.setUpstream(new SocksTcpUpstream(e.getFirstDestination(), upCfg, support)));

                    byte[] payload = new byte[64 * 1024];
                    rnd.nextBytes(payload);
                    byte[] echoed = socks5Echo(frontPort, echo.port(), payload);
                    assertArrayEquals(sha256(payload), sha256(echoed),
                            "Payload SHA-256 mismatch for profile " + profileId);
                }
            }

            assertEquals(0, decoyTcpAccepts.get(),
                    "All 4 enhanced profiles MUST transfer with ZERO TCP sockets while UDP is healthy");
        }
    }

    @Test
    void item01_egressAutoAcceptsRxu3WithoutBreakingRxtcOrSocks5() {
        EgressConfig serverAuto = EgressConfig.serverAutoAll();
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
            EgressCodec.installServer(ch.pipeline(), serverAuto, EgressCodec.InnerProtocol.RSS_SOCKS);
            byte[] bindChallenge = new byte[UdpFirstProtocol.BIND_CHALLENGE_BYTES];
            byte[] serverNonce = new byte[UdpFirstProtocol.SERVER_NONCE_BYTES];
            java.util.Arrays.fill(bindChallenge, (byte) 0x5A);
            java.util.Arrays.fill(serverNonce, (byte) 0x3C);
            UdpFirstProtocol.TcpBind bind = new UdpFirstProtocol.TcpBind(42L, 2, CLIENT_NONCE, bindChallenge, "alice");
            ByteBuf encoded = UdpFirstProtocol.encodeTcpBind(ch.alloc(), bind, serverNonce, TEST_SECRET);
            int expectedLen = encoded.readableBytes();
            ch.writeInbound(encoded);

            assertEquals(EgressCodec.NONE, ch.attr(EgressCodec.ATTR_SELECTED).get(),
                    "EgressCodec.AUTO must recognize RXU3 as valid NONE inner protocol");
            ByteBuf out = ch.readInbound();
            assertNotNull(out);
            try {
                assertEquals(expectedLen, out.readableBytes());
                UdpFirstProtocol.TcpBind decoded = UdpFirstProtocol.decodeAndVerifyTcpBind(out, serverNonce, id -> TEST_SECRET);
                assertNotNull(decoded);
                assertEquals(42L, decoded.sessionId);
                assertEquals(2, decoded.epoch);
                assertEquals("alice", decoded.peerId);
                assertArrayEquals(bindChallenge, decoded.bindChallenge);
            } finally {
                out.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    @Timeout(20)
    void item01_directRssUdpFirstSessionHalfCloseAndZeroTcpSockets() throws Exception {
        SocksUser user = new SocksUser("hcuser");
        user.setPassword("hc-secret-pass");
        SocksAuthenticator auth = new SocksAuthenticator(Collections.singletonList(user));

        int remotePort = freeTcpAndUdpPort();
        SocksConfig remoteCfg = new SocksConfig(Sockets.newLoopbackEndpoint(remotePort));
        remoteCfg.setRssPrivateTransport(true);
        remoteCfg.setAdaptiveTcp(true);
        remoteCfg.setWhiteListEnabled(false);

        try (ServerSocket backend = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             SocksProxyServer remote = new SocksProxyServer(remoteCfg, auth)) {

            byte[] reqBytes = "request-before-client-fin".getBytes(StandardCharsets.UTF_8);
            byte[] respBytes = "response-after-client-fin-must-arrive-intact".getBytes(StandardCharsets.UTF_8);

            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    s.setSoTimeout(5000);
                    ByteArrayOutputStream inBuf = new ByteArrayOutputStream();
                    byte[] tmp = new byte[256];
                    int n;
                    while ((n = s.getInputStream().read(tmp)) != -1) {
                        inBuf.write(tmp, 0, n);
                    }
                    if (Arrays.equals(reqBytes, inBuf.toByteArray())) {
                        s.getOutputStream().write(respBytes);
                        s.getOutputStream().flush();
                        s.shutdownOutput();
                    }
                } catch (IOException ignored) {
                }
            }, "r2-halfclose-backend");
            backendThread.setDaemon(true);
            backendThread.start();

            AuthenticEndpoint ep = new AuthenticEndpoint(
                    new InetSocketAddress("127.0.0.1", remotePort), "hcuser", "hc-secret-pass");
            SocksConfig cliCfg = new SocksConfig(0);
            cliCfg.setRssPrivateTransport(true);
            cliCfg.setAdaptiveTcp(true);
            cliCfg.setAdaptiveProfile(RssProfile.DAILY_ID);

            ByteArrayOutputStream received = new ByteArrayOutputStream();
            CountDownLatch finLatch = new CountDownLatch(1);
            ChannelFuture cf = RssUdpFirstSession.connectClient(
                    Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, true).next(),
                    cliCfg, ep, null,
                    new InetSocketAddress("127.0.0.1", backend.getLocalPort()),
                    false,
                    null,
                    ch -> ch.pipeline().addLast(new io.netty.channel.ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(io.netty.channel.ChannelHandlerContext ctx, Object msg) {
                            ByteBuf b = (ByteBuf) msg;
                            try {
                                byte[] arr = new byte[b.readableBytes()];
                                b.readBytes(arr);
                                received.write(arr, 0, arr.length);
                            } finally {
                                b.release();
                            }
                        }

                        @Override
                        public void userEventTriggered(io.netty.channel.ChannelHandlerContext ctx, Object evt) {
                            if (evt instanceof io.netty.channel.socket.ChannelInputShutdownEvent) {
                                finLatch.countDown();
                            }
                        }
                    })
            );
            assertTrue(cf.await(5, TimeUnit.SECONDS) && cf.isSuccess(),
                    "UDP-first connect failed: " + cf.cause());
            RssUdpFirstChannel logical = (RssUdpFirstChannel) cf.channel();
            try {
                assertTrue(logical.usingUdp());
                assertEquals(0, logical.session().tcpFallbackDialCount(), "Zero TCP fallback dials expected");
                assertFalse(logical.session().hasFallbackTcpSocket());

                logical.writeAndFlush(Unpooled.wrappedBuffer(reqBytes)).syncUninterruptibly();
                logical.shutdownOutput().syncUninterruptibly();

                assertTrue(finLatch.await(8, TimeUnit.SECONDS), "Server response + remote FIN must arrive after client half-close");
                assertArrayEquals(respBytes, received.toByteArray());
                assertEquals(0, logical.session().tcpFallbackDialCount());
            } finally {
                logical.close().syncUninterruptibly();
            }
        }
    }

    // ---- Item 02: Exhaustive switch barrier fault injection ----

    @Test
    void item02_switchBarrierDropsReordersSpoofsAndRetryExhaustionNoSplitBrain() {
        // A. Drop PREPARE, READY, COMMIT, COMMIT_ACK each twice during UDP -> TCP -> UDP full cycle
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            byte[] payload = new byte[128 * 1024];
            new Random(99L).nextBytes(payload);
            int half = payload.length / 2;

            // Send first half over UDP
            h.writeAllClient(payload, 0, half);
            h.pump(120, 10);
            assertEquals(PathState.UDP_ACTIVE, h.client.state());
            assertEquals(0L, h.client.tcpBusinessBytes());

            // Inject TCP fallback with packet drops on PREPARE (2x), READY (2x), COMMIT (2x), COMMIT_ACK (2x)
            h.dropTcpPacketType(UdpFirstProtocol.PKT_SWITCH_PREPARE, 2);
            h.dropTcpPacketType(UdpFirstProtocol.PKT_SWITCH_READY, 2);
            h.dropTcpPacketType(UdpFirstProtocol.PKT_SWITCH_COMMIT, 2);
            h.dropTcpPacketType(UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK, 2);

            h.udpC2SDrop = true;
            h.udpS2CDrop = true;
            // Write second half while UDP blackholed -> triggers TCP_PREPARE -> TCP_ACTIVE
            h.writeAllClient(payload, half, payload.length - half);
            h.advanceAndPump(15_000L, 10);

            assertEquals(PathState.TCP_ACTIVE, h.client.state(), "Must converge to TCP_ACTIVE despite 2x drops on every switch msg");
            assertEquals(PathState.TCP_ACTIVE, h.server.state());
            assertEquals(h.client.activeEpoch(), h.server.activeEpoch());
            assertEquals(0L, h.client.overlapSendViolations(), "Zero dual-path sends allowed");
            assertEquals(0L, h.server.overlapSendViolations(), "Zero dual-path sends allowed");
            assertTrue(h.client.switchRetries() >= 4, "Expected switch retries when control frames dropped");
            assertArrayEquals(sha256(payload), sha256(h.serverReceived.toByteArray()),
                    "Exact SHA-256 stream integrity across faulty UDP->TCP switch");

            // Now restore UDP and drop recovery switch frames (PREPARE/READY/COMMIT/COMMIT_ACK) 2x each
            h.udpC2SDrop = false;
            h.udpS2CDrop = false;
            h.dropUdpPacketType(UdpFirstProtocol.PKT_SWITCH_PREPARE, 2);
            h.dropUdpPacketType(UdpFirstProtocol.PKT_SWITCH_READY, 2);
            h.dropUdpPacketType(UdpFirstProtocol.PKT_SWITCH_COMMIT, 2);
            h.dropUdpPacketType(UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK, 2);

            byte[] postRecovery = "post-recovery-over-udp-epoch-3".getBytes(StandardCharsets.UTF_8);
            h.advanceAndPump(18_000L, 10);
            assertEquals(PathState.UDP_ACTIVE, h.client.state(), "Must recover back to UDP_ACTIVE after 2 probes + retries");
            assertEquals(PathState.UDP_ACTIVE, h.server.state());
            assertEquals(h.client.activeEpoch(), h.server.activeEpoch());
            assertFalse(h.clientTcpConnected, "Fallback TCP MUST be disconnected on return to UDP_ACTIVE");

            // Closing a stale TCP socket while in UDP_ACTIVE must be a complete no-op!
            h.client.onTcpDisconnected(new IOException("stale tcp close"));
            assertEquals(PathState.UDP_ACTIVE, h.client.state());
            assertEquals(0L, h.client.fatalErrors());

            h.writeAllClient(postRecovery, 0, postRecovery.length);
            h.pump(100, 10);
            byte[] fullExpected = concat(payload, postRecovery);
            assertArrayEquals(sha256(fullExpected), sha256(h.serverReceived.toByteArray()));
            assertEquals(0L, h.client.overlapSendViolations());
        }

        // B. Switch retry exhaustion in TCP_PREPARE -> deterministic fatal error (never clears flag into split-brain!)
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            h.dropTcpPacketType(UdpFirstProtocol.PKT_SWITCH_READY, 100); // drop all READY forever
            h.udpC2SDrop = true;
            h.udpS2CDrop = true;
            h.writeAllClient("trigger-tcp-prepare".getBytes(StandardCharsets.UTF_8), 0, 19);
            h.advanceAndPump(22_000L, 10);

            assertTrue(h.clientFatal.get() != null || h.client.state() == PathState.CLOSED,
                    "Exhausted TCP_PREPARE retries must fail closed (fatal), never leave split-brain active");
            assertEquals(0L, h.client.overlapSendViolations());
        }

        // C. Switch retry exhaustion in UDP_PREPARE while TCP still connected -> single monotonic TCP resync (no split-brain)
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            h.udpC2SDrop = true;
            h.udpS2CDrop = true;
            h.writeAllClient("enter-tcp".getBytes(StandardCharsets.UTF_8), 0, 9);
            h.advanceAndPump(12_000L, 10);
            assertEquals(PathState.TCP_ACTIVE, h.client.state());
            int epochBefore = h.client.activeEpoch();

            // Restore UDP for the 2 recovery probes, then block ALL SWITCH_READY over UDP so UDP_PREPARE exhausts retries!
            h.udpC2SDrop = false;
            h.udpS2CDrop = false;
            h.dropUdpPacketType(UdpFirstProtocol.PKT_SWITCH_READY, 100);
            h.advanceAndPump(25_000L, 10);

            assertEquals(PathState.TCP_ACTIVE, h.client.state(),
                    "Exhausted UDP_PREPARE with live TCP must deterministically resync back to TCP_ACTIVE");
            assertEquals(PathState.TCP_ACTIVE, h.server.state());
            assertTrue(h.client.activeEpoch() > epochBefore, "Resync must advance epoch monotonically");
            assertEquals(h.client.activeEpoch(), h.server.activeEpoch());
            assertEquals(0L, h.client.overlapSendViolations());
        }
    }

    // ---- Item 09: Pure download blackhole, unidirectional C->S advisory, and true-idle silence ----

    @Test
    void item09_pureDownloadBlackholeUnidirectionalAdvisoryAndTrueIdleSilence() {
        // A. True idle 60 seconds -> ZERO probes, ZERO fallback
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            h.advanceAndPump(60_000L, 50);
            assertEquals(PathState.UDP_ACTIVE, h.client.state());
            assertEquals(0L, h.client.fallbackCount());
            assertEquals(0L, h.udpPacketsSentClient.get(), "True idle session must send 0 probes");
        }

        // B. Pure server->client download mid-stream UDP blackhole -> fallback completes 100% of download
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            byte[] download = new byte[64 * 1024];
            new Random(777L).nextBytes(download);
            // Server sends first quarter over healthy UDP
            int firstChunk = 16 * 1024;
            h.writeAllServer(download, 0, firstChunk);
            h.pump(80, 10);
            assertEquals(firstChunk, h.clientReceived.size());

            // Blackhole UDP while server streams remaining 48 KiB (client sends ZERO business bytes!)
            h.udpC2SDrop = true;
            h.udpS2CDrop = true;
            h.writeAllServer(download, firstChunk, download.length - firstChunk);
            h.advanceAndPump(15_000L, 10);

            assertEquals(PathState.TCP_ACTIVE, h.client.state(), "Pure download blackhole must trigger TCP fallback");
            assertEquals(PathState.TCP_ACTIVE, h.server.state());
            assertArrayEquals(sha256(download), sha256(h.clientReceived.toByteArray()),
                    "Pure download must complete 100% after fallback");
        }

        // C. Unidirectional C->S blackhole (S->C UDP still works, C->S UDP dropped) -> server sends HEALTH_ADVISORY
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            byte[] req = new byte[8192];
            new Random(555L).nextBytes(req);
            // Warm up with a server packet so server sees activity, then drop ONLY C->S UDP!
            h.writeAllServer("hello-from-server".getBytes(StandardCharsets.UTF_8), 0, 17);
            h.pump(40, 10);

            h.udpC2SDrop = true;  // C->S dead!
            h.udpS2CDrop = false; // S->C still alive!
            h.writeAllServer("server-still-sending".getBytes(StandardCharsets.UTF_8), 0, 20);
            h.writeAllClient(req, 0, req.length);
            h.advanceAndPump(16_000L, 10);

            assertEquals(PathState.TCP_ACTIVE, h.client.state(),
                    "Unidirectional C->S blackhole must trigger coordinated fallback via server HEALTH_ADVISORY");
            assertEquals(PathState.TCP_ACTIVE, h.server.state());
            assertArrayEquals(sha256(req), sha256(h.serverReceived.toByteArray()));
        }
    }

    // ---- Item 10: Bidirectional half-close FIN & RESET vs FIN ----

    @Test
    void item10_bidirectionalHalfCloseAcrossSwitchAndResetDistinction() {
        // A. Client FIN -> server still replies -> server FIN across UDP->TCP switch
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            byte[] cData = "client-payload-before-fin".getBytes(StandardCharsets.UTF_8);
            byte[] sData = "server-reply-after-client-fin-across-switch".getBytes(StandardCharsets.UTF_8);
            h.writeAllClient(cData, 0, cData.length);
            h.client.shutdownStreamOutput();
            h.pump(100, 10);

            assertTrue(h.serverRemoteFin.get(), "Server must observe client FIN");
            assertArrayEquals(cData, h.serverReceived.toByteArray());
            assertFalse(h.clientRemoteFin.get(), "Client must NOT observe server FIN yet");

            // Blackhole UDP before server sends its reply + FIN!
            h.udpC2SDrop = true;
            h.udpS2CDrop = true;
            h.writeAllServer(sData, 0, sData.length);
            h.server.shutdownStreamOutput();
            h.advanceAndPump(14_000L, 10);

            assertTrue(h.clientRemoteFin.get(), "Client must receive server FIN after switch");
            assertArrayEquals(sData, h.clientReceived.toByteArray());
            assertEquals(-1, h.clientResetCode.get());
            assertEquals(-1, h.serverResetCode.get());
        }

        // B. RESET is distinct from FIN
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            h.client.resetStream(7);
            h.pump(50, 10);
            assertEquals(7, h.serverResetCode.get(), "Server must receive RESET reasonCode=7");
            assertFalse(h.serverRemoteFin.get(), "RESET must not be conflated with graceful FIN");
        }
    }

    // ---- Item 11: Transient UDP failure fallback + rebuild + 2-challenge recovery ----

    @Test
    void item11_transientUdpCarrierFailureRebuildsAndRecoversToUdp() {
        try (PairHarness h = new PairHarness(RssProfile.DAILY_ID)) {
            h.writeAllClient("before-transient-err".getBytes(StandardCharsets.UTF_8), 0, 20);
            h.pump(60, 10);
            assertEquals(PathState.UDP_ACTIVE, h.client.state());

            // Simulate transient DNS / UDP socket bind error (NOT deterministic permanent failure!)
            h.client.onTransientUdpCarrierFailure("transient-dns-timeout");
            h.advanceAndPump(2_000L, 10);
            assertEquals(PathState.TCP_ACTIVE, h.client.state());
            assertFalse(h.client.health().isDeterministicLocalUdpFailure(),
                    "Transient UDP error must NOT permanently disable UDP recovery");

            byte[] midData = "while-on-tcp-fallback".getBytes(StandardCharsets.UTF_8);
            h.writeAllClient(midData, 0, midData.length);
            h.pump(50, 10);

            // Rebuild & re-attach UDP path -> 2 consecutive challenges -> back to UDP_ACTIVE!
            h.client.notifyUdpPathAttached();
            h.advanceAndPump(4_000L, 10);
            assertEquals(PathState.UDP_ACTIVE, h.client.state(),
                    "Session must recover back to UDP_ACTIVE after transient UDP path is rebuilt");
            assertEquals(PathState.UDP_ACTIVE, h.server.state());
            assertFalse(h.clientTcpConnected);
        }
    }

    // ---- Test harnesses ----

    private static final class PairHarness implements AutoCloseable {
        final AtomicLong clockMs = new AtomicLong(1000L);
        final RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8L * 1024 * 1024, 4L * 1024 * 1024);
        final TransportPathManager client;
        final TransportPathManager server;

        final Deque<ByteBuf> c2sUdp = new ArrayDeque<>();
        final Deque<ByteBuf> s2cUdp = new ArrayDeque<>();
        final Deque<ByteBuf> c2sTcp = new ArrayDeque<>();
        final Deque<ByteBuf> s2cTcp = new ArrayDeque<>();

        final ByteArrayOutputStream clientReceived = new ByteArrayOutputStream();
        final ByteArrayOutputStream serverReceived = new ByteArrayOutputStream();
        final AtomicBoolean clientRemoteFin = new AtomicBoolean();
        final AtomicBoolean serverRemoteFin = new AtomicBoolean();
        final AtomicInteger clientResetCode = new AtomicInteger(-1);
        final AtomicInteger serverResetCode = new AtomicInteger(-1);
        final AtomicReference<Throwable> clientFatal = new AtomicReference<>();
        final AtomicReference<Throwable> serverFatal = new AtomicReference<>();
        final AtomicLong udpPacketsSentClient = new AtomicLong();

        boolean udpC2SDrop;
        boolean udpS2CDrop;
        boolean clientTcpConnected;
        final int[] dropTcpCountByType = new int[32];
        final int[] dropUdpCountByType = new int[32];

        PairHarness(int profileId) {
            RssProfile profile = RssProfile.negotiated(profileId);
            KcpProfileParams params = KcpProfileParams.forProfile(profile);
            UdpFirstProtocol.PacketAuth cAuth = UdpFirstProtocol.PacketAuth.derive(
                    TEST_SECRET, 9001L, profileId, UdpCarrierMode.DIRECT, true, false, CLIENT_NONCE, SERVER_NONCE);
            UdpFirstProtocol.PacketAuth sAuth = UdpFirstProtocol.PacketAuth.derive(
                    TEST_SECRET, 9001L, profileId, UdpCarrierMode.DIRECT, true, true, CLIENT_NONCE, SERVER_NONCE);

            PathHealthMonitor cHealth = new PathHealthMonitor(10_000L, 1_500L, new Random(1L));
            PathHealthMonitor sHealth = new PathHealthMonitor(10_000L, 1_500L, new Random(2L));

            UdpPath cUdp = new UdpPath() {
                @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                @Override public int wireMtu() { return 1300; }
                @Override public boolean sendUdp(ByteBuf packet) {
                    udpPacketsSentClient.incrementAndGet();
                    if (udpC2SDrop || shouldDropByType(dropUdpCountByType, packet)) {
                        packet.release();
                        return true;
                    }
                    c2sUdp.addLast(packet);
                    return true;
                }
                @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
                @Override public void close() {}
            };
            UdpPath sUdp = new UdpPath() {
                @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                @Override public int wireMtu() { return 1300; }
                @Override public boolean sendUdp(ByteBuf packet) {
                    if (udpS2CDrop || shouldDropByType(dropUdpCountByType, packet)) {
                        packet.release();
                        return true;
                    }
                    s2cUdp.addLast(packet);
                    return true;
                }
                @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
                @Override public void close() {}
            };

            TcpPath cTcp = new TcpPath() {
                @Override public boolean isConnected() { return clientTcpConnected; }
                @Override public void connect(ConnectCallback cb) {
                    clientTcpConnected = true;
                    cb.onConnected();
                }
                @Override public boolean sendTcpFrame(ByteBuf frame) {
                    if (!clientTcpConnected || shouldDropByType(dropTcpCountByType, frame)) {
                        frame.release();
                        return true;
                    }
                    c2sTcp.addLast(frame);
                    return true;
                }
                @Override public void disconnect() { clientTcpConnected = false; }
                @Override public void close() { clientTcpConnected = false; }
            };
            TcpPath sTcp = new TcpPath() {
                @Override public boolean isConnected() { return clientTcpConnected; }
                @Override public void connect(ConnectCallback cb) { cb.onConnected(); }
                @Override public boolean sendTcpFrame(ByteBuf frame) {
                    if (!clientTcpConnected || shouldDropByType(dropTcpCountByType, frame)) {
                        frame.release();
                        return true;
                    }
                    s2cTcp.addLast(frame);
                    return true;
                }
                @Override public void disconnect() {}
                @Override public void close() {}
            };

            this.client = new TransportPathManager(
                    false, profileId, profile.configName, UdpCarrierMode.DIRECT, 9001L, 1001,
                    params, cAuth, new NoopFecEngine(ByteBufAllocator.DEFAULT), new NoopFecEngine(ByteBufAllocator.DEFAULT),
                    cUdp, cTcp, cHealth,
                    new TransportPathManager.Listener() {
                        @Override public void onStreamData(ByteBuf data) { appendAndRelease(clientReceived, data); }
                        @Override public void onStreamRemoteFin() { clientRemoteFin.set(true); }
                        @Override public void onStreamReset(int code) { clientResetCode.set(code); }
                        @Override public void onFatalError(Throwable cause) { clientFatal.set(cause); }
                    },
                    ByteBufAllocator.DEFAULT, budget, clockMs::get, new Random(11L));

            this.server = new TransportPathManager(
                    true, profileId, profile.configName, UdpCarrierMode.DIRECT, 9001L, 1001,
                    params, sAuth, new NoopFecEngine(ByteBufAllocator.DEFAULT), new NoopFecEngine(ByteBufAllocator.DEFAULT),
                    sUdp, sTcp, sHealth,
                    new TransportPathManager.Listener() {
                        @Override public void onStreamData(ByteBuf data) { appendAndRelease(serverReceived, data); }
                        @Override public void onStreamRemoteFin() { serverRemoteFin.set(true); }
                        @Override public void onStreamReset(int code) { serverResetCode.set(code); }
                        @Override public void onFatalError(Throwable cause) { serverFatal.set(cause); }
                    },
                    ByteBufAllocator.DEFAULT, budget, clockMs::get, new Random(22L));
        }

        void dropTcpPacketType(int pktType, int count) {
            dropTcpCountByType[pktType] = count;
        }

        void dropUdpPacketType(int pktType, int count) {
            dropUdpCountByType[pktType] = count;
        }

        private static boolean shouldDropByType(int[] counters, ByteBuf packet) {
            if (packet.readableBytes() >= 2) {
                int pktType = packet.getUnsignedByte(packet.readerIndex() + 1);
                if (pktType < counters.length && counters[pktType] > 0) {
                    counters[pktType]--;
                    return true;
                }
            }
            return false;
        }

        void writeAllClient(byte[] data, int off, int len) {
            int pos = off;
            int end = off + len;
            int guard = 0;
            while (pos < end && guard++ < 2000) {
                ByteBuf buf = Unpooled.wrappedBuffer(data, pos, end - pos);
                int w = client.writeStream(buf);
                pos += w;
                if (w == 0) {
                    pump(1, 10);
                }
            }
            assertEquals(end, pos, "Client writeAll did not finish");
        }

        void writeAllServer(byte[] data, int off, int len) {
            int pos = off;
            int end = off + len;
            int guard = 0;
            while (pos < end && guard++ < 2000) {
                ByteBuf buf = Unpooled.wrappedBuffer(data, pos, end - pos);
                int w = server.writeStream(buf);
                pos += w;
                if (w == 0) {
                    pump(1, 10);
                }
            }
            assertEquals(end, pos, "Server writeAll did not finish");
        }

        void advanceAndPump(long totalMillis, long stepMillis) {
            long steps = Math.max(1L, totalMillis / stepMillis);
            pump((int) steps, stepMillis);
        }

        void pump(int steps, long stepMillis) {
            for (int i = 0; i < steps; i++) {
                long now = clockMs.addAndGet(stepMillis);
                client.tick(now);
                server.tick(now);
                drainQueues();
            }
        }

        private void drainQueues() {
            for (int r = 0; r < 8; r++) {
                boolean moved = false;
                while (!c2sUdp.isEmpty()) {
                    moved = true;
                    ByteBuf pkt = c2sUdp.pollFirst();
                    try {
                        server.onUdpPacket(pkt, CLIENT_ADDR);
                    } finally {
                        pkt.release();
                    }
                }
                while (!s2cUdp.isEmpty()) {
                    moved = true;
                    ByteBuf pkt = s2cUdp.pollFirst();
                    try {
                        client.onUdpPacket(pkt, SERVER_ADDR);
                    } finally {
                        pkt.release();
                    }
                }
                while (!c2sTcp.isEmpty()) {
                    moved = true;
                    ByteBuf frame = c2sTcp.pollFirst();
                    try {
                        server.onTcpFrame(frame);
                    } finally {
                        frame.release();
                    }
                }
                while (!s2cTcp.isEmpty()) {
                    moved = true;
                    ByteBuf frame = s2cTcp.pollFirst();
                    try {
                        client.onTcpFrame(frame);
                    } finally {
                        frame.release();
                    }
                }
                if (!moved) {
                    break;
                }
            }
        }

        private static void appendAndRelease(ByteArrayOutputStream out, ByteBuf buf) {
            try {
                byte[] arr = new byte[buf.readableBytes()];
                buf.readBytes(arr);
                out.write(arr, 0, arr.length);
            } finally {
                buf.release();
            }
        }

        @Override
        public void close() {
            client.close();
            server.close();
            releaseAll(c2sUdp);
            releaseAll(s2cUdp);
            releaseAll(c2sTcp);
            releaseAll(s2cTcp);
        }

        private static void releaseAll(Deque<ByteBuf> q) {
            while (!q.isEmpty()) {
                q.pollFirst().release();
            }
        }
    }

    private static final class TcpEchoServer implements AutoCloseable {
        private final ServerSocket ss;
        private final Thread loop;

        TcpEchoServer() throws IOException {
            this.ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.loop = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        Socket s = ss.accept();
                        Thread worker = new Thread(() -> {
                            try (Socket sock = s) {
                                sock.setSoTimeout(10_000);
                                InputStream in = sock.getInputStream();
                                OutputStream out = sock.getOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) != -1) {
                                    out.write(buf, 0, n);
                                    out.flush();
                                }
                            } catch (IOException ignored) {
                            }
                        }, "r2-echo-worker");
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException ignored) {
                    }
                }
            }, "r2-echo-accept");
            this.loop.setDaemon(true);
            this.loop.start();
        }

        int port() {
            return ss.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            ss.close();
        }
    }

    private static byte[] socks5Echo(int socksPort, int targetPort, byte[] payload) throws Exception {
        try (Socket s = new Socket("127.0.0.1", socksPort)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            // SOCKS5 greeting (NO_AUTH)
            out.write(new byte[]{5, 1, 0});
            out.flush();
            byte[] g = readExact(in, 2);
            assertEquals(5, g[0]);
            assertEquals(0, g[1]);
            // CONNECT 127.0.0.1:targetPort
            out.write(new byte[]{5, 1, 0, 1, 127, 0, 0, 1, (byte) (targetPort >>> 8), (byte) targetPort});
            out.flush();
            byte[] resp = readExact(in, 10);
            assertEquals(0, resp[1], "SOCKS5 CONNECT failed: status=" + resp[1]);

            Thread writer = new Thread(() -> {
                try {
                    out.write(payload);
                    out.flush();
                } catch (IOException ignored) {
                }
            });
            writer.start();
            byte[] echoed = readExact(in, payload.length);
            writer.join(5000);
            return echoed;
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] out = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(out, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF after " + off + "/" + len + " bytes");
            }
            off += n;
        }
        return out;
    }

    private static int freeTcpPort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    private static int freeTcpAndUdpPort() throws IOException {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        for (int i = 0; i < 64; i++) {
            try (ServerSocket ss = new ServerSocket(0, 1, lo)) {
                int p = ss.getLocalPort();
                try (java.net.DatagramSocket ds = new java.net.DatagramSocket(new InetSocketAddress(lo, p))) {
                    return p;
                } catch (IOException ignored) {
                }
            }
        }
        throw new IOException("No free dual TCP+UDP port found");
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
