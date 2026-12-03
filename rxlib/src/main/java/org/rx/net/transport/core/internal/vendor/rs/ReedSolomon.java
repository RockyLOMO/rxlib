/*
 * Derived from Backblaze/JavaReedSolomon (ReedSolomon.java)
 * Upstream commit: d3c481dc69471e0c47ff6f67f33d53bde941675e
 * Upstream license: MIT License
 * Copyright 2015, Backblaze, Inc.
 *
 * Modifications for rxlib:
 * - Relocated package to org.rx.net.transport.core.internal.vendor.rs.
 * - Added decodeMissingDataOnly() to recover only missing data shards (skipping unused parity recovery).
 * - Added bounded thread-safe LRU cache (max 64 entries) of immutable (k, m) ReedSolomon codecs
 *   to avoid rebuilding Vandermonde/Cauchy matrices per FEC group.
 */
package org.rx.net.transport.core.internal.vendor.rs;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Reed-Solomon Coding over GF(256). Thread-safe and immutable after construction.
 */
public final class ReedSolomon {
    private static final int MAX_CACHED_CODECS = 64;
    private static final int FAST_DIM = 32;
    private static final AtomicReferenceArray<ReedSolomon> FAST_CACHE = new AtomicReferenceArray<>(FAST_DIM * FAST_DIM);
    private static final Map<Integer, ReedSolomon> CACHE = new LinkedHashMap<Integer, ReedSolomon>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, ReedSolomon> eldest) {
            if (size() > MAX_CACHED_CODECS) {
                int key = eldest.getKey();
                int ek = key >>> 8;
                int em = key & 0xFF;
                if (ek < FAST_DIM && em < FAST_DIM) {
                    FAST_CACHE.lazySet((ek << 5) | em, null);
                }
                return true;
            }
            return false;
        }
    };

    private final int dataShardCount;
    private final int parityShardCount;
    private final int totalShardCount;
    private final Matrix matrix;
    private final CodingLoop codingLoop;
    private final byte[][] parityRows;

    public static ReedSolomon create(int dataShardCount, int parityShardCount) {
        return new ReedSolomon(dataShardCount, parityShardCount, InputOutputByteTableCodingLoop.INSTANCE);
    }

    /**
     * Returns a cached immutable {@link ReedSolomon} instance for {@code (dataShardCount, parityShardCount)}.
     * P03: Hot path ({@code k < 32, m < 32}) is lock-free and allocation-free while keeping the total cache strictly
     * bounded at {@value #MAX_CACHED_CODECS} entries.
     */
    public static ReedSolomon cached(int dataShardCount, int parityShardCount) {
        if (dataShardCount <= 0 || parityShardCount <= 0 || dataShardCount + parityShardCount > 256) {
            throw new IllegalArgumentException("Invalid RS shards: k=" + dataShardCount + ", m=" + parityShardCount);
        }
        if (dataShardCount < FAST_DIM && parityShardCount < FAST_DIM) {
            ReedSolomon fast = FAST_CACHE.get((dataShardCount << 5) | parityShardCount);
            if (fast != null) {
                return fast;
            }
        }
        int key = (dataShardCount << 8) | parityShardCount;
        synchronized (CACHE) {
            ReedSolomon rs = CACHE.get(key);
            if (rs == null) {
                rs = create(dataShardCount, parityShardCount);
                CACHE.put(key, rs);
            }
            if (dataShardCount < FAST_DIM && parityShardCount < FAST_DIM) {
                FAST_CACHE.set((dataShardCount << 5) | parityShardCount, rs);
            }
            return rs;
        }
    }

    public static int cacheSize() {
        synchronized (CACHE) {
            return CACHE.size();
        }
    }

    public ReedSolomon(int dataShardCount, int parityShardCount, CodingLoop codingLoop) {
        if (dataShardCount <= 0 || parityShardCount <= 0) {
            throw new IllegalArgumentException("dataShardCount and parityShardCount must be > 0");
        }
        if (256 < dataShardCount + parityShardCount) {
            throw new IllegalArgumentException("too many shards - max is 256");
        }
        this.dataShardCount = dataShardCount;
        this.parityShardCount = parityShardCount;
        this.codingLoop = codingLoop == null ? InputOutputByteTableCodingLoop.INSTANCE : codingLoop;
        this.totalShardCount = dataShardCount + parityShardCount;
        this.matrix = buildMatrix(dataShardCount, this.totalShardCount);
        this.parityRows = new byte[parityShardCount][];
        for (int i = 0; i < parityShardCount; i++) {
            this.parityRows[i] = this.matrix.getRow(dataShardCount + i);
        }
    }

    public int getDataShardCount() {
        return dataShardCount;
    }

    public int getParityShardCount() {
        return parityShardCount;
    }

    public int getTotalShardCount() {
        return totalShardCount;
    }

    public void encodeParity(byte[][] shards, int offset, int byteCount) {
        checkBuffersAndSizes(shards, offset, byteCount);
        byte[][] outputs = new byte[parityShardCount][];
        System.arraycopy(shards, dataShardCount, outputs, 0, parityShardCount);
        codingLoop.codeSomeShards(
                parityRows,
                shards, dataShardCount,
                outputs, parityShardCount,
                offset, byteCount);
    }

    public void encodeParity(byte[][] dataShards, byte[][] parityOutputs, int offset, int byteCount) {
        if (dataShards.length < dataShardCount || parityOutputs.length < parityShardCount) {
            throw new IllegalArgumentException("Insufficient shard arrays");
        }
        codingLoop.codeSomeShards(
                parityRows,
                dataShards, dataShardCount,
                parityOutputs, parityShardCount,
                offset, byteCount);
    }

    public boolean isParityCorrect(byte[][] shards, int firstByte, int byteCount) {
        checkBuffersAndSizes(shards, firstByte, byteCount);
        byte[][] toCheck = new byte[parityShardCount][];
        System.arraycopy(shards, dataShardCount, toCheck, 0, parityShardCount);
        return codingLoop.checkSomeShards(
                parityRows,
                shards, dataShardCount,
                toCheck, parityShardCount,
                firstByte, byteCount,
                null);
    }

    /**
     * Reconstructs ONLY missing data shards (indices {@code 0..dataShardCount-1}),
     * skipping parity reconstruction for low-latency network FEC decoding.
     *
     * @return number of missing data shards recovered ({@code 0} if all data shards were already present).
     */
    public int decodeMissingDataOnly(byte[][] shards, boolean[] shardPresent, int offset, int byteCount) {
        if (shards.length < totalShardCount || shardPresent.length < totalShardCount) {
            throw new IllegalArgumentException("wrong number of shards");
        }
        int k = dataShardCount;
        int missingData = 0;
        for (int i = 0; i < k; i++) {
            if (!shardPresent[i]) {
                missingData++;
            }
        }
        if (missingData == 0) {
            return 0;
        }
        int knownCount = k - missingData;
        int[] missingIdx = new int[missingData];
        int[] knownIdx = new int[knownCount];
        byte[][] subShards = new byte[k][];
        byte[][] outputs = new byte[missingData][];
        int mi = 0;
        int ki = 0;
        for (int i = 0; i < k; i++) {
            if (shardPresent[i]) {
                knownIdx[ki] = i;
                subShards[ki] = shards[i];
                ki++;
            } else {
                missingIdx[mi] = i;
                outputs[mi] = shards[i];
                mi++;
            }
        }
        int[] chosenParity = new int[missingData];
        int pi = 0;
        for (int p = 0; p < parityShardCount && pi < missingData; p++) {
            if (shardPresent[k + p]) {
                chosenParity[pi] = p;
                subShards[knownCount + pi] = shards[k + p];
                pi++;
            }
        }
        if (pi < missingData) {
            throw new IllegalArgumentException("Not enough shards present: " + (knownCount + pi) + " < " + k);
        }

        // R4.11: Exact r x r Schur-complement systematic decode (zero k x k Matrix inversion!).
        // Since parity[p_a] = sum_{known} P_a[j]*d_j XOR sum_{missing} S[a,b]*d_{m_b},
        // d_{m_b} = sum_a S_inv[b,a]*parity[p_a] XOR sum_{known} (sum_a S_inv[b,a]*P_a[j])*d_j.
        byte[][] matrixRows = new byte[missingData][k];
        if (missingData == 1) {
            byte[] pRow = parityRows[chosenParity[0]];
            byte inv00 = Galois.divide((byte) 1, pRow[missingIdx[0]]);
            byte[] row = matrixRows[0];
            if (inv00 == 1) {
                for (int c = 0; c < knownCount; c++) {
                    row[c] = pRow[knownIdx[c]];
                }
            } else {
                byte[] invMult = Galois.MULTIPLICATION_TABLE[inv00 & 0xFF];
                for (int c = 0; c < knownCount; c++) {
                    row[c] = invMult[pRow[knownIdx[c]] & 0xFF];
                }
            }
            row[knownCount] = inv00;
        } else if (missingData == 2) {
            byte[] p0 = parityRows[chosenParity[0]];
            byte[] p1 = parityRows[chosenParity[1]];
            byte a00 = p0[missingIdx[0]];
            byte a01 = p0[missingIdx[1]];
            byte a10 = p1[missingIdx[0]];
            byte a11 = p1[missingIdx[1]];
            byte det = (byte) (Galois.multiply(a00, a11) ^ Galois.multiply(a01, a10));
            byte invDet = Galois.divide((byte) 1, det);
            byte i00 = Galois.multiply(a11, invDet);
            byte i01 = Galois.multiply(a01, invDet);
            byte i10 = Galois.multiply(a10, invDet);
            byte i11 = Galois.multiply(a00, invDet);
            byte[] m00 = Galois.MULTIPLICATION_TABLE[i00 & 0xFF];
            byte[] m01 = Galois.MULTIPLICATION_TABLE[i01 & 0xFF];
            byte[] m10 = Galois.MULTIPLICATION_TABLE[i10 & 0xFF];
            byte[] m11 = Galois.MULTIPLICATION_TABLE[i11 & 0xFF];
            byte[] r0 = matrixRows[0];
            byte[] r1 = matrixRows[1];
            for (int c = 0; c < knownCount; c++) {
                int col = knownIdx[c];
                int v0 = p0[col] & 0xFF;
                int v1 = p1[col] & 0xFF;
                r0[c] = (byte) (m00[v0] ^ m01[v1]);
                r1[c] = (byte) (m10[v0] ^ m11[v1]);
            }
            r0[knownCount] = i00;
            r0[knownCount + 1] = i01;
            r1[knownCount] = i10;
            r1[knownCount + 1] = i11;
        } else {
            Matrix sub = new Matrix(missingData, missingData);
            for (int a = 0; a < missingData; a++) {
                byte[] pa = parityRows[chosenParity[a]];
                for (int b = 0; b < missingData; b++) {
                    sub.set(a, b, pa[missingIdx[b]]);
                }
            }
            Matrix subInv = sub.invert();
            for (int b = 0; b < missingData; b++) {
                byte[] outRow = matrixRows[b];
                for (int a = 0; a < missingData; a++) {
                    byte coef = subInv.get(b, a);
                    outRow[knownCount + a] = coef;
                    if (coef != 0) {
                        byte[] pa = parityRows[chosenParity[a]];
                        byte[] mult = Galois.MULTIPLICATION_TABLE[coef & 0xFF];
                        for (int c = 0; c < knownCount; c++) {
                            outRow[c] ^= mult[pa[knownIdx[c]] & 0xFF];
                        }
                    }
                }
            }
        }

        codingLoop.codeSomeShards(
                matrixRows,
                subShards, k,
                outputs, missingData,
                offset, byteCount);
        return missingData;
    }

    public void decodeMissing(byte[][] shards, boolean[] shardPresent, int offset, int byteCount) {
        checkBuffersAndSizes(shards, offset, byteCount);
        int numberPresent = 0;
        for (int i = 0; i < totalShardCount; i++) {
            if (shardPresent[i]) {
                numberPresent++;
            }
        }
        if (numberPresent == totalShardCount) {
            return;
        }
        if (numberPresent < dataShardCount) {
            throw new IllegalArgumentException("Not enough shards present");
        }

        decodeMissingDataOnly(shards, shardPresent, offset, byteCount);

        byte[][] outputs = new byte[parityShardCount][];
        byte[][] matrixRows = new byte[parityShardCount][];
        int outputCount = 0;
        for (int iShard = dataShardCount; iShard < totalShardCount; iShard++) {
            if (!shardPresent[iShard]) {
                outputs[outputCount] = shards[iShard];
                matrixRows[outputCount] = parityRows[iShard - dataShardCount];
                outputCount++;
            }
        }
        if (outputCount > 0) {
            codingLoop.codeSomeShards(
                    matrixRows,
                    shards, dataShardCount,
                    outputs, outputCount,
                    offset, byteCount);
        }
    }

    private void checkBuffersAndSizes(byte[][] shards, int offset, int byteCount) {
        if (shards.length != totalShardCount) {
            throw new IllegalArgumentException("wrong number of shards: " + shards.length);
        }
        int shardLength = shards[0].length;
        for (int i = 1; i < shards.length; i++) {
            if (shards[i].length != shardLength) {
                throw new IllegalArgumentException("Shards are different sizes");
            }
        }
        if (offset < 0 || byteCount < 0 || shardLength < offset + byteCount) {
            throw new IllegalArgumentException("Invalid offset/byteCount: " + offset + "/" + byteCount);
        }
    }

    private static Matrix buildMatrix(int dataShards, int totalShards) {
        Matrix vandermonde = vandermonde(totalShards, dataShards);
        Matrix top = vandermonde.submatrix(0, 0, dataShards, dataShards);
        return vandermonde.times(top.invert());
    }

    private static Matrix vandermonde(int rows, int cols) {
        Matrix result = new Matrix(rows, cols);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                result.set(r, c, Galois.exp((byte) r, c));
            }
        }
        return result;
    }
}
