/*
 * Derived from skywind3000/kcp (ikcp.h)
 * Upstream commit: b1a7a2101dcbb96017681a500d6b82bbe5a88766
 * Upstream license: MIT License
 * Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
 *
 * Modifications for rxlib:
 * - Java 8 output callback receiving a pooled Netty ByteBuf (callee takes ownership).
 */
package org.rx.net.transport.core.internal.vendor.kcp;

import io.netty.buffer.ByteBuf;

/**
 * Output callback invoked by {@link KcpCore} when flushing wire packets.
 * The implementation takes ownership of {@code packet} and must release it (or transfer it to Netty).
 */
public interface KcpOutput {
    void output(ByteBuf packet, KcpCore kcp);
}
