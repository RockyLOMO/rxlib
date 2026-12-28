package org.rx.net.rpc;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.ThreadLocalRandom;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.rx.bean.$;
import org.rx.bean.DynamicProxyBean;
import org.rx.core.EventArgs;
import org.rx.core.EventPublisher;
import org.rx.core.Linq;
import org.rx.core.ObjectPool;
import org.rx.core.Reflects;
import org.rx.core.ResetEventWait;
import org.rx.core.RunFlag;
import org.rx.core.RxConfig;
import org.rx.core.Sys;
import org.rx.core.Tasks;
import org.rx.core.ThreadPool;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;
import org.rx.net.NetObjectPool;
import org.rx.net.Sockets;
import org.rx.net.rpc.protocol.EventFlag;
import org.rx.net.rpc.protocol.EventMessage;
import org.rx.net.rpc.protocol.MetadataMessage;
import org.rx.net.rpc.protocol.MethodMessage;
import org.rx.net.transport.ClientDisconnectedException;
import org.rx.net.transport.TcpServerConfig;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportServer;
import org.rx.net.transport.core.TransportSession;
import org.rx.util.BeanMapper;
import org.rx.util.IdGenerator;
import org.rx.util.Snowflake;
import org.rx.util.function.TripleAction;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.rx.bean.$.$;
import static org.rx.core.Extends.as;
import static org.rx.core.Extends.ifNull;
import static org.rx.core.Extends.tryAs;
import static org.rx.core.Extends.tryClose;
import static org.rx.core.Sys.proxy;
import static org.rx.core.Sys.toJsonString;

@Slf4j
public final class Remoting {
    static final class DeadlineSlot {
        boolean active;
        long deadlineNanos;
    }

    private static final FastThreadLocal<DeadlineSlot> CALL_DEADLINE = new FastThreadLocal<DeadlineSlot>() {
        @Override
        protected DeadlineSlot initialValue() {
            return new DeadlineSlot();
        }
    };

    /**
     * Scopes a monotonic {@code System.nanoTime()} deadline to synchronous RPC calls on the current thread.
     * Nested scopes intersect using the earliest deadline and restore/remove the previous slot in {@code finally}.
     */
    @SneakyThrows
    public static <T> T withDeadlineNanos(long deadlineNanos, @NonNull org.rx.util.function.Func<T> action) {
        DeadlineSlot slot = CALL_DEADLINE.get();
        boolean hadPrev = slot.active;
        long prevDeadline = slot.deadlineNanos;
        slot.active = true;
        slot.deadlineNanos = (hadPrev && prevDeadline - deadlineNanos < 0L) ? prevDeadline : deadlineNanos;
        try {
            return action.get();
        } finally {
            if (hadPrev) {
                slot.active = true;
                slot.deadlineNanos = prevDeadline;
            } else {
                CALL_DEADLINE.remove();
            }
        }
    }

    private static long currentCallDeadlineNanos() {
        DeadlineSlot slot = CALL_DEADLINE.getIfExists();
        return (slot != null && slot.active) ? slot.deadlineNanos : 0L;
    }

    private static long resolveEffectiveDeadlineNanos(RpcClientConfig<?> config, long capturedCallDeadlineNanos,
                                                      int fallbackConnectTimeoutMillis) {
        int timeoutMs = config.getRequestTimeoutMillis() > 0
                ? config.getRequestTimeoutMillis()
                : Math.max(500, fallbackConnectTimeoutMillis);
        long ownDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        if (capturedCallDeadlineNanos != 0L && capturedCallDeadlineNanos - ownDeadline < 0L) {
            return capturedCallDeadlineNanos;
        }
        return ownDeadline;
    }

    public static class ClientBean {
        final ResetEventWait syncRoot = new ResetEventWait(false, Sockets.scheduler());
        final AtomicBoolean completed = new AtomicBoolean();
        final AtomicBoolean responseWaitTracked = new AtomicBoolean();
        final CompletableFuture<MethodMessage> completion = new CompletableFuture<MethodMessage>();
        volatile TransportSession trackedSession;
        volatile TransportClient ownerClient;
        volatile long ownerGeneration;
        volatile long deadlineNanos;
        long responseNanos;
        volatile MethodMessage pack;
        volatile boolean idempotent;
        volatile boolean sent;
        volatile Throwable error;

        void trackResponseWait(TransportSession session) {
            if (session != null && responseWaitTracked.compareAndSet(false, true)) {
                trackedSession = session;
                session.beginAwaitingResponse();
            }
        }

        void releaseResponseWait() {
            if (responseWaitTracked.compareAndSet(true, false)) {
                TransportSession s = trackedSession;
                trackedSession = null;
                if (s != null) {
                    s.endAwaitingResponse();
                }
            }
        }

        boolean tryCompleteSuccess(MethodMessage msg) {
            if (!completed.compareAndSet(false, true)) {
                return false;
            }
            this.pack = msg;
            responseNanos = DiagnosticMetrics.startNanos();
            releaseResponseWait();
            completion.complete(msg);
            syncRoot.set();
            return true;
        }

        boolean tryCompleteFailure(Throwable err) {
            if (!completed.compareAndSet(false, true)) {
                return false;
            }
            this.error = err;
            releaseResponseWait();
            completion.completeExceptionally(err);
            syncRoot.set();
            return true;
        }
    }

    static final class ClientRef {
        final RpcClientConfig<?> config;
        final RemotingCodec codec;
        final FastThreadLocal<Boolean> isCompute = new FastThreadLocal<Boolean>();
        final $<TransportClient> sync = $();
        final Set<String> subscribedEvents = ConcurrentHashMap.newKeySet();
        final Set<String> deferredEvents = ConcurrentHashMap.newKeySet();

        ClientRef(RpcClientConfig<?> config, RemotingCodec codec) {
            this.config = config;
            this.codec = codec;
        }
    }

    @RequiredArgsConstructor
    public static class ServerBean {
        static class EventContext {
            final EventArgs computedArgs;
            final Promise<EventArgs> computedPromise = new DefaultPromise<EventArgs>(GlobalEventExecutor.INSTANCE);
            volatile TransportSession computingSession;

            EventContext(EventArgs computedArgs) {
                this.computedArgs = computedArgs;
            }
        }

        static class EventBean {
            final Set<TransportSession> subscribe = ConcurrentHashMap.newKeySet();
            final Map<Long, EventContext> contextMap = new ConcurrentHashMap<Long, EventContext>();
            final AtomicBoolean listenerAttached = new AtomicBoolean();
            final AtomicInteger subscribePacketCount = new AtomicInteger();
        }

        final RpcServerConfig config;
        final RemotingCodec codec;
        final TransportServer server;
        final Map<String, EventBean> eventBeans = new ConcurrentHashMap<String, EventBean>();
    }

    static final AttributeKey<MetadataMessage> HANDSHAKE_META_KEY = AttributeKey.valueOf("HandshakeMeta");
    private static final AttributeKey<Boolean> CLIENT_META_SENT_KEY = AttributeKey.valueOf("RemotingClientMetaSent");
    static final String M_0 = "publishEvent", M_1 = "publishEventAsync", M_2 = "attachEvent";
    static final String M_PING = "__remotingPing";
    static final Map<Object, ServerBean> serverBeans = new ConcurrentHashMap<Object, ServerBean>();
    static final Map<Object, Object> serverInitLocks = new ConcurrentHashMap<Object, Object>();
    static final Map<RpcClientConfig, RpcTransportClientPool> clientPools = new ConcurrentHashMap<RpcClientConfig, RpcTransportClientPool>();
    static final Map<Object, ClientRef> facadeRefs = Collections.synchronizedMap(new IdentityHashMap<Object, ClientRef>());
    static final IdGenerator generator = new IdGenerator();
    static final Map<TransportClient, Map<Integer, ClientBean>> clientBeans = new ConcurrentHashMap<TransportClient, Map<Integer, ClientBean>>();
    static final Map<TransportClient, AtomicInteger> clientRefCounts = new ConcurrentHashMap<TransportClient, AtomicInteger>();

    public static RemotingClientHandle currentClientHandle() {
        RemotingContext ctx;
        try {
            ctx = RemotingContext.context();
        } catch (IllegalArgumentException e) {
            throw new InvalidException("No Remoting server RPC context");
        }
        TransportSession session = ctx.getClient();
        if (ctx.getServer() == null || session == null) {
            throw new InvalidException("No Remoting server RPC context");
        }
        return new RemotingClientHandle(ctx.getServer(), session.sessionId(), session.remotePeerId(), session.remoteEndpoint());
    }

