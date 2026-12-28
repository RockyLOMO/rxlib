/*
 * Derived from Backblaze/JavaReedSolomon (InputOutputByteTableCodingLoop.java)
 * Upstream commit: d3c481dc69471e0c47ff6f67f33d53bde941675e
 * Upstream license: MIT License
 * Copyright 2015, Backblaze, Inc. All rights reserved.
 *
 * Modifications for rxlib:
 * - Relocated package to org.rx.net.transport.core.internal.vendor.rs.
 */
package org.rx.net.transport.core.internal.vendor.rs;

/**
 * Default GF(256) Reed-Solomon coding loop pairing two inputs per pass, batching 2-3 outputs
 * per input pair for L1 locality, short-circuiting 0/1 coefficients (SSE2/AVX XOR), and writing
 * the first pair directly without a prior {@code Arrays.fill} pass.
 */
public final class InputOutputByteTableCodingLoop extends CodingLoopBase {
    public static final InputOutputByteTableCodingLoop INSTANCE = new InputOutputByteTableCodingLoop();

    @Override
    public void codeSomeShards(
            byte[][] matrixRows,
            byte[][] inputs, int inputCount,
            byte[][] outputs, int outputCount,
            int offset, int byteCount) {
        if (inputCount == 0 || outputCount == 0 || byteCount == 0) {
            return;
        }
        final int end = offset + byteCount;
        int r = 0;
        for (; r + 2 < outputCount; r += 3) {
            code3Rows(matrixRows[r], matrixRows[r + 1], matrixRows[r + 2],
                    inputs, inputCount, outputs[r], outputs[r + 1], outputs[r + 2], offset, end);
        }
        if (r + 1 < outputCount) {
            code2Rows(matrixRows[r], matrixRows[r + 1],
                    inputs, inputCount, outputs[r], outputs[r + 1], offset, end);
            r += 2;
        }
        if (r < outputCount) {
            codeRow(matrixRows[r], inputs, inputCount, outputs[r], offset, end);
        }
    }

    private static void code3Rows(byte[] r0, byte[] r1, byte[] r2,
                                  byte[][] inputs, int count,
                                  byte[] o0, byte[] o1, byte[] o2, int offset, int end) {
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        int i;
        if (count >= 2) {
            byte[] in0 = inputs[0];
            byte[] in1 = inputs[1];
            byte[] t00 = table[r0[0] & 0xFF], t01 = table[r0[1] & 0xFF];
            byte[] t10 = table[r1[0] & 0xFF], t11 = table[r1[1] & 0xFF];
            byte[] t20 = table[r2[0] & 0xFF], t21 = table[r2[1] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                int v1 = in1[j] & 0xFF;
                o0[j] = (byte) (t00[v0] ^ t01[v1]);
                o1[j] = (byte) (t10[v0] ^ t11[v1]);
                o2[j] = (byte) (t20[v0] ^ t21[v1]);
            }
            i = 2;
        } else {
            byte[] in0 = inputs[0];
            byte[] t00 = table[r0[0] & 0xFF];
            byte[] t10 = table[r1[0] & 0xFF];
            byte[] t20 = table[r2[0] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                o0[j] = t00[v0];
                o1[j] = t10[v0];
                o2[j] = t20[v0];
            }
            i = 1;
        }
        for (; i + 1 < count; i += 2) {
            byte[] in0 = inputs[i];
            byte[] in1 = inputs[i + 1];
            byte[] t00 = table[r0[i] & 0xFF], t01 = table[r0[i + 1] & 0xFF];
            byte[] t10 = table[r1[i] & 0xFF], t11 = table[r1[i + 1] & 0xFF];
            byte[] t20 = table[r2[i] & 0xFF], t21 = table[r2[i + 1] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                int v1 = in1[j] & 0xFF;
                o0[j] ^= (byte) (t00[v0] ^ t01[v1]);
                o1[j] ^= (byte) (t10[v0] ^ t11[v1]);
                o2[j] ^= (byte) (t20[v0] ^ t21[v1]);
            }
        }
        if (i < count) {
            byte[] in0 = inputs[i];
            byte[] t00 = table[r0[i] & 0xFF];
            byte[] t10 = table[r1[i] & 0xFF];
            byte[] t20 = table[r2[i] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                o0[j] ^= t00[v0];
                o1[j] ^= t10[v0];
                o2[j] ^= t20[v0];
            }
        }
    }

