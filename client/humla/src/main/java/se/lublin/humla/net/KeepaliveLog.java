package se.lublin.humla.net;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Persistent keepalive trace used to measure the real heartbeat cadence while the phone sleeps.
 *
 * <p>Each ping records how much wall/elapsed time (includes deep sleep) and uptime (stops during
 * deep sleep) passed since the previous ping, so a stretched interval caused by the scheduler
 * being frozen in suspend is directly visible. Lines go to logcat (tag {@value #TAG}) and to
 * {@code files/keepalive.log}, which survives logcat rollover:
 * {@code adb shell run-as se.lublin.mumla cat files/keepalive.log}.
 */
public final class KeepaliveLog {
    public static final String TAG = "MumlaKeepalive";
    private static final String FILE_NAME = "keepalive.log";
    private static final long MAX_BYTES = 512 * 1024;

    private static volatile File sFile;
    private static volatile PowerManager sPowerManager;

    private static long sLastPingElapsedMs = -1L;
    private static long sLastPingUptimeMs = -1L;

    private KeepaliveLog() {
    }

    public static void init(Context context) {
        Context app = context.getApplicationContext();
        sFile = new File(app.getFilesDir(), FILE_NAME);
        sPowerManager = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
    }

    /**
     * One keepalive line from the Rust link ({@code LinkCallbacks.onLog} with keepalive = true).
     * {@code "PING <detail>"} gets the real and awake time since the previous tick prepended (so
     * a suspended device shows up as a late tick), {@code "SESSION <detail>"} restarts that gap
     * tracking; anything else is written as is.
     */
    public static void fromLink(String line) {
        if (line.startsWith("PING ")) {
            onPingTick(line.substring(5));
        } else if (line.startsWith("SESSION ")) {
            onSessionStart(line.substring(8));
        } else {
            write(line);
        }
    }

    private static synchronized void onPingTick(String detail) {
        long elapsed = SystemClock.elapsedRealtime();
        long uptime = SystemClock.uptimeMillis();
        String gap;
        if (sLastPingElapsedMs < 0) {
            gap = "first";
        } else {
            long realS = (elapsed - sLastPingElapsedMs) / 1000L;
            long awakeS = (uptime - sLastPingUptimeMs) / 1000L;
            gap = "real=" + realS + "s awake=" + awakeS + "s";
        }
        sLastPingElapsedMs = elapsed;
        sLastPingUptimeMs = uptime;
        write("PING " + gap + " " + detail);
    }

    /** Resets gap tracking so the first ping of a new session is not compared to the last one. */
    private static synchronized void onSessionStart(String detail) {
        sLastPingElapsedMs = -1L;
        sLastPingUptimeMs = -1L;
        write("SESSION " + detail);
    }

    public static void event(String detail) {
        write(detail);
    }

    private static void write(String msg) {
        String line = stamp() + " " + powerState() + " " + msg;
        Log.i(TAG, line);
        File file = sFile;
        if (file == null) {
            return;
        }
        synchronized (KeepaliveLog.class) {
            try {
                if (file.length() > MAX_BYTES) {
                    File old = new File(file.getPath() + ".1");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(old);
                }
                try (FileWriter w = new FileWriter(file, true)) {
                    w.write(line);
                    w.write('\n');
                }
            } catch (IOException e) {
                Log.w(TAG, "keepalive log write failed: " + e.getMessage());
            }
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static String powerState() {
        PowerManager pm = sPowerManager;
        if (pm == null) {
            return "[?]";
        }
        boolean screenOn = pm.isInteractive();
        boolean doze = android.os.Build.VERSION.SDK_INT >= 23 && pm.isDeviceIdleMode();
        return "[" + (screenOn ? "screen" : "dark") + (doze ? ",doze" : "") + "]";
    }
}