    public static <TEvent extends EventArgs> boolean publishEventToCurrentClient(@NonNull String eventName, TEvent eventArgs) {
        return publishEventToClient(currentClientHandle(), eventName, eventArgs);
    }

    public static <TEvent extends EventArgs> boolean publishEventToClient(RemotingClientHandle client,
            @NonNull String eventName, TEvent eventArgs) {
        if (client == null || client.getServer() == null) {
            return false;
        }
        ServerBean bean = findServerBean(client.getServer());
        if (bean == null) {
            return false;
        }

        TransportSession session = client.getServer().getSession(client.getSessionId());
        if (!isSameClientSession(client, session)) {
            return false;
        }

        EventMessage pack = new EventMessage(eventName, EventFlag.BROADCAST);
        pack.eventArgs = eventArgs;
        try {
            sendEncoded(session, bean.codec, pack);
            log.info("serverSide event {} {} -> DIRECTED", eventName, session.remoteEndpoint());
            return true;
        } catch (Exception e) {
            log.warn("serverSide event {} {} -> DIRECTED FAIL", eventName, client.getRemoteEndpoint(), e);
            return false;
        }
    }

    private static ServerBean findServerBean(TransportServer server) {
        for (ServerBean bean : serverBeans.values()) {
            if (bean.server == server) {
                return bean;
            }
        }
        return null;
    }

    private static EventDispatchMode resolveDispatchMode(EventArgs eventArgs) {
        RemotingEventArgs<?> remotingEventArgs = as(eventArgs, RemotingEventArgs.class);
        if (remotingEventArgs == null || remotingEventArgs.getDispatchMode() == null) {
            return EventDispatchMode.BROADCAST;
        }
        return remotingEventArgs.getDispatchMode();
    }

    private static boolean sendEventToSession(RemotingCodec codec, TransportSession session, String eventName, EventArgs eventArgs) {
        if (session == null || !session.isConnected()) {
            return false;
        }

        EventMessage pack = new EventMessage(eventName, EventFlag.BROADCAST);
        pack.eventArgs = eventArgs;
        try {
            sendEncoded(session, codec, pack);
            log.info("serverSide event {} {} -> DIRECT", eventName, session.remoteEndpoint());
            return true;
        } catch (Exception e) {
            log.warn("serverSide event {} {} -> DIRECT FAIL", eventName, session.remoteEndpoint(), e);
            return false;
        }
    }

    static void dispatchPublishComputeAsync(ServerBean bean, ServerBean.EventBean eventBean, EventMessage p,
            TransportSession session, TransportServer server) {
        ServerBean.EventContext publishContext = new ServerBean.EventContext(p.eventArgs);
        EventMessage computePack = prepareComputePack(bean, eventBean, p.eventName, p.eventArgs, publishContext);
        if (computePack == null) {
            log.info("serverSide event {} {} -> PUBLISH {}", p.eventName, session.remoteEndpoint(), EventDispatchMode.COMPUTE);
            List<TransportSession> publishTargets = collectBroadcastTargets(bean, eventBean, publishContext);
            addCallerIfBroadcastAllowed(bean, session, publishContext, publishTargets);
            doSendBroadcast(bean, p, publishContext, publishTargets);
            return;
        }

        publishContext.computedPromise.addListener(future -> {
            try {
                eventBean.contextMap.remove(computePack.computeId, publishContext);
                if (!future.isSuccess() && future.cause() != null) {
                    log.warn("serverSide event {} {} -> COMPUTE_ARGS FAIL", p.eventName,
                            publishContext.computingSession == null ? null : publishContext.computingSession.remoteEndpoint(), future.cause());
                }
                log.info("serverSide event {} {} -> PUBLISH {}", p.eventName, session.remoteEndpoint(), EventDispatchMode.COMPUTE);
                List<TransportSession> publishTargets = collectBroadcastTargets(bean, eventBean, publishContext);
                addCallerIfBroadcastAllowed(bean, session, publishContext, publishTargets);
                doSendBroadcast(bean, p, publishContext, publishTargets);
            } catch (Throwable ex) {
                log.error("serverSide event {} {} -> COMPUTE_BROADCAST ERROR", p.eventName, session.remoteEndpoint(), ex);
            }
        });

        long timeoutMillis = server.getConfig().getTcpServerConfig().getConnectTimeoutMillis();
        final Runnable completeComputeTimeout = () -> {
            if (!publishContext.computedPromise.isDone()) {
                log.warn("serverSide event {} {} -> COMPUTE_ARGS TIMEOUT", p.eventName,
                        publishContext.computingSession == null ? null : publishContext.computingSession.remoteEndpoint());
                publishContext.computedPromise.trySuccess(publishContext.computedArgs);
            }
        };
        final org.rx.core.TimeoutFuture<?> computeTimeoutFuture = Sockets.setPriorityTimeout(
                completeComputeTimeout::run, timeoutMillis, null, null, err -> {
                    // A queued GLOBAL task may not run until saturation ends. Claim the timeout now.
                    if (!eventBean.contextMap.remove(computePack.computeId, publishContext)) {
                        return;
                    }
                    if (!Tasks.tryExecute(completeComputeTimeout)
                            && !Tasks.dispatchCriticalFinalization(null, completeComputeTimeout, "rpc-compute-timeout:" + p.eventName)) {
                        log.error("serverSide event {} COMPUTE_ARGS timeout finalization exhausted (context cleaned): {}",
                                p.eventName, err.toString());
                    }
                });
        publishContext.computedPromise.addListener(future -> computeTimeoutFuture.cancel(false));

        try {
            sendEncoded(publishContext.computingSession, bean.codec, computePack);
            log.info("serverSide event {} {} -> COMPUTE_ARGS WAIT {}", p.eventName,
                    publishContext.computingSession.remoteEndpoint(), timeoutMillis);
        } catch (Exception ex) {
            publishContext.computedPromise.tryFailure(ex);
            log.error("serverSide event {} {} -> COMPUTE_ARGS ERROR", p.eventName,
                    publishContext.computingSession == null ? null : publishContext.computingSession.remoteEndpoint(), ex);
        }
    }

    private static void addCallerIfBroadcastAllowed(ServerBean bean, TransportSession session,
            ServerBean.EventContext publishContext, List<TransportSession> publishTargets) {
        List<Integer> allow = bean.config.getEventBroadcastVersions();
        MetadataMessage meta = session == null ? null : session.attr(HANDSHAKE_META_KEY);
        if (session != null && session.isConnected() && session != publishContext.computingSession
                && meta != null && (allow.isEmpty() || allow.contains(meta.getEventVersion()))) {
            for (TransportSession target : publishTargets) {
                if (target == session) {
                    return;
                }
            }
            publishTargets.add(session);
        }
    }

    private static boolean isSameClientSession(RemotingClientHandle client, TransportSession session) {
        return session != null && session.isConnected()
                && Objects.equals(client.getPeerId(), session.remotePeerId())
                && Objects.equals(client.getRemoteEndpoint(), session.remoteEndpoint());
    }

