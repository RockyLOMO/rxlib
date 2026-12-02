package org.rx.net.rpc;

import io.netty.channel.local.LocalAddress;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.ObjectPool;
import org.rx.core.Sys;
import org.rx.exception.InvalidException;
import org.rx.net.NetObjectPool;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportSession;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Slf4j
class RpcTransportClientPoolImpl extends Disposable implements RpcTransportClientPool {
    final NetObjectPool<TransportClient> pool;

    public RpcTransportClientPoolImpl(RpcClientConfig<?> template) {
        template.getTransportConfig().validateSecurity(false, template.getLocalAddress() != null);
        int maxSize = Math.max(1, template.getMaxPoolSize());
        int minIdleSize = Math.max(0, Math.min(template.getMinPoolSize(), maxSize));
        int borrowTimeout = template.getTcpConfig().getConnectTimeoutMillis();
        if (template.getRequestTimeoutMillis() > 0 && (borrowTimeout <= 0 || template.getRequestTimeoutMillis() < borrowTimeout)) {
            borrowTimeout = template.getRequestTimeoutMillis();
        }
        String poolName = template.getLocalAddress() != null
                ? "rpc-local:" + template.getLocalAddress().id()
                : "rpc:" + template.getTcpConfig().getServerEndpoint();

        ObjectPool.Config<TransportClient> config = ObjectPool.Config
                .of(minIdleSize, maxSize, () -> createPooledClient(template), RpcTransportClientPoolImpl::isClientSessionReady)
                .passivateHandler(client -> {
                    client.getConfig().getTcpClientConfig().setEnableReconnect(false);
                    client.resetHandlers();
                })
                .destroyHandler(TransportClient::close)
                .borrowTimeout(borrowTimeout)
                .leakDetectionThreshold(600000L)
                .closeObjectOnLeak(false)
                .name(poolName);
        this.pool = new NetObjectPool<>(config);
    }

    static boolean isClientSessionReady(TransportClient client) {
        if (client == null || client.isClosed() || !client.isSessionReady()) {
            return false;
        }
        TransportSession session = client.session();
        if (session == null || !session.isConnected()) {
            return false;
        }
        int heartbeatTimeoutSeconds = client.getConfig().getTcpClientConfig().getHeartbeatTimeout();
        long lastHeartbeatMillis = session.lastHeartbeatMillis();
        return heartbeatTimeoutSeconds <= 0 || lastHeartbeatMillis <= 0L
                || System.currentTimeMillis() - lastHeartbeatMillis <= heartbeatTimeoutSeconds * 2000L;
    }

    /**
     * Pooled RPC client factory backed by {@link NetObjectPool#awaitAsync}:
     * shares a single monotonic deadline across connect + handshake, preserves original config timeouts
     * after initial connect, aborts in-flight connects on timeout/cancel, and destroys any late success.
     */
    private static TransportClient createPooledClient(RpcClientConfig<?> template) throws Exception {
        final TransportConfig config = Sys.deepClone(template.getTransportConfig());
        final int origConnectTimeout = config.getTcpClientConfig().getConnectTimeoutMillis();
        final long configuredTimeout = Math.max(500L, origConnectTimeout);
        final LocalAddress localAddress = template.getLocalAddress();

        TransportClient created = NetObjectPool.awaitAsync(configuredTimeout, new NetObjectPool.AsyncResourceOp<TransportClient>() {
            private volatile TransportClient client;

            @Override
            public CompletableFuture<TransportClient> start(long timeoutMillis) {
                if (origConnectTimeout <= 0 || timeoutMillis < origConnectTimeout) {
                    config.getTcpClientConfig().setConnectTimeoutMillis((int) Math.min(Integer.MAX_VALUE, timeoutMillis));
                }
                final TransportClient c = new TransportClient(config);
                this.client = c;
                @SuppressWarnings("unchecked")
                CompletableFuture<Void> connectFuture = (CompletableFuture<Void>) (localAddress != null
                        ? c.connectLocalAsync(localAddress)
                        : c.connectAsync(config.getTcpClientConfig().getServerEndpoint()));
                final CompletableFuture<TransportClient> ready = new CompletableFuture<TransportClient>() {
                    @Override
                    public boolean cancel(boolean mayInterruptIfRunning) {
                        boolean cancelled = super.cancel(mayInterruptIfRunning);
                        if (cancelled) {
                            c.close();
                        }
                        return cancelled;
                    }
                };
                connectFuture.whenComplete((v, err) -> {
                    config.getTcpClientConfig().setConnectTimeoutMillis(origConnectTimeout);
                    if (err != null) {
                        c.close();
                        ready.completeExceptionally(err);
                        return;
                    }
                    if (!ready.complete(c)) {
                        c.close();
                    }
                });
                return ready;
            }

            @Override
            public void abort() {
                TransportClient c = this.client;
                if (c != null) {
                    c.close();
                }
            }
        }, TransportClient::close);
        log.debug("Create RpcTransportClient {}", created);
        return created;
    }

    /**
     * Shared factory for non-pooled stateful RPC facades: preserves auto-reconnect behavior on initial
     * connect timeout when {@code enableReconnect=true} over TCP, and closes cleanly on non-recoverable failure.
     */
    static TransportClient createSharedClient(RpcClientConfig<?> template) {
        TransportConfig config = Sys.deepClone(template.getTransportConfig());
        LocalAddress localAddress = template.getLocalAddress();
        TransportClient client = new TransportClient(config);
        try {
            if (localAddress != null) {
                client.connectLocal(localAddress);
            } else {
                client.connect(config.getTcpClientConfig().getServerEndpoint());
            }
        } catch (TimeoutException e) {
            if (localAddress != null || !config.getTcpClientConfig().isEnableReconnect()) {
                client.close();
                throw InvalidException.sneaky(e);
            }
        } catch (Throwable e) {
            client.close();
            throw InvalidException.sneaky(e);
        }
        return client;
    }

    @Override
    protected void dispose() {
        pool.close();
    }

    @SneakyThrows
    @Override
    public ObjectPool.Lease<TransportClient> borrowLease() {
        checkNotClosed();
        return pool.borrowLease();
    }

    @Override
    public boolean isHealthy() {
        return !isClosed() && pool.anyMatch(RpcTransportClientPoolImpl::isClientSessionReady);
    }

    @Override
    public void forEachClient(Consumer<TransportClient> consumer) {
        pool.forEach(consumer);
    }
}
