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
 * Default GF(256) Reed-Solomon coding loop pairing two inputs per output pass and writing the
 * first pair directly without a prior {@code Arrays.fill} pass.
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
        for (int r = 0; r < outputCount; r++) {
            codeRow(matrixRows[r], inputs, inputCount, outputs[r], offset, end);
        }
    }

    private static void codeRow(byte[] row, byte[][] inputs, int count, byte[] out, int offset, int end) {
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        int i;
        if (count >= 2) {
            byte[] in0 = inputs[0];
            byte[] in1 = inputs[1];
            byte[] t0 = table[row[0] & 0xFF];
            byte[] t1 = table[row[1] & 0xFF];
            for (int j = offset; j < end; j++) {
                out[j] = (byte) (t0[in0[j] & 0xFF] ^ t1[in1[j] & 0xFF]);
            }
            i = 2;
        } else {
            byte[] in0 = inputs[0];
            byte[] t0 = table[row[0] & 0xFF];
            for (int j = offset; j < end; j++) {
                out[j] = t0[in0[j] & 0xFF];
            }
            i = 1;
        }
        for (; i + 1 < count; i += 2) {
            byte[] in0 = inputs[i];
            byte[] in1 = inputs[i + 1];
            byte[] t0 = table[row[i] & 0xFF];
            byte[] t1 = table[row[i + 1] & 0xFF];
            for (int j = offset; j < end; j++) {
                out[j] ^= (byte) (t0[in0[j] & 0xFF] ^ t1[in1[j] & 0xFF]);
            }
        }
        if (i < count) {
            byte[] in0 = inputs[i];
            byte[] t0 = table[row[i] & 0xFF];
            for (int j = offset; j < end; j++) {
                out[j] ^= t0[in0[j] & 0xFF];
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