    @SneakyThrows
    public static <T> T createFacade(@NonNull Class<T> contract, @NonNull RpcClientConfig<T> config) {
        config.getTransportConfig().validateSecurity(false, config.getLocalAddress() != null);
        RemotingCodec codec = resolveClientCodec(config);
        DiagnosticMetrics.setNetComponent(config.getTcpConfig(), DiagnosticMetrics.NET_RPC_CLIENT);
        ClientRef ref = new ClientRef(config, codec);
        T facade = proxy(contract, (m, p) -> {
            if (Reflects.OBJECT_METHODS.contains(m)) {
                return p.fastInvokeSuper();
            }
            if (Reflects.isCloseMethod(m)) {
                closeFacade(p.getProxyObject(), ref);
                return null;
            }

            Object pack = null;
            Object[] args = p.arguments;
            ClientBean clientBean = new ClientBean();
            switch (m.getName()) {
                case M_0:
                case M_1:
                    if (args.length == 2) {
                        if (!(args[0] instanceof String) || BooleanUtils.isTrue(ref.isCompute.get())) {
                            return invokeSuper(m, p);
                        }
                        EventArgs eventArgs = (EventArgs) args[1];
                        EventDispatchMode dispatchMode = resolveDispatchMode(eventArgs);
                        ref.isCompute.remove();

                        if (dispatchMode == EventDispatchMode.BROADCAST) {
                            setReturnValue(clientBean, invokeSuper(m, p));
                        }
                        EventMessage eventMessage = new EventMessage((String) args[0], EventFlag.PUBLISH);
                        eventMessage.eventArgs = eventArgs;
                        pack = eventMessage;
                        log.info("clientSide event {} -> PUBLISH {}", eventMessage.eventName, dispatchMode);
                    }
                    break;
                case M_2:
                    switch (args.length) {
                        case 2:
                            return invokeSuper(m, p);
                        case 3:
                            if (config.isUsePool()) {
                                throw new InvalidException("Remoting event subscription requires statefulMode");
                            }
                            setReturnValue(clientBean, invokeSuper(m, p));
                            String eventName = (String) args[0];
                            ref.subscribedEvents.add(eventName);
                            if (DiagnosticMetrics.isEnabled()) {
                                DiagnosticMetrics.record("rx.rpc.event.subscribe.count", (double) ref.subscribedEvents.size(), "op=add");
                            }
                            pack = new EventMessage(eventName, EventFlag.SUBSCRIBE);
                            log.info("clientSide event {} -> SUBSCRIBE", eventName);
                            break;
                    }
                    break;
                case "detachEvent":
                    if (args.length == 2) {
                        setReturnValue(clientBean, invokeSuper(m, p));
                        String eventName = (String) args[0];
                        ref.subscribedEvents.remove(eventName);
                        ref.deferredEvents.remove(eventName);
                        if (DiagnosticMetrics.isEnabled()) {
                            DiagnosticMetrics.record("rx.rpc.event.subscribe.count", (double) ref.subscribedEvents.size(), "op=remove");
                        }
                        pack = new EventMessage(eventName, EventFlag.UNSUBSCRIBE);
                        log.info("clientSide event {} -> UNSUBSCRIBE", eventName);
                    }
                    break;
                case "eventFlags":
                case "asyncScheduler":
                    if (args.length == 0) {
                        return invokeSuper(m, p);
                    }
                    break;
            }

            if (pack == null) {
                pack = clientBean.pack = new MethodMessage(generator.increment(), m.getName(), args, ThreadPool.traceId());
            }
            final long callDeadlineNanos = currentCallDeadlineNanos();
            final boolean hasExplicitCallDeadline = callDeadlineNanos != 0L;
            if (hasExplicitCallDeadline && callDeadlineNanos - System.nanoTime() <= 0L) {
                throw new TimeoutException(String.format("The method %s deadline exceeded before borrow", m.getName()));
            }
            RpcTransportClientPool pool = resolveClientPool(config);
            final long effectiveDeadlineNanos = resolveEffectiveDeadlineNanos(
                    config, callDeadlineNanos, config.getTcpConfig().getConnectTimeoutMillis());
            clientBean.deadlineNanos = effectiveDeadlineNanos;

            final long borrowStartNanos = DiagnosticMetrics.startNanos();
            final String borrowMode = config.isUsePool() ? "pool" : "stateful";
            ObjectPool.Lease<TransportClient> clientLease;
            try {
                clientLease = borrowFacadeClientLease(
                        ref, p.getProxyObject(), pool, hasExplicitCallDeadline, effectiveDeadlineNanos);
                if (borrowStartNanos != 0L) {
                    DiagnosticMetrics.recordElapsedMillis("rx.rpc.borrow.ms", borrowStartNanos,
                            "mode=" + borrowMode + ",outcome=ok");
                }
            } catch (Throwable borrowErr) {
                if (borrowStartNanos != 0L) {
                    String bOutcome = borrowErr instanceof TimeoutException ? "timeout" : "error";
                    DiagnosticMetrics.recordElapsedMillis("rx.rpc.borrow.ms", borrowStartNanos,
                            "mode=" + borrowMode + ",outcome=" + bOutcome);
                }
                throw borrowErr;
            }
            TransportClient client = clientLease.get();
            TransportSession session = currentSession(client);

            MethodMessage methodMessage = as(pack, MethodMessage.class);
            boolean isMethodCall = methodMessage != null;
            int requestId = clientBean.pack == null ? -1 : clientBean.pack.id;
            AtomicBoolean discardOnReturn = new AtomicBoolean(false);
            final long callStartNanos = isMethodCall ? DiagnosticMetrics.startNanos() : 0L;
            String callOutcome = isMethodCall ? "error" : null;
            try {
                if (isMethodCall) {
                    clientBean.idempotent = config.isIdempotentMethod(methodMessage.methodName);
                    clientBean.ownerClient = client;
                    clientBean.ownerGeneration = client.sessionGeneration();
                    Object ret = Sys.callLog(contract, methodMessage.methodName,
                            () -> String.format("Client %s.%s [%s -> %s]", contract.getSimpleName(), methodMessage.methodName,
                                    currentLocalEndpoint(client), Sockets.toString(currentRemoteEndpoint(client))),
                            config.getSensitiveMethods().contains(methodMessage.methodName) ? null : methodMessage.parameters, () -> {
                                if (clientBean.deadlineNanos - System.nanoTime() <= 0L) {
                                    throw new TimeoutException(String.format("The method %s deadline exceeded before send", methodMessage.methodName));
                                }
                                TransportSession requestSession = resolveSession(client, session);
                                Map<Integer, ClientBean> waitMap = getClientBeans(client);
                                waitMap.put(clientBean.pack.id, clientBean);
                                try {
                                    TransportSession target = activeSession(client, requestSession);
                                    clientBean.trackResponseWait(target);
                                    clientBean.sent = true;
                                    long writeStart = DiagnosticMetrics.startNanos();
                                    ChannelFuture writeFuture = sendEncodedAsync(target, ref.codec, methodMessage, clientBean.deadlineNanos);
                                    if (writeFuture != null) {
                                        writeFuture.addListener(wf -> {
                                            DiagnosticMetrics.recordElapsedMillis("rx.rpc.write.ms", writeStart,
                                                    wf.isSuccess() ? "outcome=ok" : "outcome=error");
                                            if (!wf.isSuccess()) {
                                                Throwable cause = wf.cause() != null ? wf.cause() : new ClientDisconnectedException(currentRemoteEndpoint(client));
                                                if (!client.isHealthy()) {
                                                    discardOnReturn.set(config.isUsePool());
                                                }
                                                boolean expired = clientBean.deadlineNanos != 0L && clientBean.deadlineNanos - System.nanoTime() <= 0L;
                                                if (expired || !client.isReconnectEnabled() || !clientBean.idempotent
                                                        || cause instanceof TimeoutException
                                                        || cause instanceof IllegalArgumentException
                                                        || cause instanceof IllegalStateException) {
                                                    clientBean.tryCompleteFailure(cause);
                                                }
                                            }
                                        });
                                    }
                                } catch (ClientDisconnectedException e) {
                                    clientBean.releaseResponseWait();
                                    if (!client.isReconnectEnabled()
                                            || (clientBean.sent && !clientBean.idempotent)) {
                                        throw e;
                                    }
                                }
                                return awaitMethodResponse(config, client, clientBean);
                            });
                    callOutcome = "ok";
                    return ret;
                }
                sendEncoded(activeSession(client, session), ref.codec, pack);
            } catch (ClientDisconnectedException e) {
                callOutcome = "disconnected";
                if (!client.isReconnectEnabled()) {
                    discardOnReturn.set(config.isUsePool());
                    synchronized (ref.sync) {
                        if (ref.sync.v == client) {
                            ref.sync.v = null;
                        }
                    }
                    throw e;
                }

                if (isMethodCall) {
                    throw e;
                } else if (isSubscriptionPacket(pack)) {
                    String eventName = ((EventMessage) pack).eventName;
                    ref.deferredEvents.add(eventName);
                    TransportSession reconnected = client.session();
                    if (reconnected != null && reconnected.isConnected() && ref.deferredEvents.remove(eventName)) {
                        try {
                            sendEncoded(reconnected, ref.codec, pack);
                        } catch (ClientDisconnectedException ignored) {
                            ref.deferredEvents.add(eventName);
                            log.info("clientSide event subscription deferred until reconnect");
                        }
                    } else {
                        log.info("clientSide event subscription deferred until reconnect");
                    }
                } else {
                    throw e;
                }
            } catch (Throwable err) {
                if (isMethodCall) {
                    callOutcome = (err instanceof TimeoutException) ? "timeout" : "error";
                }
                throw err;
            } finally {
                if (callStartNanos != 0L) {
                    String tags = "outcome=" + callOutcome;
                    long received = clientBean.responseNanos;
                    if (received != 0L) {
                        DiagnosticMetrics.recordElapsedMillis("rx.rpc.dispatch.ms", received, tags);
                        DiagnosticMetrics.record("rx.rpc.response.ms", (received - callStartNanos) / 1_000_000D, tags);
                    }
                    DiagnosticMetrics.recordElapsedMillis("rx.rpc.call.ms", callStartNanos, tags);
                    DiagnosticMetrics.record("rx.rpc.call.count", 1D, tags);
                }
                clientBean.releaseResponseWait();
                if (requestId >= 0) {
                    removeWaitBean(client, requestId, clientBean);
                }
                boolean shouldDiscard = discardOnReturn.get() || (config.isUsePool() && !client.isHealthy());
                if (releaseClient(client) && (!config.isUsePool() || !hasPendingWaitBeans(client))) {
                    releaseClientLease(clientLease, shouldDiscard);
                }
            }
            return clientBean.pack != null ? clientBean.pack.returnValue : null;
        });
        facadeRefs.put(facade, ref);
        return facade;
    }

