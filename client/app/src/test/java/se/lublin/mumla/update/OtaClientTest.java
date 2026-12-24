package se.lublin.mumla.update;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.protobuf.ByteString;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import se.lublin.humla.protobuf.Mumble;

public class OtaClientTest {
    private static final int CURRENT = 100;
    private static final int CHUNK = 256 * 1024;
    private static final int APK_SIZE = 700_000;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final List<Mumble.RustpttOta> sent = new ArrayList<>();
    private final RecordingListener listener = new RecordingListener();
    private File dir;
    private byte[] apk;
    private String sha;
    private OtaClient client;

    private static final class RecordingListener implements OtaClient.Listener {
        final List<OtaClient.Info> infos = new ArrayList<>();
        final List<Boolean> newer = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        File ready;
        String readySha;
        long lastHave = -1;
        long lastSize = -1;

        @Override
        public void onInfo(OtaClient.Info i, boolean isNewer) {
            infos.add(i);
            newer.add(isNewer);
        }

        @Override
        public void onProgress(long have, long size) {
            lastHave = have;
            lastSize = size;
        }

        @Override
        public void onReady(File apk, String sha256) {
            ready = apk;
            readySha = sha256;
        }

        @Override
        public void onFailed(String reason) {
            failures.add(reason);
        }
    }

    @Before
    public void setUp() throws Exception {
        dir = new File(tmp.getRoot(), "updates");
        apk = new byte[APK_SIZE];
        new Random(42).nextBytes(apk);
        sha = sha256Hex(apk);
        client = new OtaClient(m -> sent.add(m), dir, CURRENT, listener, Runnable::run);
    }

