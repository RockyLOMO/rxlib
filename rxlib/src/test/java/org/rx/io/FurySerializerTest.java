package org.rx.io;

import org.junit.jupiter.api.Test;
import org.rx.bean.DateTime;

import java.io.EOFException;
import java.io.StreamCorruptedException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FurySerializerTest {
    @Test
    void roundTripObjectAndDateTime() {
        FurySerializer serializer = new FurySerializer();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "fury");
        payload.put("seq", 7);
        Map<String, Object> decoded = serializer.deserialize(serializer.serialize(payload));
        assertEquals(payload, decoded);

        DateTime dateTime = new DateTime(1711960245123L, TimeZone.getTimeZone("UTC"));
        DateTime decodedDateTime = serializer.deserialize(serializer.serialize(dateTime));
        assertEquals(dateTime.getTime(), decodedDateTime.getTime());
        assertEquals(dateTime.getTimeZone().getID(), decodedDateTime.getTimeZone().getID());
    }

    @Test
    void readsOneFrameAtATime() {
        FurySerializer serializer = new FurySerializer();
        HybridStream stream = new HybridStream();
        try {
            serializer.serialize("first", stream);
            serializer.serialize("second", stream);

            stream.rewind();
            assertEquals("first", serializer.deserialize(stream, true));
            assertEquals("second", serializer.deserialize(stream, true));
        } finally {
            stream.close();
        }
    }

    @Test
    void rejectsTypeOutsideAllowlist() {
        FurySerializer writer = new FurySerializer().allowPrefix("com.acme");
        byte[] encoded = writer.serializeToBytes(new com.acme.transport.ForbiddenPojo("deny"));

        assertThrows(Exception.class, () -> new FurySerializer().deserializeFromBytes(encoded));
    }

    @Test
    void invalidFrameLooksLikeCorruptedStream() {
        assertThrows(StreamCorruptedException.class,
                () -> new FurySerializer().deserialize(DuplexStream.wrap("", new byte[8])));
    }

    @Test
    void serializersReuseSharedFuryLocalForSameAllowlist() {
        FurySerializer first = new FurySerializer();
        FurySerializer second = new FurySerializer();

        first.fury();
        second.fury();

        assertSame(first.furyLocal, second.furyLocal);
        assertSame(first.furyPool(), second.furyPool());
    }

    @Test
    void serializeToBytesAndSmallStreamAvoidHumongousInitialBuffer() {
        FurySerializer serializer = new FurySerializer();
        try (HybridStream stream = (HybridStream) serializer.serialize("compact-payload")) {
            assertTrue(stream.getMemoryCapacity() <= HybridStream.DEFAULT_INITIAL_CAPACITY,
                    "Small serialized stream should allocate <= 4 KiB initially, actual=" + stream.getMemoryCapacity());
            assertEquals("compact-payload", serializer.deserialize(stream, true));
        }

        byte[] encodedNull = serializer.serializeToBytes((Object) null);
        assertNull(serializer.deserializeFromBytes(encodedNull));

        DateTime dt = new DateTime(1711960245123L, TimeZone.getTimeZone("UTC"));
        byte[] encodedDt = serializer.serializeToBytes(dt);
        DateTime decodedDt = serializer.deserializeFromBytes(encodedDt);
        assertEquals(dt.getTime(), decodedDt.getTime());
        assertEquals(dt.getTimeZone().getID(), decodedDt.getTimeZone().getID());

        assertThrows(EOFException.class, () -> serializer.deserializeFromBytes(new byte[4]));
        assertThrows(StreamCorruptedException.class, () -> serializer.deserializeFromBytes(new byte[8]));
    }

    @Test
    void sharedFuryPoolReusesInstancesAcrossEphemeralThreads() throws Exception {
        FurySerializer serializer = new FurySerializer().allowPrefix("org.rx.test.poolcheck.serializer");
        FurySupport.FuryPool pool = serializer.furyPool();
        int before = pool.createdCount();
        AtomicReference<Throwable> error = new AtomicReference<>();
        for (int i = 0; i < 16; i++) {
            final int idx = i;
            Thread worker = new Thread(() -> {
                try {
                    byte[] bytes = serializer.serializeToBytes("ephemeral-" + idx);
                    assertEquals("ephemeral-" + idx, serializer.deserializeFromBytes(bytes));
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }, "fury-serializer-ephemeral-" + i);
            worker.start();
            worker.join(5000);
        }
        assertNull(error.get(), () -> "Worker failed: " + error.get());
        assertEquals(before + 1, pool.createdCount(), "Sequential ephemeral threads must reuse one pooled Fury instance");
    }
}