    private static void closeFacade(Object proxyObject, ClientRef ref) {
        synchronized (facadeRefs) {
            facadeRefs.remove(proxyObject);
        }

        TransportClient client;
        synchronized (ref.sync) {
            client = ref.sync.v;
            ref.sync.v = null;
            ref.subscribedEvents.clear();
        }
        if (client != null) {
            clearClient(client);
            client.close();
        }
        releaseClientPoolIfUnused(ref.config);
    }

    public static boolean ping(Object facade) {
        return ping(facade, 0);
    }

    public static boolean isHealthy(Object facade) {
        ClientRef ref = facadeRefs.get(facade);
        if (ref == null) {
            return false;
        }

        TransportClient client;
        synchronized (ref.sync) {
            client = ref.sync.v;
        }
        if (client != null) {
            return isClientHealthy(client);
        }
        RpcTransportClientPool pool = clientPools.get(ref.config);
        return pool != null && pool.isHealthy();
    }

    public static boolean ping(Object facade, int timeoutMillis) {
        if (facade == null) {
            return false;
        }
        ClientRef ref = facadeRefs.get(facade);
        if (ref == null) {
            return false;
        }

        final long callDeadlineNanos = currentCallDeadlineNanos();
        final boolean hasExplicitCallDeadline = callDeadlineNanos != 0L;
        if (hasExplicitCallDeadline && callDeadlineNanos - System.nanoTime() <= 0L) {
            return false;
        }
        RpcTransportClientPool pool = resolveClientPool(ref.config);
        int waitMillis = timeoutMillis > 0 ? timeoutMillis : Math.max(500, ref.config.getRequestTimeoutMillis() > 0
                ? ref.config.getRequestTimeoutMillis() : ref.config.getTcpConfig().getConnectTimeoutMillis());
        long ownDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        long effectiveDeadlineNanos = (hasExplicitCallDeadline && callDeadlineNanos - ownDeadlineNanos < 0L)
                ? callDeadlineNanos : ownDeadlineNanos;
        if (effectiveDeadlineNanos - System.nanoTime() <= 0L) {
            return false;
        }
        ObjectPool.Lease<TransportClient> clientLease = null;
        TransportClient client = null;
        ClientBean clientBean = new ClientBean();
        clientBean.pack = new MethodMessage(generator.increment(), M_PING, null, ThreadPool.traceId());
        clientBean.deadlineNanos = effectiveDeadlineNanos;
        int requestId = clientBean.pack.id;
        boolean ok = false;
        try {
            clientLease = borrowFacadeClientLease(ref, facade, pool, hasExplicitCallDeadline, effectiveDeadlineNanos);
            client = clientLease.get();
            clientBean.ownerClient = client;
            clientBean.ownerGeneration = client.sessionGeneration();
            TransportSession session = currentSession(client);
            getClientBeans(client).put(requestId, clientBean);
            TransportSession target = activeSession(client, resolveSession(client, session));
            clientBean.trackResponseWait(target);
            clientBean.sent = true;
            ChannelFuture wf = sendEncodedAsync(target, ref.codec, clientBean.pack, effectiveDeadlineNanos);
            if (wf != null) {
                wf.addListener(f -> {
                    if (!f.isSuccess()) {
                        clientBean.tryCompleteFailure(f.cause() != null ? f.cause() : new ClientDisconnectedException(ref.config.getTcpConfig().getServerEndpoint()));
                    }
                });
            }
            long remNanos = effectiveDeadlineNanos - System.nanoTime();
            if (!clientBean.completion.isDone() && remNanos <= 0L) {
                return false;
            }
            int blockToken = clientBean.completion.isDone() ? 0
                    : ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, Sockets.scheduler());
            MethodMessage reply;
            try {
                reply = clientBean.completion.get(Math.max(1L, remNanos), TimeUnit.NANOSECONDS);
            } finally {
                ThreadPool.afterManagedBlock(blockToken);
            }
            ok = reply != null && reply.errorMessage == null && Boolean.TRUE.equals(reply.returnValue);
            return ok;
        } catch (Throwable e) {
            log.debug("Remoting ping {} fail", ref.config.getTcpConfig().getServerEndpoint(), e);
            return false;
        } finally {
            clientBean.releaseResponseWait();
            if (client != null) {
                removeWaitBean(client, requestId, clientBean);
                boolean discard = ref.config.isUsePool() && (!ok || !client.isHealthy());
                if (releaseClient(client) && (!ref.config.isUsePool() || !hasPendingWaitBeans(client))) {
                    releaseClientLease(clientLease, discard);
                }
            }
        }
    }

    private static RpcTransportClientPool resolveClientPool(RpcClientConfig<?> config) {
        if (!config.isUsePool()) {
            return null;
        }
        return clientPools.computeIfAbsent(config, k -> {
            log.info("RpcTransportClientPool {}", toJsonString(k));
            return new RpcTransportClientPoolImpl(config);
        });
    }

    private static void releaseClientPoolIfUnused(RpcClientConfig<?> config) {
        if (hasFacadeForConfig(config)) {
            return;
        }
        RpcTransportClientPool pool = clientPools.remove(config);
        if (pool == null) {
            return;
        }
        pool.forEachClient(Remoting::clearClient);
        tryClose(pool);
    }

    private static boolean hasFacadeForConfig(RpcClientConfig<?> config) {
        synchronized (facadeRefs) {
            for (ClientRef ref : facadeRefs.values()) {
                if (ref.config == config) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isClientHealthy(TransportClient client) {
        return client != null && client.isHealthy();
    }

    private static ObjectPool.Lease<TransportClient> borrowFacadeClientLease(ClientRef ref, Object proxyObject,
                                                                             RpcTransportClientPool pool,
                                                                             boolean hasExplicitCallDeadline,
                                                                             long effectiveDeadlineNanos) {
        if (ref.config.isUsePool()) {
            ObjectPool.Lease<TransportClient> lease = (hasExplicitCallDeadline || pool instanceof RpcTransportClientPoolImpl)
                    ? pool.borrowLeaseUntil(effectiveDeadlineNanos)
                    : pool.borrowLease();
            TransportClient client = lease.get();
            try {
                init(client, proxyObject, ref);
                retainClient(client);
                return lease;
            } catch (Throwable e) {
                clearClient(client);
                lease.discard();
                throw InvalidException.sneaky(e);
            }
        }

        if (ref.sync.v == null) {
            TransportClient candidate = RpcTransportClientPoolImpl.createSharedClient(ref.config,
                    hasExplicitCallDeadline ? effectiveDeadlineNanos : 0L);
            boolean closeCandidate = false;
            boolean assignedCandidate = false;
            boolean initOk = false;
            try {
                synchronized (ref.sync) {
                    if (ref.sync.v == null) {
                        ref.sync.v = candidate;
                        assignedCandidate = true;
                        init(candidate, proxyObject, ref);
                        initOk = true;
                    } else {
                        closeCandidate = true;
                    }
                }
            } catch (Throwable e) {
                if (assignedCandidate && !initOk) {
                    synchronized (ref.sync) {
                        if (ref.sync.v == candidate) {
                            ref.sync.v = null;
                        }
                    }
                    clearClient(candidate);
                    candidate.close();
                } else if (!assignedCandidate) {
                    candidate.close();
                }
                throw InvalidException.sneaky(e);
            }
            if (closeCandidate) {
                // Losing candidate in concurrent first-call race: close explicitly so the socket never leaks.
                candidate.close();
            }
        }

        synchronized (ref.sync) {
            final TransportClient client = ref.sync.v;
            retainClient(client);
            // Shared stateful facade owns the connection until closeFacade() / non-reconnect disconnect;
            // per-request release must NOT close the shared connection.
            return ObjectPool.Lease.unpooled(client, null, null);
        }
    }

    private static void init(TransportClient client, Object proxyObject, ClientRef ref) {
        client.resetHandlers();
        AtomicReference<TransportSession> sessionRef = new AtomicReference<TransportSession>();
        AtomicBoolean initHandlerInvoked = new AtomicBoolean();
        client.onError.add((s, e) -> e.setCancel(true));
        client.onDisconnected.add((s, e) -> {
            failNonIdempotentPending(client);
            if (!client.isReconnectEnabled()) {
                clientBeans.remove(client);
                clientRefCounts.remove(client);
            }
        });
        client.setReceiveHandler((session, frame) -> {
            Object value;
            try {
                value = ref.codec.decode(frame);
            } catch (Exception ex) {
                log.error("clientSide decode fail {}", session.remoteEndpoint(), ex);
                session.close();
                return;
            }
            if (value instanceof MethodMessage) {
                completeMethodResponse(client, client.sessionGeneration(), (MethodMessage) value);
                return;
            }
            if (value instanceof EventMessage) {
                EventMessage event = (EventMessage) value;
                boolean isCompute = event.flag == EventFlag.COMPUTE_ARGS;
                client.asyncScheduler().tryRunAsync(() -> {
                    handleClientEvent(client, sessionRef.get(), ref.codec, proxyObject, ref.isCompute, event);
                    return null;
                }, null, isCompute ? RunFlag.PRIORITY.flags() : null).whenComplete((v, err) -> {
                    if (err instanceof RejectedExecutionException) {
                        log.warn("clientSide event {} {} rejected by scheduler", event.eventName, event.flag);
                        if (DiagnosticMetrics.isEnabled()) {
                            DiagnosticMetrics.record("rx.rpc.client.event.rejected.count", 1D, "flag=" + event.flag);
                        }
                        if (isCompute) {
                            // Reply promptly with unmodified args so server COMPUTE_ARGS does not hang until connect timeout
                            try {
                                TransportSession active = activeSession(client, sessionRef.get());
                                if (active != null && active.isConnected()) {
                                    sendEncoded(active, ref.codec, event);
                                }
                            } catch (Throwable replyErr) {
                                log.warn("clientSide event {} COMPUTE_ARGS overload fallback reply failed", event.eventName, replyErr);
                            }
                        }
                    }
                });
            }
        });
        client.onSessionReady.add((s, e) -> onClientSessionReady(client, sessionRef, proxyObject, ref,
                e.getValue(), initHandlerInvoked));
        TransportSession current = client.session();
        if (current != null) {
            onClientSessionReady(client, sessionRef, proxyObject, ref, current, initHandlerInvoked);
        }
    }

    @SneakyThrows
    private static void onClientSessionReady(TransportClient client, AtomicReference<TransportSession> sessionRef,
            Object proxyObject, ClientRef ref, TransportSession session, AtomicBoolean initHandlerInvoked) {
        TransportSession previous = sessionRef.getAndSet(session);
        if (previous == session) {
            return;
        }

        if (!Boolean.TRUE.equals(session.attr(CLIENT_META_SENT_KEY))) {
            session.attr(CLIENT_META_SENT_KEY, Boolean.TRUE);
            sendEncoded(session, ref.codec, new MetadataMessage(ref.config.getEventVersion()));
        }
        List<String> replayEvents = new ArrayList<String>(ref.subscribedEvents);
        if (initHandlerInvoked.compareAndSet(false, true)) {
            @SuppressWarnings("unchecked")
            TripleAction<Object, TransportClient> initHandler = (TripleAction<Object, TransportClient>) ref.config.getInitHandler();
            if (initHandler != null) {
                initHandler.invoke(proxyObject, client);
            }
        }
        if (previous != null) {
            ref.deferredEvents.clear();
            resendSubscriptions(session, ref.codec, replayEvents);
        } else if (!ref.deferredEvents.isEmpty()) {
            List<String> deferredToSend = new ArrayList<String>();
            for (String eventName : replayEvents) {
                if (ref.deferredEvents.remove(eventName)) {
                    deferredToSend.add(eventName);
                }
            }
            if (!deferredToSend.isEmpty()) {
                resendSubscriptions(session, ref.codec, deferredToSend);
            }
        }
        resendPending(client, ref.codec, session);
    }

    private static void resendSubscriptions(TransportSession session, RemotingCodec codec, Iterable<String> subscribedEvents) {
        for (String eventName : subscribedEvents) {
            sendEncoded(session, codec, new EventMessage(eventName, EventFlag.SUBSCRIBE));
            log.info("clientSide event {} -> RESUBSCRIBE", eventName);
        }
    }

    private static void completeMethodResponse(TransportClient client, long generation, MethodMessage svrPack) {
        Map<Integer, ClientBean> waitMap = clientBeans.get(client);
        ClientBean clientBean = waitMap == null ? null : waitMap.get(svrPack.id);
        if (clientBean == null || clientBean.ownerClient != client || clientBean.ownerGeneration != generation) {
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("rx.rpc.call.late_response.count", 1D, "role=client");
            }
            log.debug("clientSide callback pack[{}] ignored (missing/stale generation)", svrPack.id);
            return;
        }
        waitMap.remove(svrPack.id, clientBean);
        if (!clientBean.tryCompleteSuccess(svrPack)) {
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("rx.rpc.call.late_response.count", 1D, "role=client");
            }
        }
    }

    private static void handleClientEvent(TransportClient client, TransportSession session, RemotingCodec codec,
            Object proxyObject, FastThreadLocal<Boolean> isCompute, EventMessage x) {
        switch (x.flag) {
            case BROADCAST:
            case COMPUTE_ARGS:
                try {
                    isCompute.set(true);
                    EventPublisher<?> target = (EventPublisher<?>) proxyObject;
                    target.publishEvent(x.eventName, x.eventArgs);
                    log.info("clientSide event {} -> {} OK & args={}", x.eventName, x.flag, toJsonString(x.eventArgs));
                } catch (Exception ex) {
                    log.error("clientSide event {} -> {}", x.eventName, x.flag, ex);
                } finally {
                    if (x.flag == EventFlag.COMPUTE_ARGS) {
                        try {
                            sendEncoded(activeSession(client, session), codec, x);
                        } finally {
                            isCompute.remove();
                        }
                    } else {
                        isCompute.remove();
                    }
                }
                break;
            default:
                break;
        }
    }

    private static Map<Integer, ClientBean> getClientBeans(TransportClient client) {
        return clientBeans.computeIfAbsent(client, k -> new ConcurrentHashMap<Integer, ClientBean>());
    }

    private static void failNonIdempotentPending(TransportClient client) {
        Map<Integer, ClientBean> waitMap = clientBeans.get(client);
        if (waitMap == null || waitMap.isEmpty()) {
            return;
        }
        InetSocketAddress ep = currentRemoteEndpoint(client);
        for (Map.Entry<Integer, ClientBean> entry : waitMap.entrySet()) {
            ClientBean bean = entry.getValue();
            if (bean != null && bean.sent && !bean.idempotent) {
                if (waitMap.remove(entry.getKey(), bean)) {
                    bean.tryCompleteFailure(new ClientDisconnectedException(ep));
                }
            }
        }
    }

    private static void resendPending(TransportClient client, RemotingCodec codec, TransportSession newSession) {
        Map<Integer, ClientBean> waitMap = clientBeans.get(client);
        if (waitMap == null || waitMap.isEmpty()) {
            return;
        }
        long newGen = client.sessionGeneration();
        long now = System.nanoTime();
        for (Map.Entry<Integer, ClientBean> entry : waitMap.entrySet()) {
            ClientBean value = entry.getValue();
            if (value == null || value.pack == null || value.completed.get()) {
                continue;
            }
            if (value.deadlineNanos != 0L && value.deadlineNanos - now <= 0L) {
                if (waitMap.remove(entry.getKey(), value)) {
                    value.tryCompleteFailure(new TimeoutException(
                            String.format("The method %s deadline expired before reconnect resend", value.pack.methodName)));
                }
                continue;
            }
            if (value.sent && !value.idempotent) {
                if (waitMap.remove(entry.getKey(), value)) {
                    value.tryCompleteFailure(new ClientDisconnectedException(currentRemoteEndpoint(client)));
                }
                continue;
            }
            log.info("clientSide resent pack[{}] {}", value.pack.id, value.pack.methodName);
            try {
                value.ownerGeneration = newGen;
                value.releaseResponseWait();
                value.trackResponseWait(newSession);
                value.sent = true;
                ChannelFuture wf = sendEncodedAsync(newSession, codec, value.pack, value.deadlineNanos);
                if (wf != null) {
                    wf.addListener(f -> {
                        if (!f.isSuccess()) {
                            Throwable err = f.cause() != null ? f.cause() : new ClientDisconnectedException(currentRemoteEndpoint(client));
                            if (err instanceof TimeoutException || (value.deadlineNanos != 0L && value.deadlineNanos - System.nanoTime() <= 0L)) {
                                value.tryCompleteFailure(err);
                            }
                        }
                    });
                }
            } catch (ClientDisconnectedException ex) {
                log.warn("clientSide resent pack[{}] fail", value.pack.id);
            }
        }
    }

    @SneakyThrows
    private static Object awaitMethodResponse(RpcClientConfig<?> config, TransportClient client, ClientBean clientBean) {
        NetObjectPool.guardBlockingThread("Remoting.awaitMethodResponse");
        long deadlineNanos = clientBean.deadlineNanos != 0L
                ? clientBean.deadlineNanos
                : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resolveRequestTimeout(config, client));
        long remNanos = deadlineNanos - System.nanoTime();
        MethodMessage reply;
        if (!clientBean.completion.isDone() && remNanos <= 0L) {
            TimeoutException te = new TimeoutException(String.format("The method %s read timeout", clientBean.pack.methodName));
            if (clientBean.tryCompleteFailure(te)) {
                if (!client.isConnected()) {
                    throw new ClientDisconnectedException(currentRemoteEndpoint(client));
                }
                throw te;
            }
        }
        int blockToken = clientBean.completion.isDone() ? 0
                : ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, Sockets.scheduler());
        try {
            if (clientBean.completion.isDone()) {
                reply = clientBean.completion.getNow(null);
            } else {
                reply = clientBean.completion.get(Math.max(1L, remNanos), TimeUnit.NANOSECONDS);
            }
        } catch (TimeoutException te) {
            TimeoutException finalTe = new TimeoutException(String.format("The method %s read timeout", clientBean.pack.methodName));
            if (clientBean.tryCompleteFailure(finalTe)) {
                if (!client.isConnected()) {
                    throw new ClientDisconnectedException(currentRemoteEndpoint(client));
                }
                throw finalTe;
            }
            // A concurrent valid response (including legitimate null) won the atomic completion CAS.
            reply = clientBean.completion.getNow(null);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            throw cause != null ? cause : ee;
        } finally {
            ThreadPool.afterManagedBlock(blockToken);
        }
        if (reply != null && reply.errorMessage != null) {
            throw new RemotingException(reply.errorMessage);
        }
        return reply == null ? null : reply.returnValue;
    }

    private static void retainClient(TransportClient client) {
        if (client == null) {
            return;
        }
        clientRefCounts.computeIfAbsent(client, k -> new AtomicInteger()).incrementAndGet();
    }

    private static boolean releaseClient(TransportClient client) {
        if (client == null) {
            return true;
        }

        AtomicInteger ref = clientRefCounts.get(client);
        if (ref == null) {
            return true;
        }

        int remain = ref.decrementAndGet();
        if (remain > 0) {
            return false;
        }
        clientRefCounts.remove(client, ref);
        return true;
    }

    private static void releaseClientLease(ObjectPool.Lease<TransportClient> lease, boolean discard) {
        if (lease == null) {
            return;
        }
        if (discard) {
            lease.discard();
        } else {
            lease.recycle();
        }
    }

    private static void clearClient(TransportClient client) {
        clientBeans.remove(client);
        clientRefCounts.remove(client);
    }

    private static void removeWaitBean(TransportClient client, int requestId, ClientBean expected) {
        if (requestId < 0) {
            return;
        }
        Map<Integer, ClientBean> waitMap = clientBeans.get(client);
        if (waitMap != null) {
            waitMap.remove(requestId, expected);
        }
    }

    private static boolean hasPendingWaitBeans(TransportClient client) {
        if (client == null) {
            return false;
        }
        Map<Integer, ClientBean> waitMap = clientBeans.get(client);
        return waitMap != null && !waitMap.isEmpty();
    }

    private static int resolveRequestTimeout(RpcClientConfig<?> config, TransportClient client) {
        return config.getRequestTimeoutMillis() > 0 ? config.getRequestTimeoutMillis()
                : client.getConfig().getTcpClientConfig().getConnectTimeoutMillis();
    }

    private static TransportSession currentSession(TransportClient client) {
        return client == null ? null : client.session();
    }

    private static TransportSession resolveSession(TransportClient client, TransportSession session) {
        if (session != null && session.isConnected()) {
            return session;
        }
        TransportSession current = currentSession(client);
        if (current != null && current.isConnected()) {
            return current;
        }
        return null;
    }

    private static TransportSession activeSession(TransportClient client, TransportSession session) {
        TransportSession resolved = resolveSession(client, session);
        if (resolved == null || !resolved.isConnected()) {
            throw new ClientDisconnectedException(currentRemoteEndpoint(client));
        }
        return resolved;
    }

    private static String currentLocalEndpoint(TransportClient client) {
        TransportSession session = currentSession(client);
        InetSocketAddress local = session == null ? null : session.localEndpoint();
        return Sockets.toString(local);
    }

    private static InetSocketAddress currentRemoteEndpoint(TransportClient client) {
        TransportSession session = currentSession(client);
        if (session != null && session.remoteEndpoint() != null) {
            return session.remoteEndpoint();
        }
        return client == null ? null : client.getConfig().getTcpClientConfig().getServerEndpoint();
    }

    private static io.netty.buffer.ByteBufAllocator sessionAllocator(TransportSession session) {
        io.netty.buffer.ByteBufAllocator alloc = session.allocator();
        if (alloc != null) {
            return alloc;
        }
        io.netty.channel.Channel ch = session.channel();
        return ch != null ? ch.alloc() : io.netty.buffer.PooledByteBufAllocator.DEFAULT;
    }

    @SneakyThrows
    private static void sendEncoded(TransportSession session, RemotingCodec codec, Object packet) {
        if (session == null || !session.isConnected()) {
            throw new ClientDisconnectedException(session == null ? null : session.remoteEndpoint());
        }
        ByteBuf buf = codec.encode(sessionAllocator(session), packet);
        session.send(buf);
    }

    @SneakyThrows
    private static ChannelFuture sendEncodedAsync(TransportSession session, RemotingCodec codec, Object packet, long deadlineNanos) {
        if (session == null || !session.isConnected()) {
            throw new ClientDisconnectedException(session == null ? null : session.remoteEndpoint());
        }
        ByteBuf buf = codec.encode(sessionAllocator(session), packet);
        return session.sendAsync(buf, deadlineNanos);
    }

    private static boolean isSubscriptionPacket(Object packet) {
        EventMessage event = as(packet, EventMessage.class);
        return event != null && (event.flag == EventFlag.SUBSCRIBE || event.flag == EventFlag.UNSUBSCRIBE);
    }

    private static void setReturnValue(ClientBean clientBean, Object value) {
        if (clientBean.pack == null) {
            clientBean.pack = new MethodMessage(generator.increment(), null, null, ThreadPool.traceId());
        }
        clientBean.pack.returnValue = value;
    }

    @SneakyThrows
    private static Object invokeSuper(Method m, DynamicProxyBean p) {
        if (m.isDefault()) {
            return Reflects.invokeDefaultMethod(m, p.getProxyObject(), p.arguments);
        }
        return p.fastInvokeSuper();
    }

    public static TransportServer register(Object contractInstance, int listenPort, boolean enableEventCompute) {
        RpcServerConfig conf = new RpcServerConfig(new TcpServerConfig(listenPort));
        if (enableEventCompute) {
            conf.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        }
        return register(contractInstance, conf);
    }

    public static TransportServer register(@NonNull Object contractInstance, @NonNull RpcServerConfig config) {
        return registerBean(contractInstance, config).server;
    }

    private static ServerBean registerBean(@NonNull Object contractInstance, @NonNull RpcServerConfig config) {
        ServerBean existing = serverBeans.get(contractInstance);
        if (existing != null) {
            return existing;
        }
        Object initLock = serverInitLocks.computeIfAbsent(contractInstance, k -> new Object());
        synchronized (initLock) {
            try {
                existing = serverBeans.get(contractInstance);
                if (existing != null) {
                    return existing;
                }
                ServerBean bean = doRegister(contractInstance, config);
                serverBeans.put(contractInstance, bean);
                return bean;
            } finally {
                serverInitLocks.remove(contractInstance);
            }
        }
    }

    private static ServerBean doRegister(@NonNull Object contractInstance, @NonNull RpcServerConfig config) {
        config.getTransportConfig().validateSecurity(true, config.getLocalAddress() != null);
        RemotingCodec codec = resolveServerCodec(config);
        DiagnosticMetrics.setNetComponent(config.getTcpConfig(), DiagnosticMetrics.NET_RPC_SERVER);
        ServerBean bean = new ServerBean(config, codec, new TransportServer(config.getTransportConfig()));
        bean.server.onClosed.add((s, e) -> serverBeans.remove(contractInstance));
        bean.server.onDisconnected.add((s, e) -> cleanupSubscriptions(bean, e.getValue()));
        bean.server.onError.add((s, e) -> e.setCancel(true));
        bean.server.setReceiveHandler((session, frame) -> {
            Object value;
            try {
                value = codec.decode(frame);
            } catch (Exception ex) {
                log.error("serverSide decode fail {}", session.remoteEndpoint(), ex);
                session.close();
                return;
            }
            // Apply MetadataMessage immediately on EventLoop so subsequent frames always observe HANDSHAKE_META_KEY.
            if (value instanceof MetadataMessage) {
                session.attr(HANDSHAKE_META_KEY, (MetadataMessage) value);
                log.debug("Handshake: {}", toJsonString(value));
                return;
            }
            Executor executor = bean.config.getExecutor();
            if (value instanceof MethodMessage) {
                MethodMessage pack = (MethodMessage) value;
                if (M_PING.equals(pack.methodName)) {
                    if (executor != null && bean.config.isExecutorForPing()) {
                        try {
                            executor.execute(() -> replyPing(bean.codec, session, pack));
                        } catch (RejectedExecutionException ex) {
                            replyServerOverloaded(bean, session, pack, ex);
                        }
                    } else {
                        replyPing(bean.codec, session, pack);
                    }
                    return;
                }
                if (executor != null) {
                    try {
                        executor.execute(() -> invokeAndReply(contractInstance, bean, session, pack));
                    } catch (RejectedExecutionException ex) {
                        replyServerOverloaded(bean, session, pack, ex);
                    }
                } else {
                    if (!bean.server.asyncScheduler().tryExecute(() -> invokeAndReply(contractInstance, bean, session, pack))) {
                        replyServerOverloaded(bean, session, pack,
                                new RejectedExecutionException("RPC server scheduler saturated"));
                    }
                }
                return;
            }
            if (value instanceof EventMessage) {
                EventMessage event = (EventMessage) value;
                boolean isComputeReply = event.flag == EventFlag.COMPUTE_ARGS;
                bean.server.asyncScheduler().tryRunAsync(() -> {
                    handleServerEvent(contractInstance, bean, bean.server, session, event);
                    return null;
                }, null, isComputeReply ? RunFlag.PRIORITY.flags() : null).whenComplete((v, err) -> {
                    if (err != null && isComputeReply) {
                        ServerBean.EventBean eb = bean.eventBeans.get(event.eventName);
                        if (eb != null) {
                            ServerBean.EventContext ctx = eb.contextMap.remove(event.computeId);
                            if (ctx != null) {
                                ctx.computedPromise.tryFailure(err);
                            }
                        }
                        if (DiagnosticMetrics.isEnabled()) {
                            DiagnosticMetrics.record("rx.rpc.server.event.rejected.count", 1D, "flag=" + event.flag);
                        }
                        log.warn("serverSide event {} {} dispatch failed", event.eventName, event.flag, err);
                    } else if (err instanceof RejectedExecutionException) {
                        if (DiagnosticMetrics.isEnabled()) {
                            DiagnosticMetrics.record("rx.rpc.server.event.rejected.count", 1D, "flag=" + event.flag);
                        }
                        log.warn("serverSide event {} {} rejected by scheduler", event.eventName, event.flag);
                    }
                });
            }
        });
        if (config.getLocalAddress() != null) {
            bean.server.startLocal(config.getLocalAddress());
        } else {
            bean.server.start();
        }
        return bean;
    }

    private static void handleServerEvent(Object contractInstance, ServerBean bean, TransportServer s,
            TransportSession session, EventMessage p) {
        ServerBean.EventBean eventBean = bean.eventBeans.computeIfAbsent(p.eventName, x -> new ServerBean.EventBean());
        switch (p.flag) {
            case SUBSCRIBE:
                eventBean.subscribePacketCount.incrementAndGet();
                if (eventBean.listenerAttached.compareAndSet(false, true)) {
                    EventPublisher<?> eventTarget = (EventPublisher<?>) contractInstance;
                    eventTarget.attachEvent(p.eventName, (sender, args) -> {
                        EventArgs eventArgs = (EventArgs) args;
                        EventDispatchMode dispatchMode = resolveDispatchMode(eventArgs);
                        if (dispatchMode == EventDispatchMode.DIRECT) {
                            if (!publishEventToCurrentClient(p.eventName, eventArgs)) {
                                log.warn("serverSide event {} {} -> DIRECT FAIL", p.eventName, session.remoteEndpoint());
                            }
                            return;
                        }

                        ServerBean.EventContext eventContext = new ServerBean.EventContext(eventArgs);
                        if (dispatchMode == EventDispatchMode.COMPUTE) {
                            EventMessage computePack = prepareComputePack(bean, eventBean, p.eventName, eventArgs, eventContext);
                            if (computePack != null) {
                                awaitComputedArgs(bean, eventBean, eventContext, computePack, s);
                            }
                        }
                        List<TransportSession> broadcastTargets = collectBroadcastTargets(bean, eventBean, eventContext);
                        doSendBroadcast(bean, p, eventContext, broadcastTargets);
                    }, false);
                }
                log.info("serverSide event {} {} -> SUBSCRIBE", p.eventName, session.remoteEndpoint());
                eventBean.subscribe.add(session);
                break;
            case UNSUBSCRIBE:
                log.info("serverSide event {} {} -> UNSUBSCRIBE", p.eventName, session.remoteEndpoint());
                eventBean.subscribe.remove(session);
                break;
            case PUBLISH:
                EventDispatchMode dispatchMode = resolveDispatchMode(p.eventArgs);
                if (dispatchMode == EventDispatchMode.DIRECT) {
                    sendEventToSession(bean.codec, session, p.eventName, p.eventArgs);
                    break;
                }
                if (dispatchMode == EventDispatchMode.COMPUTE) {
                    dispatchPublishComputeAsync(bean, eventBean, p, session, s);
                    break;
                }

                ServerBean.EventContext publishContext = new ServerBean.EventContext(p.eventArgs);
                publishContext.computingSession = session;
                log.info("serverSide event {} {} -> PUBLISH {}", p.eventName, session.remoteEndpoint(), dispatchMode);
                List<TransportSession> publishTargets = collectBroadcastTargets(bean, eventBean, publishContext);
                doSendBroadcast(bean, p, publishContext, publishTargets);
                break;
            case COMPUTE_ARGS:
                ServerBean.EventContext context = eventBean.contextMap.remove(p.computeId);
                if (context == null) {
                    log.warn("serverSide event {} [{}] -> COMPUTE_ARGS FAIL", p.eventName, p.computeId);
                } else {
                    try {
                        BeanMapper.DEFAULT.map(p.eventArgs, context.computedArgs);
                        context.computedPromise.trySuccess(context.computedArgs);
                        log.info("serverSide event {} {} -> COMPUTE_ARGS OK & args={}", p.eventName,
                                context.computingSession == null ? null : context.computingSession.remoteEndpoint(),
                                toJsonString(context.computedArgs));
                    } catch (Throwable ex) {
                        context.computedPromise.tryFailure(ex);
                        log.error("serverSide event {} {} -> COMPUTE_ARGS ERROR", p.eventName,
                                context.computingSession == null ? null : context.computingSession.remoteEndpoint(), ex);
                    }
                }
                break;
            default:
                break;
        }
    }

    private static void replyServerOverloaded(ServerBean bean, TransportSession session, MethodMessage pack, Throwable cause) {
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.rpc.server.rejected.count", 1D, "method=" + pack.methodName);
        }
        log.warn("serverSide RPC method {} rejected due to overload: {}", pack.methodName, cause.getMessage());
        if (pack.parameters != null) {
            Arrays.fill(pack.parameters, null);
        }
        pack.errorMessage = "Server overloaded: " + cause.getMessage();
        try {
            sendEncoded(session, bean.codec, pack);
        } catch (Throwable sendErr) {
            log.warn("serverSide overload reply failed for {}, closing session", pack.methodName, sendErr);
            session.close();
        }
    }

    private static void replyPing(RemotingCodec codec, TransportSession session, MethodMessage pack) {
        pack.returnValue = Boolean.TRUE;
        try {
            sendEncoded(session, codec, pack);
        } catch (ClientDisconnectedException ignored) {
        }
    }

    private static void invokeAndReply(Object contractInstance, ServerBean bean, TransportSession session, MethodMessage pack) {
        RpcServerConfig config = bean.config;
        TransportServer s = bean.server;
        try {
            pack.returnValue = Sys.callLog(contractInstance.getClass(), pack.methodName,
                    () -> String.format("Server %s.%s [%s -> %s]", contractInstance.getClass().getSimpleName(), pack.methodName,
                            s.getConfig().getTcpServerConfig().getListenPort(), Sockets.toString(session.remoteEndpoint())),
                    config.getSensitiveMethods().contains(pack.methodName) ? null : pack.parameters, () -> RemotingContext.invoke(() -> {
                        String traceName = RxConfig.INSTANCE.getThreadPool().getTraceName();
                        if (traceName != null) {
                            ThreadPool.startTrace(pack.traceId, true);
                        }
                        try {
                            return Reflects.invokeMethod(contractInstance, pack.methodName, pack.parameters);
                        } finally {
                            ThreadPool.endTrace();
                        }
                    }, s, session));
        } catch (Throwable ex) {
            Throwable cause = ifNull(ex.getCause(), ex);
            pack.errorMessage = String.format("%s %s", cause.getClass().getSimpleName(), cause.getMessage());
        }
        if (pack.parameters != null) {
            Arrays.fill(pack.parameters, null);
        }
        try {
            sendEncoded(session, bean.codec, pack);
        } catch (ClientDisconnectedException ignored) {
        }
    }

    private static void cleanupSubscriptions(ServerBean bean, TransportSession session) {
        if (session == null) {
            return;
        }
        for (ServerBean.EventBean eventBean : bean.eventBeans.values()) {
            eventBean.subscribe.remove(session);
        }
    }

    private static List<TransportSession> collectBroadcastTargets(ServerBean bean, ServerBean.EventBean eventBean,
            ServerBean.EventContext context) {
        List<Integer> allow = bean.config.getEventBroadcastVersions();
        List<TransportSession> targets = new ArrayList<TransportSession>(eventBean.subscribe.size());
        for (TransportSession client : eventBean.subscribe) {
            if (!client.isConnected()) {
                eventBean.subscribe.remove(client);
                continue;
            }
            MetadataMessage meta;
            if (client == context.computingSession || (meta = client.attr(HANDSHAKE_META_KEY)) == null
                    || (!allow.isEmpty() && !allow.contains(meta.getEventVersion()))) {
                continue;
            }
            targets.add(client);
        }
        return targets;
    }

    private static EventMessage prepareComputePack(ServerBean bean, ServerBean.EventBean eventBean, String eventName,
            EventArgs args, ServerBean.EventContext context) {
        if (bean.config.getEventComputeVersion() == RpcServerConfig.EVENT_DISABLE_COMPUTE) {
            context.computingSession = null;
            return null;
        }

        TransportSession computingSession = selectComputingSession(bean.config, eventBean);
        if (computingSession == null) {
            log.warn("serverSide event {} subscribe empty", eventName);
            return null;
        }
        context.computingSession = computingSession;
        EventMessage pack = new EventMessage(eventName, EventFlag.COMPUTE_ARGS);
        pack.computeId = Snowflake.DEFAULT.nextId();
        pack.eventArgs = args;
        eventBean.contextMap.put(pack.computeId, context);
        return pack;
    }

    private static TransportSession selectComputingSession(RpcServerConfig config, ServerBean.EventBean eventBean) {
        Linq<TransportSession> subscribes = Linq.from(eventBean.subscribe).where(x -> x.isConnected() && x.attr(HANDSHAKE_META_KEY) != null);
        if (config.getEventComputeVersion() == RpcServerConfig.EVENT_LATEST_COMPUTE) {
            return subscribes.groupBy(x -> x.<MetadataMessage>attr(HANDSHAKE_META_KEY).getEventVersion(), (p1, p2) -> {
                int index = ThreadLocalRandom.current().nextInt(0, p2.count());
                return p2.skip(index).first();
            }).orderByDescending(x -> x.<MetadataMessage>attr(HANDSHAKE_META_KEY).getEventVersion()).firstOrDefault();
        }
        return subscribes.where(x -> x.<MetadataMessage>attr(HANDSHAKE_META_KEY).getEventVersion() == config.getEventComputeVersion())
                .orderByRand().firstOrDefault();
    }

    private static void awaitComputedArgs(ServerBean bean, ServerBean.EventBean eventBean, ServerBean.EventContext context,
            EventMessage pack, TransportServer server) {
        try {
            sendEncoded(context.computingSession, bean.codec, pack);
            int timeoutMillis = server.getConfig().getTcpServerConfig().getConnectTimeoutMillis();
            log.info("serverSide event {} {} -> COMPUTE_ARGS WAIT {}", pack.eventName,
                    context.computingSession.remoteEndpoint(), timeoutMillis);
            int blockToken = context.computedPromise.isDone() ? 0
                    : ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, server.asyncScheduler());
            boolean completed;
            try {
                completed = context.computedPromise.await(timeoutMillis);
            } finally {
                ThreadPool.afterManagedBlock(blockToken);
            }
            if (!completed) {
                log.warn("serverSide event {} {} -> COMPUTE_ARGS TIMEOUT", pack.eventName, context.computingSession.remoteEndpoint());
            }
        } catch (Exception ex) {
            context.computedPromise.tryFailure(ex);
            log.error("serverSide event {} {} -> COMPUTE_ARGS ERROR", pack.eventName, context.computingSession.remoteEndpoint(), ex);
        } finally {
            eventBean.contextMap.remove(pack.computeId, context);
        }
    }

    private static void doSendBroadcast(ServerBean bean, EventMessage p, ServerBean.EventContext context,
            List<TransportSession> targets) {
        if (targets.isEmpty()) {
            return;
        }
        List<Integer> allow = bean.config.getEventBroadcastVersions();
        EventMessage pack = new EventMessage(p.eventName, EventFlag.BROADCAST);
        pack.eventArgs = context.computedArgs;
        tryAs(pack.eventArgs, RemotingEventArgs.class, x -> x.setBroadcastVersions(allow));
        for (TransportSession client : targets) {
            if (!client.isConnected()) {
                continue;
            }
            try {
                sendEncoded(client, bean.codec, pack);
                log.info("serverSide event {} {} -> BROADCAST", pack.eventName, client.remoteEndpoint());
            } catch (ClientDisconnectedException ignored) {
            }
        }
    }

    private static RemotingCodec resolveClientCodec(RpcClientConfig<?> config) {
        RemotingCodecFactory factory = config.getCodecFactory();
        if (factory == null) {
            factory = FuryRemotingCodecFactory.createDefault();
            config.setCodecFactory(factory);
        }
        RemotingCodec codec = factory.newCodec();
        codec.warmUp();
        return codec;
    }

    private static RemotingCodec resolveServerCodec(RpcServerConfig config) {
        RemotingCodecFactory factory = config.getCodecFactory();
        if (factory == null) {
            factory = FuryRemotingCodecFactory.createDefault();
            config.setCodecFactory(factory);
        }
        RemotingCodec codec = factory.newCodec();
        codec.warmUp();
        return codec;
    }
}