    private static void code2Rows(byte[] r0, byte[] r1,
                                  byte[][] inputs, int count,
                                  byte[] o0, byte[] o1, int offset, int end) {
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        int i;
        if (count >= 2) {
            byte[] in0 = inputs[0];
            byte[] in1 = inputs[1];
            byte[] t00 = table[r0[0] & 0xFF], t01 = table[r0[1] & 0xFF];
            byte[] t10 = table[r1[0] & 0xFF], t11 = table[r1[1] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                int v1 = in1[j] & 0xFF;
                o0[j] = (byte) (t00[v0] ^ t01[v1]);
                o1[j] = (byte) (t10[v0] ^ t11[v1]);
            }
            i = 2;
        } else {
            byte[] in0 = inputs[0];
            byte[] t00 = table[r0[0] & 0xFF];
            byte[] t10 = table[r1[0] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                o0[j] = t00[v0];
                o1[j] = t10[v0];
            }
            i = 1;
        }
        for (; i + 1 < count; i += 2) {
            byte[] in0 = inputs[i];
            byte[] in1 = inputs[i + 1];
            byte[] t00 = table[r0[i] & 0xFF], t01 = table[r0[i + 1] & 0xFF];
            byte[] t10 = table[r1[i] & 0xFF], t11 = table[r1[i + 1] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                int v1 = in1[j] & 0xFF;
                o0[j] ^= (byte) (t00[v0] ^ t01[v1]);
                o1[j] ^= (byte) (t10[v0] ^ t11[v1]);
            }
        }
        if (i < count) {
            byte[] in0 = inputs[i];
            byte[] t00 = table[r0[i] & 0xFF];
            byte[] t10 = table[r1[i] & 0xFF];
            for (int j = offset; j < end; j++) {
                int v0 = in0[j] & 0xFF;
                o0[j] ^= t00[v0];
                o1[j] ^= t10[v0];
            }
        }
    }

    private static void codeRow(byte[] row, byte[][] inputs, int count, byte[] out, int offset, int end) {
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        int i;
        if (count >= 2) {
            byte[] in0 = inputs[0];
            byte[] in1 = inputs[1];
            int c0 = row[0] & 0xFF;
            int c1 = row[1] & 0xFF;
            if (c0 == 1 && c1 == 1) {
                for (int j = offset; j < end; j++) {
                    out[j] = (byte) (in0[j] ^ in1[j]);
                }
            } else {
                byte[] t0 = table[c0];
                byte[] t1 = table[c1];
                for (int j = offset; j < end; j++) {
                    out[j] = (byte) (t0[in0[j] & 0xFF] ^ t1[in1[j] & 0xFF]);
                }
            }
            i = 2;
        } else {
            byte[] in0 = inputs[0];
            int c0 = row[0] & 0xFF;
            if (c0 == 1) {
                System.arraycopy(in0, offset, out, offset, end - offset);
            } else {
                byte[] t0 = table[c0];
                for (int j = offset; j < end; j++) {
                    out[j] = t0[in0[j] & 0xFF];
                }
            }
            i = 1;
        }
        for (; i + 1 < count; i += 2) {
            byte[] in0 = inputs[i];
            byte[] in1 = inputs[i + 1];
            int c0 = row[i] & 0xFF;
            int c1 = row[i + 1] & 0xFF;
            if (c0 == 0 && c1 == 0) {
                continue;
            }
            if (c0 == 1 && c1 == 1) {
                for (int j = offset; j < end; j++) {
                    out[j] ^= (byte) (in0[j] ^ in1[j]);
                }
            } else if (c0 == 0) {
                byte[] t1 = table[c1];
                for (int j = offset; j < end; j++) {
                    out[j] ^= t1[in1[j] & 0xFF];
                }
            } else if (c1 == 0) {
                byte[] t0 = table[c0];
                for (int j = offset; j < end; j++) {
                    out[j] ^= t0[in0[j] & 0xFF];
                }
            } else {
                byte[] t0 = table[c0];
                byte[] t1 = table[c1];
                for (int j = offset; j < end; j++) {
                    out[j] ^= (byte) (t0[in0[j] & 0xFF] ^ t1[in1[j] & 0xFF]);
                }
            }
        }
        if (i < count) {
            int c0 = row[i] & 0xFF;
            if (c0 != 0) {
                byte[] in0 = inputs[i];
                if (c0 == 1) {
                    for (int j = offset; j < end; j++) {
                        out[j] ^= in0[j];
                    }
                } else {
                    byte[] t0 = table[c0];
                    for (int j = offset; j < end; j++) {
                        out[j] ^= t0[in0[j] & 0xFF];
                    }
                }
            }
        }
    }

    @Override
    public boolean checkSomeShards(
            byte[][] matrixRows,
            byte[][] inputs, int inputCount,
            byte[][] toCheck, int checkCount,
            int offset, int byteCount,
            byte[] tempBuffer) {
        if (checkCount == 0 || byteCount == 0) {
            return true;
        }
        if (tempBuffer == null || inputCount == 0) {
            return super.checkSomeShards(matrixRows, inputs, inputCount, toCheck, checkCount, offset, byteCount, tempBuffer);
        }
        final int end = offset + byteCount;
        for (int r = 0; r < checkCount; r++) {
            codeRow(matrixRows[r], inputs, inputCount, tempBuffer, offset, end);
            byte[] expected = toCheck[r];
            for (int j = offset; j < end; j++) {
                if (tempBuffer[j] != expected[j]) {
                    return false;
                }
            }
        }
        return true;
    }
}
