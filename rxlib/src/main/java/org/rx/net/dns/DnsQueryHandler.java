package org.rx.net.dns;

import io.netty.handler.codec.dns.DefaultDnsQuery;

import java.net.InetAddress;

/**
 * Full-record DNS query handler hook for {@link DnsServer}.
 * Implementations receive every DNS query (all record types, UDP/TCP/DoH) off the Netty EventLoop
 * and return a complete DNS wire-format response message.
 */
@FunctionalInterface
public interface DnsQueryHandler {
    byte[] handle(InetAddress srcIp, DefaultDnsQuery query, boolean tcp) throws Exception;
}
