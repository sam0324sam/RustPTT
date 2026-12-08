package se.lublin.mumla.util;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.Settings;

/**
 * Checks for newer Mumla APK builds via the user's NAS hub (<hubUrl>/latest & <hubUrl>/latest.apk),
 * downloads the APK in the background, verifies ZIP/APK header & optional SHA-256 integrity,
 * and launches the standard Android package installer.
 */
public final class AppUpdaterManager {
    private static final String TAG = "AppUpdaterManager";
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final long MIN_VALID_APK_BYTES = 1_000_000L;
    private static final long AUTO_CHECK_DELAY_MS = 20_000L;
    private static final long PROGRESS_NOTIFY_INTERVAL_MS = 350L;
    private static final long PUBLISH_TIME_SKEW_MS = 5 * 60 * 1000L;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    public enum State {
        IDLE,
        CHECKING,
        DOWNLOADING,
        VERIFYING
    }

    public interface UpdateCallback {
        void onStatus(@NonNull String message);
    }

    public interface UpdateListener {
        void onStateChanged(@NonNull State state, @NonNull String statusMessage);
    }

    private static final AtomicBoolean sChecking = new AtomicBoolean(false);
    private static final CopyOnWriteArraySet<UpdateListener> sListeners = new CopyOnWriteArraySet<>();
    private static volatile State sState = State.IDLE;
    private static volatile String sCurrentStatus = "";
    private static boolean sStartupScheduled = false;
    private static WeakReference<Toast> sActiveToastRef = new WeakReference<>(null);

    private AppUpdaterManager() {
    }

    public static void addListener(@NonNull UpdateListener listener) {
        sListeners.add(listener);
        final State snapshotState = sState;
        final String snapshotStatus = sCurrentStatus;
        AppExecutors.mainHandler().post(() -> listener.onStateChanged(snapshotState, snapshotStatus));
    }

    public static void removeListener(@NonNull UpdateListener listener) {
        sListeners.remove(listener);
    }

    /**
     * Schedules a single lightweight background check + pending crash upload + stale APK cleanup.
     */
    public static void scheduleStartupTasks(@NonNull Context context) {
        if (sStartupScheduled) {
            return;
        }
        sStartupScheduled = true;
        final Context appCtx = context.getApplicationContext();
        AppExecutors.io().execute(() -> cleanupStaleUpdateFiles(appCtx));
        AppExecutors.mainHandler().postDelayed(() -> {
            RemoteLogUploader.uploadPendingCrashIfAny(appCtx);
            Settings settings = Settings.getInstance(appCtx);
            if (settings.isAutoCheckUpdateEnabled() && !settings.getHubUrl().isEmpty()) {
                checkAndDownloadUpdate(appCtx, false, null);
            }
        }, AUTO_CHECK_DELAY_MS);
    }

