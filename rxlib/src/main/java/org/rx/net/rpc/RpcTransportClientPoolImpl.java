package org.rx.net.rpc;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.IdentityWrapper;
import org.rx.core.ObjectPool;
import org.rx.core.Sys;
import org.rx.exception.InvalidException;
import org.rx.net.Sockets;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Slf4j
@RequiredArgsConstructor
class RpcTransportClientPoolImpl extends Disposable implements RpcTransportClientPool {
    final ObjectPool<TransportClient> pool;
    final ConcurrentHashMap<IdentityWrapper<TransportClient>, ObjectPool.Lease<TransportClient>> borrowedLeases = new ConcurrentHashMap<>();

    public RpcTransportClientPoolImpl(RpcClientConfig<?> template) {
        int minIdleSize = Math.max(0, template.getMinPoolSize());
        int maxSize = Math.max(Math.max(1, minIdleSize), template.getMaxPoolSize());
        pool = new ObjectPool<TransportClient>(minIdleSize, maxSize, () -> {
            TransportConfig config = Sys.deepClone(template.getTransportConfig());
            TransportClient client = new TransportClient(config);
            try {
                if (template.getLocalAddress() != null) {
                    client.connectLocal(template.getLocalAddress());
                } else {
                    client.connect(config.getTcpClientConfig().getServerEndpoint());
                }
            } catch (Throwable e) {
                client.close();
                throw e;
            }
            log.debug("Create RpcTransportClient {}", client);
            return client;
        }, TransportClient::isConnected, null, client -> {
            client.getConfig().getTcpClientConfig().setEnableReconnect(false);
            client.resetHandlers();
        }, Sockets.scheduler());
        int borrowTimeout = template.getTcpConfig().getConnectTimeoutMillis();
        if (template.getRequestTimeoutMillis() > 0 && (borrowTimeout <= 0 || template.getRequestTimeoutMillis() < borrowTimeout)) {
            borrowTimeout = template.getRequestTimeoutMillis();
        }
        pool.setBorrowTimeout(borrowTimeout);
        pool.setLeakDetectionThreshold(pool.getIdleTimeout());
    }

    @Override
    protected void dispose() {
        borrowedLeases.clear();
        pool.close();
    }

    @SneakyThrows
    @Override
    public TransportClient borrowClient() {
        checkNotClosed();
        ObjectPool.Lease<TransportClient> lease = pool.borrowLease();
        TransportClient client = lease.get();
        borrowedLeases.put(new IdentityWrapper<>(client), lease);
        return client;
    }

    @Override
    public TransportClient returnClient(TransportClient client) {
        if (client == null) {
            return null;
        }
        ObjectPool.Lease<TransportClient> lease = borrowedLeases.remove(new IdentityWrapper<>(client));
        if (isClosed()) {
            if (lease != null) {
                lease.discard();
            } else {
                client.close();
            }
            return null;
        }
        try {
            if (lease != null) {
                lease.recycle();
            } else {
                pool.recycle(client);
            }
        } catch (Throwable e) {
            if (!isClosed()) {
                throw InvalidException.sneaky(e);
            }
            client.close();
        }
        return null;
    }

    @Override
    public boolean isHealthy() {
        return !isClosed() && pool.anyMatch(TransportClient::isConnected);
    }

    @Override
    public void forEachClient(Consumer<TransportClient> consumer) {
        pool.forEach(consumer);
    }
}
