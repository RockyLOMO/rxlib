package org.rx.net.transport.core;

import io.netty.channel.local.LocalAddress;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Sys;
import org.rx.exception.InvalidException;
import org.rx.net.NetObjectPool;
import org.rx.net.transport.core.multiplex.MultiplexCarrierAdapter;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared Transport Core factory centralizing config snapshotting, transient runtime handle injection
 * (parent {@link MultiplexSessionPool}, {@link MultiplexCarrierAdapter}, frame/recovery budgets),
 * bounded single-deadline connection/handshake cancellation, and late-success ownership cleanup.
 */
@Slf4j
public final class TransportClientFactory implements AutoCloseable {
    private final TransportConfig templateConfig;
    private final LocalAddress localAddress;
    private final MultiplexSessionPool parentSessionPool;
    private final boolean ownsParentPool;
    private final MultiplexCarrierAdapter carrierAdapter;
    private final RecoveryMemoryBudget recoveryMemoryBudget;
    private final FrameMemoryBudget outboundFrameBudget;
    private final FrameMemoryBudget inboundFrameBudget;
    private final AtomicBoolean closed = new AtomicBoolean();

    public TransportClientFactory(@NonNull TransportConfig templateConfig, LocalAddress localAddress) {
        this.templateConfig = templateConfig.copy();
        this.localAddress = localAddress;
        this.carrierAdapter = templateConfig.getCarrierAdapter();
        this.recoveryMemoryBudget = templateConfig.getRecoveryMemoryBudget() != null
                ? templateConfig.getRecoveryMemoryBudget() : RecoveryMemoryBudget.GLOBAL;
        this.outboundFrameBudget = templateConfig.getOutboundFrameBudget();
        this.inboundFrameBudget = templateConfig.getInboundFrameBudget();

        if (templateConfig.isReliableNative() && localAddress == null) {
            if (templateConfig.getParentSessionPool() != null) {
                this.parentSessionPool = templateConfig.getParentSessionPool();
                this.ownsParentPool = false;
            } else {
                int cap = Math.max(1, templateConfig.getMaxSessionsPerKey());
                this.parentSessionPool = new MultiplexSessionPool(cap, this.recoveryMemoryBudget);
                this.ownsParentPool = true;
            }
        } else {
            this.parentSessionPool = templateConfig.getParentSessionPool();
            this.ownsParentPool = false;
        }
    }

    public TransportConfig snapshotConfig() {
        TransportConfig copy = templateConfig.copy();
        if (copy.getTcpClientConfig() == null) {
            copy.setTcpClientConfig(new org.rx.net.transport.TcpClientConfig());
        }
        copy.setParentSessionPool(parentSessionPool);
        copy.setCarrierAdapter(carrierAdapter);
        copy.setRecoveryMemoryBudget(recoveryMemoryBudget);
        copy.setOutboundFrameBudget(outboundFrameBudget);
        copy.setInboundFrameBudget(inboundFrameBudget);
        return copy;
    }

    public TransportClient createPooledClient(long configuredTimeoutMillis) throws Exception {
        final TransportConfig config = snapshotConfig();
        final int origConnectTimeout = config.getTcpClientConfig().getConnectTimeoutMillis();
        final long baseTimeout = Math.max(1L, configuredTimeoutMillis > 0L ? configuredTimeoutMillis : Math.max(500L, origConnectTimeout));
        final LocalAddress local = this.localAddress;

        TransportClient created = NetObjectPool.awaitAsync(baseTimeout, new NetObjectPool.AsyncResourceOp<TransportClient>() {
            private volatile TransportClient client;

            @Override
            public CompletableFuture<TransportClient> start(long timeoutMillis) {
                long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
                if (origConnectTimeout <= 0 || timeoutMillis < origConnectTimeout) {
                    config.getTcpClientConfig().setConnectTimeoutMillis((int) Math.min(Integer.MAX_VALUE, Math.max(1L, timeoutMillis)));
                }
                final TransportClient c = new TransportClient(config);
                this.client = c;
                final CompletableFuture<Void> connectFuture = local != null
                        ? c.connectLocalAsync(local, deadlineNanos)
                        : c.connectAsync(config.getTcpClientConfig().getServerEndpoint(), deadlineNanos);
                final CompletableFuture<TransportClient> ready = new CompletableFuture<TransportClient>() {
                    @Override
                    public boolean cancel(boolean mayInterruptIfRunning) {
                        boolean cancelled = super.cancel(mayInterruptIfRunning);
                        if (cancelled) {
                            connectFuture.cancel(mayInterruptIfRunning);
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
        log.debug("Create pooled TransportClient {}", created);
        return created;
    }

    public TransportClient createSharedClient() {
        return createSharedClient(0L);
    }

    public TransportClient createSharedClient(long explicitDeadlineNanos) {
        return createSharedClient(snapshotConfig(), localAddress, explicitDeadlineNanos);
    }

    /**
     * Creates a standalone shared/stateful client preserving the template's {@code parentSessionPool}
     * (leaving it {@code null} when absent so the client owns and disposes its own parent pool).
     */
    public static TransportClient createSharedClient(@NonNull TransportConfig templateConfig,
                                                     LocalAddress localAddress,
                                                     long explicitDeadlineNanos) {
        TransportConfig config = templateConfig.isReliableNative()
                ? templateConfig.copy()
                : Sys.deepClone(templateConfig);
        if (config.getTcpClientConfig() == null) {
            config.setTcpClientConfig(new org.rx.net.transport.TcpClientConfig());
        }
        config.setParentSessionPool(templateConfig.getParentSessionPool());
        config.setCarrierAdapter(templateConfig.getCarrierAdapter());
        config.setRecoveryMemoryBudget(templateConfig.getRecoveryMemoryBudget());
        config.setOutboundFrameBudget(templateConfig.getOutboundFrameBudget());
        config.setInboundFrameBudget(templateConfig.getInboundFrameBudget());
        return connectSharedClient(config, localAddress, explicitDeadlineNanos);
    }

    private static TransportClient connectSharedClient(TransportConfig config,
                                                       LocalAddress localAddress,
                                                       long explicitDeadlineNanos) {
        TransportClient client = new TransportClient(config);
        long timeoutMs;
        if (explicitDeadlineNanos != 0L) {
            long remNanos = explicitDeadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                client.close();
                throw InvalidException.sneaky(new TimeoutException("Transport shared connect deadline exceeded"));
            }
            timeoutMs = (remNanos + 999_999L) / 1_000_000L;
        } else {
            timeoutMs = Math.max(500L, config.getTcpClientConfig().getConnectTimeoutMillis());
        }
        try {
            if (localAddress != null) {
                client.connectLocal(localAddress, timeoutMs);
            } else {
                client.connect(config.getTcpClientConfig().getServerEndpoint(), timeoutMs);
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
    public void close() {
        if (closed.compareAndSet(false, true) && ownsParentPool && parentSessionPool != null) {
            parentSessionPool.close();
        }
    }
}
