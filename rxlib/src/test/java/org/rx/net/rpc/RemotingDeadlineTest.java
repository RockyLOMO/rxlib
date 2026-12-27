package org.rx.net.rpc;

import org.junit.jupiter.api.Test;
import org.rx.core.ObjectPool;
import org.rx.core.ResourcePressure;
import org.rx.core.ResourceWatchman;
import org.rx.net.NetObjectPool;
import org.rx.net.transport.core.TransportClient;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.TransportServer;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A-02 verification: Remoting.withDeadlineNanos, ObjectPool.borrowLeaseUntil, custom pool fail-closed rejection,
 * legitimate null return vs timeout, and thread-local cleanup.
 */
public class RemotingDeadlineTest {
    public interface EchoContract extends AutoCloseable {
        String delayedEcho(String msg, long sleepMillis);

        String returnNull();

        @Override
        default void close() {
        }
    }

    @Test
    public void deadlineBoundsWaitSupportsNullReturnAndCleansThreadLocal() throws Exception {
        int port = freeTcpUdpPort();
        TransportConfig svrCfg = TransportConfig.reliableServer(port);
        svrCfg.setAuthSecret("deadline-test-secret-key-v1");
        svrCfg.setServiceId("rpc/1");
        svrCfg.setPeerId("deadline-svr");
        CountDownLatch late = new CountDownLatch(1);
        EchoContract impl = new EchoContract() {
            @Override
            public String delayedEcho(String msg, long sleepMillis) {
                try {
                    Thread.sleep(sleepMillis);
                    if ("slow".equals(msg)) {
                        late.countDown();
                    } else if ("ok".equals(msg) && !late.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("First RPC did not finish during lease reuse");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "echo:" + msg;
            }

            @Override
            public String returnNull() {
                return null;
            }
        };
        TransportServer server = Remoting.register(impl, new RpcServerConfig(svrCfg));

        TransportConfig cliCfg = TransportConfig.reliableClient(new InetSocketAddress("127.0.0.1", port));
        cliCfg.setAuthSecret("deadline-test-secret-key-v1");
        cliCfg.setServiceId("rpc/1");
        cliCfg.setPeerId("deadline-cli");
        RpcClientConfig<EchoContract> rpcCli = RpcClientConfig.poolMode(cliCfg, 1, 1);
        rpcCli.setRequestTimeoutMillis(5000);
        EchoContract facade = Remoting.createFacade(EchoContract.class, rpcCli);
        try {
            // Legitimate null return must succeed without throwing TimeoutException
            assertNull(facade.returnNull());
            NetObjectPool<TransportClient> pool = ((RpcTransportClientPoolImpl) Remoting.clientPools.get(rpcCli)).pool;
            // Hold the only lease. The shorter method limit must still govern a longer outer deadline.
            try (ObjectPool.Lease<TransportClient> held = pool.borrowLease()) {
                rpcCli.setRequestTimeoutMillis(200);
                long start = System.nanoTime();
                assertThrows(TimeoutException.class, () -> Remoting.withDeadlineNanos(
                        start + TimeUnit.SECONDS.toNanos(4), facade::returnNull));
                assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(700));
                assertTrue(held.isValid());
                assertEquals(1, pool.borrowTimeoutCount());
                assertEquals(0, pool.waitingSize());
                assertEquals(1, pool.borrowedSize());
            } finally {
                rpcCli.setRequestTimeoutMillis(5000);
            }

            // Outer tighter deadline (300ms) overrides longer requestTimeoutMillis (5000ms)
            long dl = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300L);
            long startMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            assertThrows(TimeoutException.class, () ->
                    Remoting.withDeadlineNanos(dl, () -> facade.delayedEcho("slow", 1500L)));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - startMs;
            assertTrue(elapsedMs < 750L, "Deadline call should abort promptly near 300ms, took " + elapsedMs + "ms");

            // Nested withDeadlineNanos takes earliest deadline and cleans up cleanly in finally
            long outerDl = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4000L);
            long innerDl = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200L);
            long nestedStart = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            assertThrows(TimeoutException.class, () ->
                    Remoting.withDeadlineNanos(outerDl, () ->
                            Remoting.withDeadlineNanos(innerDl, () -> facade.delayedEcho("nested", 1500L))));
            long nestedElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - nestedStart;
            assertTrue(nestedElapsed < 700L, "Nested deadline must honor inner shorter limit, took " + nestedElapsed + "ms");

