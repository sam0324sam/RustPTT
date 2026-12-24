package se.lublin.mumla.update;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import se.lublin.humla.protobuf.Mumble;

/**
 * Downloads APK updates over the Mumble TCP connection (RustpttOta, message type 101).
 *
 * <p>CHECK asks the server what it offers; one GET(sha256, offset) makes the server stream every
 * DATA chunk from offset to the end. Chunks go straight into {@code ota-<sha256>.part} in append
 * mode, so the APK is never held in memory and a later GET resumes from the file size. The server
 * sends no completion message: the download is complete when the file reaches the offered size.
 *
 * <p>Every public method only queues work on one serial executor, which owns all state, file I/O
 * and hashing. Listener callbacks run on that executor.
 */
public final class OtaClient {
    private static final String TAG = "OtaClient";

    public static final String FAIL_UNAVAILABLE = "unavailable";
    public static final String FAIL_CHANGED = "changed";
    public static final String FAIL_BAD_SHA256 = "bad sha256";
    public static final String FAIL_DISCONNECTED = "disconnected";
    public static final String FAIL_IO = "io";

    private static final String SERVER_UNAVAILABLE = "unavailable";
    private static final String SERVER_CHANGED = "changed";

    public interface Sender {
        /** @return false when the message could not be sent (not connected). */
        boolean send(Mumble.RustpttOta m);
    }

    public interface Listener {
        void onInfo(Info i, boolean newer);

        void onProgress(long have, long size);

        /** @param sha256 of {@code apk}, checked just now */
        void onReady(File apk, String sha256);

        void onFailed(String reason);
    }

    /** What the server offers; {@code size == 0} means nothing is on offer. */
    public record Info(int versionCode, String versionName, String sha256, long size) {
    }

    private final Sender mSender;
    private final File mDir;
    private final int mCurrentVersionCode;
    private final Listener mListener;
    private final Executor mExecutor;

    // Owned by the executor thread.
    private Info mTarget;
    private File mPart;
    private FileOutputStream mOut;
    private long mHave;

