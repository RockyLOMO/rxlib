package org.rx.net.socks;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.rx.net.Sockets;

import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RssNativeUploadTest {
    enum End { NEXT_TURN, UNWRITABLE, HALF_CLOSE, CLOSE }

    static final class FlushProbe extends ChannelOutboundHandlerAdapter {
        volatile int flushes;

        @Override
        public void flush(ChannelHandlerContext ctx) {
            flushes++;
            ctx.flush();
        }
    }

    @ParameterizedTest
    @EnumSource(End.class)
    @Timeout(15)
    void targetFlushesOncePerBurstAndPreservesTail(End end) throws Exception {
        try (ServerSocket target = new ServerSocket();
             SocksProxyServer server = new SocksProxyServer(NativeDatagramFixture.serverConfig(), NativeDatagramFixture.auth());
             NativeDatagramFixture fixture = new NativeDatagramFixture(server)) {
            target.bind(Sockets.newLoopbackEndpoint(0));
            target.setSoTimeout(3000);
            AtomicReference<SocksContext> route = new AtomicReference<>();
            server.onTcpRoute.replace((s, e) -> route.set(e), SocksProxyServer.DIRECT_ROUTER);
            byte[] meta = RssNativeHub.encodeTargetMetadata((InetSocketAddress) target.getLocalSocketAddress());
            fixture.pool.openStream(fixture.echo.eventLoop(), fixture.config, new SocksConfig(0),
                    null, null, meta, null, false, null).get(5, TimeUnit.SECONDS);
            try (Socket peer = target.accept()) {
                peer.setSoTimeout(3000);
                SocksContext sc = route.get();
                Channel tcp = sc.outbound.channel();
                assertSame(sc.inbound.eventLoop(), tcp.eventLoop());
                FlushProbe probe = new FlushProbe();
                tcp.eventLoop().submit(() -> {
                    tcp.pipeline().addFirst(probe);
                    // Reproduce consecutive virtual stream deliveries without relying on UDP packet timing.
                    for (int i = 0; i < 8; i++) {
                        sc.inbound.pipeline().fireChannelRead(Unpooled.buffer(4).writeInt(i)).fireChannelReadComplete();
                    }
                    assertEquals(0, probe.flushes, "upload flushed within burst");
                    if (end == End.UNWRITABLE) {
                        tcp.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
                        sc.inbound.pipeline().fireChannelRead(Unpooled.buffer(4).writeInt(8)).fireChannelReadComplete();
                        assertEquals(1, probe.flushes, "high watermark must force pending writes out");
                    } else if (end == End.HALF_CLOSE) {
                        sc.inbound.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
                    } else if (end == End.CLOSE) {
                        tcp.close();
                    }
                }).get(3, TimeUnit.SECONDS);
                DataInputStream data = new DataInputStream(peer.getInputStream());
                for (int i = 0; i < (end == End.UNWRITABLE ? 9 : 8); i++) {
                    assertEquals(i, data.readInt());
                }
                if (end == End.HALF_CLOSE || end == End.CLOSE) {
                    assertEquals(-1, data.read());
                }
                if (end == End.NEXT_TURN) {
                    assertEquals(1, probe.flushes);
                }
            }
        }
    }
}
