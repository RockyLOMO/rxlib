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

import java.util.Arrays;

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
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        final int end = offset + byteCount;
        final int unrollLimit = end - 3;
        {
            final byte[] inputShard = inputs[0];
            for (int iOutput = 0; iOutput < outputCount; iOutput++) {
                final byte[] outputShard = outputs[iOutput];
                final int coef = matrixRows[iOutput][0] & 0xFF;
                if (coef == 0) {
                    Arrays.fill(outputShard, offset, end, (byte) 0);
                } else if (coef == 1) {
                    System.arraycopy(inputShard, offset, outputShard, offset, byteCount);
                } else {
                    final byte[] multTableRow = table[coef];
                    int iByte = offset;
                    for (; iByte < unrollLimit; iByte += 4) {
                        outputShard[iByte] = multTableRow[inputShard[iByte] & 0xFF];
                        outputShard[iByte + 1] = multTableRow[inputShard[iByte + 1] & 0xFF];
                        outputShard[iByte + 2] = multTableRow[inputShard[iByte + 2] & 0xFF];
                        outputShard[iByte + 3] = multTableRow[inputShard[iByte + 3] & 0xFF];
                    }
                    for (; iByte < end; iByte++) {
                        outputShard[iByte] = multTableRow[inputShard[iByte] & 0xFF];
                    }
                }
            }
        }
        for (int iInput = 1; iInput < inputCount; iInput++) {
            final byte[] inputShard = inputs[iInput];
            for (int iOutput = 0; iOutput < outputCount; iOutput++) {
                final int coef = matrixRows[iOutput][iInput] & 0xFF;
                if (coef == 0) {
                    continue;
                }
                final byte[] outputShard = outputs[iOutput];
                if (coef == 1) {
                    // Canonical pure-XOR loop for HotSpot C2 SuperWord vectorization
                    for (int iByte = offset; iByte < end; iByte++) {
                        outputShard[iByte] ^= inputShard[iByte];
                    }
                } else {
                    final byte[] multTableRow = table[coef];
                    int iByte = offset;
                    for (; iByte < unrollLimit; iByte += 4) {
                        outputShard[iByte] ^= multTableRow[inputShard[iByte] & 0xFF];
                        outputShard[iByte + 1] ^= multTableRow[inputShard[iByte + 1] & 0xFF];
                        outputShard[iByte + 2] ^= multTableRow[inputShard[iByte + 2] & 0xFF];
                        outputShard[iByte + 3] ^= multTableRow[inputShard[iByte + 3] & 0xFF];
                    }
                    for (; iByte < end; iByte++) {
                        outputShard[iByte] ^= multTableRow[inputShard[iByte] & 0xFF];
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
        if (tempBuffer == null) {
            return super.checkSomeShards(matrixRows, inputs, inputCount, toCheck, checkCount, offset, byteCount, null);
        }
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        final int end = offset + byteCount;
        for (int iOutput = 0; iOutput < checkCount; iOutput++) {
            final byte[] outputShard = toCheck[iOutput];
            final byte[] matrixRow = matrixRows[iOutput];
            {
                final byte[] inputShard = inputs[0];
                final byte[] multTableRow = table[matrixRow[0] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    tempBuffer[iByte] = multTableRow[inputShard[iByte] & 0xFF];
                }
            }
            for (int iInput = 1; iInput < inputCount; iInput++) {
                final byte[] inputShard = inputs[iInput];
                final byte[] multTableRow = table[matrixRow[iInput] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    tempBuffer[iByte] ^= multTableRow[inputShard[iByte] & 0xFF];
                }
            }
            for (int iByte = offset; iByte < end; iByte++) {
                if (tempBuffer[iByte] != outputShard[iByte]) {
                    return false;
                }
            }
        }
        return true;
    }
}
