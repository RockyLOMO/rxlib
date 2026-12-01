package org.rx.net.dns;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.dns.*;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

public final class DoHMessageCodec {
    static final int DNS_HEADER_BYTES = 12;
    static final int NAME_POINTER_MASK = 0xC0;
    static final int NAME_POINTER_VALUE = 0xC0;
    static final int MAX_NAME_DEPTH = 8;

    private DoHMessageCodec() {
    }

    public static void encodeQuery(ByteBuf out, int id, String name, DnsRecordType type) {
        encodeQuery(out, id, name, type, 0);
    }

    public static void encodeQuery(ByteBuf out, int id, String name, DnsRecordType type, int ednsUdpPayloadSize) {
        encodeQuery(out, id, name, type, DnsRecord.CLASS_IN, 0x0100, ednsUdpPayloadSize, false);
    }

    public static void encodeQuery(ByteBuf out, int id, String name, DnsRecordType type, int dnsClass,
                                   int flags, int ednsUdpPayloadSize, boolean dnssecOk) {
        boolean edns = ednsUdpPayloadSize > 512 || dnssecOk;
        out.writeShort(id & 0xffff);
        out.writeShort(flags & 0x7fff);
        out.writeShort(1);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(edns ? 1 : 0);
        writeName(out, name);
        out.writeShort(type.intValue());
        out.writeShort(dnsClass & 0xffff);
        if (edns) {
            // RFC 6891 OPT pseudo-RR: root name (0), type OPT (41), class = UDP payload size, TTL = ext-rcode/flags (DO=0x8000), RDLENGTH = 0
            int udpSize = Math.max(512, Math.min(65535, ednsUdpPayloadSize > 0 ? ednsUdpPayloadSize : DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE));
            out.writeByte(0);
            out.writeShort(DnsRecordType.OPT.intValue());
            out.writeShort(udpSize);
            out.writeInt(dnssecOk ? 0x00008000 : 0);
            out.writeShort(0);
        }
    }

    public static int extractEdnsUdpPayloadSize(ByteBuf in) {
        if (in == null || in.readableBytes() < DNS_HEADER_BYTES) {
            return 512;
        }
        ByteBuf dup = in.duplicate();
        try {
            dup.skipBytes(4); // id + flags
            int qdCount = dup.readUnsignedShort();
            int anCount = dup.readUnsignedShort();
            int nsCount = dup.readUnsignedShort();
            int arCount = dup.readUnsignedShort();
            if (arCount <= 0) {
                return 512;
            }
            for (int i = 0; i < qdCount; i++) {
                readName(dup);
                dup.skipBytes(4);
            }
            skipRecords(dup, anCount + nsCount);
            for (int i = 0; i < arCount; i++) {
                readName(dup);
                int type = dup.readUnsignedShort();
                int dnsClass = dup.readUnsignedShort();
                dup.skipBytes(4); // ttl / ext-rcode / flags
                int rdLen = dup.readUnsignedShort();
                if (dup.readableBytes() < rdLen) {
                    return 512;
                }
                dup.skipBytes(rdLen);
                if (type == DnsRecordType.OPT.intValue()) {
                    return Math.max(512, Math.min(4096, dnsClass));
                }
            }
        } catch (RuntimeException ignored) {
            return 512;
        }
        return 512;
    }

