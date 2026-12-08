package se.lublin.mumla.util;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import se.lublin.humla.IHumlaSession;
import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.Server;
import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.service.BatteryMonitor;
import se.lublin.mumla.service.GpsBeaconManager;
import se.lublin.mumla.service.MumlaService;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Uploads compressed device diagnostic logs or pending crash reports to the user's NAS hub
 * (POST <hubUrl>/log).
 */
public final class RemoteLogUploader {
    private static final String TAG = "RemoteLogUploader";
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_LOGCAT_LINES = 800;
    private static final long LOGCAT_TIMEOUT_MS = 5_000L;
    private static final int MAX_LOGCAT_BYTES = 512 * 1024;

    private static final Pattern SENSITIVE_KV_PATTERN = Pattern.compile(
            "(?i)(X-Mumla-Token|Authorization|hubToken|hub_token|password|passwd|pwd|access_token|token)(\"?\\s*[:=]\\s*\"?)([^\\s\",;}\\]]+)(\"?)"
    );

    private static final AtomicBoolean sUploadingCrashes = new AtomicBoolean(false);
    private static volatile String sCachedUsername = null;

    public interface UploadCallback {
        void onResult(boolean success, @NonNull String message);
    }

    private RemoteLogUploader() {
    }

    /**
     * Updates the in-memory and SharedPreferences username cache so CrashLogHandler
     * never needs to open SQLite during a crash.
     */
    public static void cacheUsername(@Nullable Context context, @Nullable String username) {
        if (username == null) return;
        String trimmed = username.trim();
        if (trimmed.isEmpty()) return;
        sCachedUsername = trimmed;
        if (context != null) {
            try {
                Settings.getInstance(context).setCachedUsername(trimmed);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Crash-safe username lookup that NEVER touches SQLite.
     */
    @NonNull
    public static String getCachedUsername(@Nullable Context context) {
        String mem = sCachedUsername;
        if (mem != null && !mem.isEmpty()) {
            return mem;
        }
        if (context != null) {
            try {
                Settings settings = Settings.getInstance(context);
                String prefCached = settings.getCachedUsername();
                if (!prefCached.isEmpty()) {
                    sCachedUsername = prefCached;
                    return prefCached;
                }
                String def = settings.getDefaultUsername();
                if (def != null && !def.trim().isEmpty()) {
                    return def.trim();
                }
            } catch (Exception ignored) {
            }
        }
        return "Mumla_User";
    }

    public static void uploadPendingCrashIfAny(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        final List<File> crashFiles = CrashLogHandler.getPendingCrashFiles(appCtx);
        if (crashFiles.isEmpty()) {
            return;
        }
        final Settings settings = Settings.getInstance(appCtx);
        final String hubUrl = settings.getHubUrl();
        if (hubUrl.isEmpty() || !isNetworkAvailable(appCtx)) {
            return;
        }
        if (!sUploadingCrashes.compareAndSet(false, true)) {
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                String username = resolveUsername(appCtx);
                String token = settings.getHubToken();
                for (File crashFile : CrashLogHandler.getPendingCrashFiles(appCtx)) {
                    if (!crashFile.exists() || crashFile.length() == 0) {
                        continue;
                    }
                    try {
                        byte[] content = readAllBytes(crashFile);
                        boolean ok = postGzipLog(hubUrl, token, username, "crash", content);
                        if (ok) {
                            //noinspection ResultOfMethodCallIgnored
                            crashFile.delete();
                            Log.i(TAG, "Pending crash log uploaded and cleared: " + crashFile.getName());
                        } else {
                            // Stop retrying remaining files until next connectivity event
                            break;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to upload pending crash log: " + crashFile.getName(), e);
                        break;
                    }
                }
            } finally {
                sUploadingCrashes.set(false);
            }
        });
    }

    public static void uploadRecentLogsAsync(@NonNull Context context, @Nullable UploadCallback callback) {
        final Context appCtx = context.getApplicationContext();
        final Settings settings = Settings.getInstance(appCtx);
        final String hubUrl = settings.getHubUrl();
        if (hubUrl.isEmpty()) {
            deliver(callback, false, "未設定中繼伺服器 (hubUrl)");
            return;
        }
        if (!isNetworkAvailable(appCtx)) {
            deliver(callback, false, "目前無網路連線");
            return;
        }

        AppExecutors.io().execute(() -> {
            try {
                String username = resolveUsername(appCtx);
                String payload = buildDiagnosticLog(appCtx, username);
                boolean ok = postGzipLog(
                        hubUrl,
                        settings.getHubToken(),
                        username,
                        "manual",
                        payload.getBytes(StandardCharsets.UTF_8));
                if (ok) {
                    deliver(callback, true, "除錯日誌已上傳");
                } else {
                    TelemetryStore.getInstance(appCtx).recordEvent(TelemetryStore.EVENT_SYS_HUB_FAIL, 0, 1);
                    deliver(callback, false, "上傳失敗，請檢查 hubUrl / hubToken");
                }
            } catch (Exception e) {
                Log.w(TAG, "Manual log upload failed", e);
                TelemetryStore.getInstance(appCtx).recordEvent(TelemetryStore.EVENT_SYS_HUB_FAIL, 0, 2);
                deliver(callback, false, "上傳失敗: " + e.getMessage());
            }
        });
    }

    private static String buildDiagnosticLog(@NonNull Context context, @NonNull String username) {
        StringBuilder sb = new StringBuilder(32 * 1024);
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
        DisplayMetrics dm = context.getResources().getDisplayMetrics();

        sb.append("=== MUMLA DIAGNOSTIC LOG ===\n");
        sb.append("Time: ").append(sdf.format(new Date())).append('\n');
        sb.append("App: ").append(BuildConfig.VERSION_NAME)
                .append(" | sha=").append(BuildConfig.GIT_SHA)
                .append(" | ts=").append(BuildConfig.TIMESTAMP).append('\n');
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE)
                .append(" / SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Display: ").append(dm.widthPixels).append('x').append(dm.heightPixels)
                .append(" @").append(dm.densityDpi).append("dpi")
                .append(" | clarity=").append(DisplayClarityHelper.isClarityModeEnabled(context)).append('\n');
        BatteryMonitor.Snapshot bat = BatteryMonitor.readSnapshot(context);
        if (bat != null) {
            sb.append("Battery: ").append(bat.percent).append("% (").append(bat.voltageMv).append("mV, charging=")
                    .append(bat.isCharging).append(")\n");
        } else {
            sb.append("Battery: -1%\n");
        }
        int myPid = android.os.Process.myPid();
        sb.append("User: ").append(username).append(" (pid=").append(myPid).append(")\n\n");

        HumlaCoreMetrics coreMetrics = snapshotCoreMetrics();
        sb.append(TelemetryStore.getInstance(context).formatDiagnosticSummary(coreMetrics));

        int[] byteBudget = new int[] { MAX_LOGCAT_BYTES };

        sb.append("\n--- CRASH BUFFER LOGCAT ---\n");
        appendLogcat(sb, byteBudget, "logcat", "-b", "crash", "-d", "-v", "time", "-t", "200");

        sb.append("\n--- MUMLA PROCESS LOGCAT (PID ").append(myPid).append(") ---\n");
        appendLogcat(sb, byteBudget, "logcat", "-d", "-v", "time", "--pid=" + myPid, "-t", String.valueOf(MAX_LOGCAT_LINES));

        sb.append("\n--- RECENT SYSTEM LOGCAT ---\n");
        appendLogcat(sb, byteBudget, "logcat", "-d", "-v", "time", "-t", "500");

        return sb.toString();
    }

    @Nullable
    private static HumlaCoreMetrics snapshotCoreMetrics() {
        try {
            MumlaService service = MumlaService.getInstance();
            if (service != null && service.isConnected()) {
                IHumlaSession session = service.HumlaSession();
                if (session != null) {
                    return session.getCoreMetricsSnapshot();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void appendLogcat(@NonNull StringBuilder sb,
                                     @NonNull int[] remainingBytes,
                                     @NonNull String... command) {
        if (remainingBytes[0] <= 0) {
            sb.append("(logcat truncated: 512KB cap reached)\n");
            return;
        }
        Process proc = null;
        ScheduledFuture<?> killer = null;
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        try {
            proc = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            final Process startedProc = proc;
            killer = AppExecutors.scheduled().schedule(() -> {
                timedOut.set(true);
                destroyProcess(startedProc);
            }, LOGCAT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String safeLine = redactSensitive(line);
                    int lineBytes = safeLine.length() + 1;
                    if (lineBytes > remainingBytes[0]) {
                        sb.append("(logcat truncated at 512KB limit)\n");
                        remainingBytes[0] = 0;
                        break;
                    }
                    sb.append(safeLine).append('\n');
                    remainingBytes[0] -= lineBytes;
                }
            }
            if (timedOut.get()) {
                sb.append("(logcat timed out after 5s)\n");
            }
        } catch (Exception e) {
            if (timedOut.get()) {
                sb.append("(logcat timed out after 5s)\n");
            } else {
                sb.append("(logcat read error: ").append(e.getMessage()).append(")\n");
            }
        } finally {
            if (killer != null) {
                killer.cancel(false);
            }
            destroyProcess(proc);
        }
    }

    private static void destroyProcess(@Nullable Process proc) {
        if (proc == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.destroyForcibly();
            } else {
                proc.destroy();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Redacts sensitive credentials (tokens, passwords, auth headers) before uploading logs.
     */
    @NonNull
    static String redactSensitive(@Nullable String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        return SENSITIVE_KV_PATTERN.matcher(line).replaceAll("$1$2[REDACTED]$4");
    }

    /**
     * Resolves the best available device/user identifier for log headers and filenames,
     * caching the result in memory and SharedPreferences to avoid repeated SQLite reads.
     */
    @NonNull
    public static String resolveUsername(@NonNull Context context) {
        try {
            String active = GpsBeaconManager.getInstance(context).getConnectedUserName();
            if (active != null && !active.trim().isEmpty()
                    && !"WalkieTalkie".equals(active.trim())
                    && !"Mumla_User".equals(active.trim())) {
                cacheUsername(context, active);
                return active.trim();
            }
        } catch (Exception ignored) {
        }

        String cached = sCachedUsername;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }

        String defaultName = "";
        try {
            Settings settings = Settings.getInstance(context);
            String prefCached = settings.getCachedUsername();
            if (!prefCached.isEmpty()) {
                sCachedUsername = prefCached;
                return prefCached;
            }
            defaultName = settings.getDefaultUsername();
            if (defaultName == null) defaultName = "";
        } catch (Exception ignored) {
        }

        try {
            MumlaSQLiteDatabase db = MumlaSQLiteDatabase.getInstance(context);
            List<Server> servers = db.getServers();
            String firstNonEmpty = null;
            if (servers != null) {
                for (Server server : servers) {
                    if (server == null || server.getUsername() == null) continue;
                    String u = server.getUsername().trim();
                    if (u.isEmpty()) continue;
                    if (firstNonEmpty == null) {
                        firstNonEmpty = u;
                    }
                    if (!u.equals(defaultName) && !"Mumla_User".equals(u)) {
                        cacheUsername(context, u);
                        return u;
                    }
                }
            }
            if (firstNonEmpty != null) {
                cacheUsername(context, firstNonEmpty);
                return firstNonEmpty;
            }
        } catch (Exception ignored) {
        }

        String fallback = !defaultName.trim().isEmpty() ? defaultName.trim() : "Mumla_User";
        cacheUsername(context, fallback);
        return fallback;
    }

    private static boolean postGzipLog(@NonNull String hubBaseUrl,
                                       @NonNull String hubToken,
                                       @NonNull String username,
                                       @NonNull String reason,
                                       @NonNull byte[] rawBytes) throws Exception {
        String endpoint = HttpConnectionUtils.buildHubEndpoint(hubBaseUrl, "/log");
        byte[] gzBytes = gzip(rawBytes);

        String deviceTag = Build.MODEL + "_" + username;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            conn.setRequestProperty("Content-Encoding", "gzip");
            conn.setRequestProperty("X-Device-Name", sanitizeHeader(deviceTag));
            conn.setRequestProperty("X-App-Version", sanitizeHeader(BuildConfig.GIT_SHA));
            conn.setRequestProperty("X-Log-Reason", sanitizeHeader(reason));
            HttpConnectionUtils.applyHubToken(conn, hubToken);
            conn.setFixedLengthStreamingMode(gzBytes.length);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(gzBytes);
                os.flush();
            }

            int code = conn.getResponseCode();
            HttpConnectionUtils.drainResponseQuietly(conn, code);
            if (code >= 200 && code < 300) {
                return true;
            }
            Log.w(TAG, "Hub log upload returned HTTP " + code);
            return false;
        } finally {
            HttpConnectionUtils.disconnectQuietly(conn);
        }
    }

    private static byte[] gzip(byte[] input) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(input.length, 32 * 1024));
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            gzos.write(input);
        }
        return baos.toByteArray();
    }

    private static byte[] readAllBytes(File file) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(file.length(), 65536));
        try (InputStream is = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    public static boolean isNetworkAvailable(@NonNull Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                NetworkInfo active = cm.getActiveNetworkInfo();
                return active != null && active.isConnected();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitizeHeader(String val) {
        if (val == null) return "unknown";
        return val.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static void deliver(@Nullable UploadCallback callback, boolean success, @NonNull String message) {
        if (callback == null) return;
        AppExecutors.mainHandler().post(() -> callback.onResult(success, message));
    }
}
