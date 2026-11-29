package org.rx.net.socks;

import org.junit.jupiter.api.Test;
import org.rx.core.ObjectPool;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.NetObjectPool;
import org.rx.net.Sockets;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * V3/V4 tests for R4-OP-01 / §5.3: SOCKS {@link Socks5UpstreamPoolManager.UdpLeasePool}
 * directly returning {@link ObjectPool.Lease} with generation-safe ABA protection and unified stats.
 */
public class SocksUdpLeasePoolAbaTest {

    @Test
    void r4Op01UdpLeasePoolDirectLeasePreventsCrossGenerationAbaOnLateDuplicateRelease() throws Exception {
        AtomicInteger createCount = new AtomicInteger();
        AtomicBoolean leaseClosed = new AtomicBoolean();
        Socks5Client.Socks5UdpLease mockLease = mock(Socks5Client.Socks5UdpLease.class);
        when(mockLease.isClosed()).thenAnswer(inv -> leaseClosed.get());
        doAnswer(inv -> {
            leaseClosed.set(true);
            return null;
        }).when(mockLease).close();

        NetObjectPool<Socks5Client.Socks5UdpLease> delegate = new NetObjectPool<>(
                ObjectPool.Config.of(0, 1, () -> {
                    createCount.incrementAndGet();
                    return mockLease;
                }, l -> !l.isClosed())
                        .destroyHandler(Socks5Client.Socks5UdpLease::close)
                        .maintainExecutor(Sockets.scheduler())
                        .name("test-udp-aba"));

        SocksConfig cfg = new SocksConfig(1080);
        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080));
        UdpLeasePoolKey key = UdpLeasePoolKey.from(ep, cfg, "test-reactor");
        Socks5UpstreamPoolManager.UdpLeasePool udpPool = new Socks5UpstreamPoolManager.UdpLeasePool(
                key, cfg, ep, 30_000L, delegate);

        try {
            // Generation 1: Borrower A borrows leaseA directly as ObjectPool.Lease
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> leaseA = udpPool.borrowLease();
            assertNotNull(leaseA);
            assertSame(mockLease, leaseA.get());
            assertEquals(1, createCount.get());
            assertEquals(1, udpPool.borrowedSize());
            assertEquals(1, delegate.borrowedSize());

            // Borrower A recycles normally
            leaseA.recycle();
            assertTrue(leaseA.isReleased());
            assertEquals(0, udpPool.borrowedSize());
            assertEquals(0, delegate.borrowedSize());
            assertEquals(1, delegate.idleSize());

            // Generation 2: Borrower B borrows the SAME underlying Socks5UdpLease
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> leaseB = udpPool.borrowLease();
            assertNotNull(leaseB);
            assertSame(mockLease, leaseB.get(), "expected pooled reuse of same Socks5UdpLease");
            assertEquals(1, createCount.get());
            assertEquals(1, udpPool.borrowedSize());
            assertEquals(1, delegate.borrowedSize());
            assertEquals(0, delegate.idleSize());

            // Borrower A performs late duplicate recycle() and discard() -> MUST be complete no-op!
            leaseA.recycle();
            leaseA.discard();
            leaseA.close();
            assertFalse(leaseClosed.get(), "late leaseA discard/recycle MUST NOT close B's active UDP lease");
            assertFalse(leaseB.isReleased());
            assertEquals(1, udpPool.borrowedSize(), "late leaseA release must not corrupt borrowed count");
            assertEquals(1, delegate.borrowedSize());
            assertEquals(0, delegate.idleSize());

            // Borrower B discards cleanly -> closes underlying lease once and zeroes pool counts
            leaseB.discard();
            assertTrue(leaseB.isReleased());
            assertTrue(leaseClosed.get());
            assertEquals(0, udpPool.borrowedSize());
            assertEquals(0, delegate.borrowedSize());
            assertEquals(0, delegate.size());
        } finally {
            udpPool.close();
        }
    }

    @Test
    void r503ActiveBorrowedUdpPoolIsNeverEvictedUntilLeaseReleased() throws Exception {
        AtomicBoolean leaseClosed = new AtomicBoolean();
        Socks5Client.Socks5UdpLease mockLease = mock(Socks5Client.Socks5UdpLease.class);
        when(mockLease.isClosed()).thenAnswer(inv -> leaseClosed.get());
        doAnswer(inv -> {
            leaseClosed.set(true);
            return null;
        }).when(mockLease).close();

        NetObjectPool<Socks5Client.Socks5UdpLease> delegate = new NetObjectPool<>(
                ObjectPool.Config.of(0, 1, () -> mockLease, l -> !l.isClosed())
                        .destroyHandler(Socks5Client.Socks5UdpLease::close)
                        .maintainExecutor(Sockets.scheduler())
                        .name("test-udp-active-protect"));

        SocksConfig cfg = new SocksConfig(1080);
        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080));
        UdpLeasePoolKey key = UdpLeasePoolKey.from(ep, cfg, "test-reactor-active");
        Socks5UpstreamPoolManager.UdpLeasePool udpPool = new Socks5UpstreamPoolManager.UdpLeasePool(
                key, cfg, ep, 1000L, delegate);
        try {
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> active = udpPool.borrowLease();
            assertNotNull(active);
            // Simulate long idle timestamp while active lease is still borrowed
            udpPool.lastBorrowAtMillis = System.currentTimeMillis() - 60_000L;
            assertFalse(udpPool.isIdleExpired(System.currentTimeMillis()),
                    "pool with active borrowed UDP lease must not be idle-expired");
            assertFalse(udpPool.tryMarkClosingIfIdle(),
                    "tryMarkClosingIfIdle MUST fail while UDP lease is actively borrowed");
            assertFalse(leaseClosed.get());

            // Once released, pool becomes cleanly evictable
            active.recycle();
            assertEquals(0, udpPool.borrowedSize());
            udpPool.lastBorrowAtMillis = System.currentTimeMillis() - 60_000L;
            assertTrue(udpPool.isIdleExpired(System.currentTimeMillis()));
            assertTrue(udpPool.tryMarkClosingIfIdle());
            assertNull(udpPool.borrowLease(), "borrowLease on closing pool must return null");
        } finally {
            udpPool.close();
        }
    }
}
