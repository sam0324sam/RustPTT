package se.lublin.mumla.service;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Decoupled hardware key bridge for PoC walkie-talkies (e.g., Anysecu G393) that expose
 * PTT, F4 pocket-lock, and sleep-state volume/dpad keys via WindowManager logcat output.
 *
 * Safeguards:
 * - Starts only when {@link Manifest.permission#READ_LOGS} is granted (zero overhead on regular phones).
 * - Unified exponential backoff (1s -> 2s -> 5s -> 30s) on both EOF and exceptions, disabling after
 *   repeated consecutive failures to prevent 0ms CPU fork storms.
 * - Runs at {@link Thread#NORM_PRIORITY} so audio threads are never preempted on low-end CPUs.
 * - Uses {@code volatile Process} and bounded {@code waitFor} cleanup to prevent zombie processes.
 */
public final class HardwareKeyBridge {
    private static final String TAG = "HardwareKeyBridge";
    private static final long[] BACKOFF_DELAYS_MS = { 1000L, 2000L, 5000L, 30_000L };
    private static final int MAX_CONSECUTIVE_FAILURES = 8;
    /** Our own line under the tag we read: seeing it proves that the key lines come through too. */
    private static final String CHECK_LINE = "Mumla key reader check";
    private static final long HEALTHY_RUN_RESET_MS = 30_000L;
    /** Keeps the CPU up to handle a key, and the ones that follow it, while the screen stays off. */
    private static final long KEY_WAKE_LOCK_MS = 3_000L;
    /** A vendor broadcast this soon after a release seen in the log is a late copy of that press. */
    private static final long LATE_BROADCAST_MS = 1_000L;

    public interface Callback {
        void onPttDown(@NonNull PttEventDebouncer.Source source);
        void onPttUp(@NonNull PttEventDebouncer.Source source);
        void onPocketLockTriggered();
        boolean isPocketLocked();
        void onPocketVolDownPress();
        void onPocketVolUpEvent(boolean isDown);
        /** @param pressUptimeMs when the line was read, on the clock of {@code KeyEvent.getEventTime} */
        void onPocketDpadDownPress(long pressUptimeMs);
        void onPocketOtherKeyPress(int keyCode);

        /** The log is being read. Reader thread, as the next two. */
        void onReaderStarted();

        /** The line of {@link #checkReader} came through. */
        void onReaderAnswered();

        /** The log cannot be read any more; {@link #onReaderStarted} follows if it can again. */
        void onReaderLost();

        /**
         * WindowManager logged the PTT key ({@link PttKeyPrewarm#PTT_KEYCODE}) before the vendor's
         * down/up broadcast. Logged for both down and up: a hint only, see {@link PttKeyPrewarm}.
         */
        default void onPttKeyLine() {
        }
    }

    private final Context mAppContext;
    private final Handler mUiHandler;
    /** PTT down/up and key lines go here, never through the main looper. */
    private final Handler mPttHandler;
    private final Callback mCallback;

    // Pre-allocated Runnables for zero-allocation logcat dispatch
    private final Runnable mTalkDownRunnable;
    private final Runnable mTalkUpRunnable;
    private final Runnable mPocketLockRunnable;
    private final Runnable mVolDownPressRunnable;
    private final Runnable mVolUpDownRunnable;
    private final Runnable mVolUpUpRunnable;
    private final Runnable mPttKeyLineRunnable;

    private final PowerManager.WakeLock mKeyWakeLock;
    private final SleepPttTracker mPttTracker = new SleepPttTracker(); // reader thread only
    private int mSleepKeyLines; // reader thread only
    private volatile long mSleepReleaseMs = -LATE_BROADCAST_MS;

    private Thread mLogcatThread;
    private volatile boolean mRunning = false;
    private volatile Process mLogcatProcess;

    /**
     * @param uiHandler  pocket-lock key events (main thread)
     * @param pttHandler PTT down/up and PTT key lines
     */
    public HardwareKeyBridge(@NonNull Context context,
                             @NonNull Handler uiHandler,
                             @NonNull Handler pttHandler,
                             @NonNull Callback callback) {
        mAppContext = context.getApplicationContext();
        mUiHandler = uiHandler;
        mPttHandler = pttHandler;
        mCallback = callback;
        PowerManager pm = (PowerManager) mAppContext.getSystemService(Context.POWER_SERVICE);
        mKeyWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:PocketKeys");
        mKeyWakeLock.setReferenceCounted(false);

        mTalkDownRunnable = () -> mCallback.onPttDown(PttEventDebouncer.Source.LOGCAT);
        mTalkUpRunnable = () -> mCallback.onPttUp(PttEventDebouncer.Source.LOGCAT);
        mPocketLockRunnable = mCallback::onPocketLockTriggered;
        mVolDownPressRunnable = mCallback::onPocketVolDownPress;
        mVolUpDownRunnable = () -> mCallback.onPocketVolUpEvent(true);
        mVolUpUpRunnable = () -> mCallback.onPocketVolUpEvent(false);
        mPttKeyLineRunnable = mCallback::onPttKeyLine;
    }

    public synchronized void start() {
        if (mRunning) {
            return;
        }
        if (ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.READ_LOGS)
                != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "READ_LOGS not granted; skipping WindowManager logcat hardware key monitor.");
            return;
        }

        mRunning = true;
        mLogcatThread = new Thread(this::runMonitorLoop, "MumlaLogcatMonitor");
        mLogcatThread.setPriority(Thread.NORM_PRIORITY);
        mLogcatThread.setDaemon(true);
        mLogcatThread.start();
    }

    public synchronized void stop() {
        mRunning = false;
        Process proc = mLogcatProcess;
        mLogcatProcess = null;
        destroyProcessQuietly(proc);
        if (mLogcatThread != null) {
            mLogcatThread.interrupt();
            mLogcatThread = null;
        }
    }

    private void runMonitorLoop() {
        int consecutiveFailures = 0;
        while (mRunning) {
            Process proc = null;
            long startedAtMs = SystemClock.elapsedRealtime();
            try {
                proc = Runtime.getRuntime().exec(new String[]{
                        "logcat", "-b", "system", "-b", "main", "-T", "1", "-v", "raw", "-s", "WindowManager:D"
                });
                mLogcatProcess = proc;
                mCallback.onReaderStarted();

                boolean sleepVolUpDown = false;
                long sleepVolUpDownMs = 0L;
                boolean sleepDpadDownActive = false;
                long sleepDpadDownMs = 0L;

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (mRunning && (line = reader.readLine()) != null) {
                        if (line.contains(CHECK_LINE)) {
                            mCallback.onReaderAnswered();
                            continue;
                        }
                        if (PttKeyPrewarm.isPttKeyLine(line)) {
                            // Not exclusive: the same line still feeds the checks below.
                            mPttHandler.postAtFrontOfQueue(mPttKeyLineRunnable);
                        }
                        trackSleepRelease(line);
                        if (line.contains("unipro.hotkey.ptt.down")) {
                            mPttHandler.post(mTalkDownRunnable);
                            if (mPttTracker.onDown()) {
                                releaseSeenInLog();
                            }
                        } else if (line.contains("unipro.hotkey.ptt.up")) {
                            mPttTracker.onUp();
                            mPttHandler.post(mTalkUpRunnable);
                        } else if (line.contains("MSG_KEY_F4_LONG_PRESS_TIMEOUT")) {
                            mUiHandler.post(mPocketLockRunnable);
                        } else if (mCallback.isPocketLocked() && line.contains("unipro.hotkey.p3.down")) {
                            mUiHandler.post(mVolDownPressRunnable);
                        } else if (line.contains("interactive=true")) {
                            sleepVolUpDown = false;
                            sleepDpadDownActive = false;
                        } else if (mCallback.isPocketLocked()
                                && line.contains("interceptKeyTq keycode=")
                                && line.contains("interactive=false")) {
                            int kc = parseInterceptKeyCode(line);
                            long now = SystemClock.elapsedRealtime();
                            mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
                            if (kc == 24) {
                                if (!sleepVolUpDown || (now - sleepVolUpDownMs > 3000L)) {
                                    sleepVolUpDown = true;
                                    sleepVolUpDownMs = now;
                                    mUiHandler.post(mVolUpDownRunnable);
                                } else {
                                    sleepVolUpDown = false;
                                    mUiHandler.post(mVolUpUpRunnable);
                                }
                            } else if (kc == 20) {
                                if (!sleepDpadDownActive || (now - sleepDpadDownMs > 1500L)) {
                                    sleepDpadDownActive = true;
                                    sleepDpadDownMs = now;
                                    final long pressUptimeMs = SystemClock.uptimeMillis();
                                    mUiHandler.post(() -> mCallback.onPocketDpadDownPress(pressUptimeMs));
                                } else {
                                    sleepDpadDownActive = false;
                                }
                            } else if (kc > 0 && kc != 134 && kc != 25 && kc != 26) {
                                final int otherKey = kc;
                                mUiHandler.post(() -> mCallback.onPocketOtherKeyPress(otherKey));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                if (!mRunning) {
                    break;
                }
                Log.w(TAG, "Logcat monitor error: " + e.getMessage());
            } finally {
                if (mPttTracker.onReaderLost()) {
                    Log.w(TAG, "Key log lost during a PTT press: ending it");
                    mPttHandler.post(mTalkUpRunnable);
                }
                mCallback.onReaderLost();
                destroyProcessQuietly(proc);
                if (mLogcatProcess == proc) {
                    mLogcatProcess = null;
                }
            }

            if (!mRunning) {
                break;
            }

            long runDurationMs = SystemClock.elapsedRealtime() - startedAtMs;
            if (runDurationMs >= HEALTHY_RUN_RESET_MS) {
                consecutiveFailures = 1;
            } else {
                consecutiveFailures++;
            }

            TelemetryStore telemetry = TelemetryStore.getInstance(mAppContext);
            telemetry.incrementCounter(TelemetryCodes.LOGCAT_MONITOR_RESTART_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_KEY_MONITOR_RESTART, consecutiveFailures, (int) Math.min(Integer.MAX_VALUE, runDurationMs));

            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                Log.w(TAG, "Logcat monitor exited " + consecutiveFailures
                        + " times in a row; disabling to protect CPU/battery.");
                mRunning = false;
                break;
            }

            long delayMs = BACKOFF_DELAYS_MS[Math.min(consecutiveFailures - 1, BACKOFF_DELAYS_MS.length - 1)];
            Log.w(TAG, "Logcat monitor exited after " + runDurationMs + "ms (failure #"
                    + consecutiveFailures + "); restarting in " + delayMs + "ms.");
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    /** Writes a line for the reader to find; see {@link Callback#onReaderAnswered}. */
    void checkReader() {
        mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
        Log.d("WindowManager", CHECK_LINE);
    }

    /** Ends the press at its release line: with the screen off no "ptt.up" follows. */
    private void trackSleepRelease(String line) {
        if (!line.contains("interceptKeyTq keycode=")) {
            return;
        }
        int keyCode = parseInterceptKeyCode(line);
        boolean interactive = !line.contains("interactive=false");
        if (!interactive) {
            // logd holds back the third identical line in a row, and with the screen off a key's
            // lines are all the same: 5 quick presses would arrive as 2. Our line comes between.
            Log.d(TAG, "Key " + keyCode + " with the screen off, line " + ++mSleepKeyLines);
        }
        if (!interactive && SleepPttTracker.isPttKey(keyCode)) {
            mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
        }
        if (mPttTracker.onKeyLine(keyCode, interactive, SystemClock.elapsedRealtime())) {
            releaseSeenInLog();
        }
    }

    private void releaseSeenInLog() {
        mSleepReleaseMs = SystemClock.elapsedRealtime();
        mPttHandler.post(mTalkUpRunnable);
    }

    /**
     * True when a PTT-down broadcast now can only be a late copy of a press that already ended with
     * the screen off. No PTT-up broadcast would follow it, so it must not start a transmission. A
     * new press comes through the log anyway.
     */
    boolean isLateBroadcast() {
        return SystemClock.elapsedRealtime() - mSleepReleaseMs < LATE_BROADCAST_MS;
    }

    static int parseInterceptKeyCode(String line) {
        if (line == null) return -1;
        int idx = line.indexOf("keycode=");
        if (idx < 0) return -1;
        int start = idx + 8;
        int end = start;
        while (end < line.length() && Character.isDigit(line.charAt(end))) {
            end++;
        }
        if (end == start) return -1;
        try {
            return Integer.parseInt(line.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void destroyProcessQuietly(Process proc) {
        if (proc == null) return;
        try { proc.getInputStream().close(); } catch (Exception ignored) {}
        try { proc.getErrorStream().close(); } catch (Exception ignored) {}
        try { proc.getOutputStream().close(); } catch (Exception ignored) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.destroyForcibly();
                proc.waitFor(500L, TimeUnit.MILLISECONDS);
            } else {
                proc.destroy();
            }
        } catch (Exception ignored) {}
    }
}