    private static void cleanupStaleUpdateFiles(@NonNull Context context) {
        try {
            File[] dirs = new File[] {
                    context.getExternalCacheDir(),
                    context.getCacheDir()
            };
            for (File base : dirs) {
                if (base == null) continue;
                File updateDir = new File(base, "updates");
                if (!updateDir.exists() || !updateDir.isDirectory()) continue;
                File[] files = updateDir.listFiles();
                if (files == null) continue;
                long now = System.currentTimeMillis();
                for (File f : files) {
                    if (f.getName().endsWith(".tmp") || (now - f.lastModified() > 24 * 3600 * 1000L)) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    public static void checkAndDownloadUpdate(@NonNull Context context,
                                              boolean manualTrigger,
                                              @Nullable UpdateCallback callback) {
        final Context appCtx = context.getApplicationContext();
        final Settings settings = Settings.getInstance(appCtx);
        final String hubUrl = settings.getHubUrl();
        final String hubToken = settings.getHubToken();

        if (hubUrl.isEmpty()) {
            notifyUser(appCtx, manualTrigger, callback, "尚未設定更新伺服器 (hubUrl)");
            return;
        }
        if (!RemoteLogUploader.isNetworkAvailable(appCtx)) {
            notifyUser(appCtx, manualTrigger, callback, "目前無網路連線");
            return;
        }
        if (!sChecking.compareAndSet(false, true)) {
            String activeStatus = sCurrentStatus;
            if (activeStatus.isEmpty()) {
                activeStatus = "正在檢查更新中…";
            }
            notifyUser(appCtx, manualTrigger, callback, activeStatus);
            return;
        }

        updateState(State.CHECKING, "正在檢查新版本…");
        if (manualTrigger) {
            notifyUser(appCtx, true, callback, "正在檢查新版本…");
        }

        AppExecutors.io().execute(() -> {
            try {
                JSONObject meta = fetchJson(
                        HttpConnectionUtils.buildHubEndpoint(hubUrl, "/latest"), hubToken);
                String remoteSha = meta.optString("sha", "").trim();
                String expectedSha256 = meta.optString("sha256", "").trim().toLowerCase(Locale.US);
                long remotePublishedMs = meta.optLong("published_ms", 0L);

                if (remoteSha.isEmpty()) {
                    notifyUser(appCtx, manualTrigger, callback, "無法解析遠端版本資訊");
                    return;
                }

                boolean isSameSha = remoteSha.equalsIgnoreCase(BuildConfig.GIT_SHA);
                boolean isOlderOrSameTime = remotePublishedMs > 0
                        && remotePublishedMs <= (BuildConfig.TIMESTAMP + PUBLISH_TIME_SKEW_MS);

                if (isSameSha || isOlderOrSameTime) {
                    Log.i(TAG, "Already up to date: local=" + BuildConfig.GIT_SHA + ", remote=" + remoteSha);
                    notifyUser(appCtx, manualTrigger, callback, "目前已是最新版本 (" + BuildConfig.GIT_SHA + ")");
                    return;
                }

                Log.i(TAG, "New update found: local=" + BuildConfig.GIT_SHA + " -> remote=" + remoteSha);
                String startDownloadMsg = "發現新版 (" + remoteSha + ")，開始下載…";
                updateState(State.DOWNLOADING, startDownloadMsg);
                notifyUser(appCtx, true, callback, startDownloadMsg);

                File apkFile = downloadApk(
                        appCtx,
                        HttpConnectionUtils.buildHubEndpoint(hubUrl, "/latest.apk"),
                        hubToken,
                        remoteSha,
                        expectedSha256);
                if (apkFile == null) {
                    notifyUser(appCtx, true, callback, "APK 下載或驗證失敗");
                    return;
                }

                AppExecutors.mainHandler().post(() -> launchInstaller(appCtx, apkFile, callback));
            } catch (Exception e) {
                Log.w(TAG, "Update check failed", e);
                notifyUser(appCtx, manualTrigger, callback, "檢查更新失敗: " + e.getMessage());
            } finally {
                sChecking.set(false);
                updateState(State.IDLE, "");
            }
        });
    }

    private static JSONObject fetchJson(String urlStr, @Nullable String hubToken) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(CONNECT_TIMEOUT_MS);
            HttpConnectionUtils.applyHubToken(conn, hubToken);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                HttpConnectionUtils.drainResponseQuietly(conn, code);
                throw new IllegalStateException("HTTP " + code);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            return new JSONObject(sb.toString());
        } finally {
            HttpConnectionUtils.disconnectQuietly(conn);
        }
    }

    @Nullable
    private static File downloadApk(@NonNull Context context,
                                    @NonNull String apkUrl,
                                    @Nullable String hubToken,
                                    @NonNull String remoteSha,
                                    @Nullable String expectedSha256) throws Exception {
        File cacheBase = context.getExternalCacheDir();
        if (cacheBase == null) {
            cacheBase = context.getCacheDir();
        }
        File updateDir = new File(cacheBase, "updates");
        if (!updateDir.exists() && !updateDir.mkdirs()) {
            updateDir = new File(context.getCacheDir(), "updates");
            //noinspection ResultOfMethodCallIgnored
            updateDir.mkdirs();
        }

        File tmpFile = new File(updateDir, "mumla-update.apk.tmp");
        File finalFile = new File(updateDir, "mumla-update.apk");

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(apkUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            HttpConnectionUtils.applyHubToken(conn, hubToken);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                HttpConnectionUtils.drainResponseQuietly(conn, code);
                throw new IllegalStateException("APK HTTP " + code);
            }

            long contentLength = parseContentLength(conn);
            long total = 0;
            long lastNotifyMs = 0L;
            byte[] header = new byte[2];
            int headerRead = 0;
            MessageDigest sha256 = (expectedSha256 != null && !expectedSha256.isEmpty())
                    ? MessageDigest.getInstance("SHA-256") : null;

            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = is.read(buf)) != -1) {
                    if (headerRead < 2) {
                        for (int i = 0; i < n && headerRead < 2; i++) {
                            header[headerRead++] = buf[i];
                        }
                    }
                    if (sha256 != null) {
                        sha256.update(buf, 0, n);
                    }
                    fos.write(buf, 0, n);
                    total += n;

                    long now = System.currentTimeMillis();
                    if (now - lastNotifyMs >= PROGRESS_NOTIFY_INTERVAL_MS) {
                        lastNotifyMs = now;
                        updateState(State.DOWNLOADING,
                                formatDownloadProgress(remoteSha, total, contentLength));
                    }
                }
                fos.flush();
            }

