package org.rx.net.rss.udp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic-clock tests for RS-backed WEAK (20:10 / 8ms) and GAME_FEC (2:4 / 1ms)
 * in {@link RssDatagramHandler}.
 */
class RssDatagramRsFecTest {

    private static byte[] testKey() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i * 7 + 13);
        }
        return key;
    }

    @Test
    void weakRsRecoversHeavyBurstLossAndRejectsTamperedFrames() {
        verifyRsDatagramRecovery(RssDatagramHandler.WEAK | RssDatagramHandler.FEC, 20, 8, true);
    }

    @Test
    void gameFecRsRecoversImmediateBurstLoss() {
        verifyRsDatagramRecovery(RssDatagramHandler.GAME_FEC, 2, 1, false);
    }

    private static void verifyRsDatagramRecovery(int features, int groupPackets, int dropDataCount, boolean testTamper) {
        String token = UUID.randomUUID().toString();
        UUID salt = UUID.randomUUID();
        byte[] authSecret = testKey();
        InetSocketAddress serverAddr = new InetSocketAddress("127.0.0.1", 21000);
        InetSocketAddress clientAddr = new InetSocketAddress("127.0.0.1", 21001);
        AtomicLong clockNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(100));

        RssDatagramHandler clientHandler = new RssDatagramHandler(
                token, serverAddr, serverAddr, null, clockNanos::get, features, salt, authSecret, 1280, false);
        RssDatagramHandler serverHandler = new RssDatagramHandler(
                token, null, null, addr -> false, clockNanos::get, features, salt, authSecret, 1280, false);

        EmbeddedChannel client = new EmbeddedChannel(clientHandler);
        EmbeddedChannel server = new EmbeddedChannel(serverHandler);
        try {
            List<byte[]> sentPayloads = new ArrayList<>();
            List<DatagramPacket> wirePackets = new ArrayList<>();
            for (int i = 0; i < groupPackets; i++) {
                byte[] data = new byte[120 + (i % 37)];
                for (int j = 0; j < data.length; j++) {
                    data[j] = (byte) ((i * 31 + j * 17) & 0xFF);
                }
                sentPayloads.add(data);
                client.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(data), serverAddr));
                DatagramPacket pkt;
                while ((pkt = client.readOutbound()) != null) {
                    wirePackets.add(pkt);
                }
            }
            assertTrue(wirePackets.size() > groupPackets,
                    "Expected RS parity frames for features=" + features + ", wirePackets=" + wirePackets.size());

            // Optional tamper check: flip a bit in a copy of packet 0 and ensure MAC rejects it before RS decode
            if (testTamper) {
                ByteBuf tampered = wirePackets.get(0).content().copy();
                int lastIdx = tampered.writerIndex() - 1;
                tampered.setByte(lastIdx, tampered.getByte(lastIdx) ^ 0x5A);
                server.writeInbound(new DatagramPacket(tampered, serverAddr, clientAddr));
                assertNull(server.readInbound(), "Tampered MAC frame must be dropped before RS decode");
            }

            // Drop the first `dropDataCount` data packets, deliver the remaining data + RS parity
            for (int i = 0; i < wirePackets.size(); i++) {
                DatagramPacket pkt = wirePackets.get(i);
                if (i < dropDataCount) {
                    pkt.release();
                    continue;
                }
                server.writeInbound(new DatagramPacket(pkt.content().retain(), serverAddr, clientAddr));
                pkt.release();
            }

            List<byte[]> received = new ArrayList<>();
            DatagramPacket out;
            while ((out = server.readInbound()) != null) {
                try {
                    byte[] arr = new byte[out.content().readableBytes()];
                    out.content().readBytes(arr);
                    received.add(arr);
                } finally {
                    out.release();
                }
            }

            assertEquals(groupPackets, received.size(),
                    "RS decoder should recover all " + groupPackets + " datagrams despite " + dropDataCount + " lost data packets");
            for (byte[] expected : sentPayloads) {
                boolean found = false;
                for (byte[] actual : received) {
                    if (Arrays.equals(expected, actual)) {
                        found = true;
                        break;
                    }
                }
                assertTrue(found, "Missing recovered payload in features=" + features);
            }
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }
}
