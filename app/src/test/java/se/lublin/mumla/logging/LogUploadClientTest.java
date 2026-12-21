package se.lublin.mumla.logging;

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
        final List<Long> delays = new ArrayList<>();
        final List<Runnable> tasks = new ArrayList<>();
        final LogUploadClient client = new LogUploadClient(m -> {
            if (!connected) return false;
            sent.add(m);
            return true;
        }, (task, delayMs) -> {
            tasks.add(task);
            delays.add(delayMs);
        });

        String lastId() {
            return sent.get(sent.size() - 1).getRequestId();
        }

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
        f.client.onMessage(ack(f.lastId(), null));
        assertEquals(List.of("a:null"), f.results);
        assertEquals(2, f.sent.size());
        assertEquals("manual", f.sent.get(1).getReason());
        f.client.onMessage(ack(f.lastId(), null));
        assertEquals(List.of("a:null", "b:null"), f.results);
    }

    @Test
    public void ackErrorIsReported() {
        Fixture f = new Fixture();
        f.client.upload("crash", new byte[]{1}, "", f.cb("a"));
        f.client.onMessage(ack(f.lastId(), "rate limited"));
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
        f.client.onMessage(ack(f.lastId(), null));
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
    public void ackTimeoutResendsInFlight() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "r1", f.cb("a"));
        assertEquals(1, f.tasks.size());
        assertEquals(60_000L, (long) f.delays.get(0));
        f.tasks.get(0).run();
        assertEquals(2, f.sent.size());
        assertEquals(f.sent.get(0).getRequestId(), f.sent.get(1).getRequestId());
        assertTrue(f.results.isEmpty());
    }

    @Test
    public void ackTimeoutGivesUpAfterThreeAttempts() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "ra", f.cb("a"));
        f.client.upload("manual", new byte[]{2}, "rb", f.cb("b"));
        for (int i = 0; i < LogUploadClient.MAX_ATTEMPTS; i++) {
            f.tasks.get(i).run();
        }
        assertEquals(List.of("a:" + LogUploadClient.ERR_TIMEOUT), f.results);
        assertEquals("rb", f.sent.get(f.sent.size() - 1).getRequestId());
        assertEquals(LogUploadClient.MAX_ATTEMPTS + 1, f.sent.size());
    }

    @Test
    public void staleTimeoutAfterAckIsIgnored() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "ra", f.cb("a"));
        f.client.onMessage(ack("ra", null));
        f.client.upload("manual", new byte[]{2}, "rb", f.cb("b"));
        int sentBefore = f.sent.size();
        f.tasks.get(0).run();
        assertEquals(sentBefore, f.sent.size());
        assertEquals(List.of("a:null"), f.results);
        f.client.onMessage(ack("rb", null));
        assertEquals(List.of("a:null", "b:null"), f.results);
    }

    @Test
    public void lateAckAfterResendCompletesOnce() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "", f.cb("a"));
        f.tasks.get(0).run();
        assertEquals(2, f.sent.size());
        String id = f.lastId();
        f.client.onMessage(ack(id, null));
        f.client.onMessage(ack(id, null));
        assertEquals(List.of("a:null"), f.results);
    }

    @Test
    public void duplicateAckOfResentItemDoesNotCompleteNext() {
        Fixture f = new Fixture();
        f.client.upload("manual", new byte[]{1}, "", f.cb("a"));
        String idA = f.lastId();
        f.tasks.get(0).run();
        f.client.upload("crash", new byte[]{2}, "", f.cb("b"));
        f.client.onMessage(ack(idA, null));
        assertEquals(List.of("a:null"), f.results);
        assertEquals(2, f.sent.size() - 1);
        assertTrue(!idA.isEmpty() && !idA.equals(f.lastId()));
        f.client.onMessage(ack(idA, null));
        assertEquals(List.of("a:null"), f.results);
        f.client.onMessage(ack(f.lastId(), null));
        assertEquals(List.of("a:null", "b:null"), f.results);
    }

    @Test
    public void ackTimeoutScalesWithPayload() {
        assertEquals(60_000L, LogUploadClient.ackTimeoutMs(0));
        assertEquals(60_000L, LogUploadClient.ackTimeoutMs(4095));
        assertEquals(61_000L, LogUploadClient.ackTimeoutMs(4096));
        assertEquals(285_000L, LogUploadClient.ackTimeoutMs(LogUploadClient.MAX_GZ));
    }

    @Test
    public void fullQueueDropsOldestNonCrash() {
        Fixture f = new Fixture();
        f.client.upload(RemoteLogUploader.REASON_CRASH, new byte[]{100}, "", f.cb("C0"));
        f.client.upload(RemoteLogUploader.REASON_CRASH, new byte[]{101}, "", f.cb("C1"));
        for (int i = 1; i <= 15; i++) {
            f.client.upload("manual", new byte[]{(byte) i}, "", f.cb("M" + i));
        }
        assertTrue(f.results.isEmpty());
        f.client.upload("manual", new byte[]{16}, "", f.cb("M16"));
        assertEquals(List.of("M1:" + LogUploadClient.ERR_QUEUE_FULL), f.results);
        for (int i = 0; i < 40; i++) {
            f.client.onMessage(ack(f.lastId(), null));
        }
        List<Integer> tags = new ArrayList<>();
        for (Mumble.RustpttLog m : f.sent) {
            tags.add((int) m.getData().toByteArray()[0]);
        }
        assertFalse(tags.contains(1));
        assertTrue(tags.contains(101));
        assertTrue(tags.contains(16));
    }

    @Test
    public void fullQueueOfCrashRejectsManual() {
        Fixture f = new Fixture();
        f.client.upload(RemoteLogUploader.REASON_CRASH, new byte[]{0}, "", f.cb("in"));
        for (int i = 0; i < LogUploadClient.MAX_QUEUED; i++) {
            f.client.upload(RemoteLogUploader.REASON_CRASH, new byte[]{(byte) (i + 1)}, "", f.cb("C" + i));
        }
        f.client.upload("manual", new byte[]{99}, "", f.cb("M"));
        assertEquals(List.of("M:" + LogUploadClient.ERR_QUEUE_FULL), f.results);
        for (int i = 0; i < 40; i++) {
            f.client.onMessage(ack(f.lastId(), null));
        }
        assertEquals(1 + LogUploadClient.MAX_QUEUED, f.sent.size());
    }

    @Test
    public void redactionMasksPasswords() {
        String out = RemoteLogUploader.redactSensitive("connect password=hunter2 \"password\":\"abc123\"");
        assertFalse(out.contains("hunter2"));
        assertFalse(out.contains("abc123"));
    }
}
