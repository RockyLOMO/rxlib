package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.bean.FlagsEnum;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RpcClientConfig;
import org.rx.net.rpc.RpcServerConfig;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcCapabilities;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.TcpServerConfig;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.rx.core.Sys.toJsonString;

public class R5GfwCleanupEgressAndFastRpcTest {

    private static int freePort() throws Exception {
        for (int i = 0; i < 256; i++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(10000, 48000);
            ServerSocket s = new ServerSocket();
            java.net.DatagramSocket udp = new java.net.DatagramSocket(null);
            try {
                s.bind(new InetSocketAddress(port));
                udp.setReuseAddress(false);
                udp.bind(new InetSocketAddress(port));
                return port;
            } catch (java.net.SocketException ignored) {
            } finally {
                try {
                    udp.close();
                } catch (Throwable ignored) {
                }
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }
        throw new IllegalStateException("No free TCP+UDP port");
    }

    @Test
    void transportFlagsRemovesGfwAndExplicitlyRejectsRetiredBit0x4000() {
        for (TransportFlags f : TransportFlags.values()) {
            assertNotEquals("GFW", f.name(), "GFW enum constant must be removed");
            assertEquals(0, f.getValue() & TransportFlags.RETIRED_GFW_BIT,
                    "Retired bit 0x4000 must never be reused by " + f.name());
        }
        assertEquals(0, TransportFlags.NONE.getValue());
        assertEquals(1, TransportFlags.COMPRESS_READ.getValue());
        assertEquals(1 << 1, TransportFlags.COMPRESS_WRITE.getValue());
        assertEquals(1 << 2, TransportFlags.CIPHER_READ.getValue());
        assertEquals(1 << 3, TransportFlags.CIPHER_WRITE.getValue());
        assertEquals(1 << 12, TransportFlags.TLS.getValue());
        assertEquals(1 << 15, TransportFlags.RSS_PSK_AES.getValue());

        assertThrows(IllegalArgumentException.class,
                () -> FlagsEnum.valueOf(TransportFlags.class, TransportFlags.RETIRED_GFW_BIT));
        assertThrows(IllegalArgumentException.class,
                () -> FlagsEnum.valueOf(TransportFlags.class,
                        TransportFlags.RETIRED_GFW_BIT | TransportFlags.COMPRESS_BOTH.getValue()));
        assertThrows(IllegalArgumentException.class,
                () -> FlagsEnum.valueOf(TransportFlags.class, "GFW"));
        assertThrows(IllegalArgumentException.class,
                () -> FlagsEnum.valueOf(TransportFlags.class, "GFW, COMPRESS_BOTH"));

        FlagsEnum<TransportFlags> valid = FlagsEnum.valueOf(TransportFlags.class,
                TransportFlags.COMPRESS_BOTH.getValue() | TransportFlags.CIPHER_BOTH.getValue());
        assertTrue(valid.has(TransportFlags.COMPRESS_BOTH));
        assertTrue(valid.has(TransportFlags.CIPHER_BOTH));
    }

    @Test
    void nonCoreSocketsPipelineCompressThenEncryptRoundTripWithoutGfw() {
        SocketConfig cfg = new SocketConfig();
        cfg.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags(TransportFlags.CIPHER_BOTH));

        EmbeddedChannel client = new EmbeddedChannel();
        EmbeddedChannel server = new EmbeddedChannel();
        try {
            Sockets.addTcpClientHandler(client, cfg);
            Sockets.addTcpServerHandler(server, cfg);

            byte[] payload = new byte[4096];
            Arrays.fill(payload, (byte) 'R');
            assertTrue(client.writeOutbound(Unpooled.wrappedBuffer(payload)));
            client.flushOutbound();

            ByteBuf wire = Unpooled.buffer();
            ByteBuf out;
            while ((out = client.readOutbound()) != null) {
                wire.writeBytes(out);
                out.release();
            }
            assertTrue(wire.readableBytes() > 0 && wire.readableBytes() < 1024,
                    "Compress-then-encrypt must compress repetitive 4KiB payload well below 1KiB: actual=" + wire.readableBytes());

            assertTrue(server.writeInbound(wire));
            ByteBuf decoded = Unpooled.buffer();
            ByteBuf in;
            while ((in = server.readInbound()) != null) {
                decoded.writeBytes(in);
                in.release();
            }
            byte[] got = new byte[decoded.readableBytes()];
            decoded.readBytes(got);
            decoded.release();
            assertArrayEquals(payload, got);
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    @Test
    void egressConfigIsSingleSourceOfTruthAcrossSocksUpstreamTransportAndNonSocksSockets() {
        EgressConfig customHttp = EgressConfig.clientHttpFixed("custom.example", "/api/custom");
        customHttp.setMaxBodyBytes(128 * 1024);
        customHttp.setHttpBodyEncoding(EgressCodec.HttpBodyEncoding.ZLIB_STORED);

        SocksConfig sc = new SocksConfig();
        sc.setEgressConfig(customHttp);
        assertEquals(EgressCodec.HTTP, sc.getEgressCodec());
        sc.setEgressCodec(EgressCodec.HTTP);
        assertEquals("custom.example", sc.effectiveClientEgressConfig().getHttpHost());
        assertEquals("/api/custom", sc.effectiveClientEgressConfig().getHttpPath());
        assertEquals(128 * 1024, sc.effectiveClientEgressConfig().getMaxBodyBytes());
        assertEquals(EgressCodec.HttpBodyEncoding.ZLIB_STORED, sc.effectiveClientEgressConfig().getHttpBodyEncoding());
        sc.effectiveClientEgressConfig().validateClient();

        UpstreamSupport up = new UpstreamSupport(new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080), "u", "p"), null);
        up.setEgressConfig(customHttp);
        assertEquals(EgressCodec.HTTP, up.getEgressCodec());
        up.setEgressCodec(EgressCodec.HTTP);
        assertEquals("custom.example", up.getEgressConfig().getHttpHost());
        assertEquals(128 * 1024, up.getEgressConfig().getMaxBodyBytes());
        assertThrows(IllegalArgumentException.class, () -> up.setEgressCodec(EgressCodec.AUTO));

        TransportConfig tc = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", 1080));
        tc.getTcpClientConfig().setEgressConfig(EgressConfig.client(EgressCodec.HTTP));
        // Before explicit top-level egress, falls back to tcpClientConfig.egressConfig
        assertEquals(EgressCodec.HTTP, tc.resolveEffectiveEgress(tc.getTcpClientConfig()).getTcpCodec());
        // Explicit NONE on TransportConfig must NOT be overridden by tcpClientConfig.egressConfig
        tc.setEgressConfig(EgressConfig.none());
        assertEquals(EgressCodec.NONE, tc.resolveEffectiveEgress(tc.getTcpClientConfig()).getTcpCodec());
        tc.setEgressConfig(customHttp);
        tc.setEgressCodec(EgressCodec.HTTP);
        assertEquals("custom.example", tc.effectiveEgressConfig().getHttpHost());
        tc.validateSecurity(false, false);

        // Non-SOCKS SocketConfig with null transportFlags + ZLIB_STORED must still install EgressCodec
        SocketConfig nonSocks = new SocketConfig();
        nonSocks.setTransportFlags(null);
        nonSocks.setEgressConfig(EgressConfig.client(EgressCodec.ZLIB_STORED));
        EmbeddedChannel chCli = new EmbeddedChannel();
        EmbeddedChannel chSvr = new EmbeddedChannel();
        try {
            Sockets.addTcpClientHandler(chCli, nonSocks);
            assertEquals(EgressCodec.ZLIB_STORED, chCli.attr(EgressCodec.ATTR_SELECTED).get());
            assertNotNull(chCli.pipeline().context(EgressCodec.INNER_ANCHOR));

            SocketConfig nonSocksSvr = new SocketConfig();
            nonSocksSvr.setTransportFlags(null);
            nonSocksSvr.setEgressConfig(EgressConfig.server(EgressCodec.ZLIB_STORED));
            Sockets.addTcpServerHandler(chSvr, nonSocksSvr);
            assertEquals(EgressCodec.ZLIB_STORED, chSvr.attr(EgressCodec.ATTR_SELECTED).get());
            assertNotNull(chSvr.pipeline().context(EgressCodec.INNER_ANCHOR));
        } finally {
            chCli.finishAndReleaseAll();
            chSvr.finishAndReleaseAll();
        }
    }

