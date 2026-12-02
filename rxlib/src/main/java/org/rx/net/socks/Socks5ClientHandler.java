/*
 * Copyright 2014 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.rx.net.socks;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.handler.proxy.ProxyHandler;
import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import org.rx.core.Strings;
import org.rx.net.support.UpstreamSupport;
import org.rx.util.function.Action;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Collections;

public final class Socks5ClientHandler extends ProxyHandler {
    private static final String PROTOCOL = "socks5";
    private static final String AUTH_PASSWORD = "password";
    private static final String AUTH_NONE = "none";

    private static final Socks5InitialRequest INIT_REQUEST_NO_AUTH =
            new DefaultSocks5InitialRequest(Collections.singletonList(Socks5AuthMethod.NO_AUTH));
    private static final Socks5InitialRequest INIT_REQUEST_PASSWORD =
            new DefaultSocks5InitialRequest(Arrays.asList(Socks5AuthMethod.NO_AUTH, Socks5AuthMethod.PASSWORD));
    private static final Socks5InitialRequest INIT_REQUEST_RSS_LIGHTWEIGHT =
            new DefaultSocks5InitialRequest(Arrays.asList(
                    Socks5AuthMethod.NO_AUTH, Socks5AuthMethod.PASSWORD,
                    org.rx.net.transport.core.TransportCoreCarrier.METHOD_RSS_LIGHTWEIGHT));

    private final String username;
    private final String password;
    @Getter
    private final Socks5CommandType commandType;
    @Getter @Setter private boolean adaptiveTcp;
    @Getter @Setter private int adaptiveProfile;
    @Getter @Setter private boolean udpHop;
    @Getter @Setter private boolean udp2raw;
    @Getter @Setter private InetSocketAddress adaptiveUdpAddress;
    @Getter @Setter private int adaptiveUdpMtu;
    @Getter @Setter private UpstreamSupport upstreamSupport;
    private volatile boolean destinationCommandError;
    private String decoderName;
    private String encoderName;
    private boolean lwOffered;
    private boolean lwAuthPassed;
    private org.rx.net.transport.core.TransportCoreCarrier.LightweightClientState lwState;
    @Setter
    private Action handshakeCallback;
    @Getter
    private volatile Channel channel;
    @Getter
    private volatile InetSocketAddress bindAddress;

    public Socks5ClientHandler(SocketAddress proxyAddress) {
        this(proxyAddress, null, null, null);
    }

    public Socks5ClientHandler(SocketAddress proxyAddress, String username, String password) {
        this(proxyAddress, username, password, null);
    }

    public Socks5ClientHandler(SocketAddress proxyAddress, String username, String password, Socks5CommandType commandType) {
        super(proxyAddress);
        if (username != null && username.isEmpty()) {
            username = null;
        }
        if (password != null && password.isEmpty()) {
            password = null;
        }
        this.username = username;
        this.password = password;
        this.commandType = commandType != null ? commandType : Socks5CommandType.CONNECT;
    }

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public String authScheme() {
        return socksAuthMethod() == Socks5AuthMethod.PASSWORD ? AUTH_PASSWORD : AUTH_NONE;
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    @Override
    protected void addCodec(ChannelHandlerContext ctx) throws Exception {
        channel = ctx.channel();
        ChannelPipeline p = ctx.pipeline();
        String name = ctx.name();

        Socks5InitialResponseDecoder decoder = new Socks5InitialResponseDecoder();
        p.addBefore(name, null, decoder);

        decoderName = p.context(decoder).name();
        encoderName = decoderName + ".encoder";

        p.addBefore(name, encoderName, Socks5ClientEncoder.DEFAULT);
    }

    @Override
    protected void removeEncoder(ChannelHandlerContext ctx) throws Exception {
        ctx.pipeline().remove(encoderName);
    }

    @Override
    protected void removeDecoder(ChannelHandlerContext ctx) throws Exception {
        ChannelPipeline p = ctx.pipeline();
        if (p.context(decoderName) != null) {
            p.remove(decoderName);
        }
    }

    @Override
    protected Object newInitialMessage(ChannelHandlerContext ctx) throws Exception {
        boolean hasPassword = socksAuthMethod() == Socks5AuthMethod.PASSWORD;
        boolean allowAdaptive = adaptiveTcp && commandType == Socks5CommandType.CONNECT;
        lwOffered = org.rx.net.transport.core.TransportCoreCarrier.shouldOfferLightweight(
                ctx.channel(), allowAdaptive, hasPassword);
        if (lwOffered) {
            return INIT_REQUEST_RSS_LIGHTWEIGHT;
        }
        return hasPassword ? INIT_REQUEST_PASSWORD : INIT_REQUEST_NO_AUTH;
    }

    @SneakyThrows
    @Override
    protected boolean handleResponse(ChannelHandlerContext ctx, Object response) throws Exception {
        if (response instanceof Socks5InitialResponse) {
            Socks5InitialResponse res = (Socks5InitialResponse) response;
            Socks5AuthMethod authMethod = socksAuthMethod();
            Socks5AuthMethod resAuthMethod = res.authMethod();
            boolean lwSelected = lwOffered && org.rx.net.transport.core.TransportCoreCarrier.METHOD_RSS_LIGHTWEIGHT.equals(resAuthMethod);
            if (!lwSelected && resAuthMethod != Socks5AuthMethod.NO_AUTH && resAuthMethod != authMethod) {
                // Server did not allow unauthenticated access nor accept the requested authentication scheme.
                throw new ProxyConnectException(exceptionMessage("unexpected authMethod: " + res.authMethod()));
            }

            if (lwSelected) {
                lwState = org.rx.net.transport.core.TransportCoreCarrier.beginLightweightClient(
                        ctx.channel(), password, adaptiveTcp && commandType == Socks5CommandType.CONNECT,
                        adaptiveProfile, udpHop, udp2raw, adaptiveUdpAddress, adaptiveUdpMtu);
                ctx.pipeline().replace(decoderName, decoderName, new Socks5PasswordAuthResponseDecoder());
                ctx.pipeline().addAfter(decoderName, org.rx.net.transport.core.TransportCoreCarrier.LIGHTWEIGHT_ACK_DECODER,
                        new org.rx.net.transport.core.TransportCoreCarrier.LightweightAckDecoder());
                ctx.write(new DefaultSocks5PasswordAuthRequest(
                        username != null ? username : Strings.EMPTY, password != null ? password : Strings.EMPTY));
                ctx.writeAndFlush(org.rx.net.transport.core.TransportCoreCarrier.encodeLightweightClientExt(ctx.alloc(), lwState));
            } else if (resAuthMethod == Socks5AuthMethod.NO_AUTH) {
                if (lwOffered && adaptiveTcp) {
                    throw new ProxyConnectException(exceptionMessage("unauthenticated adaptive TCP fallback rejected"));
                }
                sendCommand(ctx);
            } else if (resAuthMethod == Socks5AuthMethod.PASSWORD) {
                if (lwOffered && adaptiveTcp) {
                    org.rx.diagnostic.DiagnosticMetrics.record("rss.tcp.adaptive.negotiationFallback", 1,
                            org.rx.net.rss.profile.RssProfile.tagForId(adaptiveProfile));
                }
                // In case of password authentication, send an authentication request.
                ctx.pipeline().replace(decoderName, decoderName, new Socks5PasswordAuthResponseDecoder());
                sendToProxyServer(new DefaultSocks5PasswordAuthRequest(
                        username != null ? username : Strings.EMPTY, password != null ? password : Strings.EMPTY));
            } else {
                // Should never reach here.
                throw new Error();
            }

            return false;
        }

        if (response instanceof Socks5PasswordAuthResponse) {
            // Received an authentication response from the server.
            Socks5PasswordAuthResponse res = (Socks5PasswordAuthResponse) response;
            if (res.status() != Socks5PasswordAuthStatus.SUCCESS) {
                throw new ProxyConnectException(exceptionMessage("authStatus: " + res.status()));
            }
            if (lwState != null) {
                lwAuthPassed = true;
                return false;
            }

            sendCommand(ctx);
            return false;
        }

        if (response instanceof org.rx.net.transport.core.TransportCoreCarrier.LightweightAck) {
            if (lwState == null || !lwAuthPassed) {
                throw new ProxyConnectException(exceptionMessage("unexpected RSS lightweight ack"));
            }
            org.rx.net.transport.core.TransportCoreCarrier.LightweightClientState st = lwState;
            lwState = null;
            org.rx.net.transport.core.TransportCoreCarrier.completeLightweightClient(
                    ctx, (org.rx.net.transport.core.TransportCoreCarrier.LightweightAck) response, st, upstreamSupport);
            sendCommand(ctx);
            return false;
        }

        // This should be the last message from the server.
        Socks5CommandResponse res = (Socks5CommandResponse) response;
        if (res.status() != Socks5CommandStatus.SUCCESS) {
            if (res.status() != Socks5CommandStatus.FAILURE) {
                destinationCommandError = true;
                if (upstreamSupport != null) {
                    upstreamSupport.recordSuccess(UpstreamSupport.Capability.TCP);
                }
            }
            throw new ProxyConnectException(exceptionMessage("status: " + res.status()));
        }

        if (upstreamSupport != null) {
            upstreamSupport.recordSuccess(UpstreamSupport.Capability.TCP);
        }
        if (commandType == Socks5CommandType.UDP_ASSOCIATE) {
            bindAddress = new InetSocketAddress(res.bndAddr(), res.bndPort());
        }
        if (handshakeCallback != null) {
            handshakeCallback.invoke();
        }
        return true;
    }

    public boolean isDestinationCommandError() {
        return destinationCommandError;
    }

    private Socks5AuthMethod socksAuthMethod() {
        Socks5AuthMethod authMethod;
        if (username == null && password == null) {
            authMethod = Socks5AuthMethod.NO_AUTH;
        } else {
            authMethod = Socks5AuthMethod.PASSWORD;
        }
        return authMethod;
    }

    @Setter
    private InetSocketAddress srcAddress;

    private void sendCommand(ChannelHandlerContext ctx) throws Exception {
        ctx.pipeline().replace(decoderName, decoderName, new Socks5CommandResponseDecoder());
        if (commandType == Socks5CommandType.UDP_ASSOCIATE) {
            // Per RFC 1928: use 0.0.0.0:0 when the client UDP address is not yet known
            String host = "0.0.0.0";
            int port = 0;
            if (srcAddress != null) {
                host = srcAddress.getHostString();
                port = srcAddress.getPort();
            }
            // RFC 1928: use 0.0.0.0:0 when the client UDP address is not yet known
            sendToProxyServer(new DefaultSocks5CommandRequest(
                    Socks5CommandType.UDP_ASSOCIATE, UdpManager.addressType(host), host, port));
            return;
        }
        InetSocketAddress raddr = destinationAddress();
        sendToProxyServer(new DefaultSocks5CommandRequest(
                Socks5CommandType.CONNECT, UdpManager.addressType(raddr.getHostString()), raddr.getHostString(), raddr.getPort()));
    }
}
