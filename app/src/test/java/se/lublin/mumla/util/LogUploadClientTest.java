package se.lublin.mumla.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import se.lublin.humla.protobuf.Mumble;

public class LogUploadClientTest {
    private static String gunzip(byte[] gz) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        return out.toString("UTF-8");
    }

    private static String randomText(int chars) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        Random r = new Random(42);
        StringBuilder sb = new StringBuilder(chars);
        for (int i = 0; i < chars; i++) {
            sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
            if (i % 80 == 79) sb.append('\n');
        }
        return sb.toString();
    }

    private static Mumble.RustpttLog ack(String id, String error) {
        Mumble.RustpttLog.Builder b = Mumble.RustpttLog.newBuilder()
                .setKind(Mumble.RustpttLog.Kind.ACK).setRequestId(id);
        if (error != null) b.setError(error);
        return b.build();
    }

    private static final class Fixture {
        final List<Mumble.RustpttLog> sent = new ArrayList<>();
        final List<String> results = new ArrayList<>();
        boolean connected = true;
        final LogUploadClient client = new LogUploadClient(m -> {
            if (!connected) return false;
            sent.add(m);
            return true;
        });

        LogUploadClient.Callback cb(String tag) {
            return err -> results.add(tag + ":" + err);
        }
    }

    @Test
    public void gzipTailFitsLimitAndKeepsEnd() throws Exception {
        String text = randomText(3 * 1024 * 1024);
        byte[] gz = LogUploadClient.gzipTail(text, LogUploadClient.MAX_GZ);
        assertNotNull(gz);
        assertTrue(gz.length <= LogUploadClient.MAX_GZ);
        String back = gunzip(gz);
        assertTrue(back.length() > 500 * 1024);
        assertTrue(text.endsWith(back));
    }

    @Test
    public void smallLogUnchanged() throws Exception {
        String text = "hello\nworld\n";
        byte[] gz = LogUploadClient.gzipTail(text, LogUploadClient.MAX_GZ);
        assertEquals(text, gunzip(gz));
    }

    @Test
    public void uploadSendsReasonAndRequestId() {
        Fixture f = new Fixture();
        byte[] gz = {1, 2, 3};
        f.client.upload("remote", gz, "req-7", f.cb("a"));
        assertEquals(1, f.sent.size());
        Mumble.RustpttLog m = f.sent.get(0);
        assertEquals(Mumble.RustpttLog.Kind.UPLOAD, m.getKind());
        assertEquals("remote", m.getReason());
        assertEquals("req-7", m.getRequestId());
        assertArrayEquals(gz, m.getData().toByteArray());
    }

    @Test
    public void ackCompletesInOrder() {
        Fixture f = new Fixture();
        f.client.upload("crash", new byte[]{1}, "", f.cb("a"));
        f.client.upload("manual", new byte[]{2}, "", f.cb("b"));
        // only one in flight at a time
        assertEquals(1, f.sent.size());
        f.client.onMessage(ack("", null));
        assertEquals(List.of("a:null"), f.results);
        assertEquals(2, f.sent.size());
        assertEquals("manual", f.sent.get(1).getReason());
        f.client.onMessage(ack("", null));
        assertEquals(List.of("a:null", "b:null"), f.results);
    }

    @Test
    public void ackErrorIsReported() {
        Fixture f = new Fixture();
        f.client.upload("crash", new byte[]{1}, "", f.cb("a"));
        f.client.onMessage(ack("", "rate limited"));
        assertEquals(List.of("a:rate limited"), f.results);
    }

    @Test
    public void disconnectFailsPending() {
        Fixture f = new Fixture();
        f.client.upload("crash", new byte[]{1}, "", f.cb("a"));
        f.client.upload("manual", new byte[]{2}, "", f.cb("b"));
        f.client.onDisconnected();
        assertEquals(List.of("a:disconnected", "b:disconnected"), f.results);
        // a late ACK after the disconnect is ignored
        f.client.onMessage(ack("", null));
        assertEquals(2, f.results.size());
    }

    @Test
    public void notConnectedFailsImmediately() {
        Fixture f = new Fixture();
        f.connected = false;
        f.client.upload("manual", new byte[]{1}, "", f.cb("a"));
        assertEquals(List.of("a:disconnected"), f.results);
    }

    @Test
    public void ackWithOtherRequestIdIsIgnored() {
        Fixture f = new Fixture();
        f.client.upload("remote", new byte[]{1}, "r1", f.cb("a"));
        f.client.onMessage(ack("other", null));
        assertTrue(f.results.isEmpty());
        f.client.onMessage(ack("r1", null));
        assertEquals(List.of("a:null"), f.results);
    }

    @Test
    public void nonAckKindsAreIgnored() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "", f.cb("a"));
        f.client.onMessage(Mumble.RustpttLog.newBuilder()
                .setKind(Mumble.RustpttLog.Kind.REQUEST).build());
        f.client.onMessage(Mumble.RustpttLog.getDefaultInstance());
        assertTrue(f.results.isEmpty());
    }

    @Test
    public void redactionMasksPasswords() {
        String out = RemoteLogUploader.redactSensitive("connect password=hunter2 \"password\":\"abc123\"");
        assertFalse(out.contains("hunter2"));
        assertFalse(out.contains("abc123"));
    }
}
