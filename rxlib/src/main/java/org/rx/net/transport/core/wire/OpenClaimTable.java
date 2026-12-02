package org.rx.net.transport.core.wire;

import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Atomic, bounded, fail-closed OPEN claim &amp; anti-replay tombstone table (N4).
 *
 * <p>Hard security invariants:
 * <ul>
 *   <li>Keyed by {@code (serverInstanceId, serverGeneration, peerId, sessionId, openId)}.</li>
 *   <li>Records an immutable SHA-256 request digest binding target stream/flow ID, flags, metadata, and earlyData.</li>
 *   <li>Identical retry returns {@link Outcome#DUPLICATE_IDENTICAL} with the existing record so outbound connect/forward
 *       is NEVER executed twice.</li>
 *   <li>Same {@code openId} with different digest returns {@link Outcome#CONFLICT_DIGEST_MISMATCH} (fail-closed).</li>
 *   <li>Tombstones are retained until {@code tombstoneExpireMillis}. When full, ONLY expired tombstones are pruned;
 *       active non-expired tombstones are NEVER evicted — instead new claims fail closed with {@link Outcome#CAPACITY_FULL}!</li>
 *   <li>Memory usage is accounted atomically in {@link RecoveryMemoryBudget}.</li>
 * </ul>
 * </p>
 */
public final class OpenClaimTable {
    public enum State {
        CLAIMED,
        CONNECTING,
        ACCEPTED,
        REJECTED,
        CLOSED
    }

    public enum Outcome {
        NEW_CLAIM,
        DUPLICATE_IDENTICAL,
        CONFLICT_DIGEST_MISMATCH,
        CAPACITY_FULL
    }

    public static final int DEFAULT_MAX_ENTRIES = 16_384;
    public static final long DEFAULT_TOMBSTONE_TTL_MILLIS = 5L * 60L * 1000L; // 5 min (matches ticket lifetime)
    private static final long BYTES_PER_RECORD = 192L;

    public static final class ClaimKey {
        public final long serverInstanceId;
        public final int serverGeneration;
        public final String peerId;
        public final long sessionId;
        public final long openId;
        private final int hash;

        public ClaimKey(long serverInstanceId, int serverGeneration, String peerId, long sessionId, long openId) {
            this.serverInstanceId = serverInstanceId;
            this.serverGeneration = serverGeneration;
            this.peerId = peerId == null ? "" : peerId;
            this.sessionId = sessionId;
            this.openId = openId;
            this.hash = Objects.hash(serverInstanceId, serverGeneration, this.peerId, sessionId, openId);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ClaimKey)) {
                return false;
            }
            ClaimKey k = (ClaimKey) o;
            return serverInstanceId == k.serverInstanceId
                    && serverGeneration == k.serverGeneration
                    && sessionId == k.sessionId
                    && openId == k.openId
                    && peerId.equals(k.peerId);
        }
    }

    public static final class ClaimRecord {
        public final ClaimKey key;
        public final int targetId;
        public final boolean datagram;
        private final byte[] requestDigest;
        public final long createdMillis;
        public final long tombstoneExpireMillis;

        private volatile State state = State.CLAIMED;
        private volatile int openStatus = NativeProtocol.OPEN_STATUS_UNKNOWN;
        private volatile int earlyStatus = NativeProtocol.EARLY_NONE;
        private volatile long committedEarlyOffset;

        ClaimRecord(ClaimKey key, int targetId, boolean datagram, byte[] requestDigest,
                    long createdMillis, long tombstoneExpireMillis) {
            this.key = key;
            this.targetId = targetId;
            this.datagram = datagram;
            this.requestDigest = Arrays.copyOf(requestDigest, requestDigest.length);
            this.createdMillis = createdMillis;
            this.tombstoneExpireMillis = tombstoneExpireMillis;
        }

        public boolean matchesDigest(byte[] candidate) {
            return candidate != null && MessageDigest.isEqual(requestDigest, candidate);
        }

        public State state() {
            return state;
        }

        public int openStatus() {
            return openStatus;
        }

        public int earlyStatus() {
            return earlyStatus;
        }

        public long committedEarlyOffset() {
            return committedEarlyOffset;
        }

        public void transition(State nextState, int openStatus, int earlyStatus, long committedEarlyOffset) {
            this.state = nextState;
            this.openStatus = openStatus;
            this.earlyStatus = earlyStatus;
            this.committedEarlyOffset = Math.max(0L, committedEarlyOffset);
        }

        public NativeProtocol.OpenResult toOpenResult() {
            return new NativeProtocol.OpenResult(
                    targetId, key.openId, datagram, openStatus, earlyStatus, committedEarlyOffset);
        }
    }

    public static final class ClaimAttempt {
        public final Outcome outcome;
        public final ClaimRecord record;

        ClaimAttempt(Outcome outcome, ClaimRecord record) {
            this.outcome = outcome;
            this.record = record;
        }
    }

    private final int maxEntries;
    private final long defaultTombstoneTtlMillis;
    private final RecoveryMemoryBudget budget;
    private final LinkedHashMap<ClaimKey, ClaimRecord> table = new LinkedHashMap<>(256, 0.75f, false);
    private long reservedBytes;
    private long capacityRejections;
    private long duplicateHits;
    private long conflictRejections;

    public OpenClaimTable() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_TOMBSTONE_TTL_MILLIS, RecoveryMemoryBudget.GLOBAL);
    }

    public OpenClaimTable(int maxEntries, long defaultTombstoneTtlMillis, RecoveryMemoryBudget budget) {
        this.maxEntries = Math.max(16, maxEntries);
        this.defaultTombstoneTtlMillis = Math.max(1_000L, defaultTombstoneTtlMillis);
        this.budget = budget;
    }

    public synchronized ClaimAttempt tryClaim(ClaimKey key,
                                              int targetId,
                                              boolean datagram,
                                              byte[] requestDigest,
                                              long nowMillis,
                                              long tombstoneExpireMillis) {
        pruneExpiredLocked(nowMillis);
        ClaimRecord existing = table.get(key);
        if (existing != null) {
            if (existing.matchesDigest(requestDigest) && existing.targetId == targetId && existing.datagram == datagram) {
                duplicateHits++;
                return new ClaimAttempt(Outcome.DUPLICATE_IDENTICAL, existing);
            }
            conflictRejections++;
            return new ClaimAttempt(Outcome.CONFLICT_DIGEST_MISMATCH, null);
        }
        // Fail-closed when capacity is full: NEVER evict live non-expired tombstones!
        if (table.size() >= maxEntries) {
            capacityRejections++;
            return new ClaimAttempt(Outcome.CAPACITY_FULL, null);
        }
        if (budget != null && !budget.tryReserveControl(BYTES_PER_RECORD)) {
            capacityRejections++;
            return new ClaimAttempt(Outcome.CAPACITY_FULL, null);
        }
        reservedBytes += BYTES_PER_RECORD;
        long expireAt = tombstoneExpireMillis > nowMillis
                ? tombstoneExpireMillis
                : (nowMillis + defaultTombstoneTtlMillis);
        ClaimRecord rec = new ClaimRecord(key, targetId, datagram, requestDigest, nowMillis, expireAt);
        table.put(key, rec);
        return new ClaimAttempt(Outcome.NEW_CLAIM, rec);
    }

    public synchronized ClaimRecord find(ClaimKey key, long nowMillis) {
        pruneExpiredLocked(nowMillis);
        return table.get(key);
    }

    public synchronized int size() {
        return table.size();
    }

    public synchronized long capacityRejections() {
        return capacityRejections;
    }

    public synchronized long duplicateHits() {
        return duplicateHits;
    }

    public synchronized long conflictRejections() {
        return conflictRejections;
    }

    public synchronized int pruneExpired(long nowMillis) {
        return pruneExpiredLocked(nowMillis);
    }

    private int pruneExpiredLocked(long nowMillis) {
        int removed = 0;
        Iterator<Map.Entry<ClaimKey, ClaimRecord>> it = table.entrySet().iterator();
        while (it.hasNext()) {
            ClaimRecord r = it.next().getValue();
            if (nowMillis >= r.tombstoneExpireMillis) {
                it.remove();
                releaseOneLocked();
                removed++;
            }
        }
        return removed;
    }

    private void releaseOneLocked() {
        long release = Math.min(reservedBytes, BYTES_PER_RECORD);
        if (release > 0L) {
            reservedBytes -= release;
            if (budget != null) {
                budget.releaseControl(release);
            }
        }
    }

    public synchronized void clear() {
        table.clear();
        if (reservedBytes > 0L) {
            long toRelease = reservedBytes;
            reservedBytes = 0L;
            if (budget != null) {
                budget.releaseControl(toRelease);
            }
        }
    }
}
