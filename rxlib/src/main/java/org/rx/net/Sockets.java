package org.rx.net;

import org.rx.net.udp.compress.UdpCompressDecoder;
import org.rx.net.udp.compress.UdpCompressEncoder;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.bootstrap.ServerBootstrapConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.epoll.*;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.compression.ZlibCodecFactory;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.util.AttributeKey;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.rx.bean.$;
import org.rx.bean.FlagsEnum;
import org.rx.core.*;
import org.rx.core.StringBuilder;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;
import org.rx.io.Bytes;
import org.rx.io.Files;
import org.rx.net.dns.DnsClient;
import org.rx.net.dns.DoHClient;
import org.rx.net.dns.DnsResolveInterceptor;
import org.rx.net.dns.DnsServer;
import org.rx.net.http.HttpClient;
import org.rx.net.http.HttpClientConfig;
import org.rx.net.socks.ShadowsocksConfig;
import org.rx.net.socks.SocksConfig;
import org.rx.net.support.EndpointTracer;
import org.rx.net.udp.UdpBackpressureDecision;
import org.rx.net.udp.UdpFinalEgressGuardHandler;
import org.rx.net.udp.UdpMtuProbeDatagramPacket;
import org.rx.net.udp.UdpPeerAttributes;
import org.rx.net.udp.UdpResilience;
import org.rx.net.udp.UdpResilienceAttributes;
import org.rx.util.function.Action;
import org.rx.util.function.BiAction;
import org.rx.util.function.BiFunc;
import org.slf4j.Logger;

import javax.net.ssl.KeyManagerFactory;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.rx.bean.$.$;
import static org.rx.core.Extends.ifNull;
import static org.rx.core.Extends.quietly;
import static org.rx.core.Sys.fastCacheKey;
import static org.rx.core.Sys.toJsonString;

@Slf4j
public final class Sockets {
    public static final long RECONNECT_WARN_INTERVAL_MILLIS = 30 * 1000L;
    public static final int RECONNECT_CAUSE_STACK_SAMPLE_RATE = 16;

    public enum UdpWriteResult {
        ACCEPTED,
        CHANNEL_INACTIVE,
        CHANNEL_UNWRITABLE,
        UNRESOLVED_RECIPIENT,
        MTU_EXCEEDED,
        PENDING_OVERLIMIT,
        PENDING_PACKETS_OVERLIMIT,
        WRITE_THROWN
    }

    public static final class ReconnectLogState {
        volatile long lastWarnMillis;
        volatile long suppressedWarns;

        public void reset() {
            lastWarnMillis = 0L;
            suppressedWarns = 0L;
        }
    }

    public static String reconnectCauseText(Throwable cause) {
        return cause == null ? null : cause.toString();
    }

    public static boolean shouldLogReconnectCauseStack(Throwable cause) {
        return cause != null && ThreadLocalRandom.current().nextInt(RECONNECT_CAUSE_STACK_SAMPLE_RATE) == 0;
    }

    public static void logConnectFailure(Logger logger, Object owner, SocketAddress endpoint, boolean reconnect, Throwable cause, boolean warn) {
        String action = reconnect ? "reconnect" : "connect";
        if (warn) {
            if (shouldLogReconnectCauseStack(cause)) {
                logger.warn("{} {} {} fail", owner, action, endpoint, cause);
                return;
            }
            logger.warn("{} {} {} fail, cause={}", owner, action, endpoint, reconnectCauseText(cause));
            return;
        }
        if (shouldLogReconnectCauseStack(cause)) {
            logger.debug("{} {} {} fail", owner, action, endpoint, cause);
            return;
        }
        logger.debug("{} {} {} fail, cause={}", owner, action, endpoint, reconnectCauseText(cause));
    }

    public static void logReconnectSuccess(Logger logger, Object owner, SocketAddress endpoint, boolean warn) {
        if (warn) {
            logger.info("{} reconnect {} ok", owner, endpoint);
            return;
        }
        logger.debug("{} reconnect {} ok", owner, endpoint);
    }

    public static void logReconnectRetry(Logger logger, ReconnectLogState state, Object owner, SocketAddress endpoint, long delayMs, Throwable cause, boolean warn) {
        if (!warn || delayMs < 5000) {
            logger.debug("{} reconnect {} failed will re-attempt in {}ms, cause={}", owner, endpoint, delayMs, reconnectCauseText(cause));
            return;
        }

        if (state == null) {
            if (shouldLogReconnectCauseStack(cause)) {
                logger.warn("{} reconnect {} failed will re-attempt in {}ms", owner, endpoint, delayMs, cause);
                return;
            }
            logger.warn("{} reconnect {} failed will re-attempt in {}ms, cause={}", owner, endpoint, delayMs, reconnectCauseText(cause));
            return;
        }

        long now = NtpClock.UTC.millis();
        if (now - state.lastWarnMillis < RECONNECT_WARN_INTERVAL_MILLIS) {
            state.suppressedWarns++;
            logger.debug("{} reconnect {} failed will re-attempt in {}ms, cause={}", owner, endpoint, delayMs, reconnectCauseText(cause));
            return;
        }

        state.lastWarnMillis = now;
        long suppressed = state.suppressedWarns;
        state.suppressedWarns = 0L;
        if (suppressed > 0) {
            if (shouldLogReconnectCauseStack(cause)) {
                logger.warn("{} reconnect {} failed will re-attempt in {}ms, suppressed={}", owner, endpoint, delayMs, suppressed, cause);
                return;
            }
            logger.warn("{} reconnect {} failed will re-attempt in {}ms, suppressed={}, cause={}", owner, endpoint, delayMs, suppressed, reconnectCauseText(cause));
            return;
        }
        if (shouldLogReconnectCauseStack(cause)) {
            logger.warn("{} reconnect {} failed will re-attempt in {}ms", owner, endpoint, delayMs, cause);
            return;
        }
        logger.warn("{} reconnect {} failed will re-attempt in {}ms, cause={}", owner, endpoint, delayMs, reconnectCauseText(cause));
    }

    public interface ReactorNames {
        String SHARED_TCP = "_TCP";
        String SHARED_UDP = "_UDP";
        String SHARED_LOCAL = "_LOCAL";
        String RPC = "RPC";
    }

    @ChannelHandler.Sharable
    static class SocketChannelInitializer extends ChannelInitializer<Channel> {
        public static final SocketChannelInitializer DEFAULT = new SocketChannelInitializer();

        @Override
        protected void initChannel(Channel ch) {
            ChannelPipeline p = ch.pipeline();
            SocketConfig config = ch.attr(SocketConfig.ATTR_CONF).get();
            if (config != null && config.isDebug()) {
                p.addLast(DEFAULT_LOG);
            }
            p.addLast(GlobalChannelHandler.DEFAULT);
            NetworkFlowControl.DEFAULT.install(ch);
            getAttr(ch, SocketConfig.ATTR_INIT_FN).accept(ch);
            ch.attr(SocketConfig.ATTR_INIT_FN).set(null);
        }
    }

    public static final String ZIP_ENCODER = "ZIP_ENCODER";
    public static final String ZIP_DECODER = "ZIP_DECODER";
    public static final String UDP_FINAL_EGRESS_GUARD = "UDP_FINAL_EGRESS_GUARD";
    public static final int UDP_MAX_MESSAGES_PER_READ = 64;
    private static final int UDP_RECVMMSG_BATCH_BUFFER_BYTES = 32 * 1024;
    private static final FixedRecvByteBufAllocator UDP_RECV_ALLOCATOR = udpRecvAllocator(65536);
    private static final int UDP_SOCKET_BUF_BYTES = 2 * 1024 * 1024;

    public static FixedRecvByteBufAllocator udpRecvAllocator(int bufferSize) {
        return (FixedRecvByteBufAllocator) new FixedRecvByteBufAllocator(bufferSize)
                .maxMessagesPerRead(UDP_MAX_MESSAGES_PER_READ);
    }

