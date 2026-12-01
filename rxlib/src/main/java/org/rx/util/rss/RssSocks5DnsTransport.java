package org.rx.util.rss;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.util.concurrent.Future;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.Sockets;
import org.rx.net.dns.DnsRecordExchange;
import org.rx.net.dns.DoHMessageCodec;
import org.rx.net.socks.Socks5Client;
import org.rx.net.socks.Socks5Client.Socks5UdpSession;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.UdpManager;
import org.rx.net.support.UpstreamSupport;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.rx.core.Extends.tryClose;

/**
 * Per-generation standard SOCKS5 DNS transport supporting pooled UDP ASSOCIATE sessions
 * and pooled TCP CONNECT channels with strict response validation and bounded resources.
 * Always called off Netty EventLoops (on {@link Sockets#scheduler()}).
 */
@Slf4j
final class RssSocks5DnsTransport implements AutoCloseable {
    private static final int MAX_PENDING_UDP_PER_SESSION = 128;
    private static final int MAX_IDLE_TCP_PER_KEY = 4;
    private static final int MAX_TCP_POOL_KEYS = 16;
    private static final long TCP_IDLE_TTL_NANOS = TimeUnit.SECONDS.toNanos(15);

    private final ConcurrentHashMap<UpstreamSupport, UdpDnsSession> udpSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UpstreamSupport, CompletableFuture<UdpDnsSession>> udpConnecting = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TcpPoolKey, ConcurrentLinkedDeque<PooledTcp>> tcpPools = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UpstreamSupport, AuthenticEndpoint> resolvedProxyEndpoints = new ConcurrentHashMap<>();
    private volatile boolean draining;
    private volatile boolean closed;

    void markDraining() {
        draining = true;
    }

