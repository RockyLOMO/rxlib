/*
 * Derived from Backblaze/JavaReedSolomon (CodingLoopBase.java)
 * Upstream commit: d3c481dc69471e0c47ff6f67f33d53bde941675e
 * Upstream license: MIT License
 * Copyright 2015, Backblaze, Inc. All rights reserved.
 *
 * Modifications for rxlib:
 * - Relocated package to org.rx.net.transport.core.internal.vendor.rs.
 */
package org.rx.net.transport.core.internal.vendor.rs;

public abstract class CodingLoopBase implements CodingLoop {
    @Override
    public boolean checkSomeShards(
            byte[][] matrixRows,
            byte[][] inputs, int inputCount,
            byte[][] toCheck, int checkCount,
            int offset, int byteCount,
            byte[] tempBuffer) {
        final byte[][] table = Galois.MULTIPLICATION_TABLE;
        for (int iByte = offset; iByte < offset + byteCount; iByte++) {
            for (int iOutput = 0; iOutput < checkCount; iOutput++) {
                byte[] matrixRow = matrixRows[iOutput];
                int value = 0;
                for (int iInput = 0; iInput < inputCount; iInput++) {
                    value ^= table[matrixRow[iInput] & 0xFF][inputs[iInput][iByte] & 0xFF];
                }
                if (toCheck[iOutput][iByte] != (byte) value) {
                    return false;
                }
            }
        }
        return true;
    }
}
