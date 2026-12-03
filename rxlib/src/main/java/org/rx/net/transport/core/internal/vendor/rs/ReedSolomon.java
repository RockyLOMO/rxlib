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
        int missingData = 0;
        for (int i = 0; i < dataShardCount; i++) {
            if (!shardPresent[i]) {
                missingData++;
            }
        }
        if (missingData == 0) {
            return 0;
        }
        int numberPresent = 0;
        for (int i = 0; i < totalShardCount; i++) {
            if (shardPresent[i]) {
                numberPresent++;
            }
        }
        if (numberPresent < dataShardCount) {
            throw new IllegalArgumentException("Not enough shards present: " + numberPresent + " < " + dataShardCount);
        }

        Matrix subMatrix = new Matrix(dataShardCount, dataShardCount);
        byte[][] subShards = new byte[dataShardCount][];
        int subMatrixRow = 0;
        for (int matrixRow = 0; matrixRow < totalShardCount && subMatrixRow < dataShardCount; matrixRow++) {
            if (shardPresent[matrixRow]) {
                for (int c = 0; c < dataShardCount; c++) {
                    subMatrix.set(subMatrixRow, c, matrix.get(matrixRow, c));
                }
                subShards[subMatrixRow] = shards[matrixRow];
                subMatrixRow++;
            }
        }

        Matrix dataDecodeMatrix = subMatrix.invert();

        byte[][] outputs = new byte[missingData][];
        byte[][] matrixRows = new byte[missingData][];
        int outputCount = 0;
        for (int iShard = 0; iShard < dataShardCount; iShard++) {
            if (!shardPresent[iShard]) {
                outputs[outputCount] = shards[iShard];
                matrixRows[outputCount] = dataDecodeMatrix.getRow(iShard);
                outputCount++;
            }
        }
        codingLoop.codeSomeShards(
                matrixRows,
                subShards, dataShardCount,
                outputs, outputCount,
                offset, byteCount);
        return outputCount;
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
