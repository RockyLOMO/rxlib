package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.rx.net.Sockets;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RssNativeUploadTest {
    enum End {
        NEXT_TURN, UNWRITABLE, HALF_CLOSE, CLOSE;

        int messages() {
            return this == UNWRITABLE ? 9 : 8;
        }

        boolean expectsEof() {
            return this == HALF_CLOSE || this == CLOSE;
        }
    }

    static final class FlushProbe extends ChannelOutboundHandlerAdapter {
        volatile int flushes;
        volatile long drains;

        @Override
        public void flush(ChannelHandlerContext ctx) {
            flushes++;
            MultiplexTransportSession session = ctx.channel() instanceof MultiplexStreamChannel
                    ? ((MultiplexStreamChannel) ctx.channel()).session() : null;
            long before = session == null ? 0 : session.drainCallCount();
            ctx.flush();
            if (session != null) {
                drains += session.drainCallCount() - before;
            }
        }
    }

    static final class Download extends SimpleChannelInboundHandler<ByteBuf> {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        final CompletableFuture<byte[]> received = new CompletableFuture<>();
        final End end;

        Download(End end) {
            this.end = end;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
            buf.readBytes(data, buf.readableBytes());
            if (!end.expectsEof() && data.size() >= end.messages() * Integer.BYTES) {
                received.complete(data.toByteArray());
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof ChannelInputShutdownEvent) {
                received.complete(data.toByteArray());
            }
            super.userEventTriggered(ctx, evt);
        }
    }

    static Stream<Arguments> bursts() {
        return Stream.of(false, true).flatMap(download ->
                Arrays.stream(End.values()).map(end -> Arguments.of(download, end)));
    }

    @ParameterizedTest(name = "download={0}, {1}")
    @MethodSource("bursts")
    @Timeout(15)
    void targetFlushesOncePerBurstAndPreservesTail(boolean download, End end) throws Exception {
        try (ServerSocket target = new ServerSocket();
             SocksProxyServer server = new SocksProxyServer(NativeDatagramFixture.serverConfig(), NativeDatagramFixture.auth());
             NativeDatagramFixture fixture = new NativeDatagramFixture(server)) {
            target.bind(Sockets.newLoopbackEndpoint(0));
            target.setSoTimeout(3000);
            AtomicReference<SocksContext> route = new AtomicReference<>();
            server.onTcpRoute.replace((s, e) -> route.set(e), SocksProxyServer.DIRECT_ROUTER);
            byte[] meta = RssNativeHub.encodeTargetMetadata((InetSocketAddress) target.getLocalSocketAddress());
            Download receiver = new Download(end);
            fixture.pool.openStream(fixture.echo.eventLoop(), fixture.config, new SocksConfig(0),
                    null, null, meta, null, false, ch -> ch.pipeline().addLast(receiver)).get(5, TimeUnit.SECONDS);
            try (Socket peer = target.accept()) {
                peer.setSoTimeout(3000);
                SocksContext sc = route.get();
                Channel tcp = sc.outbound.channel();
                assertSame(sc.inbound.eventLoop(), tcp.eventLoop());
                Channel source = download ? tcp : sc.inbound;
                Channel sink = download ? sc.inbound : tcp;
                FlushProbe probe = new FlushProbe();
                tcp.eventLoop().submit(() -> burst(source, sink, download, end, probe)).get(3, TimeUnit.SECONDS);
                DataInputStream data = new DataInputStream(download
                        ? new ByteArrayInputStream(receiver.received.get(3, TimeUnit.SECONDS)) : peer.getInputStream());
                for (int i = 0; i < end.messages(); i++) {
                    assertEquals(i, data.readInt());
                }
                if (download || end.expectsEof()) {
                    assertEquals(-1, data.read());
                }
                if (end == End.NEXT_TURN) {
                    tcp.eventLoop().submit(() -> {
                        assertEquals(1, probe.flushes);
                        if (download) {
                            assertEquals(1, probe.drains);
                        }
                    }).get(3, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static void burst(Channel source, Channel sink, boolean download, End end, FlushProbe probe) {
        sink.pipeline().addFirst(probe);
        // One target TCP read batch versus eight individual virtual stream deliveries.
        for (int i = 0; i < 8; i++) {
            source.pipeline().fireChannelRead(Unpooled.buffer(4).writeInt(i));
            if (!download) {
                source.pipeline().fireChannelReadComplete();
            }
        }
        assertEquals(0, probe.flushes, "flushed within burst, synchronous drains=" + probe.drains);
        if (end == End.UNWRITABLE) {
            sink.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
            source.pipeline().fireChannelRead(Unpooled.buffer(4).writeInt(8));
            assertEquals(1, probe.flushes, "high watermark must force pending writes out");
        }
        if (download || end == End.UNWRITABLE) {
            source.pipeline().fireChannelReadComplete();
        }
        if (end == End.HALF_CLOSE) {
            source.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        } else if (end == End.CLOSE) {
            sink.close();
        }
    }
}
