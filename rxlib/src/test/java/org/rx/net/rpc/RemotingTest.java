package org.rx.net.rpc;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.*;
import org.rx.AbstractTester;
import org.rx.bean.ULID;
import org.rx.core.EventArgs;
import org.rx.core.EventPublisher;
import org.rx.exception.InvalidException;
import org.rx.net.transport.ClientDisconnectedException;
import org.rx.net.transport.TcpServerConfig;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.rpc.protocol.EventFlag;
import org.rx.net.rpc.protocol.EventMessage;
import org.rx.test.*;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.rx.core.Extends.eq;
import static org.rx.core.Extends.sleep;
import static org.rx.core.Sys.toJsonString;

@Slf4j
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class RemotingTest extends AbstractTester {
    public interface DisconnectService {
        int disconnectBeforeReply();
    }

    public static class DisconnectServiceImpl implements DisconnectService {
        @Override
        public int disconnectBeforeReply() {
            try {
                RemotingContext.context().getClient().close();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return 1;
        }
    }

    public interface ReplaySafetyService extends AutoCloseable {
        int debitOnce();

        int readIdempotent();

        default void close() {
        }
    }

    public static class ReplaySafetyServiceImpl implements ReplaySafetyService {
        final AtomicInteger debitCount = new AtomicInteger();
        final AtomicInteger readCount = new AtomicInteger();

        @Override
        public int debitOnce() {
            int n = debitCount.incrementAndGet();
            if (n == 1) {
                RemotingContext.context().getClient().close();
            }
            return n;
        }

        @Override
        public int readIdempotent() {
            int n = readCount.incrementAndGet();
            if (n == 1) {
                RemotingContext.context().getClient().close();
            }
            return n;
        }
    }

    public interface DirectedEventService extends EventPublisher<DirectedEventService>, AutoCloseable {
        default void close() {
        }

        String startDirectedTask(String taskId, int delayMillis);

        boolean notifyCurrentClient(String taskId);
    }

    public static class DirectedTaskEventArgs extends EventArgs {
        private static final long serialVersionUID = 5243381171393185311L;
        private String taskId;

        public DirectedTaskEventArgs() {
        }

        public DirectedTaskEventArgs(String taskId) {
            this.taskId = taskId;
        }

        public String getTaskId() {
            return taskId;
        }
    }

    public static class DirectedEventServiceImpl implements DirectedEventService {
        final AtomicReference<Boolean> lastSendResult = new AtomicReference<Boolean>();
        final CountDownLatch sendLatch = new CountDownLatch(1);

        @Override
        public String startDirectedTask(String taskId, int delayMillis) {
            final RemotingClientHandle client = Remoting.currentClientHandle();
            org.rx.core.Tasks.run(() -> {
                try {
                    sleep(delayMillis);
                    lastSendResult.set(Remoting.publishEventToClient(client, "taskCompleted",
                            new DirectedTaskEventArgs(taskId)));
                } finally {
                    sendLatch.countDown();
                }
            });
            return taskId;
        }

        @Override
        public boolean notifyCurrentClient(String taskId) {
            return Remoting.publishEventToCurrentClient("taskCompleted", new DirectedTaskEventArgs(taskId));
        }
    }

    static class CountingTransportClientPool implements RpcTransportClientPool {
        final TransportClient client;
        final AtomicInteger returnCount = new AtomicInteger();

        CountingTransportClientPool(RpcClientConfig<?> config) {
            client = new TransportClient(config.getTransportConfig());
        }

        @Override
        public org.rx.core.ObjectPool.Lease<TransportClient> borrowLease() {
            return org.rx.core.ObjectPool.Lease.unpooled(client, returnCount::incrementAndGet, returnCount::incrementAndGet);
        }

        @Override
        public void close() {
            client.close();
        }
    }

    static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    static void closeClientPool(RpcClientConfig<?> config) throws Exception {
        RpcTransportClientPool pool = Remoting.clientPools.remove(config);
        if (pool instanceof AutoCloseable) {
            ((AutoCloseable) pool).close();
        }
    }

    final Map<Object, TransportServer> serverHost = new ConcurrentHashMap<>();
    final long startDelay = 4000;
    final String eventName = "onCallback";

    <T> void startServer(T svcImpl, InetSocketAddress ep) {
        RpcServerConfig svr = new RpcServerConfig(new TcpServerConfig(ep.getPort()));
        svr.getTcpConfig().setReactorName("temp");
        serverHost.computeIfAbsent(svcImpl, k -> Remoting.register(k, svr));
        log.info("Start server on port {}", ep.getPort());
    }

    <T> void restartServer(T svcImpl, InetSocketAddress ep, long delay) {
        TransportServer rs = serverHost.remove(svcImpl);
        sleep(delay);
        rs.close();
        log.info("Close server on port {}", rs.listenPort());
        sleep(delay);
        startServer(svcImpl, ep);
    }

    @AfterEach
    void teardown() {
        for (TransportServer s : serverHost.values()) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        serverHost.clear();
    }

    @Test
    @Order(0)
    @Timeout(20)
    void register_sameContract_twice_returnsSameServer() throws Exception {
        int port = freePort();
        Object contract = new Object();
        RpcServerConfig conf = new RpcServerConfig(new TcpServerConfig(port));
        TransportServer s1 = Remoting.register(contract, conf);
        TransportServer s2 = Remoting.register(contract, conf);
        assertSame(s1, s2, "第二次 register 应命中 serverBeans 快路径");
        s1.close();
    }

    @Test
    @Order(1)
    @Timeout(120)
    void rpcStatefulApi() throws Exception {
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", freePort());
        UserManagerImpl svcImpl = new UserManagerImpl();
        startServer(svcImpl, endpoint);

        List<UserManager> facadeGroup = new ArrayList<>();
        facadeGroup.add(Remoting.createFacade(UserManager.class, RpcClientConfig.statefulMode(endpoint, 0)));
        facadeGroup.add(Remoting.createFacade(UserManager.class, RpcClientConfig.statefulMode(endpoint, 0)));

        rpcApiEvent(svcImpl, facadeGroup);
        // 同一组 facade 依赖自动重连；Remoting onReconnected 在 EventLoop 上排队重发在途包 + TransportServer 关服后仍 flush 应答
        restartServer(svcImpl, endpoint, startDelay);
        rpcApiEvent(svcImpl, facadeGroup);
    }

    /**
     * 单 facade、同一端口连续重启两次，验证 clientBeans 仍绑定同一 TransportClient 且 RPC 可恢复。
     */
    @Test
    @Order(5)
    @Timeout(120)
    void rpcStateful_singleFacade_survivesTwoRestartsOnSamePort() throws Exception {
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", freePort());
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);
        UserManager facade = Remoting.createFacade(UserManager.class, RpcClientConfig.statefulMode(endpoint, 0));
        assertEquals(2, facade.computeLevel(1, 1));
        restartServer(impl, endpoint, startDelay);
        assertEquals(2, facade.computeLevel(1, 1));
        restartServer(impl, endpoint, startDelay);
        assertEquals(2, facade.computeLevel(1, 1));
    }

    @Test
    @Order(6)
    @Timeout(60)
    void initHandlerRunsOnceAndSubscriptionsReplayAfterReconnect() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);

        AtomicInteger initCalls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        RpcClientConfig<UserManager> config = RpcClientConfig.statefulMode(endpoint, 0);
        config.getTcpConfig().setConnectTimeoutMillis(1000);
        config.setInitHandler((p, c) -> {
            initCalls.incrementAndGet();
            p.<UserEventArgs>attachEvent("onCreate", (s, e) -> callbacks.incrementAndGet(), false);
        });

        UserManager facade = Remoting.createFacade(UserManager.class, config);
        assertEquals(2, facade.computeLevel(1, 1));
        awaitEquals(initCalls, 1, 3000);
        awaitCallbackAfterCreate(impl, callbacks, 1, 5000);

        restartServer(impl, endpoint, 1200);
        awaitCompute(facade, 2, 15000);
        awaitCallbackAfterCreate(impl, callbacks, 2, 5000);

        restartServer(impl, endpoint, 1200);
        awaitCompute(facade, 2, 15000);
        awaitCallbackAfterCreate(impl, callbacks, 3, 5000);

        assertEquals(1, initCalls.get(), "同一个 stateful client 重连不应重复执行 initHandler");
        facade.close();
    }

    @Test
    @Order(6)
    @Timeout(20)
    void initHandlerAttachEventSendsSingleSubscribeOnFirstSession() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        RpcServerConfig serverConfig = new RpcServerConfig(new TcpServerConfig(port));
        TransportServer server = Remoting.register(impl, serverConfig);
        try {
            RpcClientConfig<UserManager> config = RpcClientConfig.statefulMode(endpoint, 0);
            config.getTcpConfig().setConnectTimeoutMillis(1000);
            config.setInitHandler((p, c) -> p.<UserEventArgs>attachEvent("onCreate", (s, e) -> {
            }, false));

            UserManager facade = Remoting.createFacade(UserManager.class, config);
            assertEquals(2, facade.computeLevel(1, 1));

            awaitTrue(() -> {
                Remoting.ServerBean sb = Remoting.serverBeans.get(impl);
                Remoting.ServerBean.EventBean eb = sb == null ? null : sb.eventBeans.get("onCreate");
                return eb != null && eb.subscribePacketCount.get() == 1;
            }, 3000);
            facade.close();
        } finally {
            server.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void rpcPoolMode_disconnectDuringMethodCall_doesNotDoubleRecycle() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        DisconnectServiceImpl service = new DisconnectServiceImpl();
        startServer(service, endpoint);

        RpcClientConfig<DisconnectService> config = RpcClientConfig.poolMode(endpoint, 1, 1);
        config.getTcpConfig().setConnectTimeoutMillis(1000);
        DisconnectService facade = Remoting.createFacade(DisconnectService.class, config);

        assertThrows(ClientDisconnectedException.class, facade::disconnectBeforeReply,
                "断链时应保留客户端断开异常，不能被连接池重复回收异常覆盖");
    }

    @Test
    @Order(6)
    @Timeout(20)
    void remotingPing_reportsFacadeReachability() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);

        RpcClientConfig<UserManager> config = RpcClientConfig.poolMode(endpoint, 1, 1);
        config.setRequestTimeoutMillis(1000);
        UserManager facade = Remoting.createFacade(UserManager.class, config);
        try {
            assertTrue(Remoting.ping(facade, 1000));
        } finally {
            facade.close();
            closeClientPool(config);
        }

        RpcClientConfig<UserManager> downConfig = RpcClientConfig.poolMode(new InetSocketAddress("127.0.0.1", freePort()), 1, 1);
        downConfig.getTcpConfig().setConnectTimeoutMillis(200);
        UserManager downFacade = Remoting.createFacade(UserManager.class, downConfig);
        try {
            assertTrue(!Remoting.ping(downFacade, 200));
        } finally {
            downFacade.close();
            closeClientPool(downConfig);
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void closingFacade_releasesPooledClientPool() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);

        RpcClientConfig<UserManager> config = RpcClientConfig.poolMode(endpoint, 1, 1);
        config.setRequestTimeoutMillis(1000);
        UserManager facade = Remoting.createFacade(UserManager.class, config);

        assertTrue(Remoting.ping(facade, 1000));
        assertTrue(Remoting.isHealthy(facade));
        assertTrue(Remoting.clientPools.containsKey(config));

        facade.close();

        assertFalse(Remoting.facadeRefs.containsKey(facade));
        assertFalse(Remoting.clientPools.containsKey(config));
        assertFalse(Remoting.isHealthy(facade));
    }

    @Test
    @Order(6)
    @Timeout(20)
    void poolModeShouldRejectEventSubscription() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        RpcClientConfig<UserManager> config = RpcClientConfig.poolMode(endpoint, 1, 1);
        UserManager facade = Remoting.createFacade(UserManager.class, config);
        try {
            assertThrows(InvalidException.class, () ->
                    facade.<UserEventArgs>attachEvent("onCreate", (s, e) -> {
                    }, false), "poolMode 不支持长连接事件订阅");
        } finally {
            facade.close();
            closeClientPool(config);
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void directedEvent_shouldNotifyOnlyCallingClient() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        DirectedEventServiceImpl impl = new DirectedEventServiceImpl();
        startServer(impl, endpoint);

        RpcClientConfig<DirectedEventService> config1 = RpcClientConfig.statefulMode(endpoint, 0);
        RpcClientConfig<DirectedEventService> config2 = RpcClientConfig.statefulMode(endpoint, 0);
        config1.getTcpConfig().setConnectTimeoutMillis(1000);
        config2.getTcpConfig().setConnectTimeoutMillis(1000);
        DirectedEventService facade1 = Remoting.createFacade(DirectedEventService.class, config1);
        DirectedEventService facade2 = Remoting.createFacade(DirectedEventService.class, config2);
        AtomicInteger client1Callbacks = new AtomicInteger();
        AtomicInteger client2Callbacks = new AtomicInteger();
        CountDownLatch client1Latch = new CountDownLatch(1);
        try {
            facade1.<DirectedTaskEventArgs>attachEvent("taskCompleted", (s, e) -> {
                if ("task-1".equals(e.getTaskId())) {
                    client1Callbacks.incrementAndGet();
                    client1Latch.countDown();
                }
            }, false);
            facade2.<DirectedTaskEventArgs>attachEvent("taskCompleted", (s, e) -> {
                if ("task-1".equals(e.getTaskId())) {
                    client2Callbacks.incrementAndGet();
                }
            }, false);

            assertEquals("task-1", facade1.startDirectedTask("task-1", 100));
            assertTrue(client1Latch.await(5, TimeUnit.SECONDS), "调用方 client 应收到定向事件");
            assertTrue(impl.sendLatch.await(5, TimeUnit.SECONDS), "服务端应完成定向发送");
            assertEquals(Boolean.TRUE, impl.lastSendResult.get());
            sleep(300);
            assertEquals(1, client1Callbacks.get());
            assertEquals(0, client2Callbacks.get(), "非调用方 client 不应收到定向事件");
        } finally {
            facade1.close();
            facade2.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void directedEvent_shouldReturnFalseWhenOriginalClientDisconnected() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        DirectedEventServiceImpl impl = new DirectedEventServiceImpl();
        startServer(impl, endpoint);

        RpcClientConfig<DirectedEventService> config = RpcClientConfig.statefulMode(endpoint, 0);
        config.getTcpConfig().setConnectTimeoutMillis(1000);
        DirectedEventService facade = Remoting.createFacade(DirectedEventService.class, config);
        assertEquals("lost-task", facade.startDirectedTask("lost-task", 700));
        facade.close();

        assertTrue(impl.sendLatch.await(5, TimeUnit.SECONDS), "服务端异步任务应完成");
        assertEquals(Boolean.FALSE, impl.lastSendResult.get());
    }

    @Test
    @Order(6)
    @Timeout(20)
    void publishEventToCurrentClient_shouldWorkInsideRpcThread() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        DirectedEventServiceImpl impl = new DirectedEventServiceImpl();
        startServer(impl, endpoint);

        RpcClientConfig<DirectedEventService> config = RpcClientConfig.statefulMode(endpoint, 0);
        config.getTcpConfig().setConnectTimeoutMillis(1000);
        DirectedEventService facade = Remoting.createFacade(DirectedEventService.class, config);
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch latch = new CountDownLatch(1);
        try {
            facade.<DirectedTaskEventArgs>attachEvent("taskCompleted", (s, e) -> {
                if ("sync-task".equals(e.getTaskId())) {
                    callbacks.incrementAndGet();
                    latch.countDown();
                }
            }, false);

            assertTrue(facade.notifyCurrentClient("sync-task"));
            assertTrue(latch.await(5, TimeUnit.SECONDS), "同步 RPC 线程内应可直接通知当前 client");
            assertEquals(1, callbacks.get());
        } finally {
            facade.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void clientPublish_directRoute_shouldReturnOnlyToCaller() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);

        RpcClientConfig<UserManager> config1 = RpcClientConfig.statefulMode(endpoint, 0);
        RpcClientConfig<UserManager> config2 = RpcClientConfig.statefulMode(endpoint, 0);
        config1.getTcpConfig().setConnectTimeoutMillis(1000);
        config2.getTcpConfig().setConnectTimeoutMillis(1000);
        UserManager facade1 = Remoting.createFacade(UserManager.class, config1);
        UserManager facade2 = Remoting.createFacade(UserManager.class, config2);
        AtomicInteger client1Callbacks = new AtomicInteger();
        AtomicInteger client2Callbacks = new AtomicInteger();
        CountDownLatch client2Latch = new CountDownLatch(1);
        try {
            facade1.<RemotingEventArgs<String>>attachEvent(eventName, (s, e) -> client1Callbacks.incrementAndGet(), false);
            facade2.<RemotingEventArgs<String>>attachEvent(eventName, (s, e) -> {
                client2Callbacks.incrementAndGet();
                client2Latch.countDown();
            }, false);
            sleep(300);

            facade2.publishEvent(eventName, RemotingEventArgs.direct("direct-1"));
            assertTrue(client2Latch.await(5, TimeUnit.SECONDS), "direct 事件应回传给发起方");
            sleep(200);
            assertEquals(0, client1Callbacks.get(), "非发起方不应收到 direct 事件");
            assertEquals(1, client2Callbacks.get());
        } finally {
            facade1.close();
            facade2.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void clientPublish_computeRoute_shouldUseComputeSubscriberThenBroadcast() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        RpcServerConfig serverConfig = new RpcServerConfig(new TcpServerConfig(port));
        serverConfig.setEventComputeVersion((short) 1);
        serverConfig.getTcpConfig().setReactorName("temp");
        TransportServer server = Remoting.register(impl, serverConfig);

        RpcClientConfig<UserManager> config1 = RpcClientConfig.statefulMode(endpoint, 1);
        RpcClientConfig<UserManager> config2 = RpcClientConfig.statefulMode(endpoint, 2);
        config1.getTcpConfig().setConnectTimeoutMillis(1000);
        config2.getTcpConfig().setConnectTimeoutMillis(1000);
        UserManager facade1 = Remoting.createFacade(UserManager.class, config1);
        UserManager facade2 = Remoting.createFacade(UserManager.class, config2);
        AtomicInteger client1Callbacks = new AtomicInteger();
        AtomicInteger client2Callbacks = new AtomicInteger();
        CountDownLatch client1Latch = new CountDownLatch(1);
        CountDownLatch client2Latch = new CountDownLatch(1);
        try {
            facade1.<RemotingEventArgs<String>>attachEvent(eventName, (s, e) -> {
                client1Callbacks.incrementAndGet();
                e.setValue("computed-" + e.getValue());
                client1Latch.countDown();
            }, false);
            facade2.<RemotingEventArgs<String>>attachEvent(eventName, (s, e) -> {
                client2Callbacks.incrementAndGet();
                assertEquals("computed-work", e.getValue());
                client2Latch.countDown();
            }, false);
            awaitTrue(() -> {
                Remoting.ServerBean sb = Remoting.serverBeans.get(impl);
                Remoting.ServerBean.EventBean eb = sb == null ? null : sb.eventBeans.get(eventName);
                return eb != null && eb.subscribePacketCount.get() >= 2;
            }, 5000);

            facade2.publishEvent(eventName, RemotingEventArgs.compute("work"));
            assertTrue(client1Latch.await(5, TimeUnit.SECONDS), "compute 事件应先到计算订阅者");
            assertTrue(client2Latch.await(5, TimeUnit.SECONDS), "compute 事件应广播给发起方");
            sleep(200);
            assertEquals(1, client1Callbacks.get());
            assertEquals(1, client2Callbacks.get());
        } finally {
            facade1.close();
            facade2.close();
            server.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void currentClientHandle_shouldFailOutsideServerRpcContext() {
        assertThrows(InvalidException.class, Remoting::currentClientHandle);
    }

    @Test
    @Order(6)
    @Timeout(20)
    void eventSubscribeShouldAttachServerListenerOnce() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        startServer(impl, endpoint);

        RpcClientConfig<UserManager> config1 = RpcClientConfig.statefulMode(endpoint, 0);
        RpcClientConfig<UserManager> config2 = RpcClientConfig.statefulMode(endpoint, 0);
        config1.getTcpConfig().setConnectTimeoutMillis(1000);
        config2.getTcpConfig().setConnectTimeoutMillis(1000);
        UserManager facade1 = Remoting.createFacade(UserManager.class, config1);
        UserManager facade2 = Remoting.createFacade(UserManager.class, config2);
        AtomicInteger callbacks = new AtomicInteger();
        try {
            facade1.<UserEventArgs>attachEvent("onCreate", (s, e) -> callbacks.incrementAndGet(), false);
            facade2.<UserEventArgs>attachEvent("onCreate", (s, e) -> callbacks.incrementAndGet(), false);
            sleep(300);

            impl.create(PersonBean.LeZhi);

            awaitEquals(callbacks, 2, 3000);
            assertEquals(1, Remoting.serverBeans.get(impl).eventBeans.get("onCreate").listenerAttached.get() ? 1 : 0);
        } finally {
            facade1.close();
            facade2.close();
        }
    }

    @Test
    @Order(6)
    @Timeout(20)
    void eventComputeTimeoutDropsLateContext() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        UserManagerImpl impl = new UserManagerImpl();
        RpcServerConfig serverConfig = new RpcServerConfig(new TcpServerConfig(port));
        serverConfig.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        serverConfig.getTcpConfig().setConnectTimeoutMillis(100);
        TransportServer server = Remoting.register(impl, serverConfig);

        RpcClientConfig<UserManager> config = RpcClientConfig.statefulMode(endpoint, 1);
        config.getTcpConfig().setConnectTimeoutMillis(1000);
        UserManager facade = Remoting.createFacade(UserManager.class, config);
        try {
            String eventName = "lateCompute";
            facade.<UserEventArgs>attachEvent(eventName, (s, e) -> {
                sleep(350);
                e.setFlag(99);
            }, false);
            sleep(300);

            UserEventArgs args = new UserEventArgs(PersonBean.LeZhi);
            args.setFlag(7);
            impl.publishEvent(eventName, args);
            assertEquals(7, args.getFlag(), "compute 超时后应使用原始参数继续执行");
            sleep(700);
            assertEquals(7, args.getFlag(), "迟到 COMPUTE_ARGS 不能再改写已广播的参数对象");
        } finally {
            facade.close();
            server.close();
        }
    }

    static void awaitCompute(UserManager facade, int expected, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Throwable last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                assertEquals(expected, facade.computeLevel(1, 1));
                return;
            } catch (Throwable e) {
                last = e;
                sleep(300);
            }
        }
        if (last instanceof RuntimeException) {
            throw (RuntimeException) last;
        }
        throw new AssertionError(last);
    }

    static void awaitEquals(AtomicInteger value, int expected, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (value.get() == expected) {
                return;
            }
            sleep(50);
        }
        assertEquals(expected, value.get());
    }

    static void awaitTrue(java.util.function.BooleanSupplier cond, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            sleep(50);
        }
        assertTrue(cond.getAsBoolean());
    }

    static void awaitCallbackAfterCreate(UserManagerImpl impl, AtomicInteger callbacks, int expected, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            impl.create(PersonBean.LeZhi);
            long shortDeadline = System.currentTimeMillis() + 300;
            while (System.currentTimeMillis() < shortDeadline) {
                if (callbacks.get() == expected) {
                    return;
                }
                if (callbacks.get() > expected) {
                    assertEquals(expected, callbacks.get());
                }
                sleep(50);
            }
        }
        assertEquals(expected, callbacks.get());
    }

    private void rpcApiEvent(UserManagerImpl svcImpl, List<UserManager> facadeGroup) {
        for (UserManager facade : facadeGroup) {
            try {
                facade.triggerError();
                fail("应抛 RemotingException");
            } catch (RemotingException e) {
                // expected
            }
            assertEquals(2, facade.computeLevel(1, 1));
        }

        for (int i = 0; i < facadeGroup.size(); i++) {
            int x = i;
            facadeGroup.get(i).<UserEventArgs>attachEvent(eventName, (s, e) -> {
                log.info("facade{} {} -> flag={}", x, eventName, e.getFlag());
                e.setFlag(e.getFlag() + 1);
            }, false);
        }

        UserEventArgs args = new UserEventArgs(PersonBean.LeZhi);
        facadeGroup.get(0).publishEvent(eventName, args);
        log.info("facade0 flag:{}", args.getFlag());
        assertEquals(1, args.getFlag());

        args = new UserEventArgs(PersonBean.LeZhi);
        args.setFlag(1);
        facadeGroup.get(1).publishEvent(eventName, args);
        log.info("facade1 flag:{}", args.getFlag());
        assertEquals(2, args.getFlag());

        svcImpl.publishEvent(eventName, args);
        sleep(100);
        log.info("svr flag:{}", args.getFlag());
        assertEquals(2, args.getFlag());
    }

    @Test
    @Order(2)
    @Timeout(60)
    void rpcStatefulImpl() throws Exception {
        int port = freePort();
        RpcServerConfig serverConfig = new RpcServerConfig(new TcpServerConfig(port));
        serverConfig.setEventComputeVersion((short) 2);
        UserManagerImpl server = new UserManagerImpl();
        serverHost.put(server, Remoting.register(server, serverConfig));

        RpcClientConfig<UserManagerImpl> config = RpcClientConfig.statefulMode("127.0.0.1:" + port, 1);
        config.setInitHandler((p, c) -> {
            log.info("onHandshake computeLevel: {}", p.computeLevel(1, 2));
        });
        UserManagerImpl facade1 = Remoting.createFacade(UserManagerImpl.class, config);
        assertEquals(2, facade1.computeLevel(1, 1));
        try {
            facade1.triggerError();
            fail("应抛 RemotingException");
        } catch (RemotingException e) {
            // expected
        }
        assertEquals(18, facade1.computeLevel(17, 1));

        config.setEventVersion((short) 2);
        UserManagerImpl facade2 = Remoting.createFacade(UserManagerImpl.class, config);

        rpcImplEvent(facade1, "0x00");
        server.create(PersonBean.LeZhi);

        rpcImplEvent(facade2, "0x01");
        server.create(PersonBean.LeZhi);

        facade1.create(PersonBean.LeZhi);
        sleep(3000);
    }

    private void rpcImplEvent(UserManagerImpl facade, String id) {
        facade.<UserEventArgs>attachEvent("onCreate", (s, e) -> {
            log.info("onInnerCall start");
            assertEquals(-1, facade.computeLevel(0, -1));
            log.info("facade{} onCreate -> {}", id, toJsonString(e));
            e.getStatefulList().add(id + ":" + ULID.randomULID());
            e.setCancel(false);
        });
    }

    @Test
    @Order(3)
    @Timeout(120)
    void rpcReconnect() throws Exception {
        InetSocketAddress firstEndpoint = new InetSocketAddress("127.0.0.1", freePort());
        InetSocketAddress secondEndpoint = new InetSocketAddress("127.0.0.1", freePort());
        UserManagerImpl svcImpl = new UserManagerImpl();
        startServer(svcImpl, firstEndpoint);

        java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean(false);
        RpcClientConfig<UserManager> config = RpcClientConfig.statefulMode(firstEndpoint, 0);
        config.setInitHandler((p, c) -> {
            p.attachEvent(eventName, (s, e) -> log.info("attachEvent callback"), false);
            c.onReconnecting.add((s, e) -> {
                InetSocketAddress next = eq(e.getValue().getPort(), firstEndpoint.getPort())
                        ? secondEndpoint : firstEndpoint;
                log.info("reconnect -> {}", next);
                e.setValue(next);
            });
            log.debug("init ok");
            connected.set(true);
        });

        UserManager userManager = Remoting.createFacade(UserManager.class, config);
        assertEquals(2, userManager.computeLevel(1, 1));
        userManager.publishEvent(eventName, EventArgs.EMPTY);

        restartServer(svcImpl, secondEndpoint, startDelay);
        sleep(3000);

        int max = 10;
        for (int i = 0; i < max; ) {
            if (!connected.get()) {
                sleep(1000);
                continue;
            }
            if (i == 0) {
                sleep(5000);
            }
            assertEquals(i + 1, userManager.computeLevel(i, 1));
            i++;
        }
        userManager.publishEvent(eventName, EventArgs.EMPTY);
    }

    @Test
    @Order(4)
    @Timeout(60)
    void rpcPoolMode() throws Exception {
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", freePort());
        serverHost.put(HttpUserManager.INSTANCE,
                Remoting.register(HttpUserManager.INSTANCE, endpoint.getPort(), true));

        int tcount = 50;
        int threadCount = 8;
        CountDownLatch latch = new CountDownLatch(tcount);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        HttpUserManager facade = Remoting.createFacade(
                HttpUserManager.class, RpcClientConfig.poolMode(endpoint, 1, threadCount));

        for (int i = 0; i < tcount; i++) {
            int finalI = i;
            org.rx.core.Tasks.run(() -> {
                try {
                    facade.computeLevel(1, finalI);
                    sleep(500);
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(55, java.util.concurrent.TimeUnit.SECONDS), "部分任务未在超时前完成");
        assertNull(firstError.get(), () -> "并发调用出现异常: " + firstError.get());
    }

    @Test
    @Order(7)
    @Timeout(20)
    void statefulReconnect_DoesNotReplayNonIdempotentCall_ButReplaysIdempotentCall() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        ReplaySafetyServiceImpl impl = new ReplaySafetyServiceImpl();
        startServer(impl, endpoint);

        // 1. Non-idempotent method (default): server runs once and disconnects before reply.
        // Client must fail fast with ClientDisconnectedException and NEVER replay on reconnect.
        RpcClientConfig<ReplaySafetyService> nonIdemCfg = RpcClientConfig.statefulMode(endpoint, 0);
        nonIdemCfg.setRequestTimeoutMillis(5000);
        nonIdemCfg.getTcpConfig().setConnectTimeoutMillis(1500);
        ReplaySafetyService nonIdemFacade = Remoting.createFacade(ReplaySafetyService.class, nonIdemCfg);
        try {
            long startMs = System.currentTimeMillis();
            assertThrows(ClientDisconnectedException.class, nonIdemFacade::debitOnce);
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(elapsedMs < 3500L, "Non-idempotent disconnect should fail fast instead of waiting full timeout, elapsed=" + elapsedMs);
            // Allow background reconnect to complete and ensure no replay happens
            sleep(600);
            assertEquals(1, impl.debitCount.get(), "Non-idempotent call MUST NOT be replayed after reconnect");
        } finally {
            nonIdemFacade.close();
        }

        // 2. Explicitly idempotent method: replays after reconnect and returns result from second execution.
        RpcClientConfig<ReplaySafetyService> idemCfg = RpcClientConfig.statefulMode(endpoint, 0);
        idemCfg.setRequestTimeoutMillis(5000);
        idemCfg.getTcpConfig().setConnectTimeoutMillis(1500);
        idemCfg.setIdempotentMethods(java.util.Collections.singleton("readIdempotent"));
        ReplaySafetyService idemFacade = Remoting.createFacade(ReplaySafetyService.class, idemCfg);
        try {
            int result = idemFacade.readIdempotent();
            assertEquals(2, result, "Idempotent method should replay after reconnect and succeed");
            assertEquals(2, impl.readCount.get());
        } finally {
            idemFacade.close();
        }
    }

    @Test
    @Order(8)
    @Timeout(20)
    void rpcAuthSecretMismatch_RejectedBeforeFuryDeserialization() throws Exception {
        int port = freePort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        ReplaySafetyServiceImpl impl = new ReplaySafetyServiceImpl();
        RpcServerConfig svrCfg = new RpcServerConfig(new TcpServerConfig(port));
        svrCfg.getTransportConfig().setAuthSecret("rpc-handshake-secret");
        TransportServer server = Remoting.register(impl, svrCfg);
        try {
            RpcClientConfig<ReplaySafetyService> badCfg = RpcClientConfig.poolMode(endpoint, 1, 1);
            badCfg.getTransportConfig().setAuthSecret("wrong-rpc-secret");
            badCfg.getTcpConfig().setConnectTimeoutMillis(1200);
            ReplaySafetyService badFacade = Remoting.createFacade(ReplaySafetyService.class, badCfg);
            try {
                assertThrows(Exception.class, badFacade::readIdempotent);
                assertEquals(0, impl.readCount.get(), "Rejected unauthenticated RPC client must never reach service");
            } finally {
                badFacade.close();
            }

            RpcClientConfig<ReplaySafetyService> okCfg = RpcClientConfig.poolMode(endpoint, 1, 1);
            okCfg.getTransportConfig().setAuthSecret("rpc-handshake-secret");
            okCfg.getTcpConfig().setConnectTimeoutMillis(1200);
            ReplaySafetyService okFacade = Remoting.createFacade(ReplaySafetyService.class, okCfg);
            try {
                assertEquals(2, okFacade.debitOnce() == 1 ? 0 : 2); // first call disconnects, test direct compute
            } catch (ClientDisconnectedException expectedOnFirstDebit) {
                assertEquals(1, impl.debitCount.get());
            } finally {
                okFacade.close();
            }
        } finally {
            server.close();
        }
    }

    @Test
    @Order(9)
    @Timeout(30)
    void statefulReliableNativeClientReconnectsAfterStartupFailureAndReplaysDeferredSubscription() throws Exception {
        int port = freeTcpUdpPort();
        InetSocketAddress endpoint = new InetSocketAddress("127.0.0.1", port);
        String secret = "remoting-native-deferred-sub-secret";

        org.rx.net.transport.core.TransportConfig cliTc = org.rx.net.transport.core.TransportConfig.reliableClient(endpoint);
        cliTc.setAuthSecret(secret);
        cliTc.setServiceId("rpc/1");
        cliTc.setPeerId("rpc-cli-deferred-sub");
        cliTc.getTcpClientConfig().setConnectTimeoutMillis(600);

        AtomicInteger initCalls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        RpcClientConfig<UserManager> cliCfg = RpcClientConfig.statefulMode(cliTc, 0);
        cliCfg.setRequestTimeoutMillis(2000);
        cliCfg.setInitHandler((p, c) -> initCalls.incrementAndGet());

        UserManager facade = Remoting.createFacade(UserManager.class, cliCfg);
        UserManagerImpl impl = new UserManagerImpl();
        TransportServer server = null;
        try {
            // Subscribe while server is still offline: initial native connect fails, subscription is deferred.
            facade.<UserEventArgs>attachEvent("onCreate", (s, e) -> callbacks.incrementAndGet(), false);
            assertEquals(0, initCalls.get());

            // Bring reliable native server online afterwards.
            org.rx.net.transport.core.TransportConfig svrTc = org.rx.net.transport.core.TransportConfig.reliableServer(port);
            svrTc.setAuthSecret(secret);
            svrTc.setServiceId("rpc/1");
            svrTc.setPeerId("rpc-svr-deferred-sub");
            server = Remoting.register(impl, new RpcServerConfig(svrTc));

            awaitEquals(initCalls, 1, 10000);
            awaitCompute(facade, 2, 10000);
            awaitTrue(() -> {
                Remoting.ServerBean sb = Remoting.serverBeans.get(impl);
                Remoting.ServerBean.EventBean eb = sb == null ? null : sb.eventBeans.get("onCreate");
                return eb != null && eb.subscribePacketCount.get() == 1;
            }, 5000);
            awaitCallbackAfterCreate(impl, callbacks, 1, 5000);
        } finally {
            facade.close();
            if (server != null) {
                server.close();
            }
        }
    }

    private static int freeTcpUdpPort() throws Exception {
        for (int i = 0; i < 256; i++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(10000, 48000);
            try (ServerSocket tcp = new ServerSocket()) {
                tcp.setReuseAddress(false);
                tcp.bind(new InetSocketAddress(port));
                java.net.DatagramSocket udp = new java.net.DatagramSocket(null);
                try {
                    udp.setReuseAddress(false);
                    udp.bind(new InetSocketAddress(port));
                    return port;
                } finally {
                    udp.close();
                }
            } catch (java.io.IOException busy) {
                // retry
            }
        }
        throw new IllegalStateException("No free TCP+UDP port");
    }
}
