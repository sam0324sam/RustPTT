package se.lublin.mumla.util;

import android.content.Context;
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
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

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
 * Builds device diagnostic logs and hands crash, manual and server-requested uploads to a
 * {@link LogUploadClient}, which sends them over the Mumble connection.
 */
public final class RemoteLogUploader {
    private static final String TAG = "RemoteLogUploader";
    public static final String REASON_CRASH = "crash";
    public static final String REASON_MANUAL = "manual";
    public static final String REASON_REMOTE = "remote";
    private static final int MAX_LOGCAT_LINES = 800;
    private static final long LOGCAT_TIMEOUT_MS = 5_000L;
    private static final int MAX_LOGCAT_BYTES = 512 * 1024;

    private static final Pattern SENSITIVE_KV_PATTERN = Pattern.compile(
            "(?i)(X-Mumla-Token|Authorization|password|passwd|pwd|access_token|token)(\"?\\s*[:=]\\s*\"?)([^\\s\",;}\\]]+)(\"?)"
    );

    private static final AtomicBoolean sUploadingCrashes = new AtomicBoolean(false);
    private static volatile String sCachedUsername = null;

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

    /**
     * Queues every pending crash log for upload; a file is deleted only after the server ACKs it
     * without an error, otherwise it stays for the next sync. Safe to call repeatedly: a pass
     * already running is not doubled up. Files are read and compressed on a background thread.
     */
    public static void uploadPendingCrashIfAny(@NonNull Context context, @NonNull LogUploadClient client) {
        final Context appCtx = context.getApplicationContext();
        if (CrashLogHandler.getPendingCrashFiles(appCtx).isEmpty()) {
            return;
        }
        if (!sUploadingCrashes.compareAndSet(false, true)) {
            return;
        }
        AppExecutors.io().execute(() -> {
            List<File> files = CrashLogHandler.getPendingCrashFiles(appCtx);
            final AtomicInteger outstanding = new AtomicInteger(files.size() + 1);
            final Runnable finishOne = () -> {
                if (outstanding.decrementAndGet() == 0) {
                    sUploadingCrashes.set(false);
                }
            };
            for (File crashFile : files) {
                try {
                    String text = redactSensitive(new String(readAllBytes(crashFile), StandardCharsets.UTF_8));
                    byte[] gz = LogUploadClient.gzipTail(text, LogUploadClient.MAX_GZ);
                    if (gz == null) {
                        finishOne.run();
                        continue;
                    }
                    client.upload(REASON_CRASH, gz, "", error -> {
                        if (error == null) {
                            //noinspection ResultOfMethodCallIgnored
                            crashFile.delete();
                            Log.i(TAG, "Pending crash log uploaded and cleared: " + crashFile.getName());
                        } else {
                            Log.w(TAG, "Crash log " + crashFile.getName() + " kept: " + error);
                        }
                        finishOne.run();
                    });
                } catch (Exception e) {
                    Log.w(TAG, "Failed to prepare pending crash log: " + crashFile.getName(), e);
                    finishOne.run();
                }
            }
            finishOne.run();
        });
    }

    /**
     * Builds the diagnostic log and uploads it with the given reason ("manual" or "remote") on a
     * background thread. {@code callback} gets null on success or an error text; it may run on
     * any thread.
     */
    public static void uploadDiagnosticLogAsync(@NonNull Context context,
                                                @NonNull LogUploadClient client,
                                                @NonNull String reason,
                                                @Nullable String requestId,
                                                @Nullable LogUploadClient.Callback callback) {
        final Context appCtx = context.getApplicationContext();
        AppExecutors.io().execute(() -> {
            try {
                String payload = buildDiagnosticLog(appCtx, resolveUsername(appCtx));
                byte[] gz = LogUploadClient.gzipTail(payload, LogUploadClient.MAX_GZ);
                if (gz == null) {
                    if (callback != null) callback.done("too large");
                    return;
                }
                client.upload(reason, gz, requestId, callback != null ? callback : error -> { });
            } catch (Exception e) {
                Log.w(TAG, "Log upload (" + reason + ") failed", e);
                if (callback != null) callback.done(String.valueOf(e.getMessage()));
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
}
