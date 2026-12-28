package org.rx.net.transport.core.multiplex;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class MultiplexStreamResetTest {
    @Test
    void normalCloseResetSkipsStackTraceWhileErrorResetPreservesIt() {
        MultiplexStreamChannel.StreamResetException normal =
                new MultiplexStreamChannel.StreamResetException(19, 0);
        assertTrue(normal instanceof IOException);
        assertEquals("Native v4 stream 19 reset: code=0", normal.getMessage());
        assertEquals(19, normal.streamId());
        assertEquals(0, normal.reasonCode());
        assertTrue(normal.isNormalClose());
        assertTrue(MultiplexStreamChannel.isNormalStreamReset(normal));
        assertEquals(0, normal.getStackTrace().length, "Normal code=0 reset should not capture stack trace");

        MultiplexStreamChannel.StreamResetException error =
                new MultiplexStreamChannel.StreamResetException(23, 2);
        assertEquals("Native v4 stream 23 reset: code=2", error.getMessage());
        assertEquals(23, error.streamId());
        assertEquals(2, error.reasonCode());
        assertFalse(error.isNormalClose());
        assertFalse(MultiplexStreamChannel.isNormalStreamReset(error));
        assertTrue(error.getStackTrace().length > 0, "Non-zero reset should keep stack trace for diagnostics");

        assertFalse(MultiplexStreamChannel.isNormalStreamReset(new IOException("other")));
        assertFalse(MultiplexStreamChannel.isNormalStreamReset(null));
    }
}
