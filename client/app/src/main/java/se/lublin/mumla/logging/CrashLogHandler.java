package se.lublin.mumla.logging;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.telemetry.TelemetryCodes;

/**
 * Persists fatal uncaught exceptions to internal storage without touching SQLite
 * (preventing secondary OOM/DB-lock crashes) and retains up to 5 rolling crash files
 * while preserving the earliest root-cause crash during crash loops.
 */
public final class CrashLogHandler implements Thread.UncaughtExceptionHandler {
    public static final String PENDING_CRASH_FILE = "pending_crash.log";
    public static final String CRASH_DIR_NAME = "crashes";
    public static final int MAX_RETAINED_CRASHES = 5;
    private static final int MAX_CRASH_BYTES = 64 * 1024;

    private final Context mAppContext;
    private final Thread.UncaughtExceptionHandler mPreviousHandler;

    private CrashLogHandler(@NonNull Context appContext, Thread.UncaughtExceptionHandler previous) {
        mAppContext = appContext;
        mPreviousHandler = previous;
    }

    public static void install(@NonNull Context context) {
        Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
        if (current instanceof CrashLogHandler) {
            return;
        }
        Thread.setDefaultUncaughtExceptionHandler(
                new CrashLogHandler(context.getApplicationContext(), current));
    }

    /**
     * Legacy single-file accessor retained for backwards compatibility.
     */
    @NonNull
    public static File getPendingCrashFile(@NonNull Context context) {
        return new File(context.getFilesDir(), PENDING_CRASH_FILE);
    }

    @NonNull
    public static File getCrashDir(@NonNull Context context) {
        return new File(context.getFilesDir(), CRASH_DIR_NAME);
    }

    /**
     * Returns all pending crash report files sorted oldest-first (including any legacy file).
     */
    @NonNull
    public static List<File> getPendingCrashFiles(@NonNull Context context) {
        List<File> result = new ArrayList<>();
        File legacy = getPendingCrashFile(context);
        if (legacy.exists() && legacy.isFile() && legacy.length() > 0) {
            result.add(legacy);
        }
        File dir = getCrashDir(context);
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles((d, name) -> name.startsWith("crash_") && name.endsWith(".log"));
            if (files != null && files.length > 0) {
                Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
                for (File f : files) {
                    if (f.isFile() && f.length() > 0) {
                        result.add(f);
                    }
                }
            }
        }
        return result;
    }

    @Override
    public void uncaughtException(@NonNull Thread t, @NonNull Throwable e) {
        try {
            StringWriter sw = new StringWriter(4096);
            PrintWriter pw = new PrintWriter(sw);
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
            pw.println("=== MUMLA FATAL CRASH REPORT ===");
            pw.println("Time: " + sdf.format(new Date()));
            pw.println("App: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.GIT_SHA + ")");
            pw.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL
                    + " (Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT + ")");
            // Never open SQLite inside uncaughtException; read in-memory/prefs cache only
            pw.println("User: " + RemoteLogUploader.getCachedUsername(mAppContext));
            pw.println("Thread: " + t.getName());
            pw.println();
            e.printStackTrace(pw);

            try {
                TelemetryStore telemetry = TelemetryStore.getInstance(mAppContext);
                telemetry.recordEvent(TelemetryCodes.EVENT_SYS_CRASH, 0, 0);
                pw.println();
                pw.print(telemetry.formatDiagnosticSummary(null));
            } catch (Throwable ignored) {
                // Never let telemetry formatting block crash persistence
            }
            pw.flush();

            byte[] bytes = sw.toString().getBytes(StandardCharsets.UTF_8);
            int len = Math.min(bytes.length, MAX_CRASH_BYTES);

            File dir = getCrashDir(mAppContext);
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }

            File outFile = createUniqueCrashFile(dir, System.currentTimeMillis());
            try (FileOutputStream fos = new FileOutputStream(outFile, false)) {
                fos.write(bytes, 0, len);
                fos.flush();
            }

            pruneCrashFiles(dir, MAX_RETAINED_CRASHES);
        } catch (Throwable ignored) {
            // Never throw inside uncaughtException
        } finally {
            if (mPreviousHandler != null) {
                mPreviousHandler.uncaughtException(t, e);
            }
        }
    }

    private static File createUniqueCrashFile(@NonNull File dir, long tsMs) {
        File candidate = new File(dir, "crash_" + tsMs + ".log");
        int seq = 1;
        while (candidate.exists() && seq < 100) {
            candidate = new File(dir, "crash_" + tsMs + "_" + seq + ".log");
            seq++;
        }
        return candidate;
    }

    /**
     * Retains at most {@code maxFiles} crash logs while preserving index 0 (earliest root-cause crash)
     * and the {@code maxFiles - 1} newest crashes.
     */
    static void pruneCrashFiles(@NonNull File dir, int maxFiles) {
        File[] files = dir.listFiles((d, name) -> name.startsWith("crash_") && name.endsWith(".log"));
        if (files == null || files.length <= maxFiles || maxFiles < 2) {
            return;
        }
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
        int toRemove = files.length - maxFiles;
        // Delete starting at index 1 so index 0 (original root cause) is preserved
        for (int i = 1; i <= toRemove && i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }
}
