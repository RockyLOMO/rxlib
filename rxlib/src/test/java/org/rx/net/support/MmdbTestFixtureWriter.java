package org.rx.net.support;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal MaxMind DB v2.0 binary writer for self-contained unit tests.
 * Uses 24-bit records and IPv6 tree (IPv4 addresses mapped under ::/96).
 */
final class MmdbTestFixtureWriter {
    private static final byte[] METADATA_MARKER = new byte[]{
            (byte) 0xab, (byte) 0xcd, (byte) 0xef,
            'M', 'a', 'x', 'M', 'i', 'n', 'd', '.', 'c', 'o', 'm'
    };

    private static final class TrieNode {
        final int index;
        TrieNode left;
        TrieNode right;
        Integer leftDataOffset;
        Integer rightDataOffset;

        TrieNode(int index) {
            this.index = index;
        }
    }

    private final String databaseType;
    private final List<TrieNode> nodes = new ArrayList<>();
    private final ByteArrayOutputStream dataSection = new ByteArrayOutputStream();

    MmdbTestFixtureWriter(String databaseType) {
        this.databaseType = databaseType;
        this.nodes.add(new TrieNode(0));
    }

    MmdbTestFixtureWriter addCountry(String ipLiteral, String isoCode, String zhName, String enName) throws IOException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("country", countryMap(isoCode, zhName, enName));
        insertHost(ipLiteral, record);
        return this;
    }

    MmdbTestFixtureWriter addCity(String ipLiteral, String isoCode, String zhCountry, String enCountry,
                                  String zhCity, String enCity) throws IOException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("country", countryMap(isoCode, zhCountry, enCountry));
        if (zhCity != null || enCity != null) {
            Map<String, Object> cityNames = new LinkedHashMap<>();
            if (zhCity != null) {
                cityNames.put("zh-CN", zhCity);
            }
            if (enCity != null) {
                cityNames.put("en", enCity);
            }
            Map<String, Object> city = new LinkedHashMap<>();
            city.put("names", cityNames);
            record.put("city", city);
        }
        insertHost(ipLiteral, record);
        return this;
    }

    private static Map<String, Object> countryMap(String isoCode, String zhName, String enName) {
        Map<String, Object> names = new LinkedHashMap<>();
        if (zhName != null) {
            names.put("zh-CN", zhName);
        }
        if (enName != null) {
            names.put("en", enName);
        }
        Map<String, Object> country = new LinkedHashMap<>();
        if (isoCode != null) {
            country.put("iso_code", isoCode);
        }
        if (!names.isEmpty()) {
            country.put("names", names);
        }
        return country;
    }

    private void insertHost(String ipLiteral, Map<String, Object> record) throws IOException {
        byte[] raw = InetAddress.getByName(ipLiteral).getAddress();
        byte[] ipv6 = new byte[16];
        if (raw.length == 4) {
            // IPv4 lives at ::/96 in MaxMind IPv6 trees (first 96 bits are 0)
            System.arraycopy(raw, 0, ipv6, 12, 4);
        } else {
            System.arraycopy(raw, 0, ipv6, 0, 16);
        }

        int dataOffset = dataSection.size();
        encodeValue(dataSection, record);

        TrieNode cur = nodes.get(0);
        for (int bitIndex = 0; bitIndex < 128; bitIndex++) {
            int bit = (ipv6[bitIndex >>> 3] >>> (7 - (bitIndex & 7))) & 1;
            boolean lastBit = (bitIndex == 127);
            if (bit == 0) {
                if (lastBit) {
                    cur.leftDataOffset = dataOffset;
                } else {
                    if (cur.left == null) {
                        cur.left = new TrieNode(nodes.size());
                        nodes.add(cur.left);
                    }
                    cur = cur.left;
                }
            } else {
                if (lastBit) {
                    cur.rightDataOffset = dataOffset;
                } else {
                    if (cur.right == null) {
                        cur.right = new TrieNode(nodes.size());
                        nodes.add(cur.right);
                    }
                    cur = cur.right;
                }
            }
        }
    }

    byte[] buildBytes() throws IOException {
        int nodeCount = nodes.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // 1. Binary search tree (24-bit records: 3 bytes left + 3 bytes right)
        for (TrieNode node : nodes) {
            int leftVal = node.left != null ? node.left.index
                    : (node.leftDataOffset != null ? nodeCount + 16 + node.leftDataOffset : nodeCount);
            int rightVal = node.right != null ? node.right.index
                    : (node.rightDataOffset != null ? nodeCount + 16 + node.rightDataOffset : nodeCount);
            write24(out, leftVal);
            write24(out, rightVal);
        }

        // 2. 16-byte zero separator
        out.write(new byte[16]);

        // 3. Data section
        out.write(dataSection.toByteArray());

        // 4. Metadata marker + metadata map
        out.write(METADATA_MARKER);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("binary_format_major_version", 2);
        meta.put("binary_format_minor_version", 0);
        meta.put("build_epoch", new UInt64(1733875200L));
        meta.put("database_type", databaseType);
        Map<String, Object> desc = new LinkedHashMap<>();
        desc.put("en", "Test " + databaseType);
        meta.put("description", desc);
        meta.put("ip_version", 6);
        List<Object> langs = new ArrayList<>();
        langs.add("zh-CN");
        langs.add("en");
        meta.put("languages", langs);
        meta.put("node_count", new UInt32(nodeCount));
        meta.put("record_size", 24);
        encodeValue(out, meta);

        return out.toByteArray();
    }

    Path writeTo(Path path) throws IOException {
        Files.write(path, buildBytes());
        return path;
    }

    static void deleteTreeBestEffort(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                if (!p.toFile().delete()) {
                    p.toFile().deleteOnExit();
                }
            });
        } catch (IOException ignored) {
            root.toFile().deleteOnExit();
        }
    }

    private static final class UInt32 {
        final int value;

        UInt32(int value) {
            this.value = value;
        }
    }

    private static final class UInt64 {
        final long value;

        UInt64(long value) {
            this.value = value;
        }
    }

    private static void write24(ByteArrayOutputStream out, int v) {
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    @SuppressWarnings("unchecked")
    private static void encodeValue(ByteArrayOutputStream out, Object val) throws IOException {
        if (val instanceof String) {
            byte[] bytes = ((String) val).getBytes(StandardCharsets.UTF_8);
            writeControl(out, 2, bytes.length); // UTF-8 string
            out.write(bytes);
        } else if (val instanceof Integer) {
            int v = (Integer) val;
            byte[] bytes = encodeUnsigned(v & 0xFFFFL);
            writeControl(out, 5, bytes.length); // uint16
            out.write(bytes);
        } else if (val instanceof UInt32) {
            byte[] bytes = encodeUnsigned(((UInt32) val).value & 0xFFFFFFFFL);
            writeControl(out, 6, bytes.length); // uint32
            out.write(bytes);
        } else if (val instanceof UInt64) {
            byte[] bytes = encodeUnsigned(((UInt64) val).value);
            writeExtendedControl(out, 9, bytes.length); // uint64 (type 9 = extended 2)
            out.write(bytes);
        } else if (val instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) val;
            writeControl(out, 7, map.size()); // map
            for (Map.Entry<String, Object> e : map.entrySet()) {
                encodeValue(out, e.getKey());
                encodeValue(out, e.getValue());
            }
        } else if (val instanceof List) {
            List<Object> list = (List<Object>) val;
            writeExtendedControl(out, 11, list.size()); // array (type 11 = extended 4)
            for (Object item : list) {
                encodeValue(out, item);
            }
        } else {
            throw new IllegalArgumentException("Unsupported value: " + val);
        }
    }

    private static byte[] encodeUnsigned(long v) {
        if (v == 0) {
            return new byte[0];
        }
        ByteArrayOutputStream tmp = new ByteArrayOutputStream();
        boolean started = false;
        for (int shift = 56; shift >= 0; shift -= 8) {
            int b = (int) ((v >>> shift) & 0xFF);
            if (b != 0 || started) {
                tmp.write(b);
                started = true;
            }
        }
        return tmp.toByteArray();
    }

    private static void writeControl(ByteArrayOutputStream out, int type, int size) {
        if (size < 29) {
            out.write((type << 5) | size);
        } else if (size < 285) {
            out.write((type << 5) | 29);
            out.write(size - 29);
        } else {
            out.write((type << 5) | 30);
            int adj = size - 285;
            out.write((adj >>> 8) & 0xFF);
            out.write(adj & 0xFF);
        }
    }

    private static void writeExtendedControl(ByteArrayOutputStream out, int type, int size) {
        int ext = type - 7;
        if (size < 29) {
            out.write(size);
            out.write(ext);
        } else if (size < 285) {
            out.write(29);
            out.write(ext);
            out.write(size - 29);
        } else {
            out.write(30);
            out.write(ext);
            int adj = size - 285;
            out.write((adj >>> 8) & 0xFF);
            out.write(adj & 0xFF);
        }
    }
}
