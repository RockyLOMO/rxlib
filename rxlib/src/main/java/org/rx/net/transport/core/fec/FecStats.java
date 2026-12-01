package org.rx.net.transport.core.fec;

/**
 * Lightweight mutable primitive counters for FEC / replication engines (exported to DiagnosticMetrics).
 */
public final class FecStats {
    public long rawPackets;
    public long rawBytes;
    public long parityPackets;
    public long parityBytes;
    public long recoveredPackets;
    public long recoveredBytes;
    public long unrecoverableGroups;
    public long paddingBytes;
    public long deadlineFlushes;
    public long lateOrDuplicateShards;
    public long evictedGroups;
    public long encodeNanos;
    public long decodeNanos;
    public long replicationHits;
    public int lastEffectiveK;
    public int lastEffectiveM;

    public void reset() {
        rawPackets = 0;
        rawBytes = 0;
        parityPackets = 0;
        parityBytes = 0;
        recoveredPackets = 0;
        recoveredBytes = 0;
        unrecoverableGroups = 0;
        paddingBytes = 0;
        deadlineFlushes = 0;
        lateOrDuplicateShards = 0;
        evictedGroups = 0;
        encodeNanos = 0;
        decodeNanos = 0;
        replicationHits = 0;
        lastEffectiveK = 0;
        lastEffectiveM = 0;
    }
}
