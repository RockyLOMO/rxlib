/*
 * Derived from skywind3000/kcp (ikcp.h / ikcp.c)
 * Upstream commit: b1a7a2101dcbb96017681a500d6b82bbe5a88766
 * Upstream license: MIT License
 * Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
 *
 * Modifications for rxlib:
 * - Direct Java 8 port using Netty ByteBuf payloads and Recycler pooling.
 * - Intrusive doubly-linked list links directly on KcpSegment (matching IQUEUEHEAD)
 *   to eliminate wrapper node and iterator allocations on the hot path.
 */
package org.rx.net.transport.core.internal.vendor.kcp;

import io.netty.buffer.ByteBuf;
import io.netty.util.Recycler;

/**
 * Pooled KCP segment with intrusive doubly-linked list pointers.
 */
public final class KcpSegment {
    private static final Recycler<KcpSegment> RECYCLER = new Recycler<KcpSegment>() {
        @Override
        protected KcpSegment newObject(Handle<KcpSegment> handle) {
            return new KcpSegment(handle);
        }
    };

    private final Recycler.Handle<KcpSegment> recyclerHandle;

    // Intrusive doubly-linked list pointers (matches ikcp.h IQUEUEHEAD).
    KcpSegment prev;
    KcpSegment next;

    int conv;
    int cmd;
    int frg;
    int wnd;
    int ts;
    int sn;
    int una;
    int resendts;
    int rto;
    int fastack;
    int xmit;
    int dataLen;
    ByteBuf data;

    private KcpSegment(Recycler.Handle<KcpSegment> recyclerHandle) {
        this.recyclerHandle = recyclerHandle;
    }

    /**
     * Creates a non-pooled sentinel head node for an intrusive circular doubly-linked list.
     */
    static KcpSegment newSentinel() {
        KcpSegment head = new KcpSegment(null);
        head.prev = head;
        head.next = head;
        return head;
    }

    static KcpSegment newSegment(ByteBuf data) {
        KcpSegment seg = RECYCLER.get();
        seg.prev = seg;
        seg.next = seg;
        seg.conv = 0;
        seg.cmd = 0;
        seg.frg = 0;
        seg.wnd = 0;
        seg.ts = 0;
        seg.sn = 0;
        seg.una = 0;
        seg.resendts = 0;
        seg.rto = 0;
        seg.fastack = 0;
        seg.xmit = 0;
        seg.data = data;
        seg.dataLen = data == null ? 0 : data.readableBytes();
        return seg;
    }

    int dataLength() {
        return dataLen;
    }

    void unlink() {
        KcpSegment p = prev;
        KcpSegment n = next;
        if (p != null && n != null) {
            n.prev = p;
            p.next = n;
        }
        prev = null;
        next = null;
    }

    static void addAfter(KcpSegment node, KcpSegment after) {
        KcpSegment n = after.next;
        node.prev = after;
        node.next = n;
        n.prev = node;
        after.next = node;
    }

    static void addTail(KcpSegment node, KcpSegment head) {
        KcpSegment tail = head.prev;
        node.prev = tail;
        node.next = head;
        tail.next = node;
        head.prev = node;
    }

    static boolean isEmpty(KcpSegment head) {
        return head.next == head;
    }

    void recycle() {
        ByteBuf buf = data;
        data = null;
        dataLen = 0;
        if (buf != null) {
            buf.release();
        }
        prev = null;
        next = null;
        if (recyclerHandle != null) {
            recyclerHandle.recycle(this);
        }
    }
}
