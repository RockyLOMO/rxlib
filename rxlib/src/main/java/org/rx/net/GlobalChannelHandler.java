package org.rx.net;

import io.netty.channel.*;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.unix.Errors;
import io.netty.util.AttributeKey;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.rx.net.transport.TcpClientConfig;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.UnresolvedAddressException;

@Slf4j
@ChannelHandler.Sharable
public class GlobalChannelHandler extends ChannelDuplexHandler {
    public static final GlobalChannelHandler DEFAULT = new GlobalChannelHandler();

    static final AttributeKey<InetSocketAddress> ATTR_BIND_ADDR = AttributeKey.valueOf("ATTR_BIND_ADDR");

    @Override
    public void bind(ChannelHandlerContext ctx, SocketAddress localAddress, ChannelPromise promise) throws Exception {
        super.bind(ctx, localAddress, promise);
        if (localAddress instanceof InetSocketAddress) {
            ctx.channel().attr(ATTR_BIND_ADDR).set((InetSocketAddress) localAddress);
        }
        if (promise != ctx.voidPromise()) {
            promise.addListener((ChannelFutureListener) f -> {
                Channel ch = f.channel();
                String pn = Sockets.protocolName(ch);
                InetSocketAddress bindAddr = ch.attr(ATTR_BIND_ADDR).get();
                ch.attr(ATTR_BIND_ADDR).set(null);
                if (!f.isSuccess()) {
                    log.error("Channel[{}] {} listen on {} fail", ch.id(), pn, bindAddr, f.cause());
                    return;
                }
                SocketAddress actualLocalAddress = ch.localAddress();
                log.info("Channel[{}] {} listened on {}", ch.id(), pn, actualLocalAddress);
            });
        }
    }

    @Override
    public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) throws Exception {
        super.connect(ctx, remoteAddress, localAddress, promise);
        if (promise != ctx.voidPromise()) {
            promise.addListener((ChannelFutureListener) f -> {
                Channel ch = f.channel();
                String pn = Sockets.protocolName(ch);
                if (!f.isSuccess()) {
                    Throwable cause = f.cause();
                    if (isExpectedConnectFailure(cause)) {
                        SocketConfig config = ch.attr(SocketConfig.ATTR_CONF).get();
                        if (config instanceof TcpClientConfig && ((TcpClientConfig) config).isEnableReconnect()) {
                            log.debug("Channel[{}] {} connect to {} fail {}", ch.id(), pn, remoteAddress, connectFailureSummary(cause));
                            return;
                        }
                        log.warn("Channel[{}] {} connect to {} fail {}", ch.id(), pn, remoteAddress, connectFailureSummary(cause));
                        return;
                    }
                    log.error("Channel[{}] {} connect to {} fail", ch.id(), pn, remoteAddress, cause);
                    return;
                }
                log.debug("Channel[{}] {} connected to {}", ch.id(), pn, remoteAddress);
            });
        }
    }

    static boolean isExpectedConnectFailure(Throwable cause) {
        Throwable rootCause = ExceptionUtils.getRootCause(cause);
        Throwable actualCause = rootCause == null ? cause : rootCause;
        return actualCause instanceof ConnectTimeoutException
                || actualCause instanceof NoRouteToHostException
                || actualCause instanceof ConnectException
                || actualCause instanceof UnknownHostException
                || actualCause instanceof UnresolvedAddressException;
    }

    static String connectFailureSummary(Throwable cause) {
        Throwable rootCause = ExceptionUtils.getRootCause(cause);
        Throwable actualCause = rootCause == null ? cause : rootCause;
        String message = actualCause == null ? null : actualCause.getMessage();
        if (message == null || message.isEmpty()) {
            return actualCause == null ? "unknown" : actualCause.getClass().getSimpleName();
        }
        return actualCause.getClass().getSimpleName() + ": " + message;
    }

    static boolean isExpectedChannelException(Throwable cause) {
        Throwable rootCause = ExceptionUtils.getRootCause(cause);
        Throwable actualCause = rootCause == null ? cause : rootCause;
        if (actualCause instanceof ClosedChannelException
                || actualCause instanceof NotYetConnectedException
                || actualCause instanceof SocketException) {
            return true;
        }
        if (actualCause instanceof Errors.NativeIoException) {
            Errors.NativeIoException nativeIoException = (Errors.NativeIoException) actualCause;
            String msg = nativeIoException.getMessage();
            return nativeIoException.expectedErr() == Errors.ERRNO_EPIPE_NEGATIVE
                    || nativeIoException.expectedErr() == Errors.ERRNO_ECONNRESET_NEGATIVE
                    || (msg != null && msg.contains("epoll_ctl")
                    && (msg.contains("No such file or directory") || msg.contains("Bad file descriptor")
                    || msg.contains("error(-2)") || msg.contains("error(-9)")));
        }
        if (actualCause instanceof IOException) {
            String message = actualCause.getMessage();
            if (message == null || message.isEmpty()) {
                return false;
            }
            String lowerMessage = message.toLowerCase();
            return lowerMessage.contains("connection reset")
                    || lowerMessage.contains("broken pipe")
                    || lowerMessage.contains("forcibly closed")
                    || lowerMessage.contains("aborted by the software");
        }
        return false;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        super.write(ctx, msg, promise);
        // VoidChannelPromise 不允许 addListener（会抛 IllegalStateException: void future），
        // 例如 UdpRedundantEncoder 对冗余副本使用 ctx.voidPromise()。
        if (promise == ctx.voidPromise()) {
            return;
        }
        promise.addListener(f -> {
            if (!f.isSuccess()) {
                Throwable cause = f.cause();
                if (isExpectedChannelException(cause)) {
                    if (log.isDebugEnabled()) {
                        log.debug("Channel[{}] expected write failure {}", ctx.channel().id(), connectFailureSummary(cause));
                    }
                    return;
                }
                log.error("Channel write operation failed", cause);
            }
        });
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        if (isExpectedChannelException(cause)) {
            if (log.isDebugEnabled()) {
                log.debug("Channel[{}] expected close {}", ctx.channel().id(), connectFailureSummary(cause));
            }
            ctx.close();
            return;
        }
        log.error("Channel error", cause);
        ctx.close();
    }
}
