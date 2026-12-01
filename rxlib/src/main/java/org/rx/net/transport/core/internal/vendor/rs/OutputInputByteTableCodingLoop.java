/*
 * Derived from Backblaze/JavaReedSolomon (OutputInputByteTableCodingLoop.java)
 * Upstream commit: d3c481dc69471e0c47ff6f67f33d53bde941675e
 * Upstream license: MIT License
 * Copyright 2015, Backblaze, Inc. All rights reserved.
 *
 * Modifications for rxlib:
 * - Relocated package to org.rx.net.transport.core.internal.vendor.rs.
 */
package org.rx.net.transport.core.internal.vendor.rs;

public final class OutputInputByteTableCodingLoop extends CodingLoopBase {
    public static final OutputInputByteTableCodingLoop INSTANCE = new OutputInputByteTableCodingLoop();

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
        for (int iOutput = 0; iOutput < outputCount; iOutput++) {
            final byte[] outputShard = outputs[iOutput];
            final byte[] matrixRow = matrixRows[iOutput];
            {
                final byte[] inputShard = inputs[0];
                final byte[] multTableRow = table[matrixRow[0] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    outputShard[iByte] = multTableRow[inputShard[iByte] & 0xFF];
                }
            }
            for (int iInput = 1; iInput < inputCount; iInput++) {
                final byte[] inputShard = inputs[iInput];
                final byte[] multTableRow = table[matrixRow[iInput] & 0xFF];
                for (int iByte = offset; iByte < end; iByte++) {
                    outputShard[iByte] ^= multTableRow[inputShard[iByte] & 0xFF];
                }
            }
        }
    }
}
