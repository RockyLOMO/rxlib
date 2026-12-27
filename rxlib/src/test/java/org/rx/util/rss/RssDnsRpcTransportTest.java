package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.dns.DefaultDnsQuery;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DefaultDnsResponse;
import io.netty.handler.codec.dns.DnsOpCode;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.channel.local.LocalAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.nameserver.NameserverConfig;
import org.rx.core.RxConfig;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.Sockets;
import org.rx.net.dns.DnsMessageUtil;
import org.rx.net.dns.DnsRecordExchange;
import org.rx.net.dns.DoHMessageCodec;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RpcClientConfig;
import org.rx.net.rpc.RpcServerConfig;
import org.rx.net.socks.Authenticator;
import org.rx.net.socks.SocksAuthenticator;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.SocksUser;
import org.rx.net.socks.UdpManager;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T-01 baseline harness (and later T-06 A-01/A-05/A-06 acceptance suite) for RSS DNS RPC over Transport Core.
 * Uses a single RSS upstream, real Remoting + FAST encryption + RssRpcApp, and an isolated loopback DNS resolver.
 */
public class RssDnsRpcTransportTest {
    private static final String RPC_USER = "rpcUsr";
    private static final String RPC_PWD = "rpcPwd";
    private static final String TEST_TOKEN = "baseline-rss-dns-rpc-token";