    @Test
    void remotingValidatesFastSecurityUpfrontEvenWithMinPoolSizeZeroAndRssSecretDerivationFailsClosed() throws Exception {
        int port = freePort();

        // Client poolMode(minPoolSize=0) with enableEncryption=true and empty secret MUST fail immediately at createFacade!
        RpcClientConfig<SocksRpcContract> badCli = RpcClientConfig.poolMode(new InetSocketAddress("127.0.0.1", port), 0, 2);
        badCli.getTransportConfig().setEnableAdaptiveUdp(false);
        badCli.getTransportConfig().setSecurityMode(SecurityMode.FAST);
        badCli.getTransportConfig().setEnableEncryption(true);
        badCli.getTransportConfig().setAuthSecret("");
        assertThrows(IllegalArgumentException.class, () -> Remoting.createFacade(SocksRpcContract.class, badCli));

        // Client statefulMode with enableEncryption=true and null secret MUST fail immediately at createFacade!
        RpcClientConfig<SocksRpcContract> badStateful = RpcClientConfig.statefulMode(new InetSocketAddress("127.0.0.1", port), 1);
        badStateful.getTransportConfig().setEnableAdaptiveUdp(false);
        badStateful.getTransportConfig().setEnableEncryption(true);
        badStateful.getTransportConfig().setAuthSecret(null);
        assertThrows(IllegalArgumentException.class, () -> Remoting.createFacade(SocksRpcContract.class, badStateful));

        // Server register with enableEncryption=true and missing secret MUST fail before bind!
        RpcServerConfig badSvr = new RpcServerConfig(new TcpServerConfig(port));
        badSvr.getTransportConfig().setEnableAdaptiveUdp(false);
        badSvr.getTransportConfig().setEnableEncryption(true);
        assertThrows(IllegalArgumentException.class, () -> Remoting.register(new Object(), badSvr));

        // SecurityMode.NONE + enableEncryption=true rejected!
        TransportConfig conflict = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", port));
        conflict.setSecurityMode(SecurityMode.NONE);
        assertThrows(IllegalArgumentException.class, () -> conflict.setEnableEncryption(true));

        // RssSupport.resolveRpcAuthSecret fails closed on empty credentials and never returns raw password or public rtoken
        assertThrows(IllegalArgumentException.class, () -> RssSupport.resolveRpcAuthSecret("   ", "u", "secret"));
        assertThrows(IllegalArgumentException.class, () -> RssSupport.resolveRpcAuthSecret(null, "u", ""));
        String derived = RssSupport.deriveRpcAuthSecret("u", "my-private-pass");
        assertNotEquals("my-private-pass", derived);
        assertNotEquals(SocksRpcContract.rpcToken(), derived);
        assertEquals(derived, RssSupport.deriveRpcAuthSecret("u", "my-private-pass"));
        assertNotEquals(derived, RssSupport.deriveRpcAuthSecret("u2", "my-private-pass"));
    }

