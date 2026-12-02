/*
 * Grouping parameters adapted from wangyu-/UDPspeeder (fec_manager.h / recommended settings)
 * Upstream commit: 2e39fbc94ec1f54f899801e60d5196c41bc6fa98
 * Upstream license: MIT License
 * Copyright (c) 2017 Yu Wang (wangyucn at gmail.com)
 *
 * Modifications for rxlib:
 * - Java 8 profile presets aligned with rxlib weak (20:10 / 10:5 / 8ms) and game-fec (2:4 / 2:2 / 1ms)
 *   with fine-grained small-group redundancy bounds and adaptive throttling hooks.
 */
package org.rx.net.transport.core.fec;

/**
 * Configuration and fine-grained small-group parity mapping for systematic mode-1 Reed-Solomon FEC (§7.2, §7.3).
 */
public final class RsFecProfile {
    public static final int MAX_DATA_SHARDS = 64;
    public static final int MAX_PARITY_SHARDS = 64;

    private final String name;
    private final int maxK;
    private final int maxM;
    private final int initialK;
    private final int initialM;
    private final int timeoutMillis;
    private final int groupTtlMillis;
    private final int maxDecodeGroups;
    private final boolean paddingGuard;
    private final int singlePacketParity;
    private final boolean adaptiveThrottling;
    private final boolean datagramLane;
    private final int cleanWindowsToBypass;
    private final int minSampleForStepDown;

    private int targetK;
    private int targetM;

    public RsFecProfile(String name, int dataShards, int parityShards, int timeoutMillis,
                        int groupTtlMillis, int maxDecodeGroups,
                        boolean paddingGuard, int singlePacketParity, boolean adaptiveThrottling) {
        this(name, dataShards, parityShards, dataShards, parityShards, timeoutMillis,
                groupTtlMillis, maxDecodeGroups, paddingGuard, singlePacketParity,
                adaptiveThrottling, false, 4, 16);
    }

    public RsFecProfile(String name, int maxK, int maxM, int initialK, int initialM, int timeoutMillis,
                        int groupTtlMillis, int maxDecodeGroups,
                        boolean paddingGuard, int singlePacketParity, boolean adaptiveThrottling,
                        boolean datagramLane, int cleanWindowsToBypass, int minSampleForStepDown) {
        if (maxK < 1 || maxK > MAX_DATA_SHARDS) {
            throw new IllegalArgumentException("dataShards out of range: " + maxK);
        }
        if (maxM < 0 || maxM > MAX_PARITY_SHARDS || maxK + maxM > 128) {
            throw new IllegalArgumentException("parityShards out of range: " + maxM);
        }
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("timeoutMillis < 0");
        }
        this.name = name;
        this.maxK = maxK;
        this.maxM = maxM;
        this.initialK = Math.max(1, Math.min(maxK, initialK));
        this.initialM = Math.max(0, Math.min(maxM, initialM));
        this.targetK = this.initialK;
        this.targetM = this.initialM;
        this.timeoutMillis = timeoutMillis;
        this.groupTtlMillis = Math.max(50, groupTtlMillis);
        this.maxDecodeGroups = Math.max(8, Math.min(256, maxDecodeGroups));
        this.paddingGuard = paddingGuard;
        this.singlePacketParity = Math.max(0, Math.min(maxM, singlePacketParity));
        this.adaptiveThrottling = adaptiveThrottling;
        this.datagramLane = datagramLane;
        this.cleanWindowsToBypass = Math.max(2, cleanWindowsToBypass);
        this.minSampleForStepDown = Math.max(1, minSampleForStepDown);
    }

    /** Weak correctness baseline: RS 20:10 / 8ms (§7.2). */
    public static RsFecProfile weak20x10() {
        return new RsFecProfile("weak-20x10", 20, 10, 8, 500, 64, true, 1, false);
    }

    /** Weak low-CPU preset: RS 10:5 / 8ms (§7.2). */
    public static RsFecProfile weak10x5() {
        return new RsFecProfile("weak-10x5", 10, 5, 8, 500, 64, true, 1, false);
    }

    /** Weak extreme-loss benchmark candidate: RS 20:20 / 8ms (not default, §7.2). */
    public static RsFecProfile weak20x20() {
        return new RsFecProfile("weak-20x20", 20, 20, 8, 500, 64, true, 1, false);
    }

    /** Weak adaptive profile for reliable TCP/KCP streams (scales across 10:0..20:10 with loss re-engagement). */
    public static RsFecProfile weakAdaptive() {
        return new RsFecProfile("weak-adaptive", 20, 10, 20, 10, 8, 500, 64, true, 1, true, false, 4, 16);
    }

    /**
     * Weak adaptive profile for normal UDP datagrams (Item 06: no KCP ARQ underneath, so uses higher
     * step-down hysteresis and scales up to 20:20 under severe burst/high loss before stepping back down).
     */
    public static RsFecProfile weakDatagramAdaptive() {
        return new RsFecProfile("weak-udp-adaptive", 20, 20, 20, 10, 8, 500, 64, true, 1, true, true, 8, 80);
    }

    /** Game-FEC baseline: RS 2:4 / 1ms (§7.3). */
    public static RsFecProfile gameFec2x4() {
        return new RsFecProfile("game-fec-2x4", 2, 4, 1, 150, 64, false, 2, false);
    }

    /** Game-FEC low-loss comparison preset: RS 2:2 / 1ms (§7.3). */
    public static RsFecProfile gameFec2x2() {
        return new RsFecProfile("game-fec-2x2", 2, 2, 1, 150, 64, false, 1, false);
    }

    public String name() {
        return name;
    }

    public int maxK() {
        return maxK;
    }

    public int maxM() {
        return maxM;
    }

    public int targetK() {
        return targetK;
    }

    public int targetM() {
        return targetM;
    }

    public int timeoutMillis() {
        return timeoutMillis;
    }

    public int groupTtlMillis() {
        return groupTtlMillis;
    }

    public int maxDecodeGroups() {
        return maxDecodeGroups;
    }

    public boolean paddingGuard() {
        return paddingGuard;
    }

    public boolean isAdaptiveThrottling() {
        return adaptiveThrottling;
    }

    public boolean isDatagramLane() {
        return datagramLane;
    }

    public int cleanWindowsToBypass() {
        return cleanWindowsToBypass;
    }

    public int minSampleForStepDown() {
        return minSampleForStepDown;
    }

    public int initialK() {
        return initialK;
    }

    public int initialM() {
        return initialM;
    }

    public void resetTarget() {
        this.targetK = this.initialK;
        this.targetM = this.initialM;
    }

    public void setTarget(int newK, int newM) {
        this.targetK = Math.max(1, Math.min(maxK, newK));
        this.targetM = Math.max(0, Math.min(maxM, newM));
    }

    /**
     * Fine-grained small-group parity count for {@code actualK} packets in an unfilled or full group.
     * Prevents generating 10 parity packets for a single data packet (§7.2).
     */
    public int parityForActualK(int actualK) {
        if (actualK <= 0 || targetM <= 0) {
            return 0;
        }
        if (actualK == 1) {
            return Math.min(singlePacketParity, targetM);
        }
        if (actualK >= targetK) {
            return targetM;
        }
        int scaled = (actualK * targetM + targetK - 1) / targetK;
        return Math.max(1, Math.min(targetM, scaled));
    }
}