    @Test
    public void baselineSingleRssUpstreamObservation() throws Exception {
        int[] ports = freeTcpUdpPorts(7);
        int outPort = ports[0];
        int rpcPort = ports[1];
        int inPort = ports[2];
        int dnsPort = ports[3];
        int nsRegPort = ports[4];
        int resolverPort = ports[5];
        int ssPort = ports[6];

        List<String> prevRemoteServers = new ArrayList<String>(RxConfig.INSTANCE.getNet().getDns().getRemoteServers());
        String prevToken = RxConfig.INSTANCE.getRtoken();
        RssClientConf prevRssConf = RssClient.rssConf;

        MockLoopbackDnsResolver resolver = new MockLoopbackDnsResolver(resolverPort);
        resolver.start();

        SocksUser outUser = new SocksUser(RPC_USER);
        outUser.setPassword(RPC_PWD);
        Authenticator outAuth = new SocksAuthenticator(Collections.singletonList(outUser));
        SocksConfig outConf = new SocksConfig(outPort);
        RssServer.configureOutboundConfig(outConf, false);
        outConf.setWhiteListEnabled(false);
        outConf.setAdaptiveTcp(false);
        outConf.setRequiredTcpCipherPorts(new int[0]);
        outConf.setRequiredUdpCipherPorts(new int[0]);
        SocksProxyServer outSvr = new SocksProxyServer(outConf, outAuth);
        RssServer.enforceServerDnsPolicy(outSvr);

        RssRpcApp realRpc = new RssRpcApp(outSvr);
        CountDownLatch slowReplies = new CountDownLatch(2);
        AtomicInteger rpcRecordCalls = new AtomicInteger();
        AtomicInteger rpcResolveHostCalls = new AtomicInteger();
        SocksRpcContract observedRpc = new SocksRpcContract() {
            @Override
            public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) {
                return realRpc.fakeEndpoint(fakeHost, realEndpoint, token);
            }

            @Override
            public void addWhiteList(InetAddress endpoint, String token) {
                realRpc.addWhiteList(endpoint, token);
            }

            @Override
            public List<InetAddress> resolveHost(InetAddress srcIp, String host) {
                rpcResolveHostCalls.incrementAndGet();
                return realRpc.resolveHost(srcIp, host);
            }

            @Override
            public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
                rpcRecordCalls.incrementAndGet();
                byte[] response = realRpc.queryDnsRecord(domain, type, tcp, token);
                if (domain.startsWith("slow-")) {
                    slowReplies.countDown();
                }
                return response;
            }
        };

        RpcServerConfig rpcServerCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, null, RPC_USER, RPC_PWD, outConf.effectiveServerEgressConfig());
        AutoCloseable rpcServer = Remoting.register(observedRpc, rpcServerCfg);

        RssRuntime runtime = null;
        try {
            RxConfig.INSTANCE.setRtoken(TEST_TOKEN);
            List<String> servers = RxConfig.INSTANCE.getNet().getDns().getRemoteServers();
            servers.clear();
            servers.add("127.0.0.1:" + resolverPort);
            DnsRecordExchange.clearCache();

            RssClientConf conf = buildSingleRssConf(outPort, rpcPort, dnsPort, nsRegPort, ssPort, 1, 2, 1500);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf));
            runtime = new RssRuntime(inPort, conf);

            int dnsEntries = 0;

            // 1. A record over SOCKS5 TCP 53
            byte[] aQuery = encodeDnsQuery(0x1001, "a.rss-test.invalid", DnsRecordType.A);
            byte[] aReply = sendSocks5TcpDns(inPort, "192.0.2.1", aQuery);
            dnsEntries++;
            assertEquals(0, aReply[3] & 0x0f, "A query must return NOERROR");
            assertEquals("198.51.100.10",
                    DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(aReply), 0x1001).get(0).getHostAddress());

            // 2. TXT record over SOCKS5 UDP 53
            byte[] txtQuery = encodeDnsQuery(0x1002, "txt.rss-test.invalid", DnsRecordType.TXT);
            byte[] txtReply = sendSocks5UdpDns(inPort, "192.0.2.1", txtQuery);
            dnsEntries++;
            assertEquals(0, txtReply[3] & 0x0f, "TXT query must return NOERROR");
            assertTrue(new String(txtReply, StandardCharsets.US_ASCII).contains("v=baseline-ok"));

            // 3. NXDOMAIN with SOA
            byte[] nxQuery = encodeDnsQuery(0x1003, "missing.rss-test.invalid", DnsRecordType.A);
            byte[] nxReply = sendSocks5TcpDns(inPort, "192.0.2.1", nxQuery);
            dnsEntries++;
            assertEquals(3, nxReply[3] & 0x0f, "Missing domain must return NXDOMAIN");

            // 4. SERVFAIL
            byte[] sfQuery = encodeDnsQuery(0x1004, "servfail.rss-test.invalid", DnsRecordType.A);
            byte[] sfReply = sendSocks5TcpDns(inPort, "192.0.2.1", sfQuery);
            dnsEntries++;
            assertEquals(2, sfReply[3] & 0x0f, "SERVFAIL domain must return SERVFAIL");

            // 5. Hot reload preserves interception
            RssClientConf conf2 = buildSingleRssConf(outPort, rpcPort, dnsPort, nsRegPort, ssPort, 1, 2, 1500);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf2));
            runtime.reload(conf, conf2);
            byte[] reloadQuery = encodeDnsQuery(0x1005, "reload.rss-test.invalid", DnsRecordType.A);
            byte[] reloadReply = sendSocks5TcpDns(inPort, "192.0.2.1", reloadQuery);
            dnsEntries++;
            assertEquals(0, reloadReply[3] & 0x0f, "Reloaded A query must return NOERROR");
            assertEquals("198.51.100.10",
                    DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(reloadReply), 0x1005).get(0).getHostAddress());

            resolver.delayMillis.set(1800L);
            long satElapsedMs = assertDnsBatch(inPort, 3, 0x2000, "slow-", false, DnsResponseCode.SERVFAIL);
            assertTrue(satElapsedMs <= 1600, "Pool saturation exhausted DNS deadline in " + satElapsedMs + "ms");
            assertTrue(slowReplies.await(3, TimeUnit.SECONDS), "Both occupied leases must get late replies");
            // Three failures can trip passive health. Run a real probe and reuse the same pool.
            runtime.upstreamManager.refreshHealth();
            resolver.delayMillis.set(5L);
            long normalElapsedMs = assertDnsBatch(inPort, 3, 0x2100, "normal-", false, DnsResponseCode.NOERROR);
            dnsEntries += 6;
            assertEquals(0, rpcResolveHostCalls.get());

            assertTrue(rpcRecordCalls.get() >= 4, "Expected real queryDnsRecord RPC calls");
            assertTrue(resolver.udpPackets.get() + resolver.tcpPackets.get() >= 4,
                    "Expected isolated loopback resolver packets");

            System.out.printf(Locale.ROOT,
                    "[BASELINE T-01] dnsEntries=%d rpcQueryDnsRecord=%d rpcResolveHost=%d resolverUdp=%d resolverTcp=%d "
                            + "satElapsedMs=%d satFailOrServfail=3 normalElapsedMs=%d normalSuccess=3%n",
                    dnsEntries, rpcRecordCalls.get(), rpcResolveHostCalls.get(),
                    resolver.udpPackets.get(), resolver.tcpPackets.get(),
                    satElapsedMs, normalElapsedMs);
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            RssClient.rssConf = prevRssConf;
            RxConfig.INSTANCE.setRtoken(prevToken);
            List<String> servers = RxConfig.INSTANCE.getNet().getDns().getRemoteServers();
            servers.clear();
            servers.addAll(prevRemoteServers);
            DnsRecordExchange.clearCache();
            DnsRecordExchange.closeIdleSockets();
            rpcServer.close();
            outSvr.close();
            resolver.close();
        }
    }

    @Test
    void dnsDeadlineUsesConfiguredBounds() {
        RssClientConf conf = new RssClientConf();
        int[][] cases = {{0, 3500}, {1000, 1500}, {3000, 3000}, {10000, 8000}};
        for (int[] c : cases) {
            conf.rpcRequestTimeoutMillis = c[0];
            assertEquals(c[1], RssDnsInterceptor.resolveDnsDeadlineMillis(conf));
        }
    }

    private static long assertDnsBatch(int port, int count, int firstId, String prefix, boolean sameKey,
                                       DnsResponseCode expected) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        AtomicLong last = new AtomicLong(Long.MIN_VALUE);
        CountDownLatch ready = new CountDownLatch(count), go = new CountDownLatch(1);
        List<Future<byte[]>> replies = new ArrayList<>(count);
        try {
            for (int i = 0; i < count; i++) {
                String name = prefix + (sameKey ? "" : i) + ".rss-test.invalid";
                byte[] query = encodeDnsQuery(firstId + i, name, DnsRecordType.A);
                replies.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    byte[] wire = sendSocks5TcpDns(port, "192.0.2.1", query);
                    last.accumulateAndGet(System.nanoTime(), Math::max);
                    return wire;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            long start = System.nanoTime();
            go.countDown();
            for (int i = 0; i < count; i++) {
                byte[] wire = replies.get(i).get(10, TimeUnit.SECONDS);
                assertEquals(firstId + i, readTxId(wire));
                assertEquals(expected.intValue(), wire[3] & 15);
                if (expected == DnsResponseCode.NOERROR) {
                    assertAddressAndTtl(wire, firstId + i);
                }
            }
            return TimeUnit.NANOSECONDS.toMillis(last.get() - start + 999_999L);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertAddressAndTtl(byte[] wire, int id) {
        DefaultDnsQuery query = new DefaultDnsQuery(id);
        DefaultDnsResponse response = DoHMessageCodec.decodeWireResponse(query, wire, true);
        try {
            DefaultDnsRawRecord answer = response.recordAt(DnsSection.ANSWER);
            assertEquals(DnsRecordType.A, answer.type());
            assertEquals(0xc633640a, answer.content().readInt(), "198.51.100.10");
            assertTrue(answer.timeToLive() > 0 && answer.timeToLive() <= 60);
        } finally {
            response.release();
            query.release();
        }
    }

    private static RssClientConf buildSingleRssConf(int outPort, int rpcPort, int dnsPort, int nsRegPort, int ssPort,
                                                      int rpcMin, int rpcMax, int rpcTimeoutMs) {
        RssClientConf conf = new RssClientConf();
        conf.socksBindPort = true;
        conf.socksPwd = "inner-socks-pwd";
        conf.rpcPort = rpcPort;
        conf.rpcMinSize = rpcMin;
        conf.rpcMaxSize = rpcMax;
        conf.rpcRequestTimeoutMillis = rpcTimeoutMs;
        conf.shadowDnsPort = dnsPort;
        conf.publicIpEndpoints = new String[]{"http://127.0.0.1:1/ip"};
        conf.rpcAutoWhiteListSeconds = 0;
        conf.upstreamHealthCheckSeconds = 60;
        conf.udpLeasePoolEnabled = false;
        conf.tcpCipherPorts = new int[0];
        conf.udpCipherPorts = new int[0];
        conf.defaultRoute = new UserRule();
        conf.defaultRoute.setEnabled(Boolean.TRUE);
        conf.defaultRoute.setRules(Collections.singletonList("default proxy"));
        conf.nameserver = new NameserverConfig();
        conf.nameserver.setRegisterPort(nsRegPort);

        RssClientConf.SocksServer rss = new RssClientConf.SocksServer("rss", 1,
                new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", outPort), RPC_USER, RPC_PWD));
        conf.socksServers = Collections.singletonList(rss);
        ShadowUser user = new ShadowUser();
        user.setUsername("u-proxy");
        user.setSocksUser("u-proxy");
        user.setSsPort(ssPort);
        user.setSsPwd("pwd-proxy");
        user.setSsCipher("aes-128-gcm");
        user.setSocksServers(Collections.singletonList("rss"));
        conf.shadowUsers = Collections.singletonList(user);
        return conf;
    }

    private static final class MockLoopbackDnsResolver implements AutoCloseable {
        final int port;
        final AtomicInteger udpPackets = new AtomicInteger();
        final AtomicInteger tcpPackets = new AtomicInteger();
        final AtomicLong delayMillis = new AtomicLong();
        final AtomicBoolean running = new AtomicBoolean();
        private DatagramSocket udpSocket;
        private ServerSocket tcpSocket;
        private ExecutorService workers;

        MockLoopbackDnsResolver(int port) {
            this.port = port;
        }

        void start() throws IOException {
            running.set(true);
            udpSocket = new DatagramSocket(new InetSocketAddress("127.0.0.1", port));
            tcpSocket = new ServerSocket();
            tcpSocket.setReuseAddress(true);
            tcpSocket.bind(new InetSocketAddress("127.0.0.1", port));
            workers = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mock-dns-resolver-" + port);
                t.setDaemon(true);
                return t;
            });
            workers.submit(this::udpLoop);
            workers.submit(this::tcpLoop);
        }

        private void udpLoop() {
            byte[] buf = new byte[2048];
            while (running.get()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(pkt);
                    udpPackets.incrementAndGet();
                    byte[] query = Arrays.copyOf(pkt.getData(), pkt.getLength());
                    InetSocketAddress sender = (InetSocketAddress) pkt.getSocketAddress();
                    workers.submit(() -> {
                        try {
                            byte[] resp = handleQuery(query);
                            if (resp != null && running.get()) {
                                udpSocket.send(new DatagramPacket(resp, resp.length, sender));
                            }
                        } catch (Exception ignored) {
                        }
                    });
                } catch (IOException e) {
                    if (running.get()) {
                        break;
                    }
                }
            }
        }

        private void tcpLoop() {
            while (running.get()) {
                try {
                    Socket sock = tcpSocket.accept();
                    workers.submit(() -> handleTcpConn(sock));
                } catch (IOException e) {
                    if (running.get()) {
                        break;
                    }
                }
            }
        }

        private void handleTcpConn(Socket sock) {
            try (Socket s = sock) {
                s.setSoTimeout(5000);
                DataInputStream dis = new DataInputStream(s.getInputStream());
                DataOutputStream dos = new DataOutputStream(s.getOutputStream());
                while (running.get()) {
                    int len;
                    try {
                        len = dis.readUnsignedShort();
                    } catch (IOException eof) {
                        break;
                    }
                    byte[] query = new byte[len];
                    dis.readFully(query);
                    tcpPackets.incrementAndGet();
                    byte[] resp = handleQuery(query);
                    if (resp != null) {
                        dos.writeShort(resp.length);
                        dos.write(resp);
                        dos.flush();
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private byte[] handleQuery(byte[] wire) throws Exception {
            long d = delayMillis.get();
            if (d > 0L) {
                Thread.sleep(d);
            }
            DefaultDnsQuery query = DoHMessageCodec.decodeQuery(Unpooled.wrappedBuffer(wire));
            try {
                DefaultDnsQuestion q = query.recordAt(DnsSection.QUESTION);
                String raw = q.name().toLowerCase(Locale.ROOT);
                String dom = raw.endsWith(".") ? raw.substring(0, raw.length() - 1) : raw;
                if ("servfail.rss-test.invalid".equals(dom)) {
                    return buildErrorReply(query.id(), q, DnsResponseCode.SERVFAIL, false);
                }
                if ("missing.rss-test.invalid".equals(dom)) {
                    return buildErrorReply(query.id(), q, DnsResponseCode.NXDOMAIN, true);
                }
                if (q.type().equals(DnsRecordType.TXT) && dom.startsWith("txt")) {
                    return buildTxtDnsReply(query.id(), dom, "v=baseline-ok");
                }
                if (dom.startsWith("cname")) {
                    return buildCnameDnsReply(query.id(), dom, "cname-target.rss-test.invalid", 60);
                }
                if (dom.startsWith("refresh-")) {
                    return encodeResponse(DnsMessageUtil.newAddressResponse(query, true, q, 2,
                            Arrays.asList(InetAddress.getByName("198.51.100.20"))));
                }
                if (q.type().equals(DnsRecordType.A) || q.type().equals(DnsRecordType.AAAA)) {
                    return encodeResponse(DnsMessageUtil.newAddressResponse(query, true, q, 60,
                            Arrays.asList(InetAddress.getByName("198.51.100.10"), InetAddress.getByName("2001:db8::10"))));
                }
                return buildErrorReply(query.id(), q, DnsResponseCode.NXDOMAIN, true);
            } finally {
                query.release();
            }
        }

        @Override
        public void close() {
            running.set(false);
            if (udpSocket != null) {
                udpSocket.close();
            }
            if (tcpSocket != null) {
                try {
                    tcpSocket.close();
                } catch (IOException ignored) {
                }
            }
            if (workers != null) {
                workers.shutdownNow();
            }
        }
    }

    private static byte[] buildErrorReply(int id, DefaultDnsQuestion q, DnsResponseCode code, boolean includeSoa) {
        DefaultDnsResponse resp = new DefaultDnsResponse(id, DnsOpCode.QUERY, code);
        resp.setRecursionAvailable(true);
        resp.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(q.name(), q.type(), q.dnsClass()));
        if (includeSoa) {
            ByteBuf soa = Unpooled.buffer(64);
            writeDnsName(soa, "ns1.rss-test.invalid");
            writeDnsName(soa, "hostmaster.rss-test.invalid");
            soa.writeInt(1);     // serial
            soa.writeInt(3600);  // refresh
            soa.writeInt(600);   // retry
            soa.writeInt(86400); // expire
            soa.writeInt(45);    // minimum TTL
            resp.addRecord(DnsSection.AUTHORITY,
                    new DefaultDnsRawRecord("rss-test.invalid.", DnsRecordType.SOA, 45, soa));
        }
        return encodeResponse(resp);
    }

    private static void writeDnsName(ByteBuf out, String name) {
        for (String label : name.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            out.writeByte(b.length);
            out.writeBytes(b);
        }
        out.writeByte(0);
    }

    private static byte[] buildTxtDnsReply(int id, String domain, String text) {
        byte[] txtBytes = text.getBytes(StandardCharsets.US_ASCII);
        DefaultDnsResponse resp = new DefaultDnsResponse(id, DnsOpCode.QUERY, DnsResponseCode.NOERROR);
        resp.setRecursionAvailable(true);
        resp.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(domain, DnsRecordType.TXT));
        ByteBuf rdata = Unpooled.buffer(1 + txtBytes.length).writeByte(txtBytes.length).writeBytes(txtBytes);
        resp.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(domain, DnsRecordType.TXT, 60, rdata));
        return encodeResponse(resp);
    }

    private static byte[] encodeResponse(DefaultDnsResponse resp) {
        ByteBuf out = Unpooled.buffer(256);
        try {
            DoHMessageCodec.encodeResponse(out, resp);
            return drainBuf(out.retain());
        } finally {
            out.release();
            resp.release();
        }
    }

    private static byte[] encodeDnsQuery(int id, String domain, DnsRecordType type) {
        ByteBuf buf = Unpooled.buffer();
        DoHMessageCodec.encodeQuery(buf, id, domain, type);
        return drainBuf(buf);
    }

    private static byte[] drainBuf(ByteBuf buf) {
        try {
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    private static Socket openSocks5Tcp(int proxyPort, String dstIp, int dstPort) throws Exception {
        Socket s = new Socket("127.0.0.1", proxyPort);
        s.setSoTimeout(8000);
        try {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] method = readExactBytes(in, 2);
            if (method[0] != 0x05 || method[1] != 0x00) {
                throw new IOException("auth method rejected: " + (method[1] & 0xff));
            }
            byte[] ip = InetAddress.getByName(dstIp).getAddress();
            out.write(new byte[]{0x05, 0x01, 0x00, 0x01, ip[0], ip[1], ip[2], ip[3],
                    (byte) (dstPort >>> 8), (byte) dstPort});
            out.flush();
            byte[] connResp = readExactBytes(in, 10);
            if (connResp[1] != 0x00) {
                throw new IOException("socks5 connect failed rep=" + (connResp[1] & 0xff));
            }
            return s;
        } catch (Exception e) {
            s.close();
            throw e;
        }
    }

    private static byte[] sendSocks5TcpDns(int proxyPort, String dstIp, byte[] query) throws Exception {
        try (Socket s = openSocks5Tcp(proxyPort, dstIp, 53)) {
            DataOutputStream dos = new DataOutputStream(s.getOutputStream());
            dos.writeShort(query.length);
            dos.write(query);
            dos.flush();
            DataInputStream dis = new DataInputStream(s.getInputStream());
            int len = dis.readUnsignedShort();
            byte[] resp = new byte[len];
            dis.readFully(resp);
            return resp;
        }
    }

    private static byte[] sendSocks5UdpDns(int proxyPort, String dstIp, byte[] query) throws Exception {
        try (Socket s = new Socket("127.0.0.1", proxyPort);
             DatagramSocket udp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            s.setSoTimeout(8000);
            udp.setSoTimeout(8000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            assertEquals(0x00, readExactBytes(in, 2)[1]);
            out.write(new byte[]{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            out.flush();
            byte[] rep = readExactBytes(in, 4);
            assertEquals(0x00, rep[1]);
            int addrLen = rep[3] == 0x01 ? 4 : (rep[3] == 0x04 ? 16 : (in.read() & 0xff));
            byte[] rest = readExactBytes(in, addrLen + 2);
            int relayPort = ((rest[addrLen] & 0xff) << 8) | (rest[addrLen + 1] & 0xff);
            ByteBuf req = UdpManager.socks5Encode(Unpooled.wrappedBuffer(query), new InetSocketAddress(dstIp, 53));
            byte[] wire = drainBuf(req);
            udp.send(new DatagramPacket(wire, wire.length, InetAddress.getLoopbackAddress(), relayPort));
            DatagramPacket pkt = new DatagramPacket(new byte[2048], 2048);
            udp.receive(pkt);
            ByteBuf dec = Unpooled.wrappedBuffer(pkt.getData(), 0, pkt.getLength());
            InetSocketAddress from = UdpManager.socks5Decode(dec);
            assertNotNull(from);
            assertEquals(dstIp, from.getHostString());
            assertEquals(53, from.getPort());
            byte[] reply = new byte[dec.readableBytes()];
            dec.readBytes(reply);
            return reply;
        }
    }

    private static byte[] readExactBytes(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF after " + off + "/" + len);
            }
            off += n;
        }
        return buf;
    }

    private static int[] freeTcpUdpPorts(int count) throws Exception {
        List<ServerSocket> tcpHeld = new ArrayList<ServerSocket>(count);
        List<DatagramSocket> udpHeld = new ArrayList<DatagramSocket>(count);
        int[] result = new int[count];
        try {
            int found = 0;
            for (int attempt = 0; attempt < count * 64 && found < count; attempt++) {
                int port = ThreadLocalRandom.current().nextInt(10000, 48000);
                ServerSocket tcp = new ServerSocket();
                DatagramSocket udp = null;
                try {
                    tcp.bind(new InetSocketAddress(port));
                    udp = new DatagramSocket(null);
                    udp.setReuseAddress(false);
                    udp.bind(new InetSocketAddress(port));
                } catch (SocketException busy) {
                    tcp.close();
                    if (udp != null) {
                        udp.close();
                    }
                    continue;
                }
                tcpHeld.add(tcp);
                udpHeld.add(udp);
                result[found++] = port;
            }
            if (found < count) {
                throw new IllegalStateException("Unable to allocate " + count + " free TCP+UDP ports");
            }
            return result;
        } finally {
            for (DatagramSocket u : udpHeld) {
                u.close();
            }
            for (ServerSocket t : tcpHeld) {
                t.close();
            }
        }
    }

    // ==================== A-01: UDP-healthy & UDP-blocked record matrix, coalescing, hot hit, refresh, no resolveHost ====================

    @Test
    @Timeout(60)
    public void a01_dnsRecordTypesCoalescingHotCacheRefreshAndNoLegacyFallback() throws Exception {
        for (boolean blockUdp : new boolean[]{false, true}) {
            runA01Scenario(blockUdp);
        }
    }

    private void runA01Scenario(boolean blockUdp) throws Exception {
        int[] ports = freeTcpUdpPorts(10);
        int outPort = ports[0];
        int rpcPort = ports[1];
        int relayRpcPort = ports[2];
        int inPort = ports[3];
        int dnsPort = ports[4];
        int nsRegPort = ports[5];
        int resolverPort = ports[6];
        int ssPort = ports[7];
        int stdSocksPort = ports[8];
        int directResolverPort = ports[9];

        String prevToken = RxConfig.INSTANCE.getRtoken();
        List<String> prevRemote = new ArrayList<String>(RxConfig.INSTANCE.getNet().getDns().getRemoteServers());
        List<String> prevDirect = new ArrayList<String>(RxConfig.INSTANCE.getNet().getDns().getDirectServers());
        RssClientConf prevRssConf = RssClient.rssConf;

        MockLoopbackDnsResolver resolver = new MockLoopbackDnsResolver(resolverPort);
        MockLoopbackDnsResolver directResolver = new MockLoopbackDnsResolver(directResolverPort);
        resolver.start();
        directResolver.start();

        UdpBlackholeTcpRelay relay = blockUdp ? new UdpBlackholeTcpRelay(relayRpcPort, rpcPort) : null;
        if (relay != null) {
            relay.start();
        }
        int clientRpcPort = blockUdp ? relayRpcPort : rpcPort;

        SocksUser outUser = new SocksUser(RPC_USER);
        outUser.setPassword(RPC_PWD);
        SocksConfig outConf = new SocksConfig(outPort);
        RssServer.configureOutboundConfig(outConf, false);
        outConf.setWhiteListEnabled(false);
        outConf.setAdaptiveTcp(false);
        outConf.setRequiredTcpCipherPorts(new int[0]);
        outConf.setRequiredUdpCipherPorts(new int[0]);
        SocksProxyServer outSvr = new SocksProxyServer(outConf, new SocksAuthenticator(Collections.singletonList(outUser)));
        RssServer.enforceServerDnsPolicy(outSvr);

        SocksConfig stdCfg = new SocksConfig(stdSocksPort);
        stdCfg.setWhiteListEnabled(false);
        SocksProxyServer stdSocks = new SocksProxyServer(stdCfg);
        stdSocks.onUdpRoute.replace((s, e) -> e.setUpstream(new org.rx.net.dns.DnsQueryUpstream(e.getFirstDestination()) {
            @Override
            protected byte[] answer(DefaultDnsQuery q, boolean tcp) throws Exception {
                DefaultDnsQuestion question = q.recordAt(DnsSection.QUESTION);
                return encodeResponse(DnsMessageUtil.newAddressResponse(q, true, question, 60,
                        Collections.singletonList(InetAddress.getByName("198.51.100.99"))));
            }
        }));

        List<InetSocketAddress> injectedResolvers = Collections.singletonList(new InetSocketAddress("127.0.0.1", resolverPort));
        RssRpcApp realRpc = new RssRpcApp(outSvr, null, () -> injectedResolvers);
        AtomicInteger rpcRecordCalls = new AtomicInteger();
        AtomicInteger rpcResolveHostCalls = new AtomicInteger();
        AtomicBoolean corruptMode = new AtomicBoolean(false);
        SocksRpcContract observedRpc = new SocksRpcContract() {
            @Override public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) {
                return realRpc.fakeEndpoint(fakeHost, realEndpoint, token);
            }
            @Override public void addWhiteList(InetAddress endpoint, String token) {
                realRpc.addWhiteList(endpoint, token);
            }
            @Override public List<InetAddress> resolveHost(InetAddress srcIp, String host) {
                rpcResolveHostCalls.incrementAndGet();
                return realRpc.resolveHost(srcIp, host);
            }
            @Override public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
                rpcRecordCalls.incrementAndGet();
                if (corruptMode.get() || domain.startsWith("corrupt-")) {
                    return new byte[]{0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d};
                }
                return realRpc.queryDnsRecord(domain, type, tcp, token);
            }
        };

        RpcServerConfig rpcServerCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, null, RPC_USER, RPC_PWD, outConf.effectiveServerEgressConfig());
        TransportServer rpcServer = Remoting.register(observedRpc, rpcServerCfg);
        RssRuntime runtime = null;
        String tag = blockUdp ? "tcpfb" : "udpok";
        try {
            RxConfig.INSTANCE.setRtoken(TEST_TOKEN);
            List<String> remoteCfg = RxConfig.INSTANCE.getNet().getDns().getRemoteServers();
            remoteCfg.clear();
            remoteCfg.add("127.0.0.1:" + resolverPort);
            List<String> direct = RxConfig.INSTANCE.getNet().getDns().getDirectServers();
            direct.clear();
            direct.add("127.0.0.1:" + directResolverPort);
            DnsRecordExchange.clearCache();

            RssClientConf conf = buildSingleRssConf(outPort, clientRpcPort, dnsPort, nsRegPort, ssPort, 1, 4, 3000);
            conf.defaultRoute.setRules(Arrays.asList(
                    "blocked.rss-test.invalid block",
                    "direct.rss-test.invalid direct",
                    "default proxy"));
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf));

            runtime = new RssRuntime(inPort, conf);
            runtime.dnsSvr.addHosts("hosts.rss-test.invalid", "192.0.2.88");

            // 1. Proxy SOCKS5 TCP+UDP 53 and built-in DNS UDP+TCP 53 across A, AAAA, TXT, CNAME, NXDOMAIN+SOA, SERVFAIL
            int id = 0x3000;
            byte[] aProxyTcp = sendSocks5TcpDns(inPort, "192.0.2.1", encodeDnsQuery(++id, "a-" + tag + ".rss-test.invalid", DnsRecordType.A));
            assertEquals(id, readTxId(aProxyTcp));
            assertEquals(0, aProxyTcp[3] & 0x0f);
            assertEquals("198.51.100.10", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(aProxyTcp), id).get(0).getHostAddress());

            byte[] aaaaProxyUdp = sendSocks5UdpDns(inPort, "192.0.2.1", encodeDnsQuery(++id, "aaaa-" + tag + ".rss-test.invalid", DnsRecordType.AAAA));
            assertEquals(id, readTxId(aaaaProxyUdp));
            assertEquals(0, aaaaProxyUdp[3] & 0x0f);
            assertEquals(InetAddress.getByName("2001:db8::10"),
                    DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(aaaaProxyUdp), id).get(0));

            byte[] txtBuiltInUdp = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, "txt-" + tag + ".rss-test.invalid", DnsRecordType.TXT));
            assertEquals(id, readTxId(txtBuiltInUdp));
            assertEquals(0, txtBuiltInUdp[3] & 0x0f);
            assertTrue(new String(txtBuiltInUdp, StandardCharsets.US_ASCII).contains("v=baseline-ok"));

            byte[] cnameBuiltInTcp = sendRawTcpDns(dnsPort, encodeDnsQuery(++id, "cname-" + tag + ".rss-test.invalid", DnsRecordType.CNAME));
            assertEquals(id, readTxId(cnameBuiltInTcp));
            assertEquals(0, cnameBuiltInTcp[3] & 0x0f);
            assertTrue(new String(cnameBuiltInTcp, StandardCharsets.US_ASCII).contains("cname-target"));

            byte[] nxReply = sendSocks5TcpDns(inPort, "192.0.2.1", encodeDnsQuery(++id, "missing.rss-test.invalid", DnsRecordType.A));
            assertEquals(id, readTxId(nxReply));
            assertEquals(3, nxReply[3] & 0x0f, "NXDOMAIN expected");

            byte[] sfReply = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, "servfail.rss-test.invalid", DnsRecordType.A));
            assertEquals(id, readTxId(sfReply));
            assertEquals(2, sfReply[3] & 0x0f, "SERVFAIL expected");

            if (blockUdp) {
                assertTrue(relay.droppedUdpPackets.get() >= 1, "Blocked UDP scenario must attempt UDP before falling back to TCP");
            }

            resolver.delayMillis.set(250L);
            for (int count : new int[]{16, 32}) {
                int before = rpcRecordCalls.get();
                String prefix = "coalesce-" + count + "-" + tag;
                long elapsedMs = assertDnsBatch(inPort, count, 0x5000, prefix, true, DnsResponseCode.NOERROR);
                assertEquals(before + 1, rpcRecordCalls.get(), "Single-flight must issue just one RPC");
                byte[] hot = sendSocks5TcpDns(inPort, "192.0.2.1",
                        encodeDnsQuery(++id, prefix + ".rss-test.invalid", DnsRecordType.A));
                assertEquals(id, readTxId(hot));
                assertEquals(0, hot[3] & 15);
                assertAddressAndTtl(hot, id);
                assertEquals(before + 1, rpcRecordCalls.get(), "Hot cache hit must issue 0 additional RPC");
                System.out.printf("[DNS batch] blockUdp=%s requests=%d rpc=1 lastMs=%d%n", blockUdp, count, elapsedMs);
            }
            resolver.delayMillis.set(0L);

            // 3. Single background refresh on TTL=2s entry (hotMinHits=2) -> exactly 1 additional RPC
            int beforeRefresh = rpcRecordCalls.get();
            String refreshDomain = "refresh-" + tag + ".rss-test.invalid";
            byte[] r1 = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, refreshDomain, DnsRecordType.A));
            assertEquals(0, r1[3] & 0x0f);
            byte[] r2 = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, refreshDomain, DnsRecordType.A));
            assertEquals(0, r2[3] & 0x0f);
            byte[] r3 = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, refreshDomain, DnsRecordType.A));
            assertEquals(0, r3[3] & 0x0f);
            assertEquals(beforeRefresh + 1, rpcRecordCalls.get(), "Cold + hot hits on refresh domain = 1 RPC");
            long waitDeadline = System.currentTimeMillis() + 4500L;
            while (System.currentTimeMillis() < waitDeadline && rpcRecordCalls.get() < beforeRefresh + 2) {
                Thread.sleep(100L);
            }
            assertEquals(beforeRefresh + 2, rpcRecordCalls.get(),
                    "Single background refresh must issue 1 additional RPC (blockUdp=" + blockUdp + ")");

            // 4. BLOCK, DIRECT, hosts, and standard SOCKS5 produce 0 RSS RPC
            int beforeBypass = rpcRecordCalls.get();
            byte[] blocked = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, "blocked.rss-test.invalid", DnsRecordType.A));
            assertEquals(5, blocked[3] & 0x0f, "BLOCK must return REFUSED");
            byte[] directReply = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, "direct.rss-test.invalid", DnsRecordType.A));
            assertEquals(0, directReply[3] & 0x0f);
            byte[] hostsReply = sendRawUdpDns(dnsPort, encodeDnsQuery(++id, "hosts.rss-test.invalid", DnsRecordType.A));
            assertEquals("192.0.2.88", DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(hostsReply), id).get(0).getHostAddress());
            assertEquals(beforeBypass, rpcRecordCalls.get(), "BLOCK/DIRECT/hosts must issue 0 RSS RPC");

            // 5. Corrupt A/AAAA wire reply must fail closed (SERVFAIL) and NEVER invoke legacy resolveHost!
            byte[] corrupt = sendSocks5TcpDns(inPort, "192.0.2.1", encodeDnsQuery(++id, "corrupt-" + tag + ".rss-test.invalid", DnsRecordType.A));
            assertEquals(2, corrupt[3] & 0x0f, "Corrupt wire reply must return SERVFAIL");
            assertEquals(0, rpcResolveHostCalls.get(), "Legacy resolveHost must NEVER be called");

            if (!blockUdp) {
                runtime.close();
                runtime = null;
                int beforeStd = rpcRecordCalls.get();
                int[] stdPorts = freeTcpUdpPorts(4);
                RssClientConf confStd = buildSingleRssConf(outPort, clientRpcPort, stdPorts[1], stdPorts[2], stdPorts[3], 1, 4, 3000);
                RssClientConf.SocksServer stdSpec = new RssClientConf.SocksServer();
                stdSpec.id = "std";
                stdSpec.type = RssClientConf.UpstreamType.SOCKS5;
                stdSpec.weight = 1;
                stdSpec.endpoint = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", stdSocksPort));
                confStd.socksServers = Arrays.asList(confStd.socksServers.get(0), stdSpec);
                ShadowUser stdUser = new ShadowUser();
                stdUser.setUsername("u-std");
                stdUser.setSocksUser("u-std");
                stdUser.setSsPort(freeTcpUdpPorts(1)[0]);
                stdUser.setSsPwd("pwd-std");
                stdUser.setSsCipher("aes-128-gcm");
                stdUser.setSocksServers(Collections.singletonList("std"));
                confStd.shadowUsers = Arrays.asList(confStd.shadowUsers.get(0), stdUser);
                assertTrue(RssClient.normalizeAndValidateRssConfig(confStd));
                RssRuntime stdRuntime = new RssRuntime(stdPorts[0], confStd);
                try {
                    RssDnsInterceptor stdInterceptor = new RssDnsInterceptor(
                            new InetSocketAddress("192.0.2.1", 53),
                            new InetSocketAddress("127.0.0.1", 55555),
                            stdUser,
                            stdRuntime);
                    DefaultDnsQuery stdQ = new DefaultDnsQuery(++id);
                    stdQ.setRecursionDesired(true);
                    stdQ.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("std-only.rss-test.invalid", DnsRecordType.A));
                    try {
                        byte[] stdReply = stdInterceptor.answer(stdQ, false);
                        assertEquals(0, stdReply[3] & 0x0f, "Standard SOCKS5 DNS query expected NOERROR");
                        assertEquals("198.51.100.99",
                                DoHMessageCodec.decodeAddresses(Unpooled.wrappedBuffer(stdReply), id).get(0).getHostAddress());
                    } finally {
                        stdQ.release();
                    }
                    assertEquals(beforeStd, rpcRecordCalls.get(), "Standard SOCKS5 upstream must issue 0 RSS RPC");
                } finally {
                    stdRuntime.close();
                }
            }

            System.out.printf(Locale.ROOT,
                    "[AFTER T-06 blockUdp=%s] rpcQueryDnsRecord=%d rpcResolveHost=%d resolverUdp=%d resolverTcp=%d%n",
                    blockUdp, rpcRecordCalls.get(), rpcResolveHostCalls.get(),
                    resolver.udpPackets.get(), resolver.tcpPackets.get());
        } finally {
            if (runtime != null) runtime.close();
            RssClient.rssConf = prevRssConf;
            RxConfig.INSTANCE.setRtoken(prevToken);
            List<String> remote = RxConfig.INSTANCE.getNet().getDns().getRemoteServers();
            remote.clear();
            remote.addAll(prevRemote);
            List<String> direct = RxConfig.INSTANCE.getNet().getDns().getDirectServers();
            direct.clear();
            direct.addAll(prevDirect);
            DnsRecordExchange.clearCache();
            DnsRecordExchange.closeIdleSockets();
            if (relay != null) relay.close();
            rpcServer.close();
            stdSocks.close();
            outSvr.close();
            resolver.close();
            directResolver.close();
        }
    }

    // ==================== A-05: Security, LocalChannel, SOCKS5 carrier, UDPCLIENT mapping, Egress, peerId, port conflicts ====================

    @Test
    @Timeout(60)
    public void a05_securityCarrierMappingEgressPeerIdPortConflictAndControlPlane() throws Exception {
        // 1. Validate peerId 64 B accepted, 65 B rejected without truncation
        byte[] p64 = new byte[64];
        Arrays.fill(p64, (byte) 'a');
        assertEquals(64, RssSupport.validateRpcClientPeerId(new String(p64, StandardCharsets.US_ASCII)).length());
        byte[] p65 = new byte[65];
        Arrays.fill(p65, (byte) 'b');
        assertThrows(IllegalArgumentException.class,
                () -> RssSupport.validateRpcClientPeerId(new String(p65, StandardCharsets.US_ASCII)));
        assertThrows(IllegalArgumentException.class, () -> RssSupport.validateRpcClientPeerId("  "));

        // 2. Validate RssServer.validateRpcPort conflict matrix
        SocksConfig portCheckCfg = new SocksConfig(14000);
        portCheckCfg.setFixedUdpPort(14005);
        portCheckCfg.setDailyPortRange("20000-20010");
        org.rx.net.transport.core.carrier.ManagedUdp2rawConfig mc =
                new org.rx.net.transport.core.carrier.ManagedUdp2rawConfig().setEnabled(true).setListenPort(14020);
        portCheckCfg.setManagedUdp2raw(mc);
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(0, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(65536, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(14000, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(14005, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(20005, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(14020, portCheckCfg, 8080));
        assertThrows(IllegalArgumentException.class, () -> RssServer.validateRpcPort(8080, portCheckCfg, 8080));
        RssServer.validateRpcPort(14001, portCheckCfg, 8080);

        // 3. min=0 still rejects missing auth secret fail-closed
        int[] ports = freeTcpUdpPorts(7);
        int outPort = ports[0];
        int rpcPort = ports[1];
        int proxyAllowPort = ports[2];
        int proxyRejectPort = ports[3];
        int mappedUdpPort = ports[4];
        int sinkRpcPort = ports[5];
        int egressRelayPort = ports[6];

        assertThrows(IllegalArgumentException.class, () ->
                RssSupport.buildRssRpcClientTransport(new InetSocketAddress("127.0.0.1", rpcPort), null, "u:1"));

        // 4. LocalChannel RPC binds 0 network ports
        LocalAddress localAddr = new LocalAddress("rss-rpc-a05-" + UUID.randomUUID());
        SocksConfig localSocksCfg = new SocksConfig(new LocalAddress("socks-local-a05-" + UUID.randomUUID()));
        SocksProxyServer localSocks = new SocksProxyServer(localSocksCfg);
        TransportConfig localSvrTc = TransportConfig.pureTcpServer(0);
        localSvrTc.setEnableEncryption(true);
        localSvrTc.setAuthSecret("local-a05-secret-v1");
        RpcServerConfig localRpcSvrCfg = RpcServerConfig.localCarrier(localAddr, localSvrTc);
        TransportServer localRpcSvr = Remoting.register(new RssRpcApp(localSocks), localRpcSvrCfg);
        TransportConfig localCliTc = TransportConfig.pureTcpClient(null);
        localCliTc.setEnableEncryption(true);
        localCliTc.setAuthSecret("local-a05-secret-v1");
        SocksRpcContract localFacade = Remoting.createFacade(SocksRpcContract.class, RpcClientConfig.localCarrier(localAddr, localCliTc));
        try {
            assertEquals(0, localRpcSvr.udpPort(), "LocalChannel RPC must not bind UDP port");
            assertTrue(Remoting.ping(localFacade, 3000), "LocalChannel RPC ping must succeed");
        } finally {
            localFacade.close();
            localRpcSvr.close();
            localSocks.close();
        }

        // 5. Real RSS RPC server for RXTC reject, wrong secret/serviceId/token, outer SOCKS5, UDPCLIENT, Egress, whitelist
        String secret = "a05-native-rpc-secret-v1";
        String prevToken = RxConfig.INSTANCE.getRtoken();
        RxConfig.INSTANCE.setRtoken(TEST_TOKEN);
        SocksConfig outConf = new SocksConfig(outPort);
        RssServer.configureOutboundConfig(outConf, false);
        outConf.setWhiteListEnabled(true);
        outConf.setAdaptiveTcp(false);
        outConf.setRequiredTcpCipherPorts(new int[0]);
        outConf.setRequiredUdpCipherPorts(new int[0]);
        SocksProxyServer outSvr = new SocksProxyServer(outConf);
        RpcServerConfig rpcServerCfg = RssServer.configureRssRpcServerConfig(
                rpcPort, secret, RPC_USER, RPC_PWD, EgressConfig.serverAutoAll());
        TransportServer rpcServer = Remoting.register(new RssRpcApp(outSvr), rpcServerCfg);

        CountingSocks5Proxy proxyAllow = new CountingSocks5Proxy(proxyAllowPort, true);
        CountingSocks5Proxy proxyReject = new CountingSocks5Proxy(proxyRejectPort, false);
        proxyAllow.start();
        proxyReject.start();
        CountingUdpForwarder udpForwarder = new CountingUdpForwarder(mappedUdpPort, rpcPort);
        udpForwarder.start();
        UdpBlackholeTcpRelay sinkRelay = new UdpBlackholeTcpRelay(sinkRpcPort, rpcPort);
        sinkRelay.start();
        UdpBlackholeTcpRelay egressRelay = new UdpBlackholeTcpRelay(egressRelayPort, rpcPort);
        egressRelay.start();

        try {
            // 5a. Legacy RXTC client rejected (0 successes)
            RpcClientConfig<SocksRpcContract> legacyCfg = RpcClientConfig.poolMode(
                    new InetSocketAddress("127.0.0.1", rpcPort), 0, 1);
            legacyCfg.getTransportConfig().setEnableAdaptiveUdp(false);
            legacyCfg.getTransportConfig().setSecurityMode(SecurityMode.FAST);
            legacyCfg.getTransportConfig().setEnableEncryption(true);
            legacyCfg.getTransportConfig().setAuthSecret(secret);
            SocksRpcContract legacy = Remoting.createFacade(SocksRpcContract.class, legacyCfg);
            try {
                assertFalse(Remoting.ping(legacy, 1500), "Legacy RXTC must be rejected on RSS RPC port");
            } finally {
                legacy.close();
            }

            // 5b. Wrong secret & wrong serviceId rejected
            TransportConfig wrongSecretTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", rpcPort), "wrong-secret", "a05-bad-secret");
            SocksRpcContract wrongSecret = Remoting.createFacade(SocksRpcContract.class, RpcClientConfig.poolMode(wrongSecretTc, 0, 1));
            try {
                assertFalse(Remoting.ping(wrongSecret, 1500), "Wrong secret must be rejected");
            } finally {
                wrongSecret.close();
            }
            TransportConfig wrongServiceTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", rpcPort), secret, "a05-bad-svc");
            wrongServiceTc.setServiceId("other/1");
            SocksRpcContract wrongService = Remoting.createFacade(SocksRpcContract.class, RpcClientConfig.poolMode(wrongServiceTc, 0, 1));
            try {
                assertFalse(Remoting.ping(wrongService, 1500), "Illegal serviceId must be rejected");
            } finally {
                wrongService.close();
            }

            // 5c. Wrong RPC token rejected + whitelist uses observed address
            TransportConfig goodTc = RssSupport.buildRssRpcClientTransport(
                    new InetSocketAddress("127.0.0.1", rpcPort), secret, "a05-good-cli");
            SocksRpcContract good = Remoting.createFacade(SocksRpcContract.class, RpcClientConfig.poolMode(goodTc, 0, 1));
            try {
                assertTrue(Remoting.ping(good, 3000));
                assertThrows(Exception.class, () -> good.queryDnsRecord("a.invalid", DnsRecordType.A.intValue(), false, "bad-token"));
                good.addWhiteList(InetAddress.getByName("198.51.100.42"), TEST_TOKEN);
                assertTrue(outConf.getWhiteList().contains(InetAddress.getByName("127.0.0.1")),
                        "Whitelist must include observed RPC peer address");
            } finally {
                good.close();
            }

            // 5d. Outer SOCKS5: UDP ASSOCIATE allowed, rejected, and killed mid-flight
            MultiplexSessionPool poolAllow = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
            SocksRpcContract nestedAllow = Remoting.createFacade(SocksRpcContract.class,
                    RpcClientConfig.poolMode(RssSupport.buildRssRpcClientTransport(
                            new InetSocketAddress("127.0.0.1", rpcPort), null, false,
                            new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyAllowPort)),
                            secret, EgressConfig.none(), "a05-nested-ok", "pooled", "n-ok", 1L, poolAllow), 0, 1));
            try {
                assertTrue(Remoting.ping(nestedAllow, 4000), "Nested SOCKS5 UDP_ASSOCIATE allowed must succeed");
                assertTrue(proxyAllow.udpRelayedPackets.get() >= 1, "Outer SOCKS5 must relay UDP packets");
                // Kill UDP ASSOCIATE control socket mid-flight -> next call switches to SOCKS5 CONNECT TCP
                proxyAllow.killControlSockets();
                assertTrue(Remoting.ping(nestedAllow, 4000), "After UDP ASSOCIATE dies, RPC must recover via SOCKS5 CONNECT TCP");
                assertTrue(proxyAllow.connectCount.get() >= 1, "TCP fallback must go through outer SOCKS5 CONNECT");
            } finally {
                nestedAllow.close();
                poolAllow.close();
            }

            MultiplexSessionPool poolRej = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
            SocksRpcContract nestedRej = Remoting.createFacade(SocksRpcContract.class,
                    RpcClientConfig.poolMode(RssSupport.buildRssRpcClientTransport(
                            new InetSocketAddress("127.0.0.1", rpcPort), null, false,
                            new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", proxyRejectPort)),
                            secret, EgressConfig.none(), "a05-nested-rej", "pooled", "n-rej", 1L, poolRej), 0, 1));
            try {
                assertTrue(Remoting.ping(nestedRej, 4000), "Nested SOCKS5 rejecting UDP ASSOCIATE must fall back to CONNECT TCP");
                assertTrue(proxyReject.connectCount.get() >= 1, "Rejected UDP must route via SOCKS5 CONNECT");
                assertEquals(0, proxyReject.udpRelayedPackets.get(), "Rejected proxy must relay 0 UDP packets");
            } finally {
                nestedRej.close();
                poolRej.close();
            }

            // 5e. UDPCLIENT with rpcUdpEndpoint (goes via forwarder, 0 bare UDP to sink) & without (direct Native TCP, 0 bare UDP)
            sinkRelay.droppedUdpPackets.set(0);
            SocksRpcContract udpMapped = Remoting.createFacade(SocksRpcContract.class,
                    RpcClientConfig.poolMode(RssSupport.buildRssRpcClientTransport(
                            new InetSocketAddress("127.0.0.1", sinkRpcPort),
                            new InetSocketAddress("127.0.0.1", mappedUdpPort),
                            true, null, secret, EgressConfig.none(), "a05-udp-map", "pooled", "u-map", 1L, null), 0, 1));
            try {
                assertTrue(Remoting.ping(udpMapped, 3000), "UDPCLIENT with rpcUdpEndpoint must succeed");
                assertTrue(udpForwarder.forwardedPackets.get() >= 1, "Packets must traverse mapped rpcUdpEndpoint");
                assertEquals(0, sinkRelay.droppedUdpPackets.get(), "No bare UDP packets may bypass rpcUdpEndpoint");
            } finally {
                udpMapped.close();
            }

            SocksRpcContract udpDisabled = Remoting.createFacade(SocksRpcContract.class,
                    RpcClientConfig.poolMode(RssSupport.buildRssRpcClientTransport(
                            new InetSocketAddress("127.0.0.1", sinkRpcPort),
                            null, true, null, secret, EgressConfig.none(), "a05-udp-none", "pooled", "u-none", 1L, null), 0, 1));
            try {
                assertTrue(Remoting.ping(udpDisabled, 3000), "UDPCLIENT without rpcUdpEndpoint must use Native TCP directly");
                assertEquals(0, sinkRelay.droppedUdpPackets.get(), "No bare UDP packets allowed when rpcUdpEndpoint is unset");
            } finally {
                udpDisabled.close();
            }

            // 5f. All TCP EgressCodec modes over Native TCP fallback
            for (EgressCodec egress : new EgressCodec[]{EgressCodec.NONE, EgressCodec.ZLIB_STORED, EgressCodec.HTTP}) {
                TransportConfig etc = RssSupport.buildRssRpcClientTransport(
                        new InetSocketAddress("127.0.0.1", egressRelayPort), null, false, null, secret,
                        EgressConfig.client(egress), "a05-egr-" + egress.name(), "pooled", "egr", 1L, null);
                etc.setUdpCarrierDisabled(true);
                SocksRpcContract ef = Remoting.createFacade(SocksRpcContract.class, RpcClientConfig.poolMode(etc, 0, 1));
                try {
                    assertTrue(Remoting.ping(ef, 3000), "Native TCP egress " + egress + " must succeed");
                } finally {
                    ef.close();
                }
            }

            // 5g. Startup rollback: binding RPC on an already-occupied port throws and never leaves outSvr open
            int busyPort = freeTcpUdpPorts(1)[0];
            try (ServerSocket blocker = new ServerSocket(busyPort)) {
                SocksConfig rollbackCfg = new SocksConfig(freeTcpUdpPorts(1)[0]);
                RssServer.configureOutboundConfig(rollbackCfg, false);
                RpcServerConfig busyRpc = RssServer.configureRssRpcServerConfig(
                        busyPort, secret, RPC_USER, RPC_PWD, EgressConfig.none());
                assertThrows(Exception.class, () -> Remoting.register(new RssRpcApp(outSvr), busyRpc));
            }
        } finally {
            RxConfig.INSTANCE.setRtoken(prevToken);
            egressRelay.close();
            sinkRelay.close();
            udpForwarder.close();
            proxyAllow.close();
            proxyReject.close();
            rpcServer.close();
            outSvr.close();
        }
    }

    // ==================== A-06: Multi-gen isolation, reload during in-flight query, rollback, 0 local fallback, drain ====================

    @Test
    @Timeout(60)
    public void a06_isolationMultiGenReloadRollbackAndDrain() throws Exception {
        // 1. Value-equality RpcFacadeKey distinguishes credentials, route type, rpcUdpEndpoint, egress, gen
        InetSocketAddress ep = new InetSocketAddress("127.0.0.1", 15555);
        InetSocketAddress udpEp1 = new InetSocketAddress("127.0.0.1", 15556);
        InetSocketAddress udpEp2 = new InetSocketAddress("127.0.0.1", 15557);
        RssUpstreamManager.RpcFacadeKey base = new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u1", EgressConfig.none(), "sec1", false, 1L);
        assertEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u1", EgressConfig.none(), "sec1", false, 1L));
        assertNotEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u2", EgressConfig.none(), "sec1", false, 1L));
        assertNotEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u1", EgressConfig.none(), "sec2", false, 1L));
        assertNotEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.UDPCLIENT, udpEp1, null, "u1", EgressConfig.none(), "sec1", false, 1L));
        assertNotEquals(
                new RssUpstreamManager.RpcFacadeKey(ep, RssClientConf.UpstreamType.UDPCLIENT, udpEp1, null, "u1", EgressConfig.none(), "sec1", false, 1L),
                new RssUpstreamManager.RpcFacadeKey(ep, RssClientConf.UpstreamType.UDPCLIENT, udpEp2, null, "u1", EgressConfig.none(), "sec1", false, 1L));
        assertNotEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u1", EgressConfig.client(EgressCodec.HTTP), "sec1", false, 1L));
        assertNotEquals(base, new RssUpstreamManager.RpcFacadeKey(
                ep, RssClientConf.UpstreamType.RSS, null, null, "u1", EgressConfig.none(), "sec1", false, 2L));

        // 2. Real reload, in-flight drain, endpoint switch, user removal, invalid reload rollback, 0 direct packets on PROXY fail
        int[] ports = freeTcpUdpPorts(9);
        int outPort = ports[0];
        int rpcPort1 = ports[1];
        int rpcPort2 = ports[2];
        int inPort = ports[3];
        int dnsPort = ports[4];
        int nsRegPort = ports[5];
        int resolverPort = ports[6];
        int directResolverPort = ports[7];
        int ssPort = ports[8];

        String prevToken = RxConfig.INSTANCE.getRtoken();
        List<String> prevDirect = new ArrayList<String>(RxConfig.INSTANCE.getNet().getDns().getDirectServers());
        RssClientConf prevRssConf = RssClient.rssConf;

        MockLoopbackDnsResolver resolver = new MockLoopbackDnsResolver(resolverPort);
        MockLoopbackDnsResolver directResolver = new MockLoopbackDnsResolver(directResolverPort);
        resolver.start();
        directResolver.start();

        SocksUser outUser = new SocksUser(RPC_USER);
        outUser.setPassword(RPC_PWD);
        SocksConfig outConf = new SocksConfig(outPort);
        RssServer.configureOutboundConfig(outConf, false);
        outConf.setWhiteListEnabled(false);
        outConf.setAdaptiveTcp(false);
        outConf.setRequiredTcpCipherPorts(new int[0]);
        outConf.setRequiredUdpCipherPorts(new int[0]);
        SocksProxyServer outSvr = new SocksProxyServer(outConf, new SocksAuthenticator(Collections.singletonList(outUser)));

        CountDownLatch inFlightEntered = new CountDownLatch(1);
        CountDownLatch releaseInFlight = new CountDownLatch(1);
        AtomicInteger rpc1Calls = new AtomicInteger();
        AtomicInteger rpc2Calls = new AtomicInteger();
        AtomicBoolean failRpc2 = new AtomicBoolean(false);
        List<InetSocketAddress> injectedResolvers = Collections.singletonList(new InetSocketAddress("127.0.0.1", resolverPort));
        RssRpcApp realRpc = new RssRpcApp(outSvr, null, () -> injectedResolvers);

        SocksRpcContract impl1 = new SocksRpcContract() {
            @Override public boolean fakeEndpoint(String f, String r, String t) { return realRpc.fakeEndpoint(f, r, t); }
            @Override public void addWhiteList(InetAddress e, String t) { realRpc.addWhiteList(e, t); }
            @Override public List<InetAddress> resolveHost(InetAddress s, String h) { return realRpc.resolveHost(s, h); }
            @Override public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
                rpc1Calls.incrementAndGet();
                if ("inflight.rss-test.invalid".equals(domain)) {
                    inFlightEntered.countDown();
                    try {
                        releaseInFlight.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return realRpc.queryDnsRecord(domain, type, tcp, token);
            }
        };
        SocksRpcContract impl2 = new SocksRpcContract() {
            @Override public boolean fakeEndpoint(String f, String r, String t) { return realRpc.fakeEndpoint(f, r, t); }
            @Override public void addWhiteList(InetAddress e, String t) { realRpc.addWhiteList(e, t); }
            @Override public List<InetAddress> resolveHost(InetAddress s, String h) { return realRpc.resolveHost(s, h); }
            @Override public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
                rpc2Calls.incrementAndGet();
                if (failRpc2.get()) {
                    throw new IllegalStateException("simulated RPC2 failure");
                }
                return realRpc.queryDnsRecord(domain, type, tcp, token);
            }
        };

        TransportServer rpcSvr1 = Remoting.register(impl1,
                RssServer.configureRssRpcServerConfig(rpcPort1, null, RPC_USER, RPC_PWD, EgressConfig.none()));
        TransportServer rpcSvr2 = Remoting.register(impl2,
                RssServer.configureRssRpcServerConfig(rpcPort2, null, RPC_USER, RPC_PWD, EgressConfig.none()));

        RssRuntime runtime = null;
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            RxConfig.INSTANCE.setRtoken(TEST_TOKEN);
            List<String> direct = RxConfig.INSTANCE.getNet().getDns().getDirectServers();
            direct.clear();
            direct.add("127.0.0.1:" + directResolverPort);
            DnsRecordExchange.clearCache();

            RssClientConf conf1 = buildSingleRssConf(outPort, rpcPort1, dnsPort, nsRegPort, ssPort, 1, 2, 3000);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf1));
            runtime = new RssRuntime(inPort, conf1);
            RssUpstreamManager oldMgr = runtime.upstreamManager;

            // Start an in-flight query on generation 1
            Future<byte[]> inFlight = exec.submit(() ->
                    sendRawUdpDns(dnsPort, encodeDnsQuery(0x6001, "inflight.rss-test.invalid", DnsRecordType.A)));
            assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS));
            assertTrue(oldMgr.inFlightDnsQueryCount() >= 1, "Old generation must retain in-flight DNS query");

            // Invalid config reload must fail validation and keep generation 1 intact
            RssClientConf invalid = buildSingleRssConf(outPort, rpcPort2, dnsPort, nsRegPort, ssPort, 1, 99, 3000);
            assertFalse(RssClient.normalizeAndValidateRssConfig(invalid));
            RssRuntime.RuntimeGeneration genBefore = runtime.currentGeneration();
            assertSame(oldMgr, genBefore.upstreamManager);

            // Valid reload switches RPC endpoint from rpcPort1 -> rpcPort2 while query 1 is still in flight
            RssClientConf conf2 = buildSingleRssConf(outPort, rpcPort2, dnsPort, nsRegPort, ssPort, 1, 2, 3000);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf2));
            runtime.reload(conf1, conf2);
            assertNotSame(oldMgr, runtime.upstreamManager);

            // Release in-flight query on gen 1 and confirm old gen drains to 0
            releaseInFlight.countDown();
            byte[] inflightReply = inFlight.get(5, TimeUnit.SECONDS);
            assertEquals(0, inflightReply[3] & 0x0f);
            assertEquals(0, oldMgr.inFlightDnsQueryCount(), "Old generation in-flight count must drain to 0");

            // New query must hit rpcPort2, NOT rpcPort1
            int r1AfterDrain = rpc1Calls.get();
            byte[] gen2Reply = sendRawUdpDns(dnsPort, encodeDnsQuery(0x6002, "gen2.rss-test.invalid", DnsRecordType.A));
            assertEquals(0, gen2Reply[3] & 0x0f);
            assertTrue(rpc2Calls.get() >= 1, "Reloaded generation must route RPC to rpcPort2");
            assertEquals(r1AfterDrain, rpc1Calls.get(), "Reloaded generation must not call old rpcPort1");

            // PROXY failure must send 0 packets to local/direct resolver!
            int directBefore = directResolver.udpPackets.get() + directResolver.tcpPackets.get();
            failRpc2.set(true);
            byte[] failReply = sendRawUdpDns(dnsPort, encodeDnsQuery(0x6003, "proxyfail.rss-test.invalid", DnsRecordType.A));
            assertEquals(2, failReply[3] & 0x0f, "PROXY RPC failure must fail closed with SERVFAIL");
            assertEquals(directBefore, directResolver.udpPackets.get() + directResolver.tcpPackets.get(),
                    "PROXY failure must send 0 packets to direct/local resolver");

            // User removal on reload causes immediate REFUSED on existing association
            RssClientConf conf3 = buildSingleRssConf(outPort, rpcPort2, dnsPort, nsRegPort, ssPort, 1, 2, 3000);
            ShadowUser other = new ShadowUser();
            other.setUsername("u-other");
            other.setSocksUser("u-other");
            other.setSsPort(freeTcpUdpPorts(1)[0]);
            other.setSsPwd("pwd-other");
            other.setSsCipher("aes-128-gcm");
            other.setSocksServers(Collections.singletonList("rss"));
            conf3.shadowUsers = Collections.singletonList(other);
            assertTrue(RssClient.normalizeAndValidateRssConfig(conf3));
            ShadowUser removedUser = runtime.authenticator.getShadowStore().get("u-proxy");
            assertNotNull(removedUser);
            RssDnsInterceptor removedInterceptor = new RssDnsInterceptor(
                    new InetSocketAddress("8.8.8.8", 53), new InetSocketAddress("127.0.0.1", 55555), removedUser, runtime);
            runtime.reload(conf2, conf3);
            DefaultDnsQuery qRemoved = DoHMessageCodec.decodeQuery(Unpooled.wrappedBuffer(
                    encodeDnsQuery(0x6004, "removed.rss-test.invalid", DnsRecordType.A)));
            try {
                byte[] removedReply = removedInterceptor.answer(qRemoved, false);
                assertEquals(5, removedReply[3] & 0x0f, "Removed user must immediately get REFUSED");
            } finally {
                qRemoved.release();
            }
            oldMgr.closeQuietly();
            assertTrue(oldMgr.closed);
        } finally {
            exec.shutdownNow();
            if (runtime != null) runtime.close();
            RssClient.rssConf = prevRssConf;
            RxConfig.INSTANCE.setRtoken(prevToken);
            List<String> direct = RxConfig.INSTANCE.getNet().getDns().getDirectServers();
            direct.clear();
            direct.addAll(prevDirect);
            DnsRecordExchange.clearCache();
            DnsRecordExchange.closeIdleSockets();
            rpcSvr1.close();
            rpcSvr2.close();
            outSvr.close();
            resolver.close();
            directResolver.close();
        }
    }

    private static int readTxId(byte[] wire) {
        return ((wire[0] & 0xff) << 8) | (wire[1] & 0xff);
    }

    private static byte[] buildCnameDnsReply(int id, String domain, String target, int ttl) {
        DefaultDnsResponse resp = new DefaultDnsResponse(id, DnsOpCode.QUERY, DnsResponseCode.NOERROR);
        resp.setRecursionAvailable(true);
        resp.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(domain, DnsRecordType.CNAME));
        ByteBuf rdata = Unpooled.buffer(64);
        writeDnsName(rdata, target);
        resp.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(domain, DnsRecordType.CNAME, ttl, rdata));
        return encodeResponse(resp);
    }

    private static byte[] sendRawUdpDns(int dnsPort, byte[] query) throws Exception {
        try (DatagramSocket sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            sock.setSoTimeout(8000);
            sock.send(new DatagramPacket(query, query.length, InetAddress.getLoopbackAddress(), dnsPort));
            DatagramPacket pkt = new DatagramPacket(new byte[2048], 2048);
            sock.receive(pkt);
            return Arrays.copyOf(pkt.getData(), pkt.getLength());
        }
    }

    private static byte[] sendRawTcpDns(int dnsPort, byte[] query) throws Exception {
        try (Socket s = new Socket("127.0.0.1", dnsPort)) {
            s.setSoTimeout(8000);
            DataOutputStream dos = new DataOutputStream(s.getOutputStream());
            dos.writeShort(query.length);
            dos.write(query);
            dos.flush();
            DataInputStream dis = new DataInputStream(s.getInputStream());
            int len = dis.readUnsignedShort();
            byte[] resp = new byte[len];
            dis.readFully(resp);
            return resp;
        }
    }

    /** TCP transparent relay + UDP silent sink on the same port to test real cold UDP -> RXU4 TCP fallback. */
    private static final class UdpBlackholeTcpRelay implements AutoCloseable {
        final int listenPort;
        final int targetTcpPort;
        final AtomicInteger droppedUdpPackets = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean();
        private ServerSocket tcpServer;
        private DatagramSocket udpSink;
        private ExecutorService workers;

        UdpBlackholeTcpRelay(int listenPort, int targetTcpPort) {
            this.listenPort = listenPort;
            this.targetTcpPort = targetTcpPort;
        }

        void start() throws IOException {
            running.set(true);
            tcpServer = new ServerSocket(listenPort);
            udpSink = new DatagramSocket(new InetSocketAddress(listenPort));
            workers = Executors.newCachedThreadPool();
            workers.submit(() -> {
                byte[] buf = new byte[2048];
                while (running.get()) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        udpSink.receive(pkt);
                        droppedUdpPackets.incrementAndGet();
                    } catch (IOException e) {
                        if (running.get()) break;
                    }
                }
            });
            workers.submit(() -> {
                while (running.get()) {
                    try {
                        Socket c = tcpServer.accept();
                        workers.submit(() -> bridgeTcp(c, "127.0.0.1", targetTcpPort));
                    } catch (IOException e) {
                        if (running.get()) break;
                    }
                }
            });
        }

        @Override
        public void close() {
            running.set(false);
            try { if (udpSink != null) udpSink.close(); } catch (Throwable ignored) {}
            try { if (tcpServer != null) tcpServer.close(); } catch (Throwable ignored) {}
            if (workers != null) workers.shutdownNow();
        }
    }

    /** Bi-directional UDP forwarder representing a fixed UDPCLIENT rpcUdpEndpoint mapping. */
    private static final class CountingUdpForwarder implements AutoCloseable {
        final int listenPort;
        final int targetPort;
        final AtomicInteger forwardedPackets = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean();
        private DatagramSocket socket;
        private volatile InetSocketAddress lastClient;
        private ExecutorService workers;

        CountingUdpForwarder(int listenPort, int targetPort) {
            this.listenPort = listenPort;
            this.targetPort = targetPort;
        }

        void start() throws IOException {
            running.set(true);
            socket = new DatagramSocket(new InetSocketAddress(listenPort));
            workers = Executors.newSingleThreadExecutor();
            workers.submit(() -> {
                byte[] buf = new byte[4096];
                InetSocketAddress target = new InetSocketAddress("127.0.0.1", targetPort);
                while (running.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        socket.receive(p);
                        InetSocketAddress sender = (InetSocketAddress) p.getSocketAddress();
                        forwardedPackets.incrementAndGet();
                        if (sender.getPort() == targetPort && lastClient != null) {
                            socket.send(new DatagramPacket(p.getData(), p.getLength(), lastClient));
                        } else {
                            lastClient = sender;
                            socket.send(new DatagramPacket(p.getData(), p.getLength(), target));
                        }
                    } catch (IOException e) {
                        if (running.get()) break;
                    }
                }
            });
        }

        @Override
        public void close() {
            running.set(false);
            if (socket != null) socket.close();
            if (workers != null) workers.shutdownNow();
        }
    }

    /** Minimal RFC 1928 loopback SOCKS5 proxy counting CONNECT / UDP_ASSOCIATE and allowing mid-flight control kill. */
    private static final class CountingSocks5Proxy implements AutoCloseable {
        final int port;
        final boolean allowUdpAssociate;
        final AtomicInteger connectCount = new AtomicInteger();
        final AtomicInteger udpRelayedPackets = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean();
        final CopyOnWriteArrayList<Socket> controlSockets = new CopyOnWriteArrayList<Socket>();
        final CopyOnWriteArrayList<DatagramSocket> relaySockets = new CopyOnWriteArrayList<DatagramSocket>();
        private ServerSocket server;
        private ExecutorService workers;

        CountingSocks5Proxy(int port, boolean allowUdpAssociate) {
            this.port = port;
            this.allowUdpAssociate = allowUdpAssociate;
        }

        void start() throws IOException {
            running.set(true);
            server = new ServerSocket(port);
            workers = Executors.newCachedThreadPool();
            workers.submit(() -> {
                while (running.get()) {
                    try {
                        Socket s = server.accept();
                        workers.submit(() -> handleClient(s));
                    } catch (IOException e) {
                        if (running.get()) break;
                    }
                }
            });
        }

        void killControlSockets() {
            for (Socket s : controlSockets) {
                try { s.close(); } catch (Throwable ignored) {}
            }
            for (DatagramSocket u : relaySockets) {
                try { u.close(); } catch (Throwable ignored) {}
            }
        }

        private void handleClient(Socket c) {
            try {
                c.setSoTimeout(10000);
                InputStream in = c.getInputStream();
                OutputStream out = c.getOutputStream();
                byte[] greeting = readExactBytes(in, 2);
                readExactBytes(in, greeting[1] & 0xff);
                out.write(new byte[]{0x05, 0x00});
                out.flush();
                byte[] req = readExactBytes(in, 4);
                int cmd = req[1] & 0xff;
                String dstHost;
                int atyp = req[3] & 0xff;
                if (atyp == 0x01) {
                    dstHost = InetAddress.getByAddress(readExactBytes(in, 4)).getHostAddress();
                } else if (atyp == 0x03) {
                    int len = in.read() & 0xff;
                    dstHost = new String(readExactBytes(in, len), StandardCharsets.US_ASCII);
                } else {
                    dstHost = InetAddress.getByAddress(readExactBytes(in, 16)).getHostAddress();
                }
                byte[] portBytes = readExactBytes(in, 2);
                int dstPort = ((portBytes[0] & 0xff) << 8) | (portBytes[1] & 0xff);

                if (cmd == 0x01) {
                    connectCount.incrementAndGet();
                    Socket up = new Socket(dstHost, dstPort);
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0});
                    out.flush();
                    workers.submit(() -> copyStream(up, c));
                    copyStream(c, up);
                } else if (cmd == 0x03) {
                    if (!allowUdpAssociate) {
                        out.write(new byte[]{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                        out.flush();
                        c.close();
                        return;
                    }
                    controlSockets.add(c);
                    DatagramSocket relay = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
                    relaySockets.add(relay);
                    int rp = relay.getLocalPort();
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, (byte) (rp >>> 8), (byte) rp});
                    out.flush();
                    workers.submit(() -> relayUdpLoop(relay));
                    while (running.get() && in.read() != -1) {
                        // hold control socket open until peer or killControlSockets() closes it
                    }
                    relay.close();
                    c.close();
                } else {
                    c.close();
                }
            } catch (Exception ignored) {
                try { c.close(); } catch (Throwable ignored2) {}
            }
        }

        private void relayUdpLoop(DatagramSocket relay) {
            byte[] buf = new byte[4096];
            InetSocketAddress clientAddr = null;
            while (running.get() && !relay.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    relay.receive(pkt);
                    InetSocketAddress sender = (InetSocketAddress) pkt.getSocketAddress();
                    ByteBuf bb = Unpooled.wrappedBuffer(pkt.getData(), 0, pkt.getLength());
                    if (clientAddr == null || sender.equals(clientAddr)) {
                        clientAddr = sender;
                        InetSocketAddress target = UdpManager.socks5Decode(bb);
                        if (target != null) {
                            byte[] inner = new byte[bb.readableBytes()];
                            bb.readBytes(inner);
                            udpRelayedPackets.incrementAndGet();
                            relay.send(new DatagramPacket(inner, inner.length, target));
                        }
                    } else {
                        ByteBuf enc = UdpManager.socks5Encode(bb, sender);
                        try {
                            byte[] outBytes = new byte[enc.readableBytes()];
                            enc.readBytes(outBytes);
                            udpRelayedPackets.incrementAndGet();
                            relay.send(new DatagramPacket(outBytes, outBytes.length, clientAddr));
                        } finally {
                            enc.release();
                        }
                    }
                } catch (Exception e) {
                    break;
                }
            }
        }

        @Override
        public void close() {
            running.set(false);
            killControlSockets();
            try { if (server != null) server.close(); } catch (Throwable ignored) {}
            if (workers != null) workers.shutdownNow();
        }
    }

    private static void bridgeTcp(Socket c, String host, int port) {
        try (Socket in = c; Socket out = new Socket(host, port)) {
            Thread back = new Thread(() -> copyStream(out, in));
            back.setDaemon(true);
            back.start();
            copyStream(in, out);
        } catch (Exception ignored) {
        }
    }

    private static void copyStream(Socket from, Socket to) {
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = from.getInputStream().read(buf)) != -1) {
                to.getOutputStream().write(buf, 0, n);
                to.getOutputStream().flush();
            }
        } catch (Exception ignored) {
        } finally {
            try { to.shutdownOutput(); } catch (Throwable ignored) {}
        }
    }
}
