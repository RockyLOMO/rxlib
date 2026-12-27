package org.rx.net;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.ScheduledFuture;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class TcpBackpressureHandlerTest {

    @Test
    public void testInstall() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();

        // Ensure WriteBufferWaterMark is set (EmbeddedChannel default might be null or default)
        // EmbeddedChannel uses DefaultChannelConfig which has a default watermark.
        // Let's verify.
        if (outbound.config().getOption(ChannelOption.WRITE_BUFFER_WATER_MARK) == null) {
            outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);
        }

        TcpBackpressureHandler.install(inbound, outbound);

        assertNotNull(outbound.pipeline().get(TcpBackpressureHandler.class));
    }

    @SneakyThrows
    @Test
    public void testInstallPairControlsBothDirections() {
        EmbeddedChannel left = new EmbeddedChannel();
        EmbeddedChannel right = new EmbeddedChannel();
        left.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);
        right.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        try {
            TcpBackpressureHandler.installPair(left, right);

            TcpBackpressureHandler leftHandler = left.pipeline().get(TcpBackpressureHandler.class);
            TcpBackpressureHandler rightHandler = right.pipeline().get(TcpBackpressureHandler.class);
            assertNotNull(leftHandler);
            assertNotNull(rightHandler);

            right.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            right.pipeline().fireChannelWritabilityChanged();
            assertTrue(rightHandler.isPaused());
            assertFalse(left.config().isAutoRead());

            Thread.sleep(TcpBackpressureHandler.COOLDOWN_MILLIS + 20);
            right.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
            right.pipeline().fireChannelWritabilityChanged();
            assertFalse(rightHandler.isPaused());
            assertTrue(left.config().isAutoRead());

            left.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            left.pipeline().fireChannelWritabilityChanged();
            assertTrue(leftHandler.isPaused());
            assertFalse(right.config().isAutoRead());
        } finally {
            right.finishAndReleaseAll();
            left.finishAndReleaseAll();
        }
    }

    @SneakyThrows
    @Test
    public void testFlow() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        // Ensure watermark is present so install works
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        TcpBackpressureHandler.install(inbound, outbound);
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);
        assertNotNull(handler);

        // Default state
        assertTrue(outbound.isWritable());
        assertFalse(handler.isPaused());
        assertTrue(inbound.config().isAutoRead());

        // 1. Trigger Unwritable on Outbound
        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertTrue(handler.isPaused());
        assertFalse(inbound.config().isAutoRead());

        // 2. Wait for cooldown
        Thread.sleep(TcpBackpressureHandler.COOLDOWN_MILLIS + 20);

        // 3. Trigger Writable on Outbound
        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertFalse(handler.isPaused());
        assertTrue(inbound.config().isAutoRead());
    }

    @Test
    public void testWritabilityChangedPropagatesWhenTimerExists() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        TcpBackpressureHandler.install(inbound, outbound);
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);
        AtomicInteger propagated = new AtomicInteger();
        outbound.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
                propagated.incrementAndGet();
                super.channelWritabilityChanged(ctx);
            }
        });

        ScheduledFuture<?> future = outbound.eventLoop().schedule(() -> {
        }, 1, java.util.concurrent.TimeUnit.DAYS);
        handler.timer.set(future);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertEquals(1, propagated.get());
        handler.stopTimer();
        outbound.finishAndReleaseAll();
        inbound.finishAndReleaseAll();
    }

    @Test
    public void testWritabilityChangedPropagatesWhenCooldownSchedules() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        TcpBackpressureHandler.install(inbound, outbound);
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);
        AtomicInteger propagated = new AtomicInteger();
        outbound.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
                propagated.incrementAndGet();
                super.channelWritabilityChanged(ctx);
            }
        });

        handler.lastEventTs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertEquals(1, propagated.get());
        assertNotNull(handler.timer.get());
        handler.stopTimer();
        outbound.finishAndReleaseAll();
        inbound.finishAndReleaseAll();
    }

    @Test
    public void testChannelActiveRestoresInboundAutoRead() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);
        inbound.config().setAutoRead(false);
        outbound.config().setAutoRead(false);

        TcpBackpressureHandler.install(inbound, outbound);
        outbound.pipeline().fireChannelActive();

        assertTrue(inbound.config().isAutoRead());
        assertFalse(outbound.config().isAutoRead());
        outbound.finishAndReleaseAll();
        inbound.finishAndReleaseAll();
    }

    @SneakyThrows
    @Test
    public void testCustomCallbacks() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean ended = new AtomicBoolean();

        TcpBackpressureHandler.install(inbound, outbound,
                (in, out) -> started.set(true),
                (in, out, e) -> ended.set(true));

        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);

        // Trigger Unwritable
        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertTrue(handler.isPaused());
        assertTrue(started.get());

        // Reset
        Thread.sleep(TcpBackpressureHandler.COOLDOWN_MILLIS + 20);

        // Trigger Writable
        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
        outbound.pipeline().fireChannelWritabilityChanged();

        assertFalse(handler.isPaused());
        assertTrue(ended.get());
    }

    @Test
    public void testExceptionCaught() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        TcpBackpressureHandler.install(inbound, outbound,
                (in, out) -> {
                },
                (in, out, e) -> errorRef.set(e));
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);

        // Manually pause
        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        outbound.pipeline().fireChannelWritabilityChanged();
        assertTrue(handler.isPaused());

        // Exception
        RuntimeException ex = new RuntimeException("test");
        outbound.pipeline().fireExceptionCaught(ex);

        // Should recover
        assertFalse(handler.isPaused());
        assertSame(ex, errorRef.get());
    }

    @Test
    public void testChannelInactiveEndsPausedBackpressure() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        AtomicInteger ended = new AtomicInteger();
        TcpBackpressureHandler.install(inbound, outbound,
                (in, out) -> Sockets.disableAutoRead(in),
                (in, out, e) -> {
                    ended.incrementAndGet();
                    Sockets.enableAutoRead(in);
                });
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);

        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        outbound.pipeline().fireChannelWritabilityChanged();
        assertTrue(handler.isPaused());
        assertFalse(inbound.config().isAutoRead());

        outbound.pipeline().fireChannelInactive();

        assertFalse(handler.isPaused());
        assertEquals(1, ended.get());
        assertTrue(inbound.config().isAutoRead());
        outbound.finishAndReleaseAll();
        inbound.finishAndReleaseAll();
    }

    @Test
    public void testChannelInactiveEndsPausedBackpressureWhenInboundClosed() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        AtomicInteger ended = new AtomicInteger();
        AtomicReference<Channel> callbackInbound = new AtomicReference<>();
        TcpBackpressureHandler.install(inbound, outbound,
                (in, out) -> {
                },
                (in, out, e) -> {
                    callbackInbound.set(in);
                    ended.incrementAndGet();
                });
        TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);

        outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        outbound.pipeline().fireChannelWritabilityChanged();
        assertTrue(handler.isPaused());

        inbound.close().syncUninterruptibly();
        outbound.pipeline().fireChannelInactive();

        assertFalse(handler.isPaused());
        assertEquals(1, ended.get());
        assertSame(inbound, callbackInbound.get());
        outbound.finishAndReleaseAll();
        inbound.finishAndReleaseAll();
    }

    @Test
    public void repeatedHighWatermarkPausesImmediatelyAndPreservesOtherReasons() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger ends = new AtomicInteger();
        try {
            TcpBackpressureHandler.install(inbound, outbound, (in, out) -> {
                starts.incrementAndGet();
                Sockets.pauseRead(in, Sockets.READ_PAUSE_BACKPRESSURE);
            }, (in, out, cause) -> {
                ends.incrementAndGet();
                Sockets.resumeRead(in, Sockets.READ_PAUSE_BACKPRESSURE);
            });
            for (int round = 1; round <= 2; round++) {
                outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
                outbound.runPendingTasks();
                assertFalse(inbound.config().isAutoRead(), "must pause immediately on high watermark " + round);
                outbound.pipeline().fireChannelWritabilityChanged();
                assertEquals(round, starts.get());

                if (round == 2) {
                    Sockets.pauseRead(inbound, Sockets.READ_PAUSE_BANDWIDTH);
                }
                outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
                outbound.runPendingTasks();
                outbound.pipeline().fireChannelWritabilityChanged();
                assertEquals(round, ends.get());
                assertEquals(round == 1, inbound.config().isAutoRead());
            }
            assertEquals(Sockets.READ_PAUSE_BANDWIDTH, Sockets.readPauseMask(inbound));
            Sockets.resumeRead(inbound, Sockets.READ_PAUSE_BANDWIDTH);
            assertTrue(inbound.config().isAutoRead());
        } finally {
            outbound.finishAndReleaseAll();
            inbound.finishAndReleaseAll();
        }
    }

    @Test
    public void factor4_recoveryResumesImmediatelyWithoutCooldownStall() {
        EmbeddedChannel inbound = new EmbeddedChannel();
        EmbeddedChannel outbound = new EmbeddedChannel();
        outbound.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark.DEFAULT);

        try {
            TcpBackpressureHandler.install(inbound, outbound);
            TcpBackpressureHandler handler = outbound.pipeline().get(TcpBackpressureHandler.class);

            outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            outbound.pipeline().fireChannelWritabilityChanged();
            assertTrue(handler.isPaused());
            assertFalse(inbound.config().isAutoRead());

            // Immediately become writable within COOLDOWN_MILLIS (no sleep) -> must resume immediately
            outbound.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
            outbound.pipeline().fireChannelWritabilityChanged();
            assertFalse(handler.isPaused());
            assertTrue(inbound.config().isAutoRead());
            assertNull(handler.timer.get());
        } finally {
            outbound.finishAndReleaseAll();
            inbound.finishAndReleaseAll();
        }
    }
}
