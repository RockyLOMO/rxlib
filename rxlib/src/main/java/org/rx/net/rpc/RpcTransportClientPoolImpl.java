package org.rx.net.rpc;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Disposable;
import org.rx.core.ObjectPool;
import org.rx.core.Sys;
import org.rx.exception.InvalidException;
import org.rx.net.Sockets;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;

import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Slf4j
@RequiredArgsConstructor
class RpcTransportClientPoolImpl extends Disposable implements RpcTransportClientPool {
    final ObjectPool<TransportClient> pool;

    public RpcTransportClientPoolImpl(RpcClientConfig<?> template) {
        int minIdleSize = Math.max(0, template.getMinPoolSize());
        int maxSize = Math.max(Math.max(1, minIdleSize), template.getMaxPoolSize());
        pool = new ObjectPool<TransportClient>(minIdleSize, maxSize, () -> {
            long remaining = ObjectPool.currentBorrowRemainingMillis();
            if (remaining == 0L) {
                throw new TimeoutException("RPC client borrow deadline exceeded before connect");
            }
            TransportConfig config = Sys.deepClone(template.getTransportConfig());
            long configuredTimeout = Math.max(500L, config.getTcpClientConfig().getConnectTimeoutMillis());
            long effectiveTimeout = remaining > 0L ? Math.max(1L, Math.min(configuredTimeout, remaining)) : configuredTimeout;
            if (remaining > 0L) {
                config.getTcpClientConfig().setConnectTimeoutMillis((int) Math.min(Integer.MAX_VALUE, effectiveTimeout));
            }
            TransportClient client = new TransportClient(config);
            try {
                if (template.getLocalAddress() != null) {
                    client.connectLocal(template.getLocalAddress(), effectiveTimeout);
                } else {
                    client.connect(config.getTcpClientConfig().getServerEndpoint(), effectiveTimeout);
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
        pool.close();
    }

    @SneakyThrows
    @Override
    public ClientLease borrowLease() {
        checkNotClosed();
        final ObjectPool.Lease<TransportClient> lease = pool.borrowLease();
        final TransportClient client = lease.get();
        return new ClientLease() {
            @Override
            public TransportClient client() {
                return client;
            }

            @Override
            public void recycle() {
                if (isClosed()) {
                    lease.discard();
                    return;
                }
                try {
                    lease.recycle();
                } catch (Throwable e) {
                    if (!isClosed()) {
                        throw InvalidException.sneaky(e);
                    }
                    lease.discard();
                }
            }

            @Override
            public void discard() {
                lease.discard();
            }
        };
    }

    @SneakyThrows
    @Override
    public TransportClient borrowClient() {
        checkNotClosed();
        return pool.borrow();
    }

    @Override
    public TransportClient returnClient(TransportClient client) {
        if (client == null) {
            return null;
        }
        if (isClosed()) {
            client.close();
            return null;
        }
        try {
            pool.recycle(client);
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
