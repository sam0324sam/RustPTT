package se.lublin.mumla.service;

import android.Manifest;
import android.annotation.SuppressLint;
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
import java.util.concurrent.atomic.AtomicInteger;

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
    private static final long HEALTHY_RUN_RESET_MS = 30_000L;
    /** Keeps the CPU up to handle a key, and the ones that follow it, while the screen stays off. */
    private static final long KEY_WAKE_LOCK_MS = 3_000L;
    /** As long as the firmware's own long press. */
    static final long LOCK_HOLD_MS = 1_000L;

    public interface Callback {
        void onPttDown(@NonNull PttEventDebouncer.Source source);
        void onPttUp(@NonNull PttEventDebouncer.Source source);
        void onPocketLockTriggered();
        boolean isPocketLocked();
        void onPocketVolDownPress();
        void onPocketVolDownRelease();
        void onPocketVolUpEvent(boolean isDown);
        /** @param pressUptimeMs when the line was read, on the clock of {@code KeyEvent.getEventTime} */
        void onPocketDpadDownPress(long pressUptimeMs);
        /** @param pressUptimeMs as given to {@link #onPocketDpadDownPress} for this press */
        void onPocketDpadDownRelease(long pressUptimeMs, long releaseUptimeMs);
        /** The system wakes up for it, and only later broadcasts that the screen is on. */
        void onPocketPowerKeyPress();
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
    private final KeyLogInterpreter mInterpreter = new KeyLogInterpreter(new KeyOutput(), new LockKeyHold.Timer() {
        @Override
        public void start() {
            mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
            cancel();
            mUiHandler.postDelayed(mLockHeldRunnable, LOCK_HOLD_MS);
        }

        @Override
        public void cancel() {
            mUiHandler.removeCallbacks(mLockHeldRunnable);
        }
    });
    private final Runnable mLockHeldRunnable;
    private final Runnable mVolDownPressRunnable;
    private final Runnable mVolDownReleaseRunnable;
    private final Runnable mVolUpDownRunnable;
    private final Runnable mVolUpUpRunnable;
    private final Runnable mPowerPressRunnable;
    private final Runnable mPttKeyLineRunnable;

    private final PowerManager.WakeLock mKeyWakeLock;
    private final AtomicInteger mChecks = new AtomicInteger();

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
        mLockHeldRunnable = mCallback::onPocketLockTriggered; // its own: cancelling must not drop the other
        mVolDownPressRunnable = mCallback::onPocketVolDownPress;
        mVolDownReleaseRunnable = mCallback::onPocketVolDownRelease;
        mVolUpDownRunnable = () -> mCallback.onPocketVolUpEvent(true);
        mVolUpUpRunnable = () -> mCallback.onPocketVolUpEvent(false);
        mPowerPressRunnable = mCallback::onPocketPowerKeyPress;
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

                mInterpreter.onReaderStarted();

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (mRunning && (line = reader.readLine()) != null) {
                        mInterpreter.onLine(line, SystemClock.elapsedRealtime());
                    }
                }
            } catch (Exception e) {
                if (!mRunning) {
                    break;
                }
                Log.w(TAG, "Logcat monitor error: " + e.getMessage());
            } finally {
                mInterpreter.onReaderLost();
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

    /** Hands each key to the thread that acts on it. */
    private final class KeyOutput implements KeyLogInterpreter.Output {
        private long mDpadPressUptimeMs; // reader thread only

        @Override
        public void onReaderAnswered() {
            mCallback.onReaderAnswered();
        }

        @Override
        public void onPttKeyLine() {
            mPttHandler.postAtFrontOfQueue(mPttKeyLineRunnable);
        }

        @Override
        public void onPttDown() {
            mPttHandler.post(mTalkDownRunnable);
        }

        @Override
        public void onPttUp() {
            mPttHandler.post(mTalkUpRunnable);
        }

        @Override
        public void onPocketLock() {
            mUiHandler.post(mPocketLockRunnable);
        }

        @Override
        public boolean isPocketLocked() {
            return mCallback.isPocketLocked();
        }

        @Override
        public void keepAwake() {
            mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
        }

        @Override
        public void writeLogLine(String line) {
            Log.d(TAG, line);
            writeSystemLogLine(line);
        }

        @Override
        public void onVolumeDownPress() {
            mUiHandler.post(mVolDownPressRunnable);
        }

        @Override
        public void onVolumeDownRelease() {
            mUiHandler.post(mVolDownReleaseRunnable);
        }

        @Override
        public void onVolumeUpEvent(boolean isDown) {
            mUiHandler.post(isDown ? mVolUpDownRunnable : mVolUpUpRunnable);
        }

        @Override
        public void onDpadDownPress() {
            long pressUptimeMs = SystemClock.uptimeMillis();
            mDpadPressUptimeMs = pressUptimeMs;
            mUiHandler.post(() -> mCallback.onPocketDpadDownPress(pressUptimeMs));
        }

        @Override
        public void onDpadDownRelease() {
            long pressUptimeMs = mDpadPressUptimeMs;
            long releaseUptimeMs = SystemClock.uptimeMillis();
            mUiHandler.post(() -> mCallback.onPocketDpadDownRelease(pressUptimeMs, releaseUptimeMs));
        }

        @Override
        public void onPowerKeyPress() {
            // On the main thread on purpose: while that hangs, the key lights the screen.
            mUiHandler.post(mPowerPressRunnable);
        }

        @Override
        public void onOtherKeyPress(int keyCode) {
            mUiHandler.post(() -> mCallback.onPocketOtherKeyPress(keyCode));
        }
    }

    /** Writes a line for the reader to find; see {@link Callback#onReaderAnswered}. */
    void checkReader() {
        mKeyWakeLock.acquire(KEY_WAKE_LOCK_MS);
        // Numbered: logd holds back a line that repeats the one before.
        Log.d("WindowManager", KeyLogInterpreter.CHECK_LINE + " " + mChecks.incrementAndGet());
    }

    /**
     * True when a PTT-down broadcast now can only be a late copy of a press that already ended with
     * the screen off. No PTT-up broadcast would follow it, so it must not start a transmission. A
     * new press comes through the log anyway.
     */
    boolean isLateBroadcast() {
        return mInterpreter.isLateBroadcast(SystemClock.elapsedRealtime());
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

    /** The firmware's own key lines go to the system log. {@link Log} has no public way to write there. */
    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
    private static void writeSystemLogLine(String line) {
        try {
            Log.class.getDeclaredMethod("println_native", int.class, int.class, String.class, String.class)
                    .invoke(null, 3 /* LOG_ID_SYSTEM */, Log.DEBUG, TAG, line);
        } catch (ReflectiveOperationException e) {
            Log.w(TAG, "Cannot write to the system log", e);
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
