package org.rx.net.rpc;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.ObjectPool;
import org.rx.net.NetObjectPool;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportClientFactory;

import java.util.function.Consumer;

@Slf4j
class RpcTransportClientPoolImpl extends Disposable implements RpcTransportClientPool {
    final NetObjectPool<TransportClient> pool;
    private final TransportClientFactory clientFactory;

    public RpcTransportClientPoolImpl(RpcClientConfig<?> template) {
        template.getTransportConfig().validateSecurity(false, template.getLocalAddress() != null);
        this.clientFactory = new TransportClientFactory(template.getTransportConfig(), template.getLocalAddress());
        int maxSize = Math.max(1, template.getMaxPoolSize());
        int minIdleSize = Math.max(0, Math.min(template.getMinPoolSize(), maxSize));
        int origConnectTimeout = Math.max(500, template.getTcpConfig().getConnectTimeoutMillis());
        int borrowTimeout = template.getTcpConfig().getConnectTimeoutMillis();
        if (template.getRequestTimeoutMillis() > 0 && (borrowTimeout <= 0 || template.getRequestTimeoutMillis() < borrowTimeout)) {
            borrowTimeout = template.getRequestTimeoutMillis();
        }
        String poolName = template.getLocalAddress() != null
                ? "rpc-local:" + template.getLocalAddress().id()
                : "rpc:" + template.getTcpConfig().getServerEndpoint();

        ObjectPool.Config<TransportClient> config = ObjectPool.Config
                .of(minIdleSize, maxSize, () -> clientFactory.createPooledClient(origConnectTimeout), TransportClient::isHealthy)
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
        return client != null && client.isHealthy();
    }

    static TransportClient createSharedClient(RpcClientConfig<?> template) {
        return createSharedClient(template, 0L);
    }

    static TransportClient createSharedClient(RpcClientConfig<?> template, long deadlineNanos) {
        return TransportClientFactory.createSharedClient(
                template.getTransportConfig(), template.getLocalAddress(), deadlineNanos);
    }

    @Override
    protected void dispose() {
        pool.close();
        clientFactory.close();
    }

    @SneakyThrows
    @Override
    public ObjectPool.Lease<TransportClient> borrowLease() {
        checkNotClosed();
        return pool.borrowLease();
    }

    @SneakyThrows
    @Override
    public ObjectPool.Lease<TransportClient> borrowLeaseUntil(long deadlineNanos) {
        checkNotClosed();
        return pool.borrowLeaseUntil(deadlineNanos);
    }

    @Override
    public boolean isHealthy() {
        return !isClosed() && pool.anyMatch(TransportClient::isHealthy);
    }

    @Override
    public void forEachClient(Consumer<TransportClient> consumer) {
        pool.forEach(consumer);
    }
}
