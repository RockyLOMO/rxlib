package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBufAllocator;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Unified {@link FecEngine} factory (Item 15 &amp; Item 06) guaranteeing a single algorithm implementation
 * across TCP reliable streams and normal UDP datagrams while isolating per-direction / per-lane state.
 */
public final class FecEngineFactory {
    private FecEngineFactory() {
    }

    /**
     * Creates an independent {@link FecEngine} for a reliable TCP/KCP stream lane.
     */
    public static FecEngine forStream(RssProfile profile,
                                      ByteBufAllocator alloc,
                                      LongSupplier msClock,
                                      boolean customClock,
                                      RecoveryMemoryBudget budget) {
        return create(profile, false, alloc, msClock, customClock, budget,
                UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES, null);
    }

    /**
     * Creates an independent {@link FecEngine} for a normal UDP datagram lane
     * (using {@link RsFecProfile#weakDatagramAdaptive()} for {@code weak} since no KCP ARQ runs underneath).
     */
    public static FecEngine forDatagram(RssProfile profile,
                                        ByteBufAllocator alloc,
                                        LongSupplier msClock,
                                        boolean customClock,
                                        RecoveryMemoryBudget budget) {
        return create(profile, true, alloc, msClock, customClock, budget,
                UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES, null);
    }

    /**
     * Creates an independent {@link FecEngine} with explicit outer wire overhead and optional shared
     * replication rate budget (used by {@code RssDatagramHandler} as well as {@code RssUdpFirstSession}).
     */
    public static FecEngine create(RssProfile profile,
                                   boolean datagramLane,
                                   ByteBufAllocator alloc,
                                   LongSupplier msClock,
                                   boolean customClock,
                                   RecoveryMemoryBudget budget,
                                   int wireOverheadBytes,
                                   AtomicLong replicationGlobalBudget) {
        ByteBufAllocator safeAlloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        RecoveryMemoryBudget effectiveBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        if (profile == null) {
            return new NoopFecEngine(safeAlloc);
        }
        switch (profile) {
            case DAILY:
                return new XorFecEngine(safeAlloc, msClock, wireOverheadBytes);
            case WEAK:
                RsFecProfile weakProfile = datagramLane
                        ? RsFecProfile.weakDatagramAdaptive()
                        : RsFecProfile.weakStreamFromSystemProperty();
                return new ReedSolomonFecEngine(safeAlloc, weakProfile, msClock, effectiveBudget);
            case GAME_FEC:
                return new ReedSolomonFecEngine(safeAlloc, RsFecProfile.gameFec2x4(), msClock, effectiveBudget);
            case GAME_REPLICATION:
                return new ReplicationFecEngine(safeAlloc, customClock ? msClock : null,
                        wireOverheadBytes, 1, replicationGlobalBudget);
            case PLAIN:
            default:
                return new NoopFecEngine(safeAlloc);
        }
    }
}
