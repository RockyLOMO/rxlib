/*
 * Derived from Backblaze/JavaReedSolomon (Galois.java)
 * Upstream commit: d3c481dc69471e0c47ff6f67f33d53bde941675e
 * Upstream license: MIT License
 * Copyright 2015, Backblaze, Inc. All rights reserved.
 *
 * Modifications for rxlib:
 * - Relocated package to org.rx.net.transport.core.internal.vendor.rs.
 * - Made MULTIPLICATION_TABLE final.
 */
package org.rx.net.transport.core.internal.vendor.rs;

import java.util.ArrayList;
import java.util.List;

/**
 * 8-bit Galois Field arithmetic (GF(256)).
 */
public final class Galois {
    public static final int FIELD_SIZE = 256;
    public static final int GENERATING_POLYNOMIAL = 29;

    public static final short[] LOG_TABLE = generateLogTable(GENERATING_POLYNOMIAL);
    static final byte[] EXP_TABLE = generateExpTable(LOG_TABLE);

    public static final byte[][] MULTIPLICATION_TABLE = generateMultiplicationTable();

    private Galois() {
    }

    public static byte add(byte a, byte b) {
        return (byte) (a ^ b);
    }

    public static byte subtract(byte a, byte b) {
        return (byte) (a ^ b);
    }

    public static byte multiply(byte a, byte b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        int logA = LOG_TABLE[a & 0xFF];
        int logB = LOG_TABLE[b & 0xFF];
        return EXP_TABLE[logA + logB];
    }

    public static byte divide(byte a, byte b) {
        if (a == 0) {
            return 0;
        }
        if (b == 0) {
            throw new IllegalArgumentException("Argument 'divisor' is 0");
        }
        int logA = LOG_TABLE[a & 0xFF];
        int logB = LOG_TABLE[b & 0xFF];
        int logResult = logA - logB;
        if (logResult < 0) {
            logResult += 255;
        }
        return EXP_TABLE[logResult];
    }

    public static byte exp(byte a, int n) {
        if (n == 0) {
            return 1;
        }
        if (a == 0) {
            return 0;
        }
        int logA = LOG_TABLE[a & 0xFF];
        int logResult = logA * n;
        while (255 <= logResult) {
            logResult -= 255;
        }
        return EXP_TABLE[logResult];
    }

    public static short[] generateLogTable(int polynomial) {
        short[] result = new short[FIELD_SIZE];
        for (int i = 0; i < FIELD_SIZE; i++) {
            result[i] = -1;
        }
        int b = 1;
        for (int log = 0; log < FIELD_SIZE - 1; log++) {
            if (result[b] != -1) {
                throw new RuntimeException("BUG: duplicate logarithm (bad polynomial?)");
            }
            result[b] = (short) log;
            b = (b << 1);
            if (FIELD_SIZE <= b) {
                b = ((b - FIELD_SIZE) ^ polynomial);
            }
        }
        return result;
    }

    public static byte[] generateExpTable(short[] logTable) {
        final byte[] result = new byte[FIELD_SIZE * 2 - 2];
        for (int i = 1; i < FIELD_SIZE; i++) {
            int log = logTable[i];
            result[log] = (byte) i;
            // Repeat the second half so multiply() can index the sum of two logs without checking for wraparound.
            result[log + FIELD_SIZE - 1] = (byte) i;
        }
        return result;
    }

    public static byte[][] generateMultiplicationTable() {
        byte[][] result = new byte[256][256];
        for (int a = 0; a < FIELD_SIZE; a++) {
            for (int b = 0; b < FIELD_SIZE; b++) {
                result[a][b] = multiply((byte) a, (byte) b);
            }
        }
        return result;
    }

    public static Integer[] allPossiblePolynomials() {
        List<Integer> result = new ArrayList<>();
        for (int i = 0; i < FIELD_SIZE; i++) {
            try {
                generateLogTable(i);
                result.add(i);
            } catch (RuntimeException ignored) {
            }
        }
        return result.toArray(new Integer[0]);
    }
}