    byte[] exchangeUdp(UpstreamSupport peer, SocksConfig standardConf, InetSocketAddress resolver,
                       String domain, int qType, int qClass, int reqFlags, int ednsUdpSize,
                       boolean dnssecOk, int maxPayloadBytes, long deadlineNanos) throws IOException {
        if (closed) {
            throw new IOException("SOCKS5 DNS transport closed");
        }
        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 UDP DNS deadline exceeded");
        }
        AuthenticEndpoint proxyEndpoint = resolveProxyEndpoint(peer, standardConf, remainMs);
        UdpDnsSession session = acquireUdpSession(peer, proxyEndpoint, standardConf, deadlineNanos);
        try {
            return session.query(resolver, domain, qType, qClass, reqFlags, ednsUdpSize, dnssecOk,
                    maxPayloadBytes, deadlineNanos);
        } catch (IOException e) {
            if (!session.isActive()) {
                udpSessions.remove(peer, session);
                session.close();
            }
            throw e;
        }
    }

    byte[] exchangeTcp(UpstreamSupport peer, SocksConfig standardConf, InetSocketAddress resolver,
                       String domain, int qType, int qClass, int reqFlags, int ednsUdpSize,
                       boolean dnssecOk, long deadlineNanos) throws IOException {
        if (closed) {
            throw new IOException("SOCKS5 DNS transport closed");
        }
        int txId = ThreadLocalRandom.current().nextInt(65536);
        byte[] request = encodeRequest(txId, domain, qType, qClass, reqFlags, ednsUdpSize, dnssecOk);
        TcpPoolKey poolKey = new TcpPoolKey(peer, resolver);
        PooledTcp borrowed = borrowTcp(poolKey);
        if (borrowed != null) {
            try {
                byte[] response = doTcpRoundTrip(borrowed, resolver, txId, domain, qType, qClass, request, deadlineNanos);
                returnTcp(poolKey, borrowed);
                return response;
            } catch (IOException stale) {
                borrowed.close();
                if (remainingMillis(deadlineNanos) <= 20L) {
                    throw stale;
                }
            }
        }
        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 TCP DNS deadline exceeded");
        }
        AuthenticEndpoint proxyEndpoint = resolveProxyEndpoint(peer, standardConf, remainMs);
        PooledTcp fresh = openTcp(proxyEndpoint, standardConf, resolver, deadlineNanos);
        boolean reusable = false;
        try {
            byte[] response = doTcpRoundTrip(fresh, resolver, txId, domain, qType, qClass, request, deadlineNanos);
            reusable = true;
            returnTcp(poolKey, fresh);
            return response;
        } finally {
            if (!reusable) {
                fresh.close();
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        draining = true;
        for (CompletableFuture<UdpDnsSession> f : udpConnecting.values()) {
            f.cancel(true);
        }
        udpConnecting.clear();
        for (UdpDnsSession session : udpSessions.values()) {
            session.close();
        }
        udpSessions.clear();
        for (ConcurrentLinkedDeque<PooledTcp> deque : tcpPools.values()) {
            PooledTcp item;
            while ((item = deque.pollFirst()) != null) {
                item.close();
            }
        }
        tcpPools.clear();
        resolvedProxyEndpoints.clear();
    }

    private AuthenticEndpoint resolveProxyEndpoint(UpstreamSupport peer, SocksConfig standardConf, long timeoutMillis)
            throws IOException {
        AuthenticEndpoint cached = resolvedProxyEndpoints.get(peer);
        if (cached != null) {
            return cached;
        }
        AuthenticEndpoint original = peer.getEndpoint();
        InetSocketAddress addr = original.getInetEndpoint();
        if (addr == null || !addr.isUnresolved()) {
            resolvedProxyEndpoints.putIfAbsent(peer, original);
            return original;
        }
        try {
            InetSocketAddress resolved = RssUpstreamManager.bootstrapResolve(addr,
                    (int) Math.max(1L, (timeoutMillis + 999L) / 1000L));
            AuthenticEndpoint pinned = new AuthenticEndpoint(resolved, original.getUsername(),
                    original.getPassword(), original.getParameters());
            resolvedProxyEndpoints.putIfAbsent(peer, pinned);
            return pinned;
        } catch (Exception e) {
            throw new IOException("Bootstrap DNS resolution failed for SOCKS5 proxy " + addr, e);
        }
    }

    private UdpDnsSession acquireUdpSession(UpstreamSupport peer, AuthenticEndpoint proxyEndpoint,
                                            SocksConfig standardConf, long deadlineNanos) throws IOException {
        UdpDnsSession existing = udpSessions.get(peer);
        if (existing != null && existing.isActive()) {
            return existing;
        }
        if (existing != null) {
            udpSessions.remove(peer, existing);
            existing.close();
        }

        CompletableFuture<UdpDnsSession> inFlight = udpConnecting.get(peer);
        boolean owner = false;
        if (inFlight == null) {
            CompletableFuture<UdpDnsSession> created = new CompletableFuture<>();
            CompletableFuture<UdpDnsSession> prev = udpConnecting.putIfAbsent(peer, created);
            if (prev == null) {
                inFlight = created;
                owner = true;
            } else {
                inFlight = prev;
            }
        }

        if (owner) {
            try {
                UdpDnsSession opened = openUdpSession(peer, proxyEndpoint, standardConf, deadlineNanos);
                if (closed || !opened.isActive()) {
                    opened.close();
                    IOException err = new IOException("SOCKS5 UDP DNS session closed during setup");
                    inFlight.completeExceptionally(err);
                    throw err;
                }
                if (!draining) {
                    UdpDnsSession prev = udpSessions.put(peer, opened);
                    if (prev != null && prev != opened) {
                        prev.close();
                    }
                }
                inFlight.complete(opened);
                return opened;
            } catch (Throwable e) {
                inFlight.completeExceptionally(e);
                if (e instanceof IOException) {
                    throw (IOException) e;
                }
                throw new IOException("SOCKS5 UDP_ASSOCIATE failed for " + peer.getRouteId(), e);
            } finally {
                udpConnecting.remove(peer, inFlight);
            }
        }

        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 UDP_ASSOCIATE wait timed out");
        }
        try {
            UdpDnsSession session = inFlight.get(remainMs, TimeUnit.MILLISECONDS);
            if (session == null || !session.isActive()) {
                throw new IOException("SOCKS5 UDP DNS session inactive");
            }
            return session;
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("SOCKS5 UDP_ASSOCIATE timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SOCKS5 UDP_ASSOCIATE interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("SOCKS5 UDP_ASSOCIATE failed", cause);
        }
    }

    private UdpDnsSession openUdpSession(UpstreamSupport peer, AuthenticEndpoint proxyEndpoint,
                                         SocksConfig standardConf, long deadlineNanos) throws IOException {
        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 UDP_ASSOCIATE deadline exceeded");
        }
        ConcurrentHashMap<Integer, PendingUdpQuery> pending = new ConcurrentHashMap<>();
        UdpDnsResponseHandler handler = new UdpDnsResponseHandler(pending);
        Channel udpChannel = null;
        Socks5Client client = null;
        CompletableFuture<Socks5UdpSession> assocFuture = null;
        boolean handoff = false;
        try {
            InetSocketAddress proxyInet = proxyEndpoint.getInetEndpoint();
            InetSocketAddress bindAddr = proxyInet != null && proxyInet.getAddress() instanceof java.net.Inet6Address
                    ? new InetSocketAddress(0) : Sockets.newAnyEndpoint(0);
            ChannelFuture bindFuture = Sockets.udpBootstrap(standardConf, ch -> ch.pipeline().addLast(handler)).bind(bindAddr);
            if (!bindFuture.await(remainMs, TimeUnit.MILLISECONDS) || !bindFuture.isSuccess()) {
                bindFuture.cancel(false);
                if (bindFuture.channel() != null) {
                    bindFuture.channel().close();
                }
                throw new IOException("Failed to bind local UDP socket for SOCKS5 DNS", bindFuture.cause());
            }
            udpChannel = bindFuture.channel();

            remainMs = remainingMillis(deadlineNanos);
            if (remainMs <= 0L) {
                throw new SocketTimeoutException("SOCKS5 UDP_ASSOCIATE deadline exceeded");
            }
            client = new Socks5Client(proxyEndpoint, standardConf);
            assocFuture = client.udpAssociateAsync(udpChannel);
            Socks5UdpSession socksSession = assocFuture.get(remainMs, TimeUnit.MILLISECONDS);
            handler.relayAddress = socksSession.getRelayAddress();
            UdpDnsSession wrapped = new UdpDnsSession(peer, client, socksSession, udpChannel, pending);
            socksSession.getTcpControl().closeFuture().addListener(f -> {
                udpSessions.remove(peer, wrapped);
                wrapped.close();
            });
            udpChannel.closeFuture().addListener(f -> {
                udpSessions.remove(peer, wrapped);
                wrapped.close();
            });
            handoff = true;
            return wrapped;
        } catch (TimeoutException e) {
            if (assocFuture != null) {
                assocFuture.cancel(true);
            }
            throw new SocketTimeoutException("SOCKS5 UDP_ASSOCIATE timed out for " + peer.getRouteId());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (assocFuture != null) {
                assocFuture.cancel(true);
            }
            throw new IOException("SOCKS5 UDP_ASSOCIATE interrupted", e);
        } catch (ExecutionException e) {
            throw new IOException("SOCKS5 UDP_ASSOCIATE failed for " + peer.getRouteId(), e.getCause());
        } finally {
            if (!handoff) {
                if (udpChannel != null && udpChannel.isOpen()) {
                    udpChannel.close();
                }
                tryClose(client);
            }
        }
    }

    private PooledTcp openTcp(AuthenticEndpoint proxyEndpoint, SocksConfig standardConf,
                              InetSocketAddress resolver, long deadlineNanos) throws IOException {
        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 TCP DNS connect deadline exceeded");
        }
        TcpDnsChannelHandler handler = new TcpDnsChannelHandler();
        AtomicReference<Channel> channelRef = new AtomicReference<>();
        CompletableFuture<Channel> ready = new CompletableFuture<>();
        Socks5Client client = new Socks5Client(proxyEndpoint, standardConf);
        Future<Channel> connectFuture = client.connect(resolver, ch -> {
            channelRef.set(ch);
            if (ready.isDone()) {
                ch.close();
                return;
            }
            ch.pipeline().addLast(
                    new LengthFieldBasedFrameDecoder(65537, 0, 2, 0, 2),
                    new LengthFieldPrepender(2),
                    handler);
        });
        connectFuture.addListener(f -> {
            if (!f.isSuccess()) {
                ready.completeExceptionally(f.cause() != null ? f.cause() : new IOException("SOCKS5 TCP DNS connect failed"));
                return;
            }
            Channel ch = (Channel) f.getNow();
            if (!ready.complete(ch)) {
                if (ch != null && ch.isOpen()) {
                    ch.close();
                }
            }
        });
        boolean handoff = false;
        try {
            Channel channel = ready.get(remainMs, TimeUnit.MILLISECONDS);
            if (channel == null || !channel.isActive()) {
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
                throw new IOException("SOCKS5 TCP DNS channel inactive after connect");
            }
            handoff = true;
            return new PooledTcp(client, channel, handler);
        } catch (TimeoutException e) {
            ready.cancel(false);
            Channel ch = channelRef.get();
            if (ch != null && ch.isOpen()) {
                ch.close();
            }
            throw new SocketTimeoutException("SOCKS5 TCP DNS connect timed out for " + resolver);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ready.cancel(false);
            Channel ch = channelRef.get();
            if (ch != null && ch.isOpen()) {
                ch.close();
            }
            throw new IOException("SOCKS5 TCP DNS connect interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("SOCKS5 TCP DNS connect failed for " + resolver, cause);
        } finally {
            if (!handoff) {
                tryClose(client);
            }
        }
    }

    private byte[] doTcpRoundTrip(PooledTcp conn, InetSocketAddress resolver, int txId,
                                  String domain, int qType, int qClass, byte[] request,
                                  long deadlineNanos) throws IOException {
        long remainMs = remainingMillis(deadlineNanos);
        if (remainMs <= 0L) {
            throw new SocketTimeoutException("SOCKS5 TCP DNS query deadline exceeded");
        }
        if (!conn.isUsable()) {
            throw new IOException("SOCKS5 TCP DNS channel not active");
        }
        CompletableFuture<byte[]> replyFuture = new CompletableFuture<>();
        if (!conn.handler.activeReply.compareAndSet(null, replyFuture)) {
            throw new IOException("SOCKS5 TCP DNS channel already busy");
        }
        try {
            ChannelFuture writeFuture = conn.channel.writeAndFlush(Unpooled.wrappedBuffer(request));
            writeFuture.addListener(f -> {
                if (!f.isSuccess()) {
                    replyFuture.completeExceptionally(f.cause() != null ? f.cause() : new IOException("TCP DNS write failed"));
                }
            });
            byte[] response = replyFuture.get(remainMs, TimeUnit.MILLISECONDS);
            DnsRecordExchange.validateWireResponse(resolver, txId, domain, qType, qClass, response);
            return response;
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("SOCKS5 TCP DNS reply timed out for " + resolver);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SOCKS5 TCP DNS interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("SOCKS5 TCP DNS failed for " + resolver, cause);
        } finally {
            conn.handler.activeReply.compareAndSet(replyFuture, null);
        }
    }

    private PooledTcp borrowTcp(TcpPoolKey key) {
        ConcurrentLinkedDeque<PooledTcp> deque = tcpPools.get(key);
        if (deque == null) {
            return null;
        }
        long now = System.nanoTime();
        PooledTcp item;
        while ((item = deque.pollFirst()) != null) {
            if (now - item.returnedAtNanos <= TCP_IDLE_TTL_NANOS && item.isUsable()) {
                return item;
            }
            item.close();
        }
        return null;
    }

    private void returnTcp(TcpPoolKey key, PooledTcp conn) {
        if (conn == null || closed || draining || !conn.isUsable()) {
            if (conn != null) {
                conn.close();
            }
            return;
        }
        if (tcpPools.size() >= MAX_TCP_POOL_KEYS && !tcpPools.containsKey(key)) {
            conn.close();
            return;
        }
        ConcurrentLinkedDeque<PooledTcp> deque = tcpPools.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<PooledTcp>());
        if (deque.size() >= MAX_IDLE_TCP_PER_KEY) {
            conn.close();
            return;
        }
        conn.returnedAtNanos = System.nanoTime();
        deque.offerFirst(conn);
        if (closed || draining) {
            if (deque.remove(conn)) {
                conn.close();
            }
        }
    }

    static byte[] encodeRequest(int id, String domain, int qType, int qClass,
                                int reqFlags, int ednsUdpSize, boolean dnssecOk) {
        ByteBuf buf = Unpooled.buffer(128, 1024);
        try {
            DoHMessageCodec.encodeQuery(buf, id, domain, DnsRecordType.valueOf(qType),
                    qClass, reqFlags, ednsUdpSize, dnssecOk);
            return ByteBufUtil.getBytes(buf);
        } finally {
            buf.release();
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    private static final class TcpPoolKey {
        final UpstreamSupport peer;
        final InetSocketAddress resolver;
        final int hash;

        TcpPoolKey(UpstreamSupport peer, InetSocketAddress resolver) {
            this.peer = peer;
            this.resolver = resolver;
            this.hash = 31 * System.identityHashCode(peer) + Objects.hashCode(resolver);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TcpPoolKey)) return false;
            TcpPoolKey that = (TcpPoolKey) o;
            return peer == that.peer && Objects.equals(resolver, that.resolver);
        }
    }

    private static final class PooledTcp {
        final Socks5Client client;
        final Channel channel;
        final TcpDnsChannelHandler handler;
        volatile long returnedAtNanos;

        PooledTcp(Socks5Client client, Channel channel, TcpDnsChannelHandler handler) {
            this.client = client;
            this.channel = channel;
            this.handler = handler;
        }

        boolean isUsable() {
            return channel != null && channel.isActive() && handler.activeReply.get() == null;
        }

        void close() {
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
            tryClose(client);
        }
    }

    private static final class TcpDnsChannelHandler extends SimpleChannelInboundHandler<ByteBuf> {
        final AtomicReference<CompletableFuture<byte[]>> activeReply = new AtomicReference<>();

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            CompletableFuture<byte[]> future = activeReply.getAndSet(null);
            if (future == null) {
                // Unexpected unsolicited DNS frame on idle TCP channel; close so it is never reused.
                ctx.close();
                return;
            }
            future.complete(ByteBufUtil.getBytes(msg));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            failPending(new IOException("SOCKS5 TCP DNS channel closed"));
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            failPending(cause);
            ctx.close();
        }

        private void failPending(Throwable cause) {
            CompletableFuture<byte[]> future = activeReply.getAndSet(null);
            if (future != null) {
                future.completeExceptionally(cause);
            }
        }
    }

    private static final class PendingUdpQuery {
        final int txId;
        final InetSocketAddress resolver;
        final String domain;
        final int qType;
        final int qClass;
        final int maxPayloadBytes;
        final CompletableFuture<byte[]> future = new CompletableFuture<>();

        PendingUdpQuery(int txId, InetSocketAddress resolver, String domain, int qType, int qClass, int maxPayloadBytes) {
            this.txId = txId;
            this.resolver = resolver;
            this.domain = domain;
            this.qType = qType;
            this.qClass = qClass;
            this.maxPayloadBytes = maxPayloadBytes;
        }

        boolean matchesSender(InetSocketAddress remoteSrc) {
            if (remoteSrc == null || remoteSrc.getPort() != resolver.getPort()) {
                return false;
            }
            InetAddress expectedIp = resolver.getAddress();
            if (expectedIp != null && !expectedIp.isAnyLocalAddress()) {
                InetAddress actualIp = remoteSrc.getAddress();
                if (actualIp != null) {
                    return expectedIp.equals(actualIp);
                }
                return resolver.getHostString().equalsIgnoreCase(remoteSrc.getHostString());
            }
            return true;
        }
    }

    private static final class UdpDnsResponseHandler extends SimpleChannelInboundHandler<DatagramPacket> {
        final ConcurrentHashMap<Integer, PendingUdpQuery> pendingQueries;
        volatile InetSocketAddress relayAddress;

        UdpDnsResponseHandler(ConcurrentHashMap<Integer, PendingUdpQuery> pendingQueries) {
            this.pendingQueries = pendingQueries;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
            InetSocketAddress expectedRelay = relayAddress;
            InetSocketAddress datagramSender = msg.sender();
            if (expectedRelay != null && datagramSender != null) {
                if (expectedRelay.getPort() != datagramSender.getPort()) {
                    return;
                }
                InetAddress relayIp = expectedRelay.getAddress();
                if (relayIp != null && !relayIp.isAnyLocalAddress()
                        && datagramSender.getAddress() != null && !relayIp.equals(datagramSender.getAddress())) {
                    return;
                }
            }
            ByteBuf content = msg.content();
            InetSocketAddress remoteSrc;
            try {
                remoteSrc = UdpManager.socks5Decode(content);
            } catch (RuntimeException malformed) {
                return;
            }
            int len = content.readableBytes();
            if (len < 12 || len > 65535) {
                return;
            }
            int rxId = content.getUnsignedShort(content.readerIndex());
            PendingUdpQuery pending = pendingQueries.get(rxId);
            if (pending == null || !pending.matchesSender(remoteSrc)) {
                return;
            }
            if (len > pending.maxPayloadBytes) {
                if (pendingQueries.remove(rxId, pending)) {
                    pending.future.completeExceptionally(new IOException("Oversized SOCKS5 UDP DNS reply: " + len));
                }
                return;
            }
            byte[] reply = new byte[len];
            content.readBytes(reply);
            try {
                DnsRecordExchange.validateWireResponse(pending.resolver, pending.txId,
                        pending.domain, pending.qType, pending.qClass, reply);
            } catch (IOException invalid) {
                // Ignore mismatched or malformed datagram; let valid response or deadline decide.
                return;
            }
            if (pendingQueries.remove(rxId, pending)) {
                pending.future.complete(reply);
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("SOCKS5 UDP DNS channel error", cause);
        }
    }

    private static final class UdpDnsSession implements AutoCloseable {
        final UpstreamSupport peer;
        final Socks5Client client;
        final Socks5UdpSession socksSession;
        final Channel udpChannel;
        final ConcurrentHashMap<Integer, PendingUdpQuery> pendingQueries;
        final AtomicBoolean closed = new AtomicBoolean();

        UdpDnsSession(UpstreamSupport peer, Socks5Client client, Socks5UdpSession socksSession,
                      Channel udpChannel, ConcurrentHashMap<Integer, PendingUdpQuery> pendingQueries) {
            this.peer = peer;
            this.client = client;
            this.socksSession = socksSession;
            this.udpChannel = udpChannel;
            this.pendingQueries = pendingQueries;
        }

        boolean isActive() {
            return !closed.get()
                    && !socksSession.isClosed()
                    && socksSession.getTcpControl().isActive()
                    && udpChannel.isActive();
        }

        byte[] query(InetSocketAddress resolver, String domain, int qType, int qClass,
                     int reqFlags, int ednsUdpSize, boolean dnssecOk, int maxPayloadBytes,
                     long deadlineNanos) throws IOException {
            if (!isActive()) {
                throw new IOException("SOCKS5 UDP DNS session inactive");
            }
            if (pendingQueries.size() >= MAX_PENDING_UDP_PER_SESSION) {
                throw new IOException("SOCKS5 UDP DNS pending capacity reached");
            }
            PendingUdpQuery pending = null;
            int txId = 0;
            for (int i = 0; i < 8; i++) {
                int candidateId = ThreadLocalRandom.current().nextInt(65536);
                PendingUdpQuery entry = new PendingUdpQuery(candidateId, resolver, domain, qType, qClass, maxPayloadBytes);
                if (pendingQueries.putIfAbsent(candidateId, entry) == null) {
                    txId = candidateId;
                    pending = entry;
                    break;
                }
            }
            if (pending == null) {
                throw new IOException("Could not allocate SOCKS5 UDP DNS transaction ID");
            }
            final PendingUdpQuery registered = pending;
            try {
                byte[] request = encodeRequest(txId, domain, qType, qClass, reqFlags, ednsUdpSize, dnssecOk);
                ChannelFuture writeFuture = socksSession.send(resolver, Unpooled.wrappedBuffer(request));
                writeFuture.addListener(f -> {
                    if (!f.isSuccess()) {
                        registered.future.completeExceptionally(
                                f.cause() != null ? f.cause() : new IOException("SOCKS5 UDP DNS send failed"));
                    }
                });
                long remainMs = remainingMillis(deadlineNanos);
                if (remainMs <= 0L) {
                    throw new SocketTimeoutException("SOCKS5 UDP DNS reply deadline exceeded");
                }
                return registered.future.get(remainMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new SocketTimeoutException("SOCKS5 UDP DNS timed out for " + resolver);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("SOCKS5 UDP DNS interrupted", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                throw new IOException("SOCKS5 UDP DNS failed for " + resolver, cause);
            } finally {
                pendingQueries.remove(txId, registered);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            IOException closedErr = new IOException("SOCKS5 UDP DNS session closed");
            for (PendingUdpQuery pending : pendingQueries.values()) {
                pending.future.completeExceptionally(closedErr);
            }
            pendingQueries.clear();
            tryClose(socksSession);
            if (udpChannel != null && udpChannel.isOpen()) {
                udpChannel.close();
            }
            tryClose(client);
        }
    }
}