    public static DefaultDnsQuery decodeQuery(ByteBuf in) {
        if (in.readableBytes() < DNS_HEADER_BYTES) {
            throw new IllegalArgumentException("DNS message too short");
        }
        int id = in.readUnsignedShort();
        int flags = in.readUnsignedShort();
        int qdCount = in.readUnsignedShort();
        int anCount = in.readUnsignedShort();
        int nsCount = in.readUnsignedShort();
        int arCount = in.readUnsignedShort();
        if (qdCount != 1) {
            throw new IllegalArgumentException("Only one DNS question is supported");
        }
        DefaultDnsQuery query = new DefaultDnsQuery(id, DnsOpCode.valueOf((byte) ((flags >>> 11) & 0x0f)));
        query.setRecursionDesired((flags & 0x0100) != 0);
        query.setZ((flags >>> 4) & 0x07);
        String name = readName(in);
        int type = in.readUnsignedShort();
        int dnsClass = in.readUnsignedShort();
        query.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(name, DnsRecordType.valueOf(type), dnsClass));
        if (arCount > 0 && in.readableBytes() > 0) {
            try {
                skipRecords(in, anCount + nsCount);
                for (int i = 0; i < arCount && in.readableBytes() > 0; i++) {
                    readName(in);
                    int rrType = in.readUnsignedShort();
                    int rrClass = in.readUnsignedShort();
                    long rrTtl = in.readUnsignedInt();
                    int rdLen = in.readUnsignedShort();
                    if (in.readableBytes() < rdLen) {
                        break;
                    }
                    in.skipBytes(rdLen);
                    if (rrType == DnsRecordType.OPT.intValue()) {
                        query.addRecord(DnsSection.ADDITIONAL,
                                new DefaultDnsRawRecord(".", DnsRecordType.OPT, rrClass, rrTtl, io.netty.buffer.Unpooled.EMPTY_BUFFER));
                        break;
                    }
                }
            } catch (RuntimeException ignored) {
                // Keep valid question even if trailing additional section is malformed.
            }
        }
        return query;
    }

    public static int extractEdnsUdpPayloadSize(DnsMessage message) {
        if (message == null) {
            return 512;
        }
        int count = message.count(DnsSection.ADDITIONAL);
        for (int i = 0; i < count; i++) {
            DnsRecord record = message.recordAt(DnsSection.ADDITIONAL, i);
            if (record != null && record.type().intValue() == DnsRecordType.OPT.intValue()) {
                return Math.max(512, Math.min(4096, record.dnsClass() & 0xffff));
            }
        }
        return 512;
    }

    public static boolean extractEdnsDnssecOk(DnsMessage message) {
        if (message == null) {
            return false;
        }
        int count = message.count(DnsSection.ADDITIONAL);
        for (int i = 0; i < count; i++) {
            DnsRecord record = message.recordAt(DnsSection.ADDITIONAL, i);
            if (record != null && record.type().intValue() == DnsRecordType.OPT.intValue()) {
                return (record.timeToLive() & 0x00008000L) != 0L;
            }
        }
        return false;
    }

    public static DefaultDnsResponse decodeWireResponse(DefaultDnsQuery query, byte[] wire, boolean isTcp) {
        if (wire == null || wire.length < DNS_HEADER_BYTES) {
            throw new IllegalArgumentException("DNS response too short");
        }
        ByteBuf in = io.netty.buffer.Unpooled.wrappedBuffer(wire);
        DefaultDnsResponse response = DnsMessageUtil.newResponse(query, isTcp);
        try {
            in.readUnsignedShort(); // ignore wire ID; response uses query.id()
            int flags = in.readUnsignedShort();
            int qdCount = in.readUnsignedShort();
            int anCount = in.readUnsignedShort();
            int nsCount = in.readUnsignedShort();
            int arCount = in.readUnsignedShort();
            response.setOpCode(DnsOpCode.valueOf((byte) ((flags >>> 11) & 0x0f)));
            response.setAuthoritativeAnswer((flags & 0x0400) != 0);
            response.setTruncated((flags & 0x0200) != 0);
            response.setRecursionDesired((flags & 0x0100) != 0);
            response.setRecursionAvailable((flags & 0x0080) != 0);
            response.setZ((flags >>> 4) & 0x07);
            response.setCode(DnsResponseCode.valueOf(flags & 0x0f));

            for (int i = 0; i < qdCount; i++) {
                String qName = readName(in);
                int qType = in.readUnsignedShort();
                int qClass = in.readUnsignedShort();
                response.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(qName, DnsRecordType.valueOf(qType), qClass));
            }
            readWireSection(in, response, DnsSection.ANSWER, anCount);
            readWireSection(in, response, DnsSection.AUTHORITY, nsCount);
            readWireSection(in, response, DnsSection.ADDITIONAL, arCount);
            return response;
        } catch (RuntimeException e) {
            response.release();
            throw e;
        } finally {
            in.release();
        }
    }

    private static void readWireSection(ByteBuf in, DefaultDnsResponse response, DnsSection section, int count) {
        for (int i = 0; i < count; i++) {
            String rrName = readName(in);
            int rrType = in.readUnsignedShort();
            int rrClass = in.readUnsignedShort();
            long rrTtl = in.readUnsignedInt();
            int rdLen = in.readUnsignedShort();
            if (in.readableBytes() < rdLen) {
                throw new IllegalArgumentException("Truncated DNS RDATA");
            }
            int rdataStart = in.readerIndex();
            int rdataEnd = rdataStart + rdLen;
            ByteBuf content = decodeWireRdata(in, rrType, rdataStart, rdLen);
            in.readerIndex(rdataEnd);
            response.addRecord(section, new DefaultDnsRawRecord(rrName, DnsRecordType.valueOf(rrType), rrClass, rrTtl, content));
        }
    }

    private static ByteBuf decodeWireRdata(ByteBuf in, int rrType, int rdataStart, int rdLen) {
        if (rdLen == 0) {
            return io.netty.buffer.Unpooled.EMPTY_BUFFER;
        }
        // RFC 3597 §4: decompress embedded domain-name pointers for legacy compressible RR types
        // so re-encoding the response into a fresh DNS message never breaks pointer offsets.
        switch (rrType) {
            case 2:  // NS
            case 3:  // MD
            case 4:  // MF
            case 5:  // CNAME
            case 7:  // MB
            case 8:  // MG
            case 9:  // MR
            case 12: // PTR
            case 39: // DNAME
                return encodeSingleDecompressedName(in);
            case 15: // MX: 2-byte preference + domain name
            case 18: // AFSDB: 2-byte subtype + domain name
            case 21: // RT: 2-byte preference + domain name
                if (rdLen < 3) {
                    break;
                }
                int pref = in.readUnsignedShort();
                String exchange = readName(in);
                ByteBuf mxOut = io.netty.buffer.Unpooled.buffer(2 + exchange.length() + 2);
                mxOut.writeShort(pref);
                writeName(mxOut, exchange);
                return mxOut;
            case 33: // SRV: priority(2) + weight(2) + port(2) + target name
                if (rdLen < 7) {
                    break;
                }
                int priority = in.readUnsignedShort();
                int weight = in.readUnsignedShort();
                int port = in.readUnsignedShort();
                String target = readName(in);
                ByteBuf srvOut = io.netty.buffer.Unpooled.buffer(6 + target.length() + 2);
                srvOut.writeShort(priority);
                srvOut.writeShort(weight);
                srvOut.writeShort(port);
                writeName(srvOut, target);
                return srvOut;
            case 6: // SOA: mname + rname + 20 bytes fixed fields
                String mname = readName(in);
                String rname = readName(in);
                if (in.readerIndex() + 20 > rdataStart + rdLen) {
                    break;
                }
                ByteBuf soaOut = io.netty.buffer.Unpooled.buffer(mname.length() + rname.length() + 24);
                writeName(soaOut, mname);
                writeName(soaOut, rname);
                soaOut.writeBytes(in, in.readerIndex(), 20);
                return soaOut;
            case 14: // MINFO: rmailbx + emailbx
            case 17: // RP: mbox-dname + txt-dname
                String first = readName(in);
                String second = readName(in);
                ByteBuf pairOut = io.netty.buffer.Unpooled.buffer(first.length() + second.length() + 4);
                writeName(pairOut, first);
                writeName(pairOut, second);
                return pairOut;
            case 26: // PX: preference(2) + map822 + mapx400
                if (rdLen < 4) {
                    break;
                }
                int pxPref = in.readUnsignedShort();
                String map822 = readName(in);
                String mapx400 = readName(in);
                ByteBuf pxOut = io.netty.buffer.Unpooled.buffer(2 + map822.length() + mapx400.length() + 4);
                pxOut.writeShort(pxPref);
                writeName(pxOut, map822);
                writeName(pxOut, mapx400);
                return pxOut;
            default:
                break;
        }
        byte[] raw = new byte[rdLen];
        in.getBytes(rdataStart, raw);
        return io.netty.buffer.Unpooled.wrappedBuffer(raw);
    }

    private static ByteBuf encodeSingleDecompressedName(ByteBuf in) {
        String name = readName(in);
        ByteBuf out = io.netty.buffer.Unpooled.buffer(name.length() + 2);
        writeName(out, name);
        return out;
    }

    public static void encodeResponse(ByteBuf out, DnsResponse response) {
        out.writeShort(response.id() & 0xffff);
        out.writeShort(responseFlags(response));
        out.writeShort(response.count(DnsSection.QUESTION));
        out.writeShort(response.count(DnsSection.ANSWER));
        out.writeShort(response.count(DnsSection.AUTHORITY));
        out.writeShort(response.count(DnsSection.ADDITIONAL));
        writeSection(out, response, DnsSection.QUESTION, true);
        writeSection(out, response, DnsSection.ANSWER, false);
        writeSection(out, response, DnsSection.AUTHORITY, false);
        writeSection(out, response, DnsSection.ADDITIONAL, false);
    }

    public static List<InetAddress> decodeAddresses(ByteBuf in, int expectedId) {
        if (in.readableBytes() < DNS_HEADER_BYTES) {
            throw new IllegalArgumentException("DNS response too short");
        }
        int id = in.readUnsignedShort();
        if (id != (expectedId & 0xffff)) {
            throw new IllegalArgumentException("DNS response id mismatch");
        }
        int flags = in.readUnsignedShort();
        int qdCount = in.readUnsignedShort();
        int anCount = in.readUnsignedShort();
        int nsCount = in.readUnsignedShort();
        int arCount = in.readUnsignedShort();
        int rcode = flags & 0x0f;
        if (rcode == DnsResponseCode.NXDOMAIN.intValue()) {
            return new ArrayList<>(0);
        }
        if (rcode != DnsResponseCode.NOERROR.intValue()) {
            throw new IllegalStateException("DNS response rcode " + rcode);
        }
        for (int i = 0; i < qdCount; i++) {
            readName(in);
            in.skipBytes(4);
        }
        List<InetAddress> addresses = new ArrayList<>(Math.min(anCount, 4));
        readAddressRecords(in, anCount, addresses);
        skipRecords(in, nsCount + arCount);
        return addresses;
    }

    static void writeName(ByteBuf out, String name) {
        String n = name;
        if (n.endsWith(".")) {
            n = n.substring(0, n.length() - 1);
        }
        int start = 0;
        while (start < n.length()) {
            int dot = n.indexOf('.', start);
            int end = dot == -1 ? n.length() : dot;
            int len = end - start;
            if (len <= 0 || len > 63) {
                throw new IllegalArgumentException("Invalid DNS label");
            }
            out.writeByte(len);
            for (int i = start; i < end; i++) {
                out.writeByte((byte) n.charAt(i));
            }
            if (dot == -1) {
                break;
            }
            start = dot + 1;
        }
        out.writeByte(0);
    }

    static String readName(ByteBuf in) {
        StringBuilder sb = new StringBuilder(64);
        readName0(in, sb, 0);
        return sb.length() == 0 ? "." : sb.append('.').toString();
    }

    private static void readName0(ByteBuf in, StringBuilder sb, int depth) {
        if (depth > MAX_NAME_DEPTH) {
            throw new IllegalArgumentException("DNS name pointer loop");
        }
        while (true) {
            int len = in.readUnsignedByte();
            if (len == 0) {
                return;
            }
            if ((len & NAME_POINTER_MASK) == NAME_POINTER_VALUE) {
                int pointer = ((len & 0x3f) << 8) | in.readUnsignedByte();
                int oldIndex = in.readerIndex();
                in.readerIndex(pointer);
                readName0(in, sb, depth + 1);
                in.readerIndex(oldIndex);
                return;
            }
            if ((len & NAME_POINTER_MASK) != 0 || in.readableBytes() < len) {
                throw new IllegalArgumentException("Invalid DNS name");
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            for (int i = 0; i < len; i++) {
                sb.append((char) in.readUnsignedByte());
            }
        }
    }

    private static int responseFlags(DnsResponse response) {
        int flags = 0x8000;
        flags |= (response.opCode().byteValue() & 0x0f) << 11;
        if (response.isAuthoritativeAnswer()) {
            flags |= 0x0400;
        }
        if (response.isTruncated()) {
            flags |= 0x0200;
        }
        if (response.isRecursionDesired()) {
            flags |= 0x0100;
        }
        if (response.isRecursionAvailable()) {
            flags |= 0x0080;
        }
        flags |= (response.z() & 0x07) << 4;
        flags |= response.code().intValue() & 0x0f;
        return flags;
    }

    private static void writeSection(ByteBuf out, DnsMessage message, DnsSection section, boolean question) {
        int count = message.count(section);
        for (int i = 0; i < count; i++) {
            DnsRecord record = message.recordAt(section, i);
            writeName(out, record.name());
            out.writeShort(record.type().intValue());
            out.writeShort(record.dnsClass());
            if (!question) {
                out.writeInt((int) record.timeToLive());
                if (record instanceof DnsRawRecord) {
                    ByteBuf content = ((DnsRawRecord) record).content().duplicate();
                    out.writeShort(content.readableBytes());
                    out.writeBytes(content, content.readerIndex(), content.readableBytes());
                } else {
                    out.writeShort(0);
                }
            }
        }
    }

    private static void readAddressRecords(ByteBuf in, int count, List<InetAddress> addresses) {
        for (int i = 0; i < count; i++) {
            readName(in);
            int type = in.readUnsignedShort();
            in.skipBytes(2);
            in.skipBytes(4);
            int len = in.readUnsignedShort();
            if ((type == DnsRecordType.A.intValue() && len == 4) || (type == DnsRecordType.AAAA.intValue() && len == 16)) {
                byte[] bytes = new byte[len];
                in.readBytes(bytes);
                try {
                    addresses.add(InetAddress.getByAddress(bytes));
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid DNS address", e);
                }
            } else {
                in.skipBytes(len);
            }
        }
    }

    private static void skipRecords(ByteBuf in, int count) {
        for (int i = 0; i < count; i++) {
            readName(in);
            in.skipBytes(8);
            int len = in.readUnsignedShort();
            in.skipBytes(len);
        }
    }
}