            // After both scopes exited, normal call with 5000ms method timeout must succeed (no leaked ThreadLocal!)
            assertEquals("echo:ok", facade.delayedEcho("ok", 50L));
            assertNull(facade.returnNull());
            assertTrue(Remoting.ping(facade, 2000));
            assertEquals(1, pool.createdCount(), "Late replies must not force a fresh connection");
            assertEquals(0, pool.waitingSize());
            assertEquals(0, pool.borrowedSize());
            assertEquals(1, pool.idleSize());
            ResourcePressure.Snapshot pressure = ResourceWatchman.pressure().snapshot();
            System.out.printf("[RPC drain] capacity=%d borrowed=%d waiting=%d timeouts=%d idle=%d directBytes=%d source=%s%n",
                    pool.capacity(), pool.borrowedSize(), pool.waitingSize(), pool.borrowTimeoutCount(), pool.idleSize(),
                    pressure.directUsedBytes, pressure.memorySource);
        } finally {
            facade.close();
            server.close();
        }
    }

    @Test
    public void customPoolWithoutBorrowLeaseUntilRejectsDeadlineExplicitly() throws Exception {
        RpcTransportClientPool legacyPool = new RpcTransportClientPool() {
            @Override
            public ObjectPool.Lease<TransportClient> borrowLease() {
                throw new AssertionError("Should never ignore deadline by falling back to borrowLease()");
            }
        };
        assertThrows(UnsupportedOperationException.class,
                () -> legacyPool.borrowLeaseUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
        legacyPool.close();
    }

    @Test
    public void expiredDeadlineNeverBorrowsOrSends() throws Exception {
        int port = freeTcpUdpPort();
        TransportConfig svrCfg = TransportConfig.reliableServer(port);
        svrCfg.setAuthSecret("expired-dl-secret-v1");
        svrCfg.setServiceId("rpc/1");
        svrCfg.setPeerId("expired-svr");
        AtomicInteger serverCalls = new AtomicInteger();
        EchoContract impl = new EchoContract() {
            @Override
            public String delayedEcho(String msg, long sleepMillis) {
                serverCalls.incrementAndGet();
                return msg;
            }

            @Override
            public String returnNull() {
                serverCalls.incrementAndGet();
                return null;
            }
        };
        TransportServer server = Remoting.register(impl, new RpcServerConfig(svrCfg));
        TransportConfig cliCfg = TransportConfig.reliableClient(new InetSocketAddress("127.0.0.1", port));
        cliCfg.setAuthSecret("expired-dl-secret-v1");
        cliCfg.setServiceId("rpc/1");
        cliCfg.setPeerId("expired-cli");
        RpcClientConfig<EchoContract> rpcCli = RpcClientConfig.poolMode(cliCfg, 0, 1);
        EchoContract facade = Remoting.createFacade(EchoContract.class, rpcCli);
        try {
            long past = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(10L);
            assertThrows(TimeoutException.class, () -> Remoting.withDeadlineNanos(past, () -> facade.delayedEcho("nope", 0L)));
            assertEquals(0, serverCalls.get(), "Expired deadline must not invoke server");
        } finally {
            facade.close();
            server.close();
        }
    }

    private static int freeTcpUdpPort() throws Exception {
        for (int i = 0; i < 256; i++) {
            int port = ThreadLocalRandom.current().nextInt(10000, 48000);
            try (ServerSocket tcp = new ServerSocket()) {
                tcp.setReuseAddress(false);
                tcp.bind(new InetSocketAddress(port));
                DatagramSocket udp = new DatagramSocket(null);
                try {
                    udp.setReuseAddress(false);
                    udp.bind(new InetSocketAddress(port));
                    return port;
                } finally {
                    udp.close();
                }
            } catch (IOException busy) {
                // retry
            }
        }
        throw new IllegalStateException("No free TCP+UDP port");
    }
}
