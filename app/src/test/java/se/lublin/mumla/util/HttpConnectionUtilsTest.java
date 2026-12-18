package se.lublin.mumla.util;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HttpConnectionUtilsTest {

    @Test
    public void drainResponseQuietly_drainsAndClosesInputStreamOn2xx() throws Exception {
        byte[] payload = "{\"status\":\"ok\",\"saved\":1}".getBytes(StandardCharsets.UTF_8);
        TrackingInputStream input = new TrackingInputStream(payload);
        TrackingInputStream error = new TrackingInputStream("err".getBytes(StandardCharsets.UTF_8));
        StubHttpURLConnection conn = new StubHttpURLConnection(input, error);

        HttpConnectionUtils.drainResponseQuietly(conn, HttpURLConnection.HTTP_OK);

        assertEquals(payload.length, input.bytesRead);
        assertTrue(input.closed);
        assertFalse(error.closed);
        assertEquals(0, error.bytesRead);
    }

    @Test
    public void drainResponseQuietly_drainsAndClosesErrorStreamOn4xxAnd5xx() throws Exception {
        byte[] errorPayload = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
        TrackingInputStream input = new TrackingInputStream("ok".getBytes(StandardCharsets.UTF_8));
        TrackingInputStream error = new TrackingInputStream(errorPayload);
        StubHttpURLConnection conn = new StubHttpURLConnection(input, error);

        HttpConnectionUtils.drainResponseQuietly(conn, HttpURLConnection.HTTP_UNAUTHORIZED);

        assertEquals(errorPayload.length, error.bytesRead);
        assertTrue(error.closed);
        assertFalse(input.closed);
        assertEquals(0, input.bytesRead);
    }

    @Test
    public void drainResponseQuietly_capsDrainAtMaxBytesAndStillCloses() throws Exception {
        byte[] largePayload = new byte[HttpConnectionUtils.MAX_DRAIN_BYTES * 3];
        TrackingInputStream input = new TrackingInputStream(largePayload);
        StubHttpURLConnection conn = new StubHttpURLConnection(input, null);

        HttpConnectionUtils.drainResponseQuietly(conn, HttpURLConnection.HTTP_OK);

        assertEquals(HttpConnectionUtils.MAX_DRAIN_BYTES, input.bytesRead);
        assertTrue(input.closed);
    }

    @Test
    public void drainResponseQuietly_handlesNullConnectionAndNullStreams() throws Exception {
        HttpConnectionUtils.drainResponseQuietly(null, HttpURLConnection.HTTP_OK);
        StubHttpURLConnection conn = new StubHttpURLConnection(null, null);
        HttpConnectionUtils.drainResponseQuietly(conn, HttpURLConnection.HTTP_NO_CONTENT);
        HttpConnectionUtils.drainResponseQuietly(conn, HttpURLConnection.HTTP_INTERNAL_ERROR);
    }

    @Test
    public void disconnectQuietly_invokesDisconnectAndIgnoresNull() throws Exception {
        HttpConnectionUtils.disconnectQuietly(null);
        StubHttpURLConnection conn = new StubHttpURLConnection(null, null);
        HttpConnectionUtils.disconnectQuietly(conn);
        assertTrue(conn.disconnected);
    }

    private static final class TrackingInputStream extends ByteArrayInputStream {
        int bytesRead = 0;
        boolean closed = false;

        TrackingInputStream(byte[] buf) {
            super(buf);
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            int n = super.read(b, off, len);
            if (n > 0) {
                bytesRead += n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static final class StubHttpURLConnection extends HttpURLConnection {
        private final InputStream inputStream;
        private final InputStream errorStream;
        boolean disconnected = false;

        StubHttpURLConnection(InputStream inputStream, InputStream errorStream) throws Exception {
            super(new URL("https://example.invalid/"));
            this.inputStream = inputStream;
            this.errorStream = errorStream;
        }

        @Override
        public InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public InputStream getErrorStream() {
            return errorStream;
        }

        @Override
        public void disconnect() {
            disconnected = true;
        }

        @Override
        public boolean usingProxy() {
            return false;
        }

        @Override
        public void connect() {}
    }
}