    public OtaClient(Sender sender, File dir, int currentVersionCode, Listener l) {
        this(sender, dir, currentVersionCode, l, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MumlaOta");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }));
    }

    /** @param executor must run tasks one at a time, in order. */
    public OtaClient(Sender sender, File dir, int currentVersionCode, Listener l, Executor executor) {
        mSender = sender;
        mDir = dir;
        mCurrentVersionCode = currentVersionCode;
        mListener = l;
        mExecutor = executor;
    }

    public void check() {
        mExecutor.execute(() -> {
            Mumble.RustpttOta check = Mumble.RustpttOta.newBuilder()
                    .setKind(Mumble.RustpttOta.Kind.CHECK)
                    .build();
            if (!mSender.send(check)) {
                mListener.onFailed(FAIL_DISCONNECTED);
            }
        });
    }

    /** Starts or resumes downloading {@code i}; an existing {@code ota-<sha>.part} is resumed from its size. */
    public void download(Info i) {
        mExecutor.execute(() -> startDownload(i));
    }

    public void onMessage(Mumble.RustpttOta m) {
        mExecutor.execute(() -> handle(m));
    }

    /** The connection dropped: the running download stops, its {@code .part} stays for resuming. */
    public void onDisconnected() {
        mExecutor.execute(() -> {
            if (mTarget != null) {
                endDownload();
                mListener.onFailed(FAIL_DISCONNECTED);
            }
        });
    }

    private void handle(Mumble.RustpttOta m) {
        switch (m.getKind()) {
            case INFO:
                handleInfo(m);
                break;
            case DATA:
                handleData(m);
                break;
            case ERROR:
                handleError(m.getError());
                break;
            default:
                // KIND_UNSPECIFIED, unknown values and client-bound kinds are ignored.
                break;
        }
    }

    private void handleInfo(Mumble.RustpttOta m) {
        Info info = new Info(m.getVersionCode(), m.getVersionName(),
                m.getSha256().toLowerCase(Locale.US), m.getSize());
        if (!info.sha256().isEmpty() && !isValidSha256(info.sha256())) {
            Log.w(TAG, "INFO with malformed sha256, ignoring");
            mListener.onFailed(FAIL_BAD_SHA256);
            return;
        }
        boolean offered = info.size() > 0 && !info.sha256().isEmpty();
        boolean newer = offered && info.versionCode() > mCurrentVersionCode;
        if (newer && partFile(info.sha256()).exists()) {
            // The user already chose this version: a download is running (maybe stalled) or was
            // cut off. Ask again from the .part size; the server replaces its old stream and the
            // offset check drops that stream's stale chunks.
            Log.i(TAG, "INFO for the .part in progress, resuming " + info.sha256());
            startDownload(info);
            return;
        }
        mListener.onInfo(info, newer);
    }

    /** @param lowerHex already lower-cased; the sha becomes part of file names, so it must be plain hex. */
    static boolean isValidSha256(String lowerHex) {
        if (lowerHex == null || lowerHex.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = lowerHex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private File partFile(String sha) {
        return new File(mDir, "ota-" + sha + ".part");
    }

    private File apkFile(String sha) {
        return new File(mDir, "ota-" + sha + ".apk");
    }

    /** Hands over an APK verified earlier (e.g. the user cancelled the installer). */
    private boolean reuseVerifiedApk(Info info, String sha) {
        File apk = apkFile(sha);
        if (!apk.isFile()) {
            return false;
        }
        String actual;
        try {
            actual = sha256Hex(apk);
        } catch (IOException e) {
            Log.w(TAG, "Cannot hash " + apk.getName(), e);
            actual = "";
        }
        if (!actual.equals(sha)) {
            Log.w(TAG, "Discarding " + apk.getName() + ": SHA-256 " + actual);
            deleteQuietly(apk);
            return false;
        }
        Log.i(TAG, "Reusing verified " + apk.getName());
        mListener.onProgress(info.size(), info.size());
        mListener.onReady(apk, sha);
        return true;
    }

    private void startDownload(Info info) {
        endDownload();
        String sha = info.sha256().toLowerCase(Locale.US);
        if (info.size() <= 0 || sha.isEmpty()) {
            mListener.onFailed(FAIL_UNAVAILABLE);
            return;
        }
        if (!isValidSha256(sha)) {
            mListener.onFailed(FAIL_BAD_SHA256);
            return;
        }
        if (!mDir.isDirectory() && !mDir.mkdirs()) {
            Log.w(TAG, "Cannot create " + mDir);
            mListener.onFailed(FAIL_IO);
            return;
        }
        if (reuseVerifiedApk(info, sha)) {
            return;
        }
        File part = partFile(sha);
        long have = part.length(); // 0 when missing
        if (have > info.size()) {
            Log.w(TAG, "Discarding oversized " + part.getName() + ": " + have + " > " + info.size());
            deleteQuietly(part);
            have = 0;
        }
        mTarget = info;
        mPart = part;
        mHave = have;
        mListener.onProgress(have, info.size());
        if (have == info.size()) {
            // The server sends nothing for offset == size, so verify what we already have.
            finishDownload();
            return;
        }
        try {
            mOut = new FileOutputStream(part, true);
        } catch (IOException e) {
            Log.w(TAG, "Cannot open " + part.getName(), e);
            endDownload();
            mListener.onFailed(FAIL_IO);
            return;
        }
        Mumble.RustpttOta get = Mumble.RustpttOta.newBuilder()
                .setKind(Mumble.RustpttOta.Kind.GET)
                .setSha256(sha)
                .setOffset(have)
                .build();
        Log.i(TAG, "GET " + sha + " from " + have + "/" + info.size());
        if (!mSender.send(get)) {
            endDownload();
            mListener.onFailed(FAIL_DISCONNECTED);
        }
    }

    private void handleData(Mumble.RustpttOta m) {
        if (mTarget == null || mOut == null) {
            return;
        }
        if (m.getOffset() != mHave) {
            // A chunk from a replaced or dropped stream; the stream we asked for continues at mHave.
            Log.w(TAG, "Ignoring DATA at " + m.getOffset() + ", expected " + mHave);
            return;
        }
        int n = m.getData().size();
        if (n == 0) {
            return;
        }
        try {
            m.getData().writeTo(mOut);
        } catch (IOException e) {
            Log.w(TAG, "Write failed at " + mHave, e);
            endDownload();
            mListener.onFailed(FAIL_IO);
            return;
        }
        mHave += n;
        mListener.onProgress(mHave, mTarget.size());
        if (mHave >= mTarget.size()) {
            finishDownload();
        }
    }

    private void handleError(String error) {
        if (mTarget == null) {
            return;
        }
        File part = mPart;
        endDownload();
        Log.w(TAG, "Server error: " + error);
        if (SERVER_UNAVAILABLE.equals(error)) {
            mListener.onFailed(FAIL_UNAVAILABLE);
        } else {
            // "changed": the offer moved on. "bad offset": our .part does not match the offer.
            // Either way the partial file is useless; the user has to check again.
            deleteQuietly(part);
            mListener.onFailed(FAIL_CHANGED);
        }
    }

    /** Closes the .part, hashes it from disk and hands over the verified APK. */
    private void finishDownload() {
        Info info = mTarget;
        File part = mPart;
        endDownload();
        String actual;
        try {
            actual = sha256Hex(part);
        } catch (IOException e) {
            Log.w(TAG, "Cannot hash " + part.getName(), e);
            mListener.onFailed(FAIL_IO);
            return;
        }
        String expected = info.sha256().toLowerCase(Locale.US);
        if (!actual.equals(expected)) {
            Log.w(TAG, "SHA-256 mismatch: expected " + expected + ", got " + actual);
            deleteQuietly(part);
            mListener.onFailed(FAIL_BAD_SHA256);
            return;
        }
        File apk = apkFile(expected);
        deleteQuietly(apk);
        if (!part.renameTo(apk)) {
            Log.w(TAG, "Cannot rename " + part.getName() + " to " + apk.getName());
            mListener.onFailed(FAIL_IO);
            return;
        }
        mListener.onReady(apk, expected);
    }

    /** Forgets the running download and closes its file; the .part itself stays. */
    private void endDownload() {
        if (mOut != null) {
            try {
                mOut.close();
            } catch (IOException e) {
                Log.w(TAG, "Close failed", e);
            }
        }
        mOut = null;
        mTarget = null;
        mPart = null;
        mHave = 0;
    }

    private static String sha256Hex(File f) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] buf = new byte[32 * 1024];
        try (InputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return hex(digest.digest());
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists() && !f.delete()) {
            Log.w(TAG, "Cannot delete " + f);
        }
    }
}