    @Test
    @Timeout(30)
    void fastRssRpcE2EEnforcesEncryptionRejectsPlaintextWrongSecretReplayTamperAndSupportsAllEgressCodecs() throws Exception {
        int socksPort = freePort();
        int rpcPort = freePort();
        SocksConfig outConf = new SocksConfig(socksPort);
        RssServer.configureOutboundConfig(outConf, false);
        outConf.setWhiteListEnabled(false);
        outConf.setAdaptiveTcp(false);
        outConf.setRequiredTcpCipherPorts(new int[0]);
        outConf.setRequiredUdpCipherPorts(new int[0]);

        String secret = "r5-fast-rpc-secret-9f2a7c";
        SocksProxyServer outSvr = new SocksProxyServer(outConf);
        RpcServerConfig rpcServerCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, secret, "u", "p", EgressConfig.serverAutoAll());
        RssRpcApp rpcApp = new RssRpcApp(outSvr);
        TransportServer rpcServer = Remoting.register(rpcApp, rpcServerCfg);

        // Wire tap proxy to capture handshake/payload bytes and verify encryption + replay rejection
        CopyOnWriteArrayList<byte[]> capturedClientBytes = new CopyOnWriteArrayList<byte[]>();
        AtomicBoolean flipNextPayload = new AtomicBoolean(false);
        AtomicBoolean tapRunning = new AtomicBoolean(true);
        ServerSocket tapServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        int tapPort = tapServer.getLocalPort();
        Thread tapAccept = new Thread(() -> {
            while (tapRunning.get()) {
                try {
                    Socket inSock = tapServer.accept();
                    Thread bridge = new Thread(() -> {
                        try (Socket c = inSock; Socket s = new Socket("127.0.0.1", rpcPort)) {
                            Thread back = new Thread(() -> {
                                try {
                                    byte[] buf = new byte[4096];
                                    int n;
                                    while ((n = s.getInputStream().read(buf)) != -1) {
                                        c.getOutputStream().write(buf, 0, n);
                                        c.getOutputStream().flush();
                                    }
                                } catch (Exception ignored) {
                                }
                            });
                            back.setDaemon(true);
                            back.start();

                            ByteArrayOutputStream connBytes = new ByteArrayOutputStream();
                            byte[] buf = new byte[4096];
                            int n;
                            boolean flipped = false;
                            while ((n = c.getInputStream().read(buf)) != -1) {
                                if (connBytes.size() < 4096) {
                                    connBytes.write(buf, 0, Math.min(n, 4096 - connBytes.size()));
                                }
                                if (flipNextPayload.get() && !flipped && connBytes.size() > 80) {
                                    // Corrupt an AEAD ciphertext byte after handshake
                                    buf[n - 1] ^= 0x55;
                                    flipped = true;
                                }
                                s.getOutputStream().write(buf, 0, n);
                                s.getOutputStream().flush();
                            }
                            capturedClientBytes.add(connBytes.toByteArray());
                        } catch (Exception ignored) {
                        }
                    });
                    bridge.setDaemon(true);
                    bridge.start();
                } catch (Exception ignored) {
                }
            }
        });
        tapAccept.setDaemon(true);
        tapAccept.start();

