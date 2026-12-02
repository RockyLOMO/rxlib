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
        {
            final byte[] inputShard = inputs[0];
            for (int iOutput = 0; iOutput < outputCount; iOutput++) {
                final byte[] outputShard = outputs[iOutput];
                final byte[] multTableRow = table[matrixRows[iOutput][0] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    outputShard[iByte] = multTableRow[inputShard[iByte] & 0xFF];
                }
            }
        }
        for (int iInput = 1; iInput < inputCount; iInput++) {
            final byte[] inputShard = inputs[iInput];
            for (int iOutput = 0; iOutput < outputCount; iOutput++) {
                final byte[] outputShard = outputs[iOutput];
                final byte[] multTableRow = table[matrixRows[iOutput][iInput] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    outputShard[iByte] ^= multTableRow[inputShard[iByte] & 0xFF];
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
