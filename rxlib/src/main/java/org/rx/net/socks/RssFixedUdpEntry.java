package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.collection.LongObjectHashMap;
import org.rx.net.rss.udp.RssDatagramHandler;
import org.rx.net.transport.core.path.UdpFirstProtocol;

import java.util.function.BiPredicate;
import java.util.function.Consumer;

/** All group relay sockets and their shared ingress use this channel's event loop. */
final class RssFixedUdpEntry extends ChannelInboundHandlerAdapter {
    private final LongObjectHashMap<RssDatagramHandler> routes = new LongObjectHashMap<>();
    private volatile BiPredicate<ChannelHandlerContext, DatagramPacket> udpFirstInterceptor;
    private volatile Consumer<ChannelHandlerContext> udpFirstReadCompleteListener;

    void setUdpFirstInterceptor(BiPredicate<ChannelHandlerContext, DatagramPacket> interceptor) {
        this.udpFirstInterceptor = interceptor;
    }

    void setUdpFirstReadCompleteListener(Consumer<ChannelHandlerContext> listener) {
        this.udpFirstReadCompleteListener = listener;
    }

    void register(long prefix, RssDatagramHandler wire) {
        if (routes.containsKey(prefix)) {
            throw new IllegalStateException("Duplicate fixed UDP session token prefix");
        }
        routes.put(prefix, wire);
    }

    void remove(long prefix, RssDatagramHandler wire) {
        if (routes.get(prefix) == wire) {
            routes.remove(prefix);
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof DatagramPacket)) {
            ctx.fireChannelRead(msg);
            return;
        }
        DatagramPacket packet = (DatagramPacket) msg;
        ByteBuf data = packet.content();
        BiPredicate<ChannelHandlerContext, DatagramPacket> interceptor = udpFirstInterceptor;
        if (interceptor != null && data.readableBytes() >= 6) {
            int pos = data.readerIndex();
            int first4 = data.getInt(pos);
            int ver = (data.getUnsignedByte(pos) >>> 4) & 0x0F;
            if ((first4 == UdpFirstProtocol.MAGIC || ver == UdpFirstProtocol.VERSION
                    || first4 == org.rx.net.transport.core.wire.NativeProtocol.MAGIC
                    || ver == org.rx.net.transport.core.wire.NativeProtocol.VERSION)
                    && interceptor.test(ctx, packet)) {
                return;
            }
        }
        RssDatagramHandler wire = data.readableBytes() >= 20 ? routes.get(data.getLong(data.readerIndex())) : null;
        if (wire == null) {
            packet.release();
            return;
        }
        // The full token, sequence and authentication tag are checked before any peer state changes.
        wire.receiveFixed(ctx, packet);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        Consumer<ChannelHandlerContext> listener = udpFirstReadCompleteListener;
        if (listener != null) {
            listener.accept(ctx);
        }
        super.channelReadComplete(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Consumer<ChannelHandlerContext> listener = udpFirstReadCompleteListener;
        if (listener != null) {
            listener.accept(ctx);
        }
        super.channelInactive(ctx);
    }
}