    private static String sha256Hex(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : d) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }

    private OtaClient.Info info() {
        return new OtaClient.Info(CURRENT + 1, "1.2.3", sha, APK_SIZE);
    }

    private File part() {
        return new File(dir, "ota-" + sha + ".part");
    }

    private static Mumble.RustpttOta infoMsg(int versionCode, String sha, long size) {
        return Mumble.RustpttOta.newBuilder()
                .setKind(Mumble.RustpttOta.Kind.INFO)
                .setVersionCode(versionCode)
                .setVersionName("1.2.3")
                .setSha256(sha)
                .setSize(size)
                .build();
    }

    private static Mumble.RustpttOta dataMsg(long offset, byte[] src, int from, int to) {
        return Mumble.RustpttOta.newBuilder()
                .setKind(Mumble.RustpttOta.Kind.DATA)
                .setOffset(offset)
                .setData(ByteString.copyFrom(src, from, to - from))
                .build();
    }

    private static Mumble.RustpttOta errorMsg(String error) {
        return Mumble.RustpttOta.newBuilder()
                .setKind(Mumble.RustpttOta.Kind.ERROR)
                .setError(error)
                .build();
    }

    /** Streams the APK from {@code from} to the end in server-sized chunks, as one GET would. */
    private void streamFrom(int from) {
        for (int off = from; off < apk.length; off += CHUNK) {
            int end = Math.min(apk.length, off + CHUNK);
            client.onMessage(dataMsg(off, apk, off, end));
        }
    }

    private Mumble.RustpttOta onlySentGet() {
        assertEquals(1, sent.size());
        Mumble.RustpttOta get = sent.get(0);
        assertEquals(Mumble.RustpttOta.Kind.GET, get.getKind());
        assertEquals(sha, get.getSha256());
        return get;
    }

    private void writePart(int length) throws IOException {
        assertTrue(dir.mkdirs());
        try (FileOutputStream out = new FileOutputStream(part())) {
            out.write(apk, 0, length);
        }
    }

    private void assertReadyAndComplete() throws Exception {
        assertTrue(listener.failures.toString(), listener.failures.isEmpty());
        assertNotNull(listener.ready);
        assertEquals(sha, listener.readySha);
        byte[] got = Files.readAllBytes(listener.ready.toPath());
        assertArrayEquals(apk, got);
        assertEquals(sha, sha256Hex(got));
        assertFalse(part().exists());
    }

    @Test
    public void checkSendsCheck() {
        client.check();
        assertEquals(1, sent.size());
        assertEquals(Mumble.RustpttOta.Kind.CHECK, sent.get(0).getKind());
    }

    @Test
    public void newerVersionReported() {
        client.onMessage(infoMsg(CURRENT + 1, sha, APK_SIZE));
        client.onMessage(infoMsg(CURRENT, sha, APK_SIZE));

        assertEquals(2, listener.infos.size());
        assertEquals(Arrays.asList(true, false), listener.newer);
        OtaClient.Info first = listener.infos.get(0);
        assertEquals(CURRENT + 1, first.versionCode());
        assertEquals("1.2.3", first.versionName());
        assertEquals(sha, first.sha256());
        assertEquals(APK_SIZE, first.size());
    }

    @Test
    public void infoWithMalformedShaFails() {
        client.onMessage(infoMsg(CURRENT + 1, "../../xx", APK_SIZE));
        assertEquals(List.of(OtaClient.FAIL_BAD_SHA256), listener.failures);
        assertTrue(listener.infos.isEmpty());
        assertTrue(sent.isEmpty());
        assertFalse(dir.exists());
    }

    @Test
    public void downloadWithMalformedShaFails() {
        client.download(new OtaClient.Info(CURRENT + 1, "1.2.3", "ab/../" + sha.substring(6), APK_SIZE));
        assertEquals(List.of(OtaClient.FAIL_BAD_SHA256), listener.failures);
        assertTrue(listener.infos.isEmpty());
        assertTrue(sent.isEmpty());
        assertFalse(dir.exists());
    }

    @Test
    public void uppercaseShaStillAccepted() {
        client.onMessage(infoMsg(CURRENT + 1, sha.toUpperCase(Locale.US), APK_SIZE));
        assertTrue(listener.failures.isEmpty());
        assertEquals(sha, listener.infos.get(0).sha256());
        assertEquals(List.of(true), listener.newer);
    }

    @Test
    public void sizeZeroMeansNoUpdate() {
        client.onMessage(Mumble.RustpttOta.newBuilder()
                .setKind(Mumble.RustpttOta.Kind.INFO)
                .setSize(0)
                .build());

        assertEquals(1, listener.infos.size());
        assertEquals(0, listener.infos.get(0).size());
        assertEquals(Arrays.asList(false), listener.newer);
    }

    @Test
    public void downloadsAndVerifies() throws Exception {
        client.download(info());
        assertEquals(0, onlySentGet().getOffset());

        streamFrom(0);

        assertReadyAndComplete();
        assertEquals(APK_SIZE, listener.lastHave);
        assertEquals(APK_SIZE, listener.lastSize);
    }

    @Test
    public void resumesFromPartialFile() throws Exception {
        writePart(300_000);

        client.download(info());
        assertEquals(300_000, onlySentGet().getOffset());

        streamFrom(300_000);

        assertReadyAndComplete();
    }

    @Test
    public void fullPartVerifiesWithoutGet() throws Exception {
        writePart(APK_SIZE);

        client.download(info());

        // The server sends nothing for offset == size, so asking would hang forever.
        assertTrue(sent.isEmpty());
        assertReadyAndComplete();
    }

    @Test
    public void recheckDuringDownloadResumesFromPartSize() throws Exception {
        client.download(info());
        client.onMessage(dataMsg(0, apk, 0, CHUNK));
        assertEquals(CHUNK, part().length());
        // The stream stalls; the user presses the button again.
        sent.clear();

        client.check();
        client.onMessage(infoMsg(CURRENT + 1, sha, APK_SIZE));

        assertEquals(2, sent.size());
        assertEquals(Mumble.RustpttOta.Kind.CHECK, sent.get(0).getKind());
        Mumble.RustpttOta get = sent.get(1);
        assertEquals(Mumble.RustpttOta.Kind.GET, get.getKind());
        assertEquals(sha, get.getSha256());
        assertEquals(part().length(), get.getOffset());
        // Resuming is silent: no second download prompt.
        assertTrue(listener.infos.isEmpty());

        // A stale chunk from the replaced stream is dropped; the new stream completes the file.
        client.onMessage(dataMsg(0, apk, 0, CHUNK));
        assertEquals(CHUNK, part().length());
        streamFrom(CHUNK);

        assertReadyAndComplete();
    }

    @Test
    public void infoResumesExistingPartAfterReconnect() throws Exception {
        writePart(300_000);

        client.onMessage(infoMsg(CURRENT + 1, sha, APK_SIZE));

        assertEquals(300_000, onlySentGet().getOffset());
        assertTrue(listener.infos.isEmpty());
        streamFrom(300_000);
        assertReadyAndComplete();
    }

    @Test
    public void existingVerifiedApkIsReused() throws Exception {
        assertTrue(dir.mkdirs());
        File existing = new File(dir, "ota-" + sha + ".apk");
        Files.write(existing.toPath(), apk);

        client.download(info());

        assertTrue(sent.isEmpty());
        assertEquals(existing, listener.ready);
        assertEquals(sha, listener.readySha);
        assertTrue(listener.failures.isEmpty());
        assertArrayEquals(apk, Files.readAllBytes(existing.toPath()));
    }

    @Test
    public void corruptExistingApkIsDeletedAndDownloaded() throws Exception {
        assertTrue(dir.mkdirs());
        File existing = new File(dir, "ota-" + sha + ".apk");
        Files.write(existing.toPath(), new byte[] {1, 2, 3});

        client.download(info());

        assertEquals(0, onlySentGet().getOffset());
        assertFalse(existing.exists());
        streamFrom(0);
        assertReadyAndComplete();
    }

    @Test
    public void ignoresDataWithUnexpectedOffset() throws Exception {
        client.download(info());
        onlySentGet();

        byte[] junk = new byte[1000];
        Arrays.fill(junk, (byte) 0x5a);
        client.onMessage(dataMsg(100, junk, 0, junk.length));
        assertEquals(0, part().length());
        assertTrue(listener.failures.isEmpty());

        streamFrom(0);

        assertReadyAndComplete();
    }

    @Test
    public void badShaDeletesPart() {
        OtaClient.Info wrong = new OtaClient.Info(CURRENT + 1, "1.2.3",
                "00000000000000000000000000000000000000000000000000000000000000ff", APK_SIZE);
        File wrongPart = new File(dir, "ota-" + wrong.sha256() + ".part");

        client.download(wrong);
        streamFrom(0);

        assertEquals(Arrays.asList("bad sha256"), listener.failures);
        assertNull(listener.ready);
        assertFalse(wrongPart.exists());
    }

    @Test
    public void changedDeletesPartAndFails() {
        client.download(info());
        client.onMessage(dataMsg(0, apk, 0, CHUNK));
        assertEquals(CHUNK, part().length());

        client.onMessage(errorMsg("changed"));

        assertEquals(Arrays.asList("changed"), listener.failures);
        assertFalse(part().exists());
        assertNull(listener.ready);
    }

    @Test
    public void disconnectKeepsPart() {
        client.download(info());
        client.onMessage(dataMsg(0, apk, 0, CHUNK));

        client.onDisconnected();

        assertEquals(Arrays.asList("disconnected"), listener.failures);
        assertTrue(part().exists());
        assertEquals(CHUNK, part().length());

        // Late chunks from the dropped stream are not written.
        client.onMessage(dataMsg(CHUNK, apk, CHUNK, 2 * CHUNK));
        assertEquals(CHUNK, part().length());
    }
}