            updateState(State.VERIFYING, "正在驗證安裝檔…");

            if (total < MIN_VALID_APK_BYTES || header[0] != 'P' || header[1] != 'K') {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                Log.w(TAG, "Downloaded APK failed header/size integrity check: bytes=" + total);
                return null;
            }

            if (sha256 != null) {
                String actualHash = toHex(sha256.digest());
                if (!actualHash.equalsIgnoreCase(expectedSha256)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    Log.w(TAG, "Downloaded APK SHA-256 mismatch: expected=" + expectedSha256 + ", actual=" + actualHash);
                    return null;
                }
            }

            if (finalFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                finalFile.delete();
            }
            if (!tmpFile.renameTo(finalFile)) {
                return tmpFile;
            }
            return finalFile;
        } finally {
            HttpConnectionUtils.disconnectQuietly(conn);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    private static long parseContentLength(@NonNull HttpURLConnection conn) {
        String header = conn.getHeaderField("Content-Length");
        if (header == null || header.trim().isEmpty()) {
            return -1L;
        }
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static String formatDownloadProgress(@NonNull String remoteSha,
                                                 long downloadedBytes,
                                                 long totalBytes) {
        double downloadedMb = downloadedBytes / (1024.0 * 1024.0);
        if (totalBytes > 0) {
            int percent = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
            double totalMb = totalBytes / (1024.0 * 1024.0);
            return String.format(Locale.US, "下載新版 (%s) %d%% (%.1f/%.1f MB)",
                    remoteSha, percent, downloadedMb, totalMb);
        }
        return String.format(Locale.US, "下載新版 (%s) %.1f MB…", remoteSha, downloadedMb);
    }

    private static void launchInstaller(@NonNull Context context,
                                        @NonNull File apkFile,
                                        @Nullable UpdateCallback callback) {
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    context,
                    BuildConfig.APPLICATION_ID + ".fileprovider",
                    apkFile);

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
            if (callback != null) {
                callback.onStatus("已開啟系統安裝介面");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch APK installer", e);
            showSingleToast(context, "無法開啟安裝器: " + e.getMessage(), Toast.LENGTH_LONG);
        }
    }

    private static void updateState(@NonNull State state, @NonNull String statusMessage) {
        sState = state;
        sCurrentStatus = statusMessage;
        AppExecutors.mainHandler().post(() -> {
            for (UpdateListener listener : sListeners) {
                listener.onStateChanged(state, statusMessage);
            }
        });
    }

    private static void notifyUser(@NonNull Context context,
                                   boolean showToast,
                                   @Nullable UpdateCallback callback,
                                   @NonNull String msg) {
        AppExecutors.mainHandler().post(() -> {
            if (callback != null) {
                callback.onStatus(msg);
            } else if (showToast) {
                showSingleToast(context, msg, Toast.LENGTH_SHORT);
            }
        });
    }

    private static void showSingleToast(@NonNull Context context, @NonNull String msg, int duration) {
        Toast prev = sActiveToastRef.get();
        if (prev != null) {
            prev.cancel();
        }
        Toast next = Toast.makeText(context.getApplicationContext(), msg, duration);
        sActiveToastRef = new WeakReference<>(next);
        next.show();
    }
}