        try {
            // 1. Authorized reliable Native UDP-first client works directly against RPC server
            TransportConfig directTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", rpcPort), secret, "r5-direct-udp");
            RpcClientConfig<SocksRpcContract> directCfg = RpcClientConfig.poolMode(directTc, 0, 2);
            directCfg.setRequestTimeoutMillis(3000);
            SocksRpcContract directFacade = Remoting.createFacade(SocksRpcContract.class, directCfg);
            try {
                assertTrue(Remoting.ping(directFacade, 3000), "Reliable Native UDP-first RPC ping must succeed");
                assertNotNull(directFacade.capabilities(SocksRpcContract.rpcToken()));
                assertFalse(rpcServer.sessions().isEmpty());
                rpcServer.sessions().values().forEach(sess -> {
                    assertTrue(sess.isAuthenticated(), "Server session must be authenticated");
                    assertTrue(sess.isEncrypted(), "Server session must be FAST AEAD encrypted");
                });
            } finally {
                directFacade.close();
            }

            // 2. Authorized reliable Native TCP fallback works across NONE, ZLIB_STORED, and HTTP against Server AUTO!
            for (EgressCodec egress : new EgressCodec[]{EgressCodec.NONE, EgressCodec.ZLIB_STORED, EgressCodec.HTTP}) {
                TransportConfig cliTc = RssSupport.buildRssRpcClientTransport(
                        new InetSocketAddress("127.0.0.1", tapPort), null, false, null, secret,
                        EgressConfig.client(egress), "r5-tcp-" + egress.name(), "pooled", "r5", 1L, null);
                cliTc.setUdpCarrierDisabled(true);
                RpcClientConfig<SocksRpcContract> cliCfg = RpcClientConfig.poolMode(cliTc, 0, 2);
                cliCfg.setRequestTimeoutMillis(3000);
                SocksRpcContract facade = Remoting.createFacade(SocksRpcContract.class, cliCfg);
                try {
                    assertTrue(Remoting.ping(facade, 3000), "Reliable Native RPC ping must succeed for egress=" + egress);
                    SocksRpcCapabilities caps = facade.capabilities(SocksRpcContract.rpcToken());
                    assertNotNull(caps);
                    assertFalse(rpcServer.sessions().isEmpty());
                    rpcServer.sessions().values().forEach(sess -> {
                        assertTrue(sess.isAuthenticated(), "Server session must be authenticated");
                        assertTrue(sess.isEncrypted(), "Server session must be FAST AEAD encrypted");
                    });
                } finally {
                    facade.close();
                }
            }

            // Wait briefly for tap bridges to flush captured bytes
            Thread.sleep(150);
            assertFalse(capturedClientBytes.isEmpty());
            byte[] tokenBytes = SocksRpcContract.rpcToken().getBytes(StandardCharsets.UTF_8);
            for (byte[] wire : capturedClientBytes) {
                assertFalse(containsBytes(wire, tokenBytes),
                        "Business rpcToken must NEVER appear in plaintext on FAST AEAD wire");
            }

            // 3. Legacy RXTC pure-TCP client MUST be rejected by strict RXU4 Native RSS RPC server!
            RpcClientConfig<SocksRpcContract> legacyRxtc = RpcClientConfig.poolMode(
                    new InetSocketAddress("127.0.0.1", rpcPort), 0, 1);
            legacyRxtc.setRequestTimeoutMillis(1500);
            legacyRxtc.getTransportConfig().setEnableAdaptiveUdp(false);
            legacyRxtc.getTransportConfig().setSecurityMode(SecurityMode.FAST);
            legacyRxtc.getTransportConfig().setEnableEncryption(true);
            legacyRxtc.getTransportConfig().setAuthSecret(secret);
            SocksRpcContract legacyFacade = Remoting.createFacade(SocksRpcContract.class, legacyRxtc);
            try {
                assertFalse(Remoting.ping(legacyFacade, 1500), "Legacy RXTC client must be rejected by Native RSS RPC server");
            } finally {
                legacyFacade.close();
            }

            // 4. Unencrypted client MUST be rejected (fail closed)
            RpcClientConfig<SocksRpcContract> plainCli = RpcClientConfig.poolMode(
                    new InetSocketAddress("127.0.0.1", rpcPort), 0, 1);
            plainCli.setRequestTimeoutMillis(1500);
            plainCli.getTransportConfig().setEnableAdaptiveUdp(false);
            plainCli.getTransportConfig().setEnableEncryption(false);
            plainCli.getTransportConfig().setAuthSecret(null);
            SocksRpcContract plainFacade = Remoting.createFacade(SocksRpcContract.class, plainCli);
            try {
                assertFalse(Remoting.ping(plainFacade, 1500), "Plaintext RPC client must be rejected by FAST server");
            } finally {
                plainFacade.close();
            }

            // 5. Wrong secret client MUST be rejected (fail closed)
            TransportConfig wrongTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", rpcPort), "wrong-secret-value", "r5-wrong");
            RpcClientConfig<SocksRpcContract> wrongCli = RpcClientConfig.poolMode(wrongTc, 0, 1);
            wrongCli.setRequestTimeoutMillis(1500);
            SocksRpcContract wrongFacade = Remoting.createFacade(SocksRpcContract.class, wrongCli);
            try {
                assertFalse(Remoting.ping(wrongFacade, 1500), "Wrong-secret RPC client must be rejected");
            } finally {
                wrongFacade.close();
            }

            // 6. Replaying captured first NONE handshake bytes MUST be rejected by replay cache!
            byte[] firstNoneWire = capturedClientBytes.get(0);
            assertTrue(firstNoneWire.length >= 60);
            try (Socket replay = new Socket("127.0.0.1", rpcPort)) {
                replay.setSoTimeout(1500);
                replay.getOutputStream().write(firstNoneWire, 0, Math.min(firstNoneWire.length, 256));
                replay.getOutputStream().flush();
                int r = replay.getInputStream().read();
                assertEquals(-1, r, "Replayed RXU4 handshake must be rejected and closed");
            }

            // 7. Mid-stream AEAD ciphertext tampering MUST fail closed!
            flipNextPayload.set(true);
            TransportConfig tamperTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", tapPort), null, false, null, secret,
                    EgressConfig.none(), "r5-tamper", "event", "r5", 1L, null);
            tamperTc.setUdpCarrierDisabled(true);
            tamperTc.getTcpClientConfig().setEnableReconnect(false);
            RpcClientConfig<SocksRpcContract> tamperCli = RpcClientConfig.statefulMode(tamperTc, 1);
            tamperCli.setRequestTimeoutMillis(1500);
            SocksRpcContract tamperFacade = Remoting.createFacade(SocksRpcContract.class, tamperCli);
            try {
                assertThrows(Exception.class, () -> tamperFacade.capabilities(SocksRpcContract.rpcToken()),
                        "Tampered AEAD ciphertext must close session and fail RPC");
            } finally {
                tamperFacade.close();
                flipNextPayload.set(false);
            }
        } finally {
            tapRunning.set(false);
            tapServer.close();
            rpcServer.close();
            outSvr.close();
        }
    }

    @Test
    @Timeout(20)
    void rssRpcAppResolveHostRejectsUnencryptedRpcSessions() throws Exception {
        int socksPort = freePort();
        int rpcPort = freePort();
        SocksProxyServer backSvr = new SocksProxyServer(new SocksConfig(socksPort));
        RpcServerConfig unencryptedServer = new RpcServerConfig(new TcpServerConfig(rpcPort));
        unencryptedServer.getTransportConfig().setEnableAdaptiveUdp(false);
        unencryptedServer.getTransportConfig().setEnableEncryption(false);
        unencryptedServer.getTransportConfig().setAuthSecret(null);

        TransportServer rpcServer = Remoting.register(new RssRpcApp(backSvr), unencryptedServer);
        RpcClientConfig<SocksRpcContract> clientCfg = RpcClientConfig.poolMode(
                new InetSocketAddress("127.0.0.1", rpcPort), 0, 1);
        clientCfg.setRequestTimeoutMillis(2000);
        clientCfg.getTransportConfig().setEnableAdaptiveUdp(false);
        SocksRpcContract facade = Remoting.createFacade(SocksRpcContract.class, clientCfg);
        try {
            Exception ex = assertThrows(Exception.class,
                    () -> facade.resolveHost(InetAddress.getLoopbackAddress(), "example.com"));
            assertTrue(ex.getMessage() != null && ex.getMessage().contains("FAST"),
                    "Unencrypted resolveHost must fail closed with FAST SecurityException: " + ex);
        } finally {
            facade.close();
            rpcServer.close();
            backSvr.close();
        }
    }

    @Test
    @Timeout(20)
    void pingUpstreamWithRpcMinSizeZeroDoesNotMarkHealthyServerDown() throws Exception {
        int socksPort = freePort();
        int rpcPort = freePort();
        SocksProxyServer backSvr = new SocksProxyServer(new SocksConfig(socksPort));
        String secret = "r5-min0-health-secret";
        RpcServerConfig serverCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, secret, "u", "p", EgressConfig.none());
        TransportServer rpcServer = Remoting.register(new RssRpcApp(backSvr), serverCfg);

        TransportConfig cliTc = RssSupport.buildRssRpcClientTransport(
                new InetSocketAddress("127.0.0.1", rpcPort), secret, "r5-min0-cli");
        RpcClientConfig<SocksRpcContract> clientCfg = RpcClientConfig.poolMode(cliTc, 0, 2);
        clientCfg.setRequestTimeoutMillis(2000);
        SocksRpcContract facade = Remoting.createFacade(SocksRpcContract.class, clientCfg);

        try {
            // Before any RPC call, minPoolSize=0 pool is not yet initialized; Remoting.isHealthy is false,
            // but RssUpstreamManager.pingUpstream must actively probe and report healthy=true!
            assertFalse(Remoting.isHealthy(facade));
            UpstreamSupport support = new UpstreamSupport(
                    new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", socksPort), "u", "p"), facade);
            assertTrue(RssUpstreamManager.pingUpstream(support),
                    "rpcMinSize=0 upstream must NOT be falsely marked DOWN while RPC server is reachable");

            // After closing server and facade idle client, ping must report false
            rpcServer.close();
            facade.close();
            assertFalse(RssUpstreamManager.pingUpstream(support));
        } finally {
            facade.close();
            rpcServer.close();
            backSvr.close();
        }
    }

    @Test
    void rssClientHotReloadChangeDetectorDetectsSensitiveAuthFieldsWithoutSerializingSecrets() {
        RssClientConf a = new RssClientConf();
        a.socksPwd = "s";
        a.rpcAuthSecret = "rpc-secret-v1";
        a.nodeService.authToken = "node-token-v1";
        RssClientConf.SocksServer sA = new RssClientConf.SocksServer(
                "up1", 1, new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080), "u", "p"));
        sA.rpcAuthSecret = "per-up-v1";
        a.socksServers = Collections.singletonList(sA);

        RssClientConf b = new RssClientConf();
        b.socksPwd = "s";
        b.rpcAuthSecret = "rpc-secret-v1";
        b.nodeService.authToken = "node-token-v1";
        RssClientConf.SocksServer sB = new RssClientConf.SocksServer(
                "up1", 1, new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080), "u", "p"));
        sB.rpcAuthSecret = "per-up-v1";
        b.socksServers = Collections.singletonList(sB);

        String json = toJsonString(a);
        assertFalse(json.contains("rpc-secret-v1"), "rpcAuthSecret must never be serialized into JSON/logs");
        assertFalse(json.contains("node-token-v1"), "nodeService.authToken must never be serialized into JSON/logs");
        assertFalse(json.contains("per-up-v1"), "upstream rpcAuthSecret must never be serialized into JSON/logs");

        assertFalse(RssClient.hasConfigChanged(a, b));

        b.nodeService.authToken = "node-token-v2";
        assertTrue(RssClient.hasConfigChanged(a, b), "Hot-reload must detect nodeService.authToken change");
        b.nodeService.authToken = "node-token-v1";

        b.rpcAuthSecret = "rpc-secret-v2";
        assertTrue(RssClient.hasConfigChanged(a, b), "Hot-reload must detect top-level rpcAuthSecret change");
        b.rpcAuthSecret = "rpc-secret-v1";

        sB.rpcAuthSecret = "per-up-v2";
        assertTrue(RssClient.hasConfigChanged(a, b), "Hot-reload must detect per-upstream rpcAuthSecret change");

        // TransportConfig.authSecret must never leak into JSON/Remoting config logs either
        TransportConfig tc = TransportConfig.pureTcpClient(new InetSocketAddress("127.0.0.1", 19901));
        tc.setAuthSecret("derived-transport-secret-xyz");
        assertFalse(toJsonString(tc).contains("derived-transport-secret-xyz"),
                "TransportConfig.authSecret must be excluded from JSON serialization/logs");
        assertFalse(tc.toString().contains("derived-transport-secret-xyz"),
                "TransportConfig.authSecret must be excluded from toString()");

        // Shadowsocks -> local inServer hop must outlive cold UDP-first blackhole fallback threshold
        RssClientConf c = new RssClientConf();
        c.connectTimeoutSeconds = 10;
        SocksConfig toIn = RssRuntime.createShadowToInConfig(c);
        long expectedMin = org.rx.net.rss.tcp.AdaptiveTcpStream.configuredDeadTimeoutMillis() + 10_000L;
        assertTrue(toIn.getConnectTimeoutMillis() >= expectedMin,
                "Shadow->inServer local hop connectTimeoutMillis=" + toIn.getConnectTimeoutMillis()
                        + " must exceed UDP deadTimeout + outbound connectTimeout=" + expectedMin);
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (haystack == null || needle == null || needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