    /**
     * Configures multi-packet UDP RX draining ({@code maxMessagesPerRead=64}) and, on Linux Epoll for
     * bounded-MTU sockets (&lt;= 4096 B), enables native {@code recvmmsg} scattering reads into a
     * 32 KiB {@code PoolThreadCache}-friendly direct buffer.
     */
    public static Bootstrap configureUdpRecvBatching(Bootstrap bootstrap, int maxDatagramSize) {
        if (Epoll.isAvailable() && maxDatagramSize > 0 && maxDatagramSize <= 4096) {
            int slot = Math.max(2048, maxDatagramSize);
            int count = Math.max(2, UDP_RECVMMSG_BATCH_BUFFER_BYTES / slot);
            bootstrap.option(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, slot);
            bootstrap.option(ChannelOption.RCVBUF_ALLOCATOR, udpRecvAllocator(slot * count));
        } else {
            bootstrap.option(ChannelOption.RCVBUF_ALLOCATOR,
                    udpRecvAllocator(maxDatagramSize > 0 ? maxDatagramSize : 65536));
        }
        return bootstrap;
    }
    public static final LengthFieldPrepender INT_LENGTH_FIELD_ENCODER = new LengthFieldPrepender(4);
    public static final AttributeKey<InetSocketAddress> ATTR_ORIGIN_REMOTE_ADDR = AttributeKey.valueOf("originRemoteAddr");
    static final AttributeKey<SocketAddress> ATTR_CONNECT_HINT = AttributeKey.valueOf("connectHint");
    public static final AttributeKey<AtomicInteger> ATTR_UDP_PENDING_WRITE_BYTES = AttributeKey.valueOf("udpPendingWriteBytes");
    public static final AttributeKey<AtomicInteger> ATTR_UDP_PENDING_WRITE_PACKETS = AttributeKey.valueOf("udpPendingWritePackets");
    public static final AttributeKey<Integer> ATTR_UDP_WRITE_LIMIT_BYTES = AttributeKey.valueOf("udpWriteLimitBytes");
    public static final AttributeKey<Integer> ATTR_UDP_WRITE_LIMIT_PACKETS = AttributeKey.valueOf("udpWriteLimitPackets");
    static final int DEFAULT_UDP_WRITE_LIMIT_BYTES = 256 * 1024;
    static final Set<Integer> TCP_COMPRESS_BYPASS_PORTS = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            22, 443, 465, 636, 853, 989, 990, 993, 995, 3389, 8443, 8883, 9443)));
    static final long CACHE_PUBLIC_IP_NANOS = TimeUnit.SECONDS.toNanos(120);
    static final String[] DEFAULT_PUBLIC_IP_SERVICES = new String[]{"https://checkip.amazonaws.com", "https://api.seeip.org"};
    static final String M_0 = "lookupAllHostAddr";
    static final String M_1 = "lookupByName";
    static final LoggingHandler DEFAULT_LOG = new LoggingHandler(LogLevel.INFO);
    static final Map<String, MultithreadEventLoopGroup> reactors = new ConcurrentHashMap<>();
    static final Map<String, EventLoopGroup> localReactors = new ConcurrentHashMap<>();
    static String loopbackAddr;
    static volatile DnsResolveInterceptor nsInterceptor;
    static volatile List<InetSocketAddress> injectedNameServers = Collections.emptyList();
    static volatile PublicIpSnapshot publicIpSnapshot = PublicIpSnapshot.empty;
    static final AddressResolverGroup<InetSocketAddress> TCP_DIRECT_RESOLVER_GROUP = new DynamicTcpDirectResolverGroup();
    /** 共享 TCP Bootstrap 解析器：走直连 DNS Client。 */
    static volatile AddressResolverGroup<InetSocketAddress> tcpDirectDnsAddressResolverGroup;
    /** 共享 TCP Bootstrap 解析器：走远程 DNS Client。 */
    static volatile AddressResolverGroup<InetSocketAddress> tcpRemoteDnsAddressResolverGroup;

    static AddressResolverGroup<InetSocketAddress> tcpDnsAddressResolverGroup(SocketConfig config) {
        if (!(config instanceof SocksConfig)) {
            return tcpDnsAddressResolverGroup(SocksConfig.TcpAsyncDnsMode.DIRECT);
        }

        SocksConfig socksConfig = (SocksConfig) config;
        SocksConfig.TcpAsyncDnsMode mode = socksConfig.getTcpAsyncDnsMode();
        return tcpDnsAddressResolverGroup(mode == null ? SocksConfig.TcpAsyncDnsMode.DIRECT : mode);
    }

    static AddressResolverGroup<InetSocketAddress> tcpDnsAddressResolverGroup(SocksConfig.TcpAsyncDnsMode mode) {
        if (mode == null || mode == SocksConfig.TcpAsyncDnsMode.SYSTEM) {
            return DefaultAddressResolverGroup.INSTANCE;
        }
        if (isDirectDnsMode(mode)) {
            return TCP_DIRECT_RESOLVER_GROUP;
        }
        if (isRemoteDnsMode(mode)) {
            AddressResolverGroup<InetSocketAddress> g = tcpRemoteDnsAddressResolverGroup;
            if (g != null) {
                return g;
            }
            synchronized (Sockets.class) {
                if (tcpRemoteDnsAddressResolverGroup == null) {
                    tcpRemoteDnsAddressResolverGroup = buildTcpDnsAddressResolverGroup(SocksConfig.TcpAsyncDnsMode.REMOTE, DnsClient.remoteNameServers());
                }
                return tcpRemoteDnsAddressResolverGroup;
            }
        }
        return DefaultAddressResolverGroup.INSTANCE;
    }

    static AddressResolverGroup<InetSocketAddress> currentTcpDirectDnsAddressResolverGroup() {
        Collection<InetSocketAddress> nameServerList = DnsClient.directNameServers();
        if (CollectionUtils.isEmpty(nameServerList)) {
            return DefaultAddressResolverGroup.INSTANCE;
        }

        AddressResolverGroup<InetSocketAddress> g = tcpDirectDnsAddressResolverGroup;
        if (g != null) {
            return g;
        }
        synchronized (Sockets.class) {
            if (tcpDirectDnsAddressResolverGroup == null) {
                tcpDirectDnsAddressResolverGroup = buildTcpDnsAddressResolverGroup(SocksConfig.TcpAsyncDnsMode.DIRECT, nameServerList);
            }
            return tcpDirectDnsAddressResolverGroup;
        }
    }

    static final class DynamicTcpDirectResolverGroup extends AddressResolverGroup<InetSocketAddress> {
        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new AddressResolver<InetSocketAddress>() {
                AddressResolver<InetSocketAddress> delegate() {
                    return currentTcpDirectDnsAddressResolverGroup().getResolver(executor);
                }

                @Override
                public boolean isSupported(SocketAddress address) {
                    return delegate().isSupported(address);
                }

                @Override
                public boolean isResolved(SocketAddress address) {
                    return delegate().isResolved(address);
                }

                @Override
                public Future<InetSocketAddress> resolve(SocketAddress address) {
                    return delegate().resolve(address);
                }

                @Override
                public Future<InetSocketAddress> resolve(SocketAddress address, Promise<InetSocketAddress> promise) {
                    return delegate().resolve(address, promise);
                }

                @Override
                public Future<List<InetSocketAddress>> resolveAll(SocketAddress address) {
                    return delegate().resolveAll(address);
                }

                @Override
                public Future<List<InetSocketAddress>> resolveAll(SocketAddress address, Promise<List<InetSocketAddress>> promise) {
                    return delegate().resolveAll(address, promise);
                }

                @Override
                public void close() {
                }
            };
        }
    }

    private static AddressResolverGroup<InetSocketAddress> buildTcpDnsAddressResolverGroup(SocksConfig.TcpAsyncDnsMode mode,
                                                                                          Collection<InetSocketAddress> nameServerList) {
        DnsNameResolverBuilder nb = DnsClient.configureResolverCache(new DnsNameResolverBuilder())
                .channelType(udpChannelClass())
                .socketChannelType(tcpChannelClass())
                .nameServerProvider(DnsClient.nameServerProvider(nameServerList, DnsClient.localSystemFallback()))
                .queryTimeoutMillis(TimeUnit.SECONDS.toMillis(5))
                .resolvedAddressTypes(ResolvedAddressTypes.IPV4_PREFERRED)
                .recursionDesired(true)
                .maxQueriesPerResolve(8)
                .ndots(1);
        if (log.isInfoEnabled()) {
            log.info("TCP DNS resolver use {} {}", mode, CollectionUtils.isEmpty(nameServerList) ? "platformDefault" : nameServerList);
        }
        return new DnsAddressResolverGroup(nb);
    }

    private static boolean isDirectDnsMode(SocksConfig.TcpAsyncDnsMode mode) {
        return mode == SocksConfig.TcpAsyncDnsMode.DIRECT;
    }

    private static boolean isRemoteDnsMode(SocksConfig.TcpAsyncDnsMode mode) {
        return mode == SocksConfig.TcpAsyncDnsMode.REMOTE;
    }

    public static CompletableFuture<InetSocketAddress> resolveUdpEndpointAsync(InetSocketAddress endpoint, SocketConfig config) {
        CompletableFuture<InetSocketAddress> result = new CompletableFuture<>();
        if (endpoint == null || !endpoint.isUnresolved()) {
            result.complete(endpoint);
            return result;
        }

        String host = endpoint.getHostString().trim();
        if (isValidIp(host)) {
            result.complete(new InetSocketAddress(parseIpAddress(host), endpoint.getPort()));
            return result;
        }

        io.netty.util.concurrent.Future<InetAddress> resolveFuture = udpDnsClient(config).resolveAsync(host);
        resolveFuture.addListener(f -> {
            if (!f.isSuccess()) {
                result.completeExceptionally(f.cause());
                return;
            }
            InetAddress address = (InetAddress) f.getNow();
            if (address == null) {
                result.completeExceptionally(new UnknownHostException(host));
                return;
            }
            result.complete(new InetSocketAddress(address, endpoint.getPort()));
        });
        return result;
    }

    static DnsClient udpDnsClient(SocketConfig config) {
        if (config instanceof SocksConfig
                && isRemoteDnsMode(((SocksConfig) config).getTcpAsyncDnsMode())) {
            return DnsClient.remoteClient();
        }
        return DnsClient.directClient();
    }
    
    public static LengthFieldBasedFrameDecoder intLengthFieldDecoder() {
        return new LengthFieldBasedFrameDecoder(Constants.MAX_HEAP_BUF_SIZE, 0, 4, 0, 4);
    }

    // region netty
    public static void injectNameService(List<InetSocketAddress> nameServerList) {
        if (CollectionUtils.isEmpty(nameServerList)) {
            throw new InvalidException("Empty server list");
        }
        injectNameService(new DnsClientNameService(nameServerList));
    }

    public static void injectNameService(@NonNull DoHClient client) {
        injectNameService((DnsResolveInterceptor) client);
    }

    @SneakyThrows
    public static void injectNameService(@NonNull DnsResolveInterceptor interceptor) {
        DnsResolveInterceptor old = nsInterceptor;
        if (nsInterceptor == null) {
            synchronized (Sockets.class) {
                if (nsInterceptor == null) {
                    nsInterceptor = interceptor;
                    // Ensure the platform name service is initialized before field replacement.
                    InetAddress.getLoopbackAddress();
                    Class<?> type = InetAddress.class;
                    try {
                        Field field = type.getDeclaredField("nameServices");
                        Reflects.setAccess(field);
                        List<Object> nsList = (List<Object>) field.get(null);
                        nsList.set(0, nsProxy(nsList.get(0)));
                        log.info("nsProxy jdk8 injected"); //jdk8
                    } catch (NoSuchFieldException e) {
                        try {
                            Field field = type.getDeclaredField("nameService");
                            Reflects.setAccess(field);
                            field.set(null, nsProxy(field.get(null)));
                            log.info("nsProxy jdk9-17 injected"); //jdk17
                        } catch (NoSuchFieldException ex) {
                            injectInetAddressResolver(type);
                            log.info("nsProxy jdk18+ injected"); //jdk21
                        }
                    }
                }
            }
        }
        nsInterceptor = interceptor;
        setInjectedNameServers(interceptor instanceof DnsClientNameService
                ? ((DnsClientNameService) interceptor).nameServers
                : Collections.<InetSocketAddress>emptyList());
        closeOldNameService(old, interceptor);
    }

    public static List<InetSocketAddress> injectedNameServers() {
        return injectedNameServers;
    }

    static void setInjectedNameServers(Collection<InetSocketAddress> nameServerList) {
        List<InetSocketAddress> next;
        if (CollectionUtils.isEmpty(nameServerList)) {
            next = Collections.emptyList();
        } else {
            ArrayList<InetSocketAddress> copy = new ArrayList<InetSocketAddress>(nameServerList.size());
            for (InetSocketAddress endpoint : nameServerList) {
                if (endpoint != null) {
                    copy.add(endpoint);
                }
            }
            next = copy.isEmpty() ? Collections.<InetSocketAddress>emptyList() : Collections.unmodifiableList(copy);
        }
        if (injectedNameServers.equals(next)) {
            return;
        }
        injectedNameServers = next;
        tcpDirectDnsAddressResolverGroup = null;
        DnsClient.resetDirectClient();
    }

    private static void closeOldNameService(DnsResolveInterceptor old, DnsResolveInterceptor current) {
        if (old == null || old == current || !(old instanceof AutoCloseable)) {
            return;
        }
        quietly(((AutoCloseable) old)::close);
    }

    static final class DnsClientNameService implements DnsResolveInterceptor, AutoCloseable {
        final List<InetSocketAddress> nameServers;
        final DnsClient client;

        DnsClientNameService(List<InetSocketAddress> nameServerList) {
            nameServers = Collections.unmodifiableList(new ArrayList<InetSocketAddress>(nameServerList));
            client = new DnsClient(nameServerList);
        }

        @Override
        public List<InetAddress> resolveHost(InetAddress srcIp, String host) {
            return client.resolveAll(host);
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private static Object nsProxy(Object ns) {
        Class<?> type = ns.getClass();
        InetAddress[] empty = new InetAddress[0];
        return Proxy.newProxyInstance(type.getClassLoader(), type.getInterfaces(), (pObject, method, args) -> {
            if (Strings.hashEquals(method.getName(), M_0)) {
                String host = (String) args[0];
                // null means delegate to the platform resolver; empty means negative answer.
                DnsResolveInterceptor interceptor = nsInterceptor;
                try {
                    List<InetAddress> addresses = interceptor != null ? interceptor.resolveHost(null, host) : null;
                    if (addresses != null) {
                        if (addresses.isEmpty()) {
                            throw new UnknownHostException(host);
                        }
                        return addresses.toArray(empty);
                    }
                } catch (IllegalStateException | UnknownHostException e) {
                    throw e;
                } catch (Exception e) {
                    log.info("nsProxy error {}", e.getMessage());
                }
            }
            return invokePlatformResolver(method, ns, args);
        });
    }

    @SneakyThrows
    private static void injectInetAddressResolver(Class<?> type) {
        Method resolverMethod = type.getDeclaredMethod("resolver");
        Reflects.setAccess(resolverMethod);
        Object resolver = resolverMethod.invoke(null);
        Field field = type.getDeclaredField("resolver");
        Reflects.setAccess(field);
        field.set(null, inetAddressResolverProxy(resolver));
    }

    private static Object inetAddressResolverProxy(Object resolver) {
        Class<?> resolverInterface = Reflects.loadClass("java.net.spi.InetAddressResolver", true, false);
        if (resolverInterface == null) {
            throw new InvalidException("InetAddressResolver not found");
        }
        return Proxy.newProxyInstance(resolverInterface.getClassLoader(), new Class[]{resolverInterface}, (pObject, method, args) -> {
            if (Strings.hashEquals(method.getName(), M_1)) {
                String host = (String) args[0];
                DnsResolveInterceptor interceptor = nsInterceptor;
                try {
                    List<InetAddress> addresses = interceptor != null ? interceptor.resolveHost(null, host) : null;
                    if (addresses != null) {
                        if (addresses.isEmpty()) {
                            throw new UnknownHostException(host);
                        }
                        return addresses.stream();
                    }
                } catch (IllegalStateException | UnknownHostException e) {
                    throw e;
                } catch (Exception e) {
                    log.info("nsProxy error {}", e.getMessage());
                }
            }
            return invokePlatformResolver(method, resolver, args);
        });
    }

    private static Object invokePlatformResolver(Method method, Object target, Object[] args) throws Throwable {
        try {
            Reflects.setAccess(method);
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    public static EventLoopGroup reactor(String reactorName, boolean isTcp) {
        return reactors.computeIfAbsent(reactorName, k -> {
            int amount = RxConfig.INSTANCE.getNet().getReactorThreadAmount();
            return Epoll.isAvailable() ? new EpollEventLoopGroup(amount) : new NioEventLoopGroup(amount);
        });
    }

    public static EventLoopGroup localReactor(String reactorName) {
        String rn = reactorName == null ? ReactorNames.SHARED_LOCAL : reactorName;
        return localReactors.computeIfAbsent(rn, k -> {
            int amount = RxConfig.INSTANCE.getNet().getReactorThreadAmount();
            return new DefaultEventLoopGroup(amount <= 0 ? 1 : amount);
        });
    }

    private static final class NetPoolHolder {
        static final ThreadPool SCHEDULER = ThreadPool.createNetPool();
        static final ExecutorService EXECUTOR = ThreadPool.nonOwningWrapper(SCHEDULER, "Sockets.executor()");
    }

    public static ThreadPool scheduler() {
        return NetPoolHolder.SCHEDULER;
    }

    /**
     * Returns {@code true} if the current thread is a Netty {@link io.netty.channel.EventLoop} thread
     * (either an external Netty EventLoop via {@link io.netty.util.internal.ThreadExecutorMap} or one
     * managed by {@link Sockets}).
     */
    public static boolean isEventLoopThread() {
        io.netty.util.concurrent.EventExecutor current = io.netty.util.internal.ThreadExecutorMap.currentExecutor();
        if (current instanceof io.netty.channel.EventLoop) {
            return true;
        }
        Thread cur = Thread.currentThread();
        if (!(cur instanceof io.netty.util.concurrent.FastThreadLocalThread)
                || ThreadPool.isPoolWorkerThread()
                || org.rx.core.WheelTimer.isTimerThread()) {
            return false;
        }
        for (EventLoopGroup group : reactors.values()) {
            for (io.netty.util.concurrent.EventExecutor exec : group) {
                if (exec.inEventLoop(cur)) {
                    return true;
                }
            }
        }
        for (EventLoopGroup group : localReactors.values()) {
            for (io.netty.util.concurrent.EventExecutor exec : group) {
                if (exec.inEventLoop(cur)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static ExecutorService executor() {
        return NetPoolHolder.EXECUTOR;
    }

    public static TimeoutFuture<?> setTimeout(@NonNull Action task, long delay) {
        return Tasks.timer().setTimeout(task, delay, scheduler());
    }

    public static TimeoutFuture<?> setTimeout(@NonNull Action task, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return Tasks.timer().setTimeout(task, delay, taskId, flags, scheduler());
    }

    public static TimeoutFuture<?> setPriorityTimeout(@NonNull Action task, long delay) {
        return Tasks.timer().setPriorityTimeout(task, delay, null, null, scheduler(), null);
    }

    public static TimeoutFuture<?> setPriorityTimeout(@NonNull Action task, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            java.util.function.Consumer<Throwable> onFinalFailure) {
        return Tasks.timer().setPriorityTimeout(task, delay, taskId, flags, scheduler(), onFinalFailure);
    }

    public static ScheduledFuture<?> schedulePeriod(@NonNull Action task, long period) {
        return schedulePeriod(task, period, period);
    }

    public static ScheduledFuture<?> schedulePeriod(@NonNull Action task, long initialDelay, long period) {
        long init = initialDelay == 0 ? 1 : initialDelay;
        return Tasks.timer().setTimeout(task, d -> d == 0 ? init : period, null, Constants.TIMER_PERIOD_FLAG, scheduler());
    }

    // Don't use executor
    private static EventLoopGroup newEventLoop(int threadAmount) {
        return Epoll.isAvailable() ? new EpollEventLoopGroup(threadAmount) : new NioEventLoopGroup(threadAmount);
    }

    public static Class<? extends SocketChannel> tcpChannelClass() {
        return Epoll.isAvailable() ? EpollSocketChannel.class : NioSocketChannel.class;
    }

    public static Class<? extends DatagramChannel> udpChannelClass() {
        return Epoll.isAvailable() ? EpollDatagramChannel.class : NioDatagramChannel.class;
    }

    public static int reusePortBindCount(SocketConfig config, SocketAddress bindAddress) {
        if (!Epoll.isAvailable()) {
            return 1;
        }
        if (bindAddress != null) {
            if (!(bindAddress instanceof InetSocketAddress)) {
                return 1;
            }
            InetSocketAddress inetAddress = (InetSocketAddress) bindAddress;
            if (inetAddress.getPort() <= 0) {
                return 1;
            }
        }
        int bindCount = config == null ? -1 : config.getReusePortBindCount();
        if (bindCount < 0) {
            bindCount = RxConfig.INSTANCE.getNet().getReusePortBindCount();
        }
        if (bindCount == 0) {
            int cpuThreads = Math.max(1, Constants.CPU_THREADS);
            int reactorThreadAmount = RxConfig.INSTANCE.getNet().getReactorThreadAmount();
            int effectiveReactorThreads = reactorThreadAmount > 0 ? reactorThreadAmount : cpuThreads;
            return Math.max(1, Math.min(effectiveReactorThreads, cpuThreads));
        }
        return Math.max(1, bindCount);
    }

    /**
     * 统一处理 REUSEPORT 多 bind。
     * 仅在 Linux epoll + 固定 Inet 端口 + reusePortBindCount != 1 时创建多 listener。
     */
    public static List<Channel> bindChannels(Bootstrap bootstrap, SocketAddress bindAddress, SocketConfig config) {
        int bindCount = reusePortBindCount(config, bindAddress);
        List<Channel> channels = new ArrayList<>(bindCount);
        try {
            for (int i = 0; i < bindCount; i++) {
                Bootstrap bindBootstrap = i == 0 ? bootstrap : bootstrap.clone();
                if (bindCount > 1) {
                    bindBootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
                }
                ChannelFuture future = bindBootstrap.bind(bindAddress);
                future.addListener((ChannelFutureListener) f -> {
                    if (!f.isSuccess()) {
                        log.error("UDP bind {} fail", toString(bindAddress), f.cause());
                    }
                });
                future.syncUninterruptibly();
                channels.add(future.channel());
            }
        } catch (Throwable e) {
            for (Channel channel : channels) {
                channel.close();
            }
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new RuntimeException(e);
        }
        if (bindCount > 1) {
            log.info("UDP SO_REUSEPORT enabled bindAddress={} bindCount={}", toString(bindAddress), bindCount);
        }
        return channels;
    }

    /**
     * 统一处理 REUSEPORT 多 bind。
     * 仅在 Linux epoll + 固定 Inet 端口 + reusePortBindCount != 1 时创建多 listener。
     */
    public static List<Channel> bindChannels(ServerBootstrap bootstrap, SocketAddress bindAddress, SocketConfig config) {
        int bindCount = reusePortBindCount(config, bindAddress);
        List<Channel> channels = new ArrayList<>(bindCount);
        try {
            for (int i = 0; i < bindCount; i++) {
                ServerBootstrap bindBootstrap = i == 0 ? bootstrap : bootstrap.clone();
                if (bindCount > 1) {
                    bindBootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
                }
                ChannelFuture future = bindBootstrap.bind(bindAddress);
                future.addListener((ChannelFutureListener) f -> {
                    if (!f.isSuccess()) {
                        log.error("TCP bind {} fail", toString(bindAddress), f.cause());
                    }
                });
                future.syncUninterruptibly();
                channels.add(future.channel());
            }
        } catch (Throwable e) {
            for (Channel channel : channels) {
                channel.close();
            }
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new RuntimeException(e);
        }
        if (bindCount > 1) {
            log.info("TCP SO_REUSEPORT enabled bindAddress={} bindCount={}", toString(bindAddress), bindCount);
        }
        return channels;
    }

    // region tcp
    public static ServerBootstrap serverBootstrap(BiAction<SocketChannel> initChannel) {
        return serverBootstrap(null, initChannel);
    }

    public static ServerBootstrap serverBootstrap(SocketConfig config, BiAction<SocketChannel> initChannel) {
        return serverBootstrap(config, null, initChannel == null ? null : ch -> initChannel.accept((SocketChannel) ch));
    }

    public static ServerBootstrap serverBootstrap(SocketConfig config, SocketAddress listenHint, BiAction<Channel> initChannel) {
        if (config == null) {
            config = SocketConfig.EMPTY;
        }
        String rn = config.getReactorName();
        if (rn == null || Strings.hashEquals(rn, ReactorNames.SHARED_UDP)) {
            rn = ReactorNames.SHARED_TCP;
        }
        if (listenHint instanceof LocalAddress) {
            EventLoopGroup localGroup = localReactor(rn);
            ServerBootstrap b = new ServerBootstrap()
                    .group(localGroup, localGroup)
                    .channel(io.netty.channel.local.LocalServerChannel.class)
                    .childAttr(SocketConfig.ATTR_CONF, config);
            b.handler(GlobalChannelHandler.DEFAULT);
            if (initChannel != null) {
                b.attr(SocketConfig.ATTR_INIT_FN, (BiAction) initChannel);
                b.childHandler(SocketChannelInitializer.DEFAULT);
            }
            return b;
        }

        OptimalSettings op = ifNull(config.getOptimalSettings(), OptimalSettings.EMPTY);
        op.calculate();
        int backlog = op.backlog;
        WriteBufferWaterMark writeBufferWaterMark = op.writeBufferWaterMark;
        AdaptiveRecvByteBufAllocator recvByteBufAllocator = op.recvByteBufAllocator;
        int connectTimeoutMillis = config.getConnectTimeoutMillis();
        // REUSEPORT 多 bind 需要至少匹配的 boss 数量，才能让监听 socket 分散到多个 accept loop。
        final int bossThreadAmount = reusePortBindCount(config, null);
        EventLoopGroup worker = reactor(rn, true);
        EventLoopGroup boss = bossThreadAmount == 1 && RxConfig.INSTANCE.getNet().isShareTcpAcceptLoop()
                ? worker : newEventLoop(bossThreadAmount);
        ServerBootstrap b = new ServerBootstrap()
                .group(boss, worker)
                .channel(Epoll.isAvailable() ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, backlog)
                // .option(ChannelOption.SO_REUSEADDR, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .option(ChannelOption.RCVBUF_ALLOCATOR, recvByteBufAllocator)
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK, writeBufferWaterMark)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.RCVBUF_ALLOCATOR, recvByteBufAllocator)
                .childAttr(SocketConfig.ATTR_CONF, config);
        // When you call .handler()/.childHandler() multiple times on a Netty Bootstrap, only the last handler set is actually used.
        // parent channel bind log
        b.handler(GlobalChannelHandler.DEFAULT);
        if (writeBufferWaterMark != null) {
            b.childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, writeBufferWaterMark);
        }
        if (initChannel != null) {
            b.attr(SocketConfig.ATTR_INIT_FN, (BiAction) initChannel);
            b.childHandler(SocketChannelInitializer.DEFAULT);
        }
        return b;
    }

    public static void closeBootstrap(ServerBootstrap bootstrap) {
        if (bootstrap == null) {
            return;
        }

        ServerBootstrapConfig config = bootstrap.config();
        EventLoopGroup group = config.group();
        if (group != null && !reactors.containsValue(group) && !localReactors.containsValue(group)) {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        }
        group = config.childGroup();
        if (group != null && !reactors.containsValue(group) && !localReactors.containsValue(group)) {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        }
    }

    public static Bootstrap bootstrap(SocketConfig config, BiAction<SocketChannel> initChannel) {
        return bootstrap(null, config, initChannel);
    }

    public static Bootstrap bootstrap(EventLoopGroup eventLoopGroup, SocketConfig config, BiAction<SocketChannel> initChannel) {
        return bootstrap(eventLoopGroup, config, null, initChannel == null ? null : ch -> initChannel.accept((SocketChannel) ch));
    }

    public static Bootstrap bootstrap(SocketConfig config, SocketAddress connectHint, BiAction<Channel> initChannel) {
        return bootstrap(null, config, connectHint, initChannel);
    }

    public static Bootstrap bootstrap(EventLoopGroup eventLoopGroup, SocketConfig config, SocketAddress connectHint, BiAction<Channel> initChannel) {
        if (config == null) {
            config = SocketConfig.EMPTY;
        }
        String rn = config.getReactorName();
        if (rn == null || Strings.hashEquals(rn, ReactorNames.SHARED_UDP)) {
            rn = ReactorNames.SHARED_TCP;
        }
        boolean localConnect = connectHint instanceof LocalAddress;
        EventLoopGroup group = eventLoopGroup instanceof EventLoop ? ((EventLoop) eventLoopGroup).parent() : eventLoopGroup;
        if (localConnect && (group == null || group instanceof NioEventLoopGroup || group instanceof EpollEventLoopGroup)) {
            eventLoopGroup = localReactor(rn);
        } else if (eventLoopGroup == null || !localConnect && group instanceof DefaultEventLoopGroup) {
            eventLoopGroup = reactor(rn, true);
        }

        OptimalSettings op = ifNull(config.getOptimalSettings(), OptimalSettings.EMPTY);
        op.calculate();
        WriteBufferWaterMark writeBufferWaterMark = op.writeBufferWaterMark;
        AdaptiveRecvByteBufAllocator recvByteBufAllocator = op.recvByteBufAllocator;
        int connectTimeoutMillis = config.getConnectTimeoutMillis();
        Bootstrap b = new Bootstrap().group(eventLoopGroup);
        b.attr(SocketConfig.ATTR_CONF, config);
        b.attr(ATTR_CONNECT_HINT, connectHint);
        if (localConnect) {
            b.channel(LocalChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis);
        } else {
            b.channel(tcpChannelClass())
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .option(ChannelOption.SO_KEEPALIVE, true)
                    .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .option(ChannelOption.RCVBUF_ALLOCATOR, recvByteBufAllocator);
            b.resolver(tcpDnsAddressResolverGroup(config));
            if (writeBufferWaterMark != null) {
                b.option(ChannelOption.WRITE_BUFFER_WATER_MARK, writeBufferWaterMark);
            }
        }
        if (initChannel != null) {
            b.attr(SocketConfig.ATTR_INIT_FN, (BiAction) initChannel);
            b.handler(SocketChannelInitializer.DEFAULT);
        }
        return b;
    }

    public static void refreshTcpResolver(Bootstrap bootstrap, SocketAddress connectHint) {
        if (bootstrap == null || connectHint instanceof LocalAddress) {
            return;
        }

        Object conf = bootstrap.config().attrs().get(SocketConfig.ATTR_CONF);
        if (conf instanceof SocketConfig) {
            bootstrap.resolver(tcpDnsAddressResolverGroup((SocketConfig) conf));
        }
    }

    public static void addBefore(ChannelPipeline pipeline, String baseName, ChannelHandler... handlers) {
        for (int i = 0; i < handlers.length; i++) {
            ChannelHandler handler = handlers[i];
            pipeline.addBefore(baseName, handler.getClass().getSimpleName(), handler);
        }
    }

    public static void addAfter(ChannelPipeline pipeline, String baseName, ChannelHandler... handlers) {
        for (int i = handlers.length - 1; i > -1; i--) {
            ChannelHandler handler = handlers[i];
            pipeline.addAfter(baseName, handler.getClass().getSimpleName(), handler);
        }
    }

    static ChannelHandler newTcpCompressionEncoder(SocketConfig config, ZlibWrapper zlib) {
        int level = config != null ? config.getTcpCompressionLevel() : -1;
        return level < 0 ? ZlibCodecFactory.newZlibEncoder(zlib) : ZlibCodecFactory.newZlibEncoder(zlib, level);
    }

    static ChannelHandler newTcpClientCompressionEncoder(Channel channel, SocketConfig config, ZlibWrapper zlib) {
        // 客户端 DNS/connect 失败时 Channel 还未 active，避免 JdkZlibEncoder.close() flush trailer。
        return channel != null && channel.isActive()
                ? newTcpCompressionEncoder(config, zlib)
                : new ActiveTcpCompressionEncoderInstaller(config, zlib);
    }

    static final class ActiveTcpCompressionEncoderInstaller extends ChannelInboundHandlerAdapter {
        final SocketConfig config;
        final ZlibWrapper zlib;

        ActiveTcpCompressionEncoderInstaller(SocketConfig config, ZlibWrapper zlib) {
            this.config = config;
            this.zlib = zlib;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            ChannelPipeline pipeline = ctx.pipeline();
            ChannelHandlerContext current = pipeline.context(this);
            if (current != null) {
                pipeline.replace(current.name(), current.name(), newTcpCompressionEncoder(config, zlib));
            }
            ctx.fireChannelActive();
        }
    }

    public static boolean hasTcpCompressionHandlers(Channel channel) {
        if (channel == null) {
            return false;
        }
        ChannelPipeline pipeline = channel.pipeline();
        return pipeline.get(ZIP_ENCODER) != null || pipeline.get(ZIP_DECODER) != null;
    }

    public static boolean removeTcpCompressionHandlers(Channel channel) {
        if (channel == null) {
            return false;
        }
        ChannelPipeline pipeline = channel.pipeline();
        boolean removed = false;
        if (pipeline.get(ZIP_ENCODER) != null) {
            pipeline.remove(ZIP_ENCODER);
            removed = true;
        }
        if (pipeline.get(ZIP_DECODER) != null) {
            pipeline.remove(ZIP_DECODER);
            removed = true;
        }
        return removed;
    }

    public static boolean shouldBypassTcpCompression(InetSocketAddress dstEp) {
        return dstEp != null && TCP_COMPRESS_BYPASS_PORTS.contains(dstEp.getPort());
    }

    @SneakyThrows
    public static Channel addTcpServerHandler(Channel channel, SocketConfig config) {
        boolean isSocks = config instanceof SocksConfig;
        SocksConfig sc = isSocks ? (SocksConfig) config : null;
        boolean rssPrivate = isSocks && sc.isRssPrivateTransport();
        boolean strictCore = rssPrivate && sc.effectiveHandshakeMode() == HandshakeMode.CORE;
        boolean adaptiveHybrid = isSocks && !rssPrivate && sc.isAdaptiveTcp();
        boolean useCoreCarrier = rssPrivate || adaptiveHybrid;
        FlagsEnum<TransportFlags> flags = config.getTransportFlags();
        boolean hasNonSocksEgress = !isSocks && config.getEgressConfig() != null
                && config.getEgressConfig().getTcpCodec() != EgressCodec.NONE;
        if (flags == null) {
            if (!useCoreCarrier && !(isSocks && sc.effectiveServerEgressConfig().getTcpCodec() != EgressCodec.NONE)
                    && !hasNonSocksEgress) {
                return channel;
            }
            flags = TransportFlags.NONE.flags();
        }
        TransportFlags.validateNumericFlags(flags.getValue());

        ZlibWrapper zlib = ZlibWrapper.ZLIB;
        // 入站事件（如数据读取、连接建立等）由 ChannelInboundHandler 处理，传播方向是从 pipeline 的 head 到 tail。
        // 出站事件（如数据写入、连接关闭等）由 ChannelOutboundHandler 处理，传播方向是从 pipeline 的 tail 到 head。
        ChannelPipeline pipeline = channel.pipeline();
        if (!useCoreCarrier && flags.has(TransportFlags.TLS)) {
            pipeline.addLast(getSelfSignedTls().newHandler(channel.alloc()));
        }

        if (channel.attr(EgressCodec.ATTR_SELECTED).get() == null && pipeline.get(EgressCodec.AUTO_DETECTOR_NAME) == null) {
            if (rssPrivate) {
                org.rx.net.transport.core.TransportPipeline.installPhysicalServerEgress(pipeline, sc.effectiveServerEgressConfig(),
                        strictCore ? EgressCodec.InnerProtocol.TRANSPORT_CORE : EgressCodec.InnerProtocol.RSS_SOCKS);
            } else if (isSocks) {
                EgressConfig egress = sc.effectiveServerEgressConfig();
                if (egress.getTcpCodec() != EgressCodec.NONE) {
                    org.rx.net.transport.core.TransportPipeline.installPhysicalServerEgress(pipeline, egress, EgressCodec.InnerProtocol.RSS_SOCKS);
                }
            } else if (hasNonSocksEgress) {
                org.rx.net.transport.core.TransportPipeline.installPhysicalServerEgress(pipeline, config.getEgressConfig(), EgressCodec.InnerProtocol.TRANSPORT_CORE);
            }
        }

        // 先压缩再加密（outbound tail->head: ZIP_ENCODER -> CipherEncoder；inbound head->tail: CipherDecoder -> ZIP_DECODER）
        boolean hasCipherR = flags.has(TransportFlags.CIPHER_READ),
                hasCipherW = flags.has(TransportFlags.CIPHER_WRITE);
        if (useCoreCarrier && (hasCipherR || hasCipherW)) {
            throw new InvalidException("Cannot combine TransportCoreCarrier with legacy TransportFlags.CIPHER_*");
        }
        if (!useCoreCarrier && (hasCipherR || hasCipherW)) {
            if (config.getCipherKey() == null) {
                throw new InvalidException("Cipher key is empty");
            }
            channel.attr(SocketConfig.ATTR_CONF).set(config);
            if (hasCipherR) {
                pipeline.addLast(new CipherDecoder().channelHandlers());
            }
            if (hasCipherW) {
                pipeline.addLast(CipherEncoder.DEFAULT.channelHandlers());
            }
        }

        if (useCoreCarrier) {
            pipeline.addLast(org.rx.net.transport.core.TransportCoreCarrier.HANDLER_NAME,
                    org.rx.net.transport.core.TransportCoreCarrier.serverHandler(sc, strictCore));
        } else {
            org.rx.net.transport.core.TransportPipeline.installStreamCompression(
                    pipeline, null, ZIP_DECODER, ZIP_ENCODER,
                    flags.has(TransportFlags.COMPRESS_READ),
                    flags.has(TransportFlags.COMPRESS_WRITE),
                    config.getTcpCompressionLevel(),
                    org.rx.net.transport.core.TransportConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES,
                    false);
        }
        DiagnosticMetrics.installNetIoHandler(pipeline, DiagnosticMetrics.netComponent(config,
                isSocks ? DiagnosticMetrics.NET_SOCKS_SERVER : DiagnosticMetrics.NET_TRANSPORT_SERVER));
        dumpPipeline("server", channel);
        return channel;
    }

    public static Channel addTcpClientHandler(Channel channel, SocketConfig config) {
        return addTcpClientHandler(channel, config, null);
    }

    @SneakyThrows
    public static Channel addTcpClientHandler(Channel channel, SocketConfig config, InetSocketAddress SNISpoofing) {
        FlagsEnum<TransportFlags> flags = config.getTransportFlags();
        boolean isSocks = config instanceof SocksConfig;
        SocksConfig sc = isSocks ? (SocksConfig) config : null;
        if (isSocks) {
            channel.attr(org.rx.net.transport.core.TransportCoreCarrier.ATTR_CLIENT_SOCKS_CONFIG).set(sc);
        }
        boolean wantAead = isSocks && flags != null && flags.has(TransportFlags.RSS_PSK_AES);
        if (wantAead && sc.effectiveSecurityMode() == SecurityMode.NONE) {
            throw new InvalidException("Protected RSS TCP connection cannot run with SecurityMode.NONE");
        }
        boolean explicitCore = isSocks && sc.effectiveHandshakeMode() == HandshakeMode.CORE;
        boolean useCoreCarrier = isSocks && (wantAead
                || (explicitCore && (sc.isRssPrivateTransport() || sc.isAdaptiveTcp()
                || sc.effectiveClientEgressConfig().getTcpCodec() != EgressCodec.NONE)));
        boolean rssPrivate = isSocks && sc.isRssPrivateTransport();
        boolean hasSocksEgress = isSocks && sc.effectiveClientEgressConfig().getTcpCodec() != EgressCodec.NONE;
        boolean hasNonSocksEgress = !isSocks && config.getEgressConfig() != null
                && config.getEgressConfig().getTcpCodec() != EgressCodec.NONE;
        if (flags == null) {
            if (!useCoreCarrier && !hasSocksEgress && !rssPrivate && !hasNonSocksEgress) {
                return channel;
            }
            flags = TransportFlags.NONE.flags();
        }
        TransportFlags.validateNumericFlags(flags.getValue());

        ZlibWrapper zlib = ZlibWrapper.ZLIB;
        ChannelPipeline pipeline = channel.pipeline();
        if (channel.attr(EgressCodec.ATTR_SELECTED).get() == null) {
            if (isSocks && (useCoreCarrier || rssPrivate || hasSocksEgress)) {
                org.rx.net.transport.core.TransportPipeline.installPhysicalClientEgress(pipeline, sc.effectiveClientEgressConfig());
            } else if (hasNonSocksEgress) {
                org.rx.net.transport.core.TransportPipeline.installPhysicalClientEgress(pipeline, config.getEgressConfig());
            }
        }
        if (useCoreCarrier) {
            channel.attr(org.rx.net.transport.core.TransportCoreCarrier.ATTR_CORE_HANDSHAKE_ACTIVE).set(Boolean.TRUE);
            pipeline.addLast(org.rx.net.transport.core.TransportCoreCarrier.HANDLER_NAME,
                    org.rx.net.transport.core.TransportCoreCarrier.clientHandler(sc));
        } else if (flags.has(TransportFlags.TLS)) {
            SslContext tls = SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build();
            if (SNISpoofing == null) {
                SNISpoofing = Sockets.parseEndpoint("qq.com:443");
            }
            pipeline.addLast(tls.newHandler(channel.alloc(), SNISpoofing.getHostString(), SNISpoofing.getPort()));
        }

        boolean deferBusinessZlib = useCoreCarrier || rssPrivate || (isSocks && sc.isAdaptiveTcp());
        boolean hasCipherR = flags.has(TransportFlags.CIPHER_READ),
                hasCipherW = flags.has(TransportFlags.CIPHER_WRITE);
        if (useCoreCarrier && (hasCipherR || hasCipherW)) {
            throw new InvalidException("Cannot combine TransportCoreCarrier with legacy TransportFlags.CIPHER_*");
        }
        if (!useCoreCarrier && (hasCipherR || hasCipherW)) {
            if (config.getCipherKey() == null) {
                throw new InvalidException("Cipher key is empty");
            }
            channel.attr(SocketConfig.ATTR_CONF).set(config);
            if (hasCipherR) {
                pipeline.addLast(new CipherDecoder().channelHandlers());
            }
            if (hasCipherW) {
                pipeline.addLast(CipherEncoder.DEFAULT.channelHandlers());
            }
        }

        if (!deferBusinessZlib) {
            org.rx.net.transport.core.TransportPipeline.installStreamCompression(
                    pipeline, null, ZIP_DECODER, ZIP_ENCODER,
                    flags.has(TransportFlags.COMPRESS_READ),
                    flags.has(TransportFlags.COMPRESS_WRITE),
                    config.getTcpCompressionLevel(),
                    org.rx.net.transport.core.TransportConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES,
                    true);
        }
        DiagnosticMetrics.installNetIoHandler(pipeline, DiagnosticMetrics.netComponent(config,
                isSocks ? DiagnosticMetrics.NET_SOCKS_CLIENT : DiagnosticMetrics.NET_TRANSPORT_CLIENT));
        dumpPipeline("client", channel);
        if (config.getSocksCarrierProxy() != null) {
            org.rx.net.socks.RssSocksCarrier.installTcp(channel, config.getSocksCarrierProxy(), SNISpoofing, config.getConnectTimeoutMillis(),
                    isSocks ? sc.getSocksCarrierOuterMtu() : 0);
        }
        return channel;
    }

    @SneakyThrows
    public static SslContext getSelfSignedTls() {
        SelfSignedCertificate certificate = new SelfSignedCertificate("localhost");
        return SslContextBuilder.forServer(certificate.certificate(), certificate.privateKey()).build();
    }

    @SneakyThrows
    public static SslContext sslContext(String certificatePath, String certificatePassword) {
        if (Strings.isEmpty(certificatePath)) {
            log.warn("TLS enabled without certificate, use localhost self-signed certificate");
            return getSelfSignedTls();
        }
        File file = new File(certificatePath);
        if (!file.exists()) {
            log.warn("Certificate file not found: {}", certificatePath);
            return getSelfSignedTls();
        }

        if (certificatePath.endsWith(".pfx") || certificatePath.endsWith(".p12") || certificatePath.endsWith(".jks")) {
            KeyStore keyStore = KeyStore.getInstance(certificatePath.endsWith(".jks") ? "JKS" : "PKCS12");
            try (InputStream is = java.nio.file.Files.newInputStream(file.toPath())) {
                keyStore.load(is, certificatePassword == null ? null : certificatePassword.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, certificatePassword == null ? null : certificatePassword.toCharArray());
            return SslContextBuilder.forServer(kmf).build();
        }
        return SslContextBuilder.forServer(file, file, certificatePassword).build();
    }

    public static void dumpPipeline(String prefix, Channel channel) {
        if (log.isDebugEnabled()) {
            ChannelPipeline pipeline = channel.pipeline();
            StringBuilder in = new StringBuilder();
            StringBuilder out = new StringBuilder();
            for (Map.Entry<String, ChannelHandler> entry : pipeline) {
                String handlerName = entry.getKey();
                ChannelHandler handler = entry.getValue();
                if (handler instanceof ChannelInboundHandler) {
                    in.append(handlerName).append(", ");
                    // in.appendMessageFormat(" {}[{}]", handlerName, handler);
                }
                if (handler instanceof ChannelOutboundHandler) {
                    out.append(handlerName).append(", ");
                    // out.appendMessageFormat(" {}[{}]", handlerName, handler);
                }
            }
            if (!in.isEmpty()) {
                in.setLength(in.length() - 2);
            }
            if (!out.isEmpty()) {
                out.setLength(out.length() - 2);
            }
            log.debug("Dump pipeline {}\nInbound: {}\nOutbound: {}", prefix, in, out);
        }
    }

    public static <T> T getAttr(Channel chnl, AttributeKey<T> key) {
        return getAttr(chnl, key, true);
    }

    public static <T> T getAttr(Channel chnl, AttributeKey<T> key, boolean throwOnEmpty) {
        T v = chnl.attr(key).get();
        Channel parent;
        if (v == null && (parent = chnl.parent()) != null) {
            v = parent.attr(key).get();
            if (v == null && throwOnEmpty) {
                throw new InvalidException("Attr {} not exist", key);
            }
        }
        return v;
    }
    // endregion

    private static Bootstrap newUdpBootstrap(EventLoopGroup group, boolean reuseAddress) {
        return new Bootstrap()
                .group(group)
                .channel(udpChannelClass())
                .option(ChannelOption.SO_REUSEADDR, reuseAddress)
                .option(ChannelOption.SO_RCVBUF, UDP_SOCKET_BUF_BYTES)
                .option(ChannelOption.SO_SNDBUF, UDP_SOCKET_BUF_BYTES);
    }

    /** Exclusive transport socket on the caller's loop. The caller installs its own pipeline before binding. */
    public static Bootstrap transportUdpBootstrap(EventLoopGroup group, int maxDatagramSize) {
        return configureUdpRecvBatching(newUdpBootstrap(group, false), maxDatagramSize);
    }

    public static Bootstrap udpBootstrap(SocketConfig config, BiAction<DatagramChannel> initChannel) {
        return udpBootstrap(config, false, initChannel);
    }

    // BlockingOperationException 因为执行sync()-wait和notify的是同一个EventLoop中的线程
    // DefaultDatagramChannelConfig
    @SneakyThrows
    public static Bootstrap udpBootstrap(SocketConfig config, boolean multicast, BiAction<DatagramChannel> initChannel) {
        if (config == null) {
            config = SocketConfig.EMPTY;
        }
        String rn = config.getReactorName();
        if (rn == null || Strings.hashEquals(rn, ReactorNames.SHARED_TCP)) {
            rn = ReactorNames.SHARED_UDP;
        }

        OptimalSettings op = ifNull(config.getOptimalSettings(), OptimalSettings.EMPTY);
        op.calculate();
        // UDP recvfrom truncates any datagram larger than the single-read buffer; pooled 64 KiB is released per tick.
        Bootstrap b = newUdpBootstrap(reactor(rn, false), true)
                .option(ChannelOption.RCVBUF_ALLOCATOR, UDP_RECV_ALLOCATOR)
                .attr(SocketConfig.ATTR_CONF, config);
        if (multicast) {
            NetworkInterface mif = NetworkInterface.getByInetAddress(Sockets.getLocalAddress(true));
            b.option(ChannelOption.SO_BROADCAST, true)
                    .option(ChannelOption.IP_MULTICAST_IF, mif);
        }
        final SocketConfig finalConfig = config;
        b.attr(SocketConfig.ATTR_INIT_FN, (BiAction<Channel>) ch -> {
            addUdpHandler(ch, finalConfig);
            if (initChannel != null) {
                initChannel.accept((DatagramChannel) ch);
            }
        });
        b.handler(SocketChannelInitializer.DEFAULT);
        return b;
    }

    /**
     * 安装 UDP 统一处理管线，包括最终 MTU/背压出口、压缩、冗余、FEC 和网络指标。
     * <p>
     * {@link #udpBootstrap(SocketConfig, BiAction)} 创建的 channel 已自动调用本方法；
     * 直接组装 DatagramChannel 时可显式调用。本方法支持重复调用，不重复安装 handler。
     */
    public static Channel addUdpHandler(Channel channel, SocketConfig config) {
        if (channel == null) {
            throw new InvalidException("UDP channel is null");
        }
        SocketConfig actual = config == null ? SocketConfig.EMPTY : config;
        addUdpOptimizationHandlers(channel.pipeline(), actual);
        DiagnosticMetrics.installNetIoHandler(channel.pipeline(), actual instanceof SocksConfig
                ? DiagnosticMetrics.NET_SOCKS_CLIENT : DiagnosticMetrics.NET_TRANSPORT_CLIENT);
        return channel;
    }

    /**
     * 为已确认支持当前 UDP 能力的对端登记优化功能。
     * <p>
     * 压缩和旧冗余仅对登记 peer 生效；UdpResilience 在 {@code resilienceAll=false}
     * 时仅对登记 peer 生效，在 {@code resilienceAll=true} 时无需登记。
     */
    public static void addUdpPeer(Channel channel, SocketConfig config, InetSocketAddress remoteAddress) {
        if (channel == null || remoteAddress == null || config == null) {
            return;
        }
        if (config.isUdpCompressEnabled() || isUdpRedundantEnabled(config)) {
            UdpPeerAttributes.addEncodePeer(channel, remoteAddress);
        }
        if (isUdpResilienceEnabled(config) && !config.getUdpResilience().isResilienceAll()) {
            UdpResilienceAttributes.addResiliencePeer(channel, remoteAddress);
        }
    }

    /**
     * 清理 {@link #addUdpPeer(Channel, SocketConfig, InetSocketAddress)} 登记的对端状态。
     */
    public static void removeUdpPeer(Channel channel, SocketConfig config, InetSocketAddress remoteAddress) {
        if (channel == null || remoteAddress == null || config == null) {
            return;
        }
        if (config.isUdpCompressEnabled() || isUdpRedundantEnabled(config)) {
            UdpPeerAttributes.removeEncodePeer(channel, remoteAddress);
        }
        if (isUdpResilienceEnabled(config) && !config.getUdpResilience().isResilienceAll()) {
            UdpResilienceAttributes.removeResiliencePeer(channel, remoteAddress);
        }
    }

    /**
     * 向 pipeline 添加 UDP 多倍发包的 Decoder（入站去重）和 Encoder（出站冗余发送）。
     * 支持静态模式和自适应模式。
     * <p>
     * 通过 {@link #udpBootstrap(SocketConfig, BiAction)} 创建 DatagramChannel 时会自动调用；
     * 仅在自行组装 pipeline 时才需要直接调用本方法。
     */
    public static void addRedundantHandlers(ChannelPipeline pipeline, SocketConfig config) {
        addUdpOptimizationHandlers(pipeline, config);
    }

    /**
     * 向 pipeline 添加 UDP 压缩 / 多倍发包优化 Handler。
     * <p>
     * 必须在业务/protocol outbound handler 之前安装。最终出站顺序为：
     * 业务写出 -> 压缩 -> 多倍发送 -> final egress guard -> transport。
     */
    public static void addUdpOptimizationHandlers(ChannelPipeline pipeline, SocketConfig config) {
        if (config == null) {
            config = SocketConfig.EMPTY;
        }
        boolean compressEnabled = config.isUdpCompressEnabled();
        boolean redundantEnabled = isUdpRedundantEnabled(config);
        boolean resilienceEnabled = isUdpResilienceEnabled(config);
        addUdpFinalEgressGuard(pipeline, config, redundantEnabled || resilienceEnabled);
        if (!compressEnabled && !redundantEnabled && !resilienceEnabled) {
            return;
        }

        // Outbound handlers run in reverse pipeline order:
        // protocol -> compress -> redundant -> resilience -> final guard.
        if (resilienceEnabled) {
            UdpResilience.install(pipeline, config.getUdpResilience());
        }

        int multiplier = config.getUdpRedundantMultiplier();
        if (redundantEnabled) {
            org.rx.net.udp.UdpRedundantMultiplierResolver resolver = config.buildUdpRedundantMultiplierResolver();
            if (config.isUdpRedundantAdaptive()) {
                org.rx.net.udp.UdpRedundantStats stats = new org.rx.net.udp.UdpRedundantStats(
                        multiplier, // 尊重用户配置的初始倍率
                        config.getUdpRedundantMinMultiplier(),
                        config.getUdpRedundantMaxMultiplier(),
                        config.getUdpRedundantIntervalMicros(),
                        config.getUdpRedundantLossThresholdHigh(),
                        config.getUdpRedundantLossThresholdLow(),
                        config.getUdpRedundantStablePeriods());
                if (pipeline.get(org.rx.net.udp.UdpRedundantDecoder.class.getSimpleName()) == null) {
                    pipeline.addLast(org.rx.net.udp.UdpRedundantDecoder.class.getSimpleName(), new org.rx.net.udp.UdpRedundantDecoder(stats));
                }
                if (compressEnabled && pipeline.get(UdpCompressDecoder.class.getSimpleName()) == null) {
                    pipeline.addLast(UdpCompressDecoder.class.getSimpleName(),
                            new UdpCompressDecoder());
                }
                if (pipeline.get(org.rx.net.udp.UdpRedundantEncoder.class.getSimpleName()) == null) {
                    pipeline.addLast(org.rx.net.udp.UdpRedundantEncoder.class.getSimpleName(), new org.rx.net.udp.UdpRedundantEncoder(stats, resolver));
                }
            } else {
                if (pipeline.get(org.rx.net.udp.UdpRedundantDecoder.class.getSimpleName()) == null) {
                    pipeline.addLast(org.rx.net.udp.UdpRedundantDecoder.class.getSimpleName(), new org.rx.net.udp.UdpRedundantDecoder());
                }
                if (compressEnabled && pipeline.get(UdpCompressDecoder.class.getSimpleName()) == null) {
                    pipeline.addLast(UdpCompressDecoder.class.getSimpleName(),
                            new UdpCompressDecoder());
                }
                if (pipeline.get(org.rx.net.udp.UdpRedundantEncoder.class.getSimpleName()) == null) {
                    pipeline.addLast(org.rx.net.udp.UdpRedundantEncoder.class.getSimpleName(),
                            new org.rx.net.udp.UdpRedundantEncoder(multiplier, config.getUdpRedundantIntervalMicros(), resolver));
                }
            }
        } else if (compressEnabled && pipeline.get(UdpCompressDecoder.class.getSimpleName()) == null) {
            pipeline.addLast(UdpCompressDecoder.class.getSimpleName(),
                    new UdpCompressDecoder());
        }

        if (compressEnabled && pipeline.get(UdpCompressEncoder.class.getSimpleName()) == null) {
            pipeline.addLast(UdpCompressEncoder.class.getSimpleName(),
                    new UdpCompressEncoder(org.rx.net.udp.UdpCompressConfig.fromSocketConfig(config)));
        }
    }

    public static void addUdpFinalEgressGuard(ChannelPipeline pipeline, SocketConfig config) {
        addUdpFinalEgressGuard(pipeline, config, false);
    }

    static void addUdpFinalEgressGuard(ChannelPipeline pipeline, SocketConfig config, boolean forceBackpressure) {
        if (pipeline.get(UDP_FINAL_EGRESS_GUARD) != null || pipeline.get(UdpFinalEgressGuardHandler.class) != null) {
            return;
        }
        pipeline.addLast(UDP_FINAL_EGRESS_GUARD,
                new UdpFinalEgressGuardHandler(config == null ? SocketConfig.EMPTY : config, forceBackpressure));
    }

    private static boolean isUdpRedundantEnabled(SocketConfig config) {
        return config != null
                && (config.getUdpRedundantMultiplier() > 1
                || config.isUdpRedundantAdaptive()
                || config.hasUdpRedundantDestinationRules());
    }

    private static boolean isUdpResilienceEnabled(SocketConfig config) {
        return config != null && config.getUdpResilience() != null && config.getUdpResilience().isEnabled();
    }

    public static void writeAndFlush(Channel channel, @NonNull Queue<?> packs) {
        EventLoop eventLoop = channel.eventLoop();
        if (eventLoop.inEventLoop()) {
            Object pack;
            while ((pack = packs.poll()) != null) {
                channel.write(pack).addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
            }
            channel.flush();
            return;
        }

        eventLoop.execute(() -> {
            Object pack;
            while ((pack = packs.poll()) != null) {
                channel.write(pack).addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
            }
            channel.flush();
        });
    }

    /**
     * UDP 没有 TCP 那种传输层背压，这里做的是应用层写侧过载保护：
     * 1) inactive / notWritable 直接丢弃
     * 2) 基于每个 channel 的待完成写入字节数做软上限保护
     */
    public static UdpWriteResult writeUdp(Channel channel, DatagramPacket packet, String metricPrefix, String tags) {
        return writeUdp(channel, packet, metricPrefix, tags, null);
    }

    public static UdpWriteResult writeUdp(Channel channel, DatagramPacket packet, String metricPrefix, String tags,
                                          ChannelFutureListener completionListener) {
        return writeUdp(channel, packet, null, metricPrefix, tags, completionListener);
    }

    public static UdpWriteResult writeUdp(Channel channel, DatagramPacket packet, SocketConfig config,
                                          String metricPrefix, String tags) {
        return writeUdp(channel, packet, config, metricPrefix, tags, null);
    }

    public static UdpWriteResult writeUdp(Channel channel, DatagramPacket packet, SocketConfig config,
                                          String metricPrefix, String tags,
                                          ChannelFutureListener completionListener) {
        if (packet == null) {
            return UdpWriteResult.WRITE_THROWN;
        }
        if (channel == null) {
            releaseUdpPacket(packet, metricPrefix, tags, "null-channel", 0, 0);
            return UdpWriteResult.WRITE_THROWN;
        }

        int bytes = packet.content().readableBytes();
        boolean finalGuard = hasUdpFinalEgressGuard(channel);
        if (!channel.isActive()) {
            releaseUdpPacket(packet, metricPrefix, tags, "inactive", 0, 0);
            return UdpWriteResult.CHANNEL_INACTIVE;
        }

        InetSocketAddress recipient = packet.recipient();
        if (recipient != null && recipient.isUnresolved() && !finalGuard) {
            releaseUdpPacket(packet, metricPrefix, tags, "unresolved-recipient", 0, udpWriteLimitBytes(channel));
            log.warn("UDP write drop unresolved recipient channel={} recipient={}", channel, recipient);
            return UdpWriteResult.UNRESOLVED_RECIPIENT;
        }

        AtomicInteger pendingBytes = null;
        AtomicInteger pendingPackets = null;
        int limitBytes = 0;
        int limitPackets = 0;
        UdpBackpressureDecision decision = UdpBackpressureDecision.ALLOW_UNTRACKED;
        int queuedBytes = 0;
        if (!finalGuard) {
            int udpMtu = udpMtu(channel, config);
            if (!(packet instanceof UdpMtuProbeDatagramPacket) && udpMtu > 0 && bytes > udpMtu) {
                releaseUdpPacketByMtu(packet, metricPrefix, tags, bytes, udpMtu);
                return UdpWriteResult.MTU_EXCEEDED;
            }

            pendingBytes = udpPendingWriteBytesState(channel);
            pendingPackets = udpPendingWritePacketsState(channel);
            limitBytes = udpWriteLimitBytes(channel);
            limitPackets = NetworkFlowControl.DEFAULT.udpBackpressurePolicy().writeLimitPackets(channel);
            decision = NetworkFlowControl.DEFAULT.udpBackpressurePolicy()
                    .reserve(channel, bytes, pendingBytes, pendingPackets, limitBytes, limitPackets, "");
            if (!decision.accepted) {
                releaseUdpPacket(packet, metricPrefix, tags, decision.reason, decision.queuedBytes, decision.limitBytes,
                        decision.queuedPackets, decision.limitPackets);
                return decision.result;
            }
            if (decision.tracked) {
                queuedBytes = Math.max(0, pendingBytes.get());
            }
        }

        try {
            AtomicInteger finalPendingBytes = pendingBytes;
            AtomicInteger finalPendingPackets = pendingPackets;
            int finalLimitBytes = limitBytes;
            int finalLimitPackets = limitPackets;
            UdpBackpressureDecision finalDecision = decision;
            channel.writeAndFlush(packet).addListener((ChannelFutureListener) f -> {
                if (finalDecision.tracked) {
                    NetworkFlowControl.DEFAULT.udpBackpressurePolicy().release(bytes,
                            finalPendingBytes, finalPendingPackets, finalLimitPackets);
                }
                if (!f.isSuccess() && !finalGuard) {
                    recordUdpMetric(metricPrefix, "drop.count",
                            appendUdpMetricTags(tags, "reason=write-fail,limitBucket=" + udpLimitBucket(finalLimitBytes)));
                    log.warn("UDP write fail channel={} recipient={}", channel, packet.recipient(), f.cause());
                }
                if (completionListener != null) {
                    try {
                        completionListener.operationComplete(f);
                    } catch (Exception e) {
                        log.warn("UDP write completion listener failed channel={}", channel, e);
                    }
                }
            });
            return UdpWriteResult.ACCEPTED;
        } catch (Throwable e) {
            if (decision.tracked) {
                NetworkFlowControl.DEFAULT.udpBackpressurePolicy().release(bytes, pendingBytes, pendingPackets, limitPackets);
            }
            releaseUdpPacket(packet, metricPrefix, tags, "write-throw", queuedBytes, limitBytes);
            log.warn("UDP write throw channel={} recipient={}", channel, packet.recipient(), e);
            return UdpWriteResult.WRITE_THROWN;
        }
    }

    public static int udpPendingWriteBytes(Channel channel) {
        AtomicInteger state = channel.attr(ATTR_UDP_PENDING_WRITE_BYTES).get();
        return state == null ? 0 : Math.max(0, state.get());
    }

    public static int udpPendingWritePackets(Channel channel) {
        AtomicInteger state = channel.attr(ATTR_UDP_PENDING_WRITE_PACKETS).get();
        return state == null ? 0 : Math.max(0, state.get());
    }

    public static int udpWriteLimitBytes(Channel channel) {
        return NetworkFlowControl.DEFAULT.udpBackpressurePolicy().writeLimitBytes(channel);
    }

    public static int udpWriteLimitBytesByWatermark(Channel channel) {
        SocketConfig config = channel.attr(SocketConfig.ATTR_CONF).get();
        OptimalSettings op = config == null ? OptimalSettings.EMPTY : ifNull(config.getOptimalSettings(), OptimalSettings.EMPTY);
        WriteBufferWaterMark waterMark = op.writeBufferWaterMark;
        if (waterMark != null) {
            return Math.max(DEFAULT_UDP_WRITE_LIMIT_BYTES, waterMark.high());
        }
        return DEFAULT_UDP_WRITE_LIMIT_BYTES;
    }

    public static boolean hasUdpFinalEgressGuard(Channel channel) {
        return channel.pipeline().get(UdpFinalEgressGuardHandler.class) != null
                || channel.pipeline().get(UDP_FINAL_EGRESS_GUARD) != null;
    }

    private static int udpMtu(Channel channel, SocketConfig override) {
        SocketConfig config = udpEffectiveConfig(channel, override);
        return config != null ? Math.max(0, config.getUdpMtu()) : 0;
    }

    public static SocketConfig udpEffectiveConfig(Channel channel, SocketConfig override) {
        return override != null ? override : channel.attr(SocketConfig.ATTR_CONF).get();
    }

    public static String udpFinalMetricPrefix(SocketConfig config) {
        if (config instanceof ShadowsocksConfig) {
            return "ss.udp";
        }
        if (config instanceof SocksConfig) {
            return "socks.udp";
        }
        return "udp";
    }

    public static AtomicInteger udpPendingWriteBytesState(Channel channel) {
        AtomicInteger state = channel.attr(ATTR_UDP_PENDING_WRITE_BYTES).get();
        if (state != null) {
            return state;
        }
        AtomicInteger newState = new AtomicInteger();
        AtomicInteger oldState = channel.attr(ATTR_UDP_PENDING_WRITE_BYTES).setIfAbsent(newState);
        return oldState != null ? oldState : newState;
    }

    public static AtomicInteger udpPendingWritePacketsState(Channel channel) {
        AtomicInteger state = channel.attr(ATTR_UDP_PENDING_WRITE_PACKETS).get();
        if (state != null) {
            return state;
        }
        AtomicInteger newState = new AtomicInteger();
        AtomicInteger oldState = channel.attr(ATTR_UDP_PENDING_WRITE_PACKETS).setIfAbsent(newState);
        return oldState != null ? oldState : newState;
    }

    public static void releaseUdpPacket(DatagramPacket packet, String metricPrefix, String tags,
                                        String reason, int queuedBytes, int limitBytes) {
        releaseUdpPacket(packet, metricPrefix, tags, reason, queuedBytes, limitBytes, 0, 0);
    }

    public static void releaseUdpPacket(DatagramPacket packet, String metricPrefix, String tags,
                                        String reason, int queuedBytes, int limitBytes,
                                        int queuedPackets, int limitPackets) {
        Bytes.release(packet);
        String metricTags = appendUdpMetricTags(tags, udpDropLimitTags(reason, limitBytes, limitPackets));
        recordUdpMetric(metricPrefix, "drop.count",
                metricTags);
        if (queuedBytes > 0) {
            recordUdpMetric(metricPrefix, "pending.write.bytes", metricTags, queuedBytes);
        }
        if (queuedPackets > 0) {
            recordUdpMetric(metricPrefix, "pending.write.packets", metricTags, queuedPackets);
        }
    }

    public static void releaseUdpPacketByMtu(DatagramPacket packet, String metricPrefix, String tags,
                                             int bytes, int udpMtu) {
        Bytes.release(packet);
        String metricTags = appendUdpMetricTags(tags,
                "reason=mtu-exceeded,mtuBucket=" + udpMtuBucket(udpMtu));
        recordUdpMetric(metricPrefix, "drop.count", metricTags);
        recordUdpMetric(metricPrefix, "mtu.drop.count", metricTags);
        recordUdpMetric(metricPrefix, "mtu.drop.bytes", metricTags, bytes);
    }

    public static void recordUdpMetric(String metricPrefix, String suffix, String tags) {
        recordUdpMetric(metricPrefix, suffix, tags, 1D);
    }

    public static void recordUdpMetric(String metricPrefix, String suffix, String tags, double value) {
        if (metricPrefix == null) {
            return;
        }
        DiagnosticMetrics.record(metricPrefix + "." + suffix, value, tags);
    }

    public static String appendUdpMetricTags(String tags, String extra) {
        if (extra == null || extra.isEmpty()) {
            return tags;
        }
        if (tags == null || tags.isEmpty()) {
            return extra;
        }
        return tags + "," + extra;
    }

    private static String udpDropLimitTags(String reason, int limitBytes, int limitPackets) {
        if (limitPackets <= 0) {
            return "reason=" + reason + ",limitBucket=" + udpLimitBucket(limitBytes);
        }
        return "reason=" + reason + ",limitBucket=" + udpLimitBucket(limitBytes)
                + ",packetLimitBucket=" + udpPacketLimitBucket(limitPackets);
    }

    public static String udpMetricTags(String component, String path, String flow, String result, String reason) {
        StringBuilder b = new StringBuilder(64);
        appendUdpMetricTag(b, "component", component);
        appendUdpMetricTag(b, "path", path);
        appendUdpMetricTag(b, "flow", flow);
        appendUdpMetricTag(b, "result", result);
        appendUdpMetricTag(b, "reason", reason);
        return b.toString();
    }

    private static void appendUdpMetricTag(StringBuilder b, String name, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (b.length() > 0) {
            b.append(',');
        }
        b.append(name).append('=').append(value);
    }

    public static String udpLimitBucket(int limitBytes) {
        if (limitBytes <= 64 * 1024) {
            return "lte64k";
        }
        if (limitBytes <= 256 * 1024) {
            return "lte256k";
        }
        if (limitBytes <= 1024 * 1024) {
            return "lte1m";
        }
        return "gt1m";
    }

    private static String udpPacketLimitBucket(int limitPackets) {
        if (limitPackets <= 0) {
            return "disabled";
        }
        if (limitPackets <= 32) {
            return "lte32";
        }
        if (limitPackets <= 128) {
            return "lte128";
        }
        if (limitPackets <= 512) {
            return "lte512";
        }
        return "gt512";
    }

    private static String udpMtuBucket(int udpMtu) {
        if (udpMtu <= 1200) {
            return "lte1200";
        }
        if (udpMtu <= 1300) {
            return "lte1300";
        }
        if (udpMtu <= 1400) {
            return "lte1400";
        }
        if (udpMtu <= 1500) {
            return "lte1500";
        }
        return "gt1500";
    }

    public static final int READ_PAUSE_BACKPRESSURE = 1;
    public static final int READ_PAUSE_CONNECT_PENDING = 1 << 1;
    public static final int READ_PAUSE_BANDWIDTH = 1 << 2;
    private static final AttributeKey<java.util.concurrent.atomic.AtomicInteger> ATTR_READ_PAUSE_MASK =
            AttributeKey.valueOf("rxReadPauseMask");

    /**
     * 优雅暂停 read（避免重复调用 setAutoRead）
     */
    public static void disableAutoRead(Channel ch) {
        if (ch == null || !ch.isOpen()) {
            return;
        }
        try {
            ChannelConfig config = ch.config();
            if (config.isAutoRead()) {
                config.setAutoRead(false);
            }
        } catch (RuntimeException e) {
            if (isBenignAutoReadCloseError(ch, e)) {
                log.debug("Ignore disableAutoRead on closing channel {}: {}", ch, e.toString());
                return;
            }
            throw e;
        }
    }

    /**
     * 优雅恢复 read
     */
    public static void enableAutoRead(Channel ch) {
        if (ch == null || !ch.isOpen() || !ch.isActive() || !ch.isRegistered()) {
            return;
        }
        if (ch instanceof io.netty.channel.socket.DuplexChannel
                && ((io.netty.channel.socket.DuplexChannel) ch).isInputShutdown()) {
            return;
        }
        try {
            ChannelConfig config = ch.config();
            if (!config.isAutoRead()) {
                config.setAutoRead(true);
                // 如果之前有积压的 read，可以立即拉数据，减少一个 EventLoop 轮次延迟
                ch.read();
            }
        } catch (RuntimeException e) {
            if (isBenignAutoReadCloseError(ch, e)) {
                log.debug("Ignore enableAutoRead on closing channel {}: {}", ch, e.toString());
                return;
            }
            throw e;
        }
    }

    private static boolean isBenignAutoReadCloseError(Channel ch, Throwable err) {
        if (ch == null || !ch.isOpen() || !ch.isActive() || !ch.isRegistered()) {
            org.rx.diagnostic.DiagnosticMetrics.record("net.autoread.benign_close_ignored", 1D);
            return true;
        }
        if (ch instanceof io.netty.channel.socket.DuplexChannel
                && ((io.netty.channel.socket.DuplexChannel) ch).isInputShutdown()) {
            org.rx.diagnostic.DiagnosticMetrics.record("net.autoread.benign_close_ignored", 1D);
            return true;
        }
        for (Throwable c = err; c != null; c = c.getCause()) {
            if (c instanceof java.nio.channels.ClosedChannelException) {
                org.rx.diagnostic.DiagnosticMetrics.record("net.autoread.benign_close_ignored", 1D);
                return true;
            }
            String msg = c.getMessage();
            if (msg != null && msg.contains("epoll_ctl")
                    && (msg.contains("No such file or directory")
                    || msg.contains("Bad file descriptor")
                    || msg.contains("error(-2)")
                    || msg.contains("error(-9)"))) {
                org.rx.diagnostic.DiagnosticMetrics.record("net.autoread.benign_close_ignored", 1D);
                return true;
            }
        }
        return false;
    }

    /**
     * 按位标记暂停读取原因；多个原因并存时，仅当全部原因清除后才恢复 autoRead。
     */
    public static void pauseRead(Channel ch, int reasonMask) {
        if (ch == null || reasonMask == 0) {
            return;
        }
        java.util.concurrent.atomic.AtomicInteger holder = ch.attr(ATTR_READ_PAUSE_MASK).get();
        if (holder == null) {
            java.util.concurrent.atomic.AtomicInteger created = new java.util.concurrent.atomic.AtomicInteger(reasonMask);
            java.util.concurrent.atomic.AtomicInteger existing = ch.attr(ATTR_READ_PAUSE_MASK).setIfAbsent(created);
            if (existing != null) {
                existing.getAndUpdate(m -> m | reasonMask);
            }
        } else {
            holder.getAndUpdate(m -> m | reasonMask);
        }
        applyAutoRead(ch, false);
    }

    /**
     * 清除指定暂停原因；若已无其他暂停原因且通道仍打开，则恢复 autoRead。
     */
    public static void resumeRead(Channel ch, int reasonMask) {
        if (ch == null || reasonMask == 0) {
            return;
        }
        java.util.concurrent.atomic.AtomicInteger holder = ch.attr(ATTR_READ_PAUSE_MASK).get();
        int remaining = holder == null ? 0 : holder.updateAndGet(m -> m & ~reasonMask);
        if (remaining == 0 && ch.isOpen()) {
            applyAutoRead(ch, true);
        }
    }

    public static int readPauseMask(Channel ch) {
        if (ch == null) {
            return 0;
        }
        java.util.concurrent.atomic.AtomicInteger holder = ch.attr(ATTR_READ_PAUSE_MASK).get();
        return holder == null ? 0 : holder.get();
    }

    public static boolean isReadPaused(Channel ch) {
        return readPauseMask(ch) != 0;
    }

    private static void applyAutoRead(Channel ch, boolean enable) {
        if (!ch.isRegistered() || ch.eventLoop().inEventLoop()) {
            if (enable) {
                if (readPauseMask(ch) == 0 && ch.isOpen()) {
                    enableAutoRead(ch);
                }
            } else {
                disableAutoRead(ch);
            }
            return;
        }
        ch.eventLoop().execute(() -> {
            if (!ch.isOpen()) {
                return;
            }
            if (enable) {
                if (readPauseMask(ch) == 0) {
                    enableAutoRead(ch);
                }
            } else if (readPauseMask(ch) != 0) {
                disableAutoRead(ch);
            }
        });
    }

    // ctx.channel()会为null
    public static void closeOnFlushed(Channel channel) {
        if (channel == null || !channel.isOpen()) {
            return;
        }
        // 非活跃通道或 ServerChannel 没有可刷出的出站缓冲，直接 close 避免残留打开句柄或对监听通道执行 writeAndFlush。
        if (!channel.isActive() || channel instanceof ServerChannel) {
            channel.close();
            return;
        }
        // Unconnected DatagramChannel cannot write Unpooled.EMPTY_BUFFER without a recipient (EDESTADDRREQ).
        if (channel instanceof DatagramChannel && !((DatagramChannel) channel).isConnected()) {
            channel.flush();
            channel.close();
            return;
        }
        channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }

    public static ByteBuf getMessageBuf(Object msg) {
        if (msg instanceof DatagramPacket) {
            return ((DatagramPacket) msg).content();
        } else if (msg instanceof ByteBuf) {
            return (ByteBuf) msg;
        } else {
            throw new InvalidException("Unsupported msg type: {}", msg.getClass());
        }
    }

    public static String protocolName(Channel channel) {
        return channel instanceof DatagramChannel ? "UDP" : "TCP";
    }
    // endregion

    // region Address
    public static boolean isBypass(Iterable<String> bypassList, String host) {
        if (bypassList == null) {
            return false;
        }
        for (String bypass : bypassList) {
            if (Files.wildcardMatch(host, bypass)) {
                return true;
            }
        }
        return false;
    }

    /**
     * isSiteLocalAddress()IPv4: 10/8, 172.16/12, 192.168/16 IPv6: fec0::/10 (site-local)；ULA 不在此自动信任范围
     * isLoopbackAddress()127.0.0.0/8, ::1是（本机回环）通常也算作本地地址
     * isLinkLocalAddress()IPv4: 169.254.0.0/16 IPv6: fe80::/10是（链路本地）自动分配的临时地址，无路由
     *
     * @param ip
     * @return
     */
    public static boolean isPrivateIp(InetAddress ip) {
        return ip.isSiteLocalAddress() || ip.isLoopbackAddress() || ip.isLinkLocalAddress();
    }

    public static boolean isValidIp(String ip) {
        return NetUtil.isValidIpV4Address(ip) || NetUtil.isValidIpV6Address(ip);
    }

    public static String getPublicIp() {
        return getPublicIp(true);
    }

    public static String getPublicIp(boolean useCache) {
        PublicIpSnapshot snapshot = publicIpSnapshot;
        long now = System.nanoTime();
        if (useCache && snapshot.isFresh(now)) {
            return snapshot.ip;
        }

        String ip = PublicIpObserver.observe(RxConfig.INSTANCE.getNet().getPublicIpEndpoints());
        publicIpSnapshot = new PublicIpSnapshot(ip, System.nanoTime());
        return ip;
    }

    public static boolean isGlobalIpv4(InetAddress address) {
        if (!(address instanceof java.net.Inet4Address)) return false;
        byte[] ip = address.getAddress();
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        return !(a == 0 || a == 10 || a == 127 || a >= 224 || a == 100 && b >= 64 && b <= 127
                || a == 169 && b == 254 || a == 172 && b >= 16 && b <= 31 || a == 192 && b == 168
                || a == 192 && b == 0 && (c == 0 || c == 2) || a == 198 && (b == 18 || b == 19)
                || a == 198 && b == 51 && c == 100 || a == 203 && b == 0 && c == 113);
    }

    private static String[] publicIpServices() {
        String resolveServer = Strings.trimToNull(Constants.rSS());
        return resolveServer != null
                ? new String[]{"https://" + resolveServer + ":8082/getPublicIp", DEFAULT_PUBLIC_IP_SERVICES[0], DEFAULT_PUBLIC_IP_SERVICES[1]}
                : DEFAULT_PUBLIC_IP_SERVICES;
    }

    private static String queryPublicIp(HttpClient client, String service) {
        try (HttpClient.Response response = client.get(service)) {
            return response.bodyAsString();
        }
    }

    private static String trimAscii(String value) {
        if (value == null) {
            return null;
        }
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        return start == 0 && end == value.length() ? value : value.substring(start, end);
    }

    public static InetSocketAddress getRemoteAddress(Channel channel) {
        if (channel == null)
            return null;
        java.net.SocketAddress addr = channel.remoteAddress();
        if (addr instanceof InetSocketAddress) {
            return (InetSocketAddress) addr;
        }
        return new InetSocketAddress("127.0.0.1", 0);
    }

    public static InetSocketAddress getLocalAddress(Channel channel) {
        if (channel == null)
            return null;
        java.net.SocketAddress addr = channel.localAddress();
        if (addr instanceof InetSocketAddress) {
            return (InetSocketAddress) addr;
        }
        return new InetSocketAddress("127.0.0.1", 0);
    }

    public static void setOriginRemoteAddress(Channel channel, InetSocketAddress originRemoteAddress) {
        if (channel == null || originRemoteAddress == null) {
            return;
        }
        channel.attr(ATTR_ORIGIN_REMOTE_ADDR).set(originRemoteAddress);
    }

    public static InetSocketAddress getOriginRemoteAddress(Channel channel) {
        if (channel == null) {
            return null;
        }

        InetSocketAddress originRemoteAddress = getAttr(channel, ATTR_ORIGIN_REMOTE_ADDR, false);
        if (originRemoteAddress != null) {
            return originRemoteAddress;
        }

        originRemoteAddress = resolveOriginRemoteAddress(channel.remoteAddress(), EndpointTracer.TCP);
        if (originRemoteAddress == null) {
            originRemoteAddress = getRemoteAddress(channel);
        }
        setOriginRemoteAddress(channel, originRemoteAddress);
        return originRemoteAddress;
    }

    public static InetSocketAddress resolveOriginRemoteAddress(SocketAddress remoteAddress, EndpointTracer tracer) {
        if (remoteAddress == null || tracer == null) {
            return null;
        }
        InetSocketAddress originRemoteAddress = tracer.find(remoteAddress);
        if (originRemoteAddress != null) {
            return originRemoteAddress;
        }
        return remoteAddress instanceof InetSocketAddress ? (InetSocketAddress) remoteAddress : null;
    }

    public static String getLoopbackHostAddress() {
        if (loopbackAddr == null) {
            loopbackAddr = getLoopbackAddress().getHostAddress();
        }
        return loopbackAddr;
    }

    public static InetAddress getLoopbackAddress() {
        return InetAddress.getLoopbackAddress();
    }

    @SneakyThrows
    public static InetAddress getAnyLocalAddress() {
        return parseIpAddress("0.0.0.0");
    }

    public static InetAddress getLocalAddress() {
        return getLocalAddress(false);
    }

    @SneakyThrows
    public static InetAddress getLocalAddress(boolean supportsMulticast) {
        Inet4Address first = Linq.from(getLocalAddresses(supportsMulticast)).orderByDescending(Inet4Address::isSiteLocalAddress).firstOrDefault();
        if (first != null) {
            return first;
        }
        return InetAddress.getLocalHost(); // may return 127.0.0.1
    }

    @SneakyThrows
    public static List<Inet4Address> getLocalAddresses(boolean supportsMulticast) {
        List<Inet4Address> ips = new ArrayList<>();
        Enumeration<NetworkInterface> networks = NetworkInterface.getNetworkInterfaces();
        while (networks.hasMoreElements()) {
            NetworkInterface network = networks.nextElement();
            if (network.isLoopback() || network.isVirtual() || !network.isUp() || (supportsMulticast && !network.supportsMulticast())) {
                continue;
            }
            Enumeration<InetAddress> addresses = network.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress addr = addresses.nextElement();
                if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()
                        || !(addr instanceof Inet4Address)) {
                    continue;
                }
                // log.info("DUMP: {} - {} {} - {} {} - {} {} {}", addr.isMulticastAddress(),
                // addr.isSiteLocalAddress(), addr.isLinkLocalAddress(),
                // addr.isMCSiteLocal(), addr.isMCLinkLocal(),
                // addr.isMCGlobal(), addr.isMCOrgLocal(), addr.isMCNodeLocal());
                ips.add((Inet4Address) addr);
            }
        }
        if (supportsMulticast && ips.isEmpty()) {
            throw new InvalidException("Not multicast network found");
        }
        return ips;
    }

    public static List<EndpointCandidate> discoverLocalCandidates(int port, EndpointCandidate.Protocol protocol) {
        return AddressDiscovery.discoverLocalCandidates(port, protocol, AddressDiscovery.LocalDiscoveryPolicy.DEFAULT);
    }

    public static InetSocketAddress newLoopbackEndpoint(int port) {
        return new InetSocketAddress(getLoopbackAddress(), port);
    }

    public static InetSocketAddress newAnyEndpoint(int port) {
        // return new InetSocketAddress(getAnyLocalAddress(), port);
        return new InetSocketAddress(port);
    }

    public static InetSocketAddress newEndpoint(String endpoint, int port) {
        return newEndpoint(parseEndpoint(endpoint), port);
    }

    public static InetSocketAddress newEndpoint(@NonNull InetSocketAddress endpoint, int port) {
        if (endpoint.getPort() == port) {
            return endpoint;
        }
        InetAddress address = endpoint.getAddress();
        if (address != null) {
            return new InetSocketAddress(address, port);
        }
        return newUnresolvedEndpoint(endpoint.getHostString(), port);
    }

    @SneakyThrows
    public static List<InetSocketAddress> newAllEndpoints(@NonNull InetSocketAddress endpoint) {
        InetAddress address = endpoint.getAddress();
        if (address != null) {
            return Collections.singletonList(new InetSocketAddress(address, endpoint.getPort()));
        }
        String host = endpoint.getHostString();
        return Collections.singletonList(newUnresolvedEndpoint(host, endpoint.getPort()));
    }

    public static InetSocketAddress parseEndpoint(@NonNull String endpoint) {
        String value = endpoint.trim();
        if (value.isEmpty()) {
            throw new InvalidException("Invalid endpoint {}", endpoint);
        }

        String host;
        String portText;
        if (value.charAt(0) == '[') {
            int close = value.indexOf(']');
            if (close <= 1 || close + 1 >= value.length() || value.charAt(close + 1) != ':') {
                throw new InvalidException("Invalid endpoint {}", endpoint);
            }
            host = value.substring(1, close);
            portText = value.substring(close + 2);
        } else {
            int i = value.lastIndexOf(":");
            if (i <= 0 || i == value.length() - 1) {
                throw new InvalidException("Invalid endpoint {}", endpoint);
            }

            host = value.substring(0, i);
            portText = value.substring(i + 1);
            if (host.indexOf(':') != -1 && !isValidIp(host)) {
                throw new InvalidException("Invalid endpoint {}", endpoint);
            }
        }

        host = host.trim();
        if (host.isEmpty()) {
            throw new InvalidException("Invalid endpoint {}", endpoint);
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new InvalidException("Invalid endpoint {}", endpoint);
        }
        if (port < 0 || port > 65535) {
            throw new InvalidException("Invalid endpoint {}", endpoint);
        }
        return newUnresolvedEndpoint(host, port);
    }

    /**
     * 字面量 IP 转为已解析地址；域名保持 unresolved，避免触发本机 DNS。
     */
    public static InetSocketAddress newUnresolvedEndpoint(@NonNull String host, int port) {
        String h = host.trim();
        return isValidIp(h) ? new InetSocketAddress(parseIpAddress(h), port)
                : InetSocketAddress.createUnresolved(h, port);
    }

    @SneakyThrows
    public static InetAddress parseIpAddress(String ip) {
        byte[] bytes = NetUtil.createByteArrayFromIpAddressString(ip);
        if (bytes == null) {
            throw new InvalidException("Invalid IP address {}", ip);
        }
        if (bytes.length == 16 && ip.indexOf('%') >= 0) {
            // NetUtil strips the zone. Ask the JDK to interpret it only after validating the literal.
            return InetAddress.getByName(ip);
        }
        return InetAddress.getByAddress(bytes);
    }

    public static String toString(InetSocketAddress endpoint) {
        if (endpoint == null) {
            return "NULL";
        }
        return String.format("%s:%s", endpoint.getHostString(), endpoint.getPort());
    }

    public static String toString(SocketAddress endpoint) {
        if (endpoint instanceof InetSocketAddress) {
            return toString((InetSocketAddress) endpoint);
        }
        return endpoint == null ? "NULL" : endpoint.toString();
    }

    static final class PublicIpSnapshot {
        static final PublicIpSnapshot empty = new PublicIpSnapshot(null, 0L);
        final String ip;
        final long refreshTime;

        PublicIpSnapshot(String ip, long refreshTime) {
            this.ip = ip;
            this.refreshTime = refreshTime;
        }

        boolean isFresh(long now) {
            return ip != null && now - refreshTime < CACHE_PUBLIC_IP_NANOS;
        }
    }

    public static InetSocketAddress asInetAddress(SocketAddress endpoint) {
        return endpoint instanceof InetSocketAddress ? (InetSocketAddress) endpoint : null;
    }

    public static InetSocketAddress requireInetAddress(SocketAddress endpoint) {
        InetSocketAddress address = asInetAddress(endpoint);
        if (address == null) {
            throw new InvalidException("SocketAddress {} is not InetSocketAddress", endpoint);
        }
        return address;
    }

    public static void closeOnFlushed(Socket socket) {
        if (socket.isClosed()) {
            return;
        }

        quietly(() -> {
            if (socket.isConnected()) {
                socket.setSoLinger(true, 2);
                if (!socket.isOutputShutdown()) {
                    socket.shutdownOutput();
                }
                if (!socket.isInputShutdown()) {
                    socket.shutdownInput();
                }
            }
            socket.close();
        });
    }

    public static Linq<SocketInfo> socketInfos(SocketProtocol protocol) {
        try (ShellCommand cmd = new ShellCommand("netstat -aon")) {
            List<SocketInfo> list = new ArrayList<>();
            cmd.onPrintOut.add((s, e) -> {
                String line = e.getLine();
                if (!line.contains(protocol.name())) {
                    return;
                }

                String[] arr = Linq.from(Strings.split(line, "  ")).select(String::trim).where(p -> !p.isEmpty()).toArray();
                try {
                    SocketProtocol p = SocketProtocol.valueOf(arr[0]);
                    SocketInfo sockInfo;
                    if (p == SocketProtocol.TCP) {
                        sockInfo = new SocketInfo(p, parseEndpoint(arr[1]), parseEndpoint(arr[2]),
                                TcpStatus.valueOf(arr[3]), Long.parseLong(arr[4]));
                    } else {
                        sockInfo = new SocketInfo(p, parseEndpoint(arr[1]), null,
                                null, Long.parseLong(arr[3]));
                    }
                    list.add(sockInfo);
                } catch (Exception ex) {
                    log.error("Parse line {} fail", toJsonString(arr), ex);
                }
            });
            cmd.start().waitFor();

            Linq<SocketInfo> q = Linq.from(list, true);
            q.forEach(p -> p.setProcessName(processName(p.pid)));
            return q;
        }
    }

    static String processName(long pid) {
        return Cache.getOrSet(fastCacheKey("processName", pid), k -> {
            $<String> name = $();
            try (ShellCommand cmd = new ShellCommand(String.format("tasklist /fi \"pid eq %s\"", pid))) {
                String t = String.format(" %s", pid);
                cmd.onPrintOut.add((s, e) -> {
                    int i = e.getLine().indexOf(t);
                    if (i == -1) {
                        return;
                    }
                    name.v = e.getLine().substring(0, i).trim();
                });
                cmd.start().waitFor();
            }
            return name.v;
        });
    }
    // #endregion

    // region httpProxy
    public static <T> T httpProxyInvoke(String proxyAddr, BiFunc<String, T> func) {
        setHttpProxy(proxyAddr);
        try {
            return func.apply(proxyAddr);
        } finally {
            clearHttpProxy();
        }
    }

    public static void setHttpProxy(String proxyAddr) {
        setHttpProxy(proxyAddr, null, null, null);
    }

    public static void setHttpProxy(String proxyAddr, List<String> nonProxyHosts, String userName, String password) {
        InetSocketAddress ipe = parseEndpoint(proxyAddr);
        Properties prop = System.getProperties();
        String proxyHost = ipe.getHostString();
        prop.setProperty("http.proxyHost", proxyHost);
        prop.setProperty("http.proxyPort", String.valueOf(ipe.getPort()));
        prop.setProperty("https.proxyHost", proxyHost);
        prop.setProperty("https.proxyPort", String.valueOf(ipe.getPort()));
        if (!CollectionUtils.isEmpty(nonProxyHosts)) {
            // "localhost|192.168.1.*"
            prop.setProperty("http.nonProxyHosts", String.join("|", nonProxyHosts));
        }
        if (userName != null && password != null) {
            Authenticator.setDefault(new UserAuthenticator(userName, password));
        }
    }

    public static void clearHttpProxy() {
        System.clearProperty("http.proxyHost");
        System.clearProperty("http.proxyPort");
        System.clearProperty("https.proxyHost");
        System.clearProperty("https.proxyPort");
        System.clearProperty("http.nonProxyHosts");
    }

    @RequiredArgsConstructor
    static class UserAuthenticator extends Authenticator {
        final String userName;
        final String password;

        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            return new PasswordAuthentication(userName, password.toCharArray());
        }
    }
    // endregion
}
