package se.lublin.mumla.service;

import static org.junit.Assert.assertNotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Consumer;

import se.lublin.mumla.app.PocketLockKeyController;
import se.lublin.mumla.app.PocketLockKeys;

/**
 * Plays a recorded key log (src/test/resources/keylog) through everything between the log and what
 * the radio does: {@link KeyLogInterpreter}, {@link PttEventDebouncer}, the lock screen's
 * {@link PocketLockKeyController} and {@link PocketTheater}. Only the wiring that
 * {@link HardwareKeyBridge} and {@link MumlaService} do with Android is rebuilt here.
 *
 * <p>A recording has one "{@code <ms> <line>}" per line, in the order the log had them. Lines that
 * start with @ are what else happened: the system awake, its broadcast, a key the lock screen got.
 */
final class KeyLogReplay {
    private static final long START_MS = 1_000_000L;
    private static final String UNLOCK_KEY = "@key 20 down";

    /** What the radio did, as "ms action". */
    final List<String> actions = new ArrayList<>();
    boolean locked;

    private final PriorityQueue<Task> mTasks = new PriorityQueue<>();
    private long mNow = START_MS;
    private long mOrder;
    private long mMainBusyUntil;
    private boolean mLogdHoldsRepeats;
    private boolean mOwnLinesReachLogd = true;
    private final Map<String, String> mLastLine = new HashMap<>();
    private final Map<String, String> mHeldLine = new HashMap<>();
    private boolean mScreenOn;
    private Task mLockTimer;
    private Task mDarkenRetry;
    private Task mReplayTimer;
    private Screen mLockScreen;

    private static final class Task implements Comparable<Task> {
        final long at;
        final long order;
        final Runnable run;

        Task(long at, long order, Runnable run) {
            this.at = at;
            this.order = order;
            this.run = run;
        }

        @Override
        public int compareTo(Task o) {
            return at != o.at ? Long.compare(at, o.at) : Long.compare(order, o.order);
        }
    }

    private final PttEventDebouncer mPtt = new PttEventDebouncer(() -> mNow, PttEventDebouncer.DEFAULT_DEDUP_WINDOW_MS);

    private final PocketTheater mTheater = new PocketTheater(new PocketTheater.Host() {
        @Override public boolean isAllowed() { return true; }
        @Override public boolean write(boolean on) { return true; }
        @Override public void checkReader() { later(5, () -> logcat("Mumla key reader check 1")); }
        @Override public void turnScreenOff() {
            if (mScreenOn) did("screen off");
            mScreenOn = false;
        }
        @Override public boolean isScreenOn() { return mScreenOn; }
        @Override public void retryDarken() { mDarkenRetry = later(PocketTheater.RETRY_MS, () -> mTheater.onRetryDarken()); }
        @Override public void cancelRetry() { mTasks.remove(mDarkenRetry); }
    });

    private final KeyLogInterpreter mInterpreter = new KeyLogInterpreter(new KeyLogInterpreter.Output() {
        @Override public void onReaderAnswered() { onMain(mTheater::onReaderAnswered); }
        @Override public void onPttKeyLine() { }
        @Override public void onPttDown() {
            if (mPtt.shouldAcceptDown(PttEventDebouncer.Source.LOGCAT)) did("PTT down");
        }
        @Override public void onPttUp() {
            if (mPtt.isPressed() && mPtt.shouldAcceptUp(PttEventDebouncer.Source.LOGCAT)) did("PTT up");
        }
        @Override public void onPocketLock() { onMain(KeyLogReplay.this::lock); }
        @Override public boolean isPocketLocked() { return locked; }
        @Override public void keepAwake() { }
        @Override public void writeLogLine(String line) {
            if (!mOwnLinesReachLogd) return;
            logd("main", "own " + line);
            logd("system", "own " + line);
        }
        @Override public void startLockTimer() {
            cancelLockTimer();
            mLockTimer = later(HardwareKeyBridge.LOCK_HOLD_MS, KeyLogReplay.this::lock);
        }
        @Override public void cancelLockTimer() { mTasks.remove(mLockTimer); }
        @Override public void onPowerKeyPress() { onMain(mTheater::onPowerKey); }
        @Override public void onLockScreenKey(Consumer<PocketLockState.Screen> key) {
            onMain(() -> { if (locked) key.accept(mLockScreen); });
        }
        @Override public long uptimeMs() { return mNow; }
    });

    boolean isTimingLock() {
        return mTasks.contains(mLockTimer);
    }

    /** Locked and dark for a while already. */
    KeyLogReplay locked() {
        showLockScreen();
        mTheater.onReaderAnswered();
        mNow += 60_000L;
        return this;
    }

    /** The app's main thread gets to nothing in the first {@code ms}. */
    KeyLogReplay mainThreadBusyFor(long ms) {
        mMainBusyUntil = mNow + ms;
        return this;
    }

    /**
     * logd keeps a line that repeats the last one of its buffer until another one follows, and then
     * drops all repeats but the last.
     */
    KeyLogReplay logdHoldsRepeats() {
        mLogdHoldsRepeats = true;
        return this;
    }

    KeyLogReplay withoutOwnLines() {
        mOwnLinesReachLogd = false;
        return this;
    }

    KeyLogReplay play(String recording) {
        return play(read(recording));
    }

    KeyLogReplay play(List<String> lines) {
        long start = mNow;
        mStart = start;
        long at = start;
        for (String line : lines) {
            int space = line.indexOf(' ');
            at = Math.max(at, start + Long.parseLong(line.substring(0, space)));
            runUntil(at);
            String what = line.substring(space + 1);
            switch (what) {
                case "@wake" -> mScreenOn = true;
                case "@broadcast" -> onMain(mTheater::onScreenOn);
                case UNLOCK_KEY -> {
                    long pressedAt = mNow;
                    onMain(() -> { if (locked) mLockScreen.onDpadDownPress(pressedAt); });
                }
                default -> logd(what.startsWith("interceptKeyTq") ? "main" : "system", what);
            }
        }
        return this;
    }

    /** Nothing more is logged, for longer than any timer runs. */
    KeyLogReplay thenNothing() {
        runUntil(mNow + 5_000L);
        return this;
    }

    KeyLogReplay readerLost() {
        mInterpreter.onReaderLost();
        return this;
    }

    static List<String> read(String recording) {
        List<String> lines = new ArrayList<>();
        InputStream in = KeyLogReplay.class.getResourceAsStream("/keylog/" + recording + ".txt");
        assertNotNull(recording, in);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (!line.startsWith("#")) lines.add(line);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return lines;
    }

    private long mStart = START_MS;

    private void did(String action) {
        actions.add((mNow - mStart) + " " + action);
    }

    /** The actions without their times. */
    List<String> what() {
        List<String> what = new ArrayList<>();
        for (String action : actions) what.add(action.substring(action.indexOf(' ') + 1));
        return what;
    }

    private void logd(String buffer, String line) {
        if (!mLogdHoldsRepeats) {
            logcat(line);
            return;
        }
        if (line.equals(mLastLine.put(buffer, line))) {
            mHeldLine.put(buffer, line);
            return;
        }
        String held = mHeldLine.remove(buffer);
        if (held != null) logcat(held);
        logcat(line);
    }

    /** The app reads only the tag WindowManager, and so not its own lines. */
    private void logcat(String line) {
        if (!line.startsWith("own ")) mInterpreter.onLine(line, mNow);
    }

    private void lock() {
        if (locked) return; // as MumlaService.triggerPocketLock
        did("lock");
        showLockScreen();
    }

    private void showLockScreen() {
        locked = true;
        mLockScreen = new Screen(PocketLockKeys.create(new PocketLockKeyController.Callback() {
            @Override public void onAnnounceTime() { did("time"); }
            @Override public void onVolumeStep(int delta) { did(delta > 0 ? "volume +1" : "volume -1"); }
            @Override public void onUnlock() {
                did("unlock");
                locked = false;
                mTheater.onUnlocked();
            }
            @Override public void onReplay() { did("replay"); }
            @Override public void onUnlockProgress() { }
            @Override public void onUnlockBroken() { }
        }, () -> mNow));
        mTheater.onLocked();
    }

    /** Stands in for the lock screen's activity. */
    private final class Screen implements PocketLockState.Screen {
        private final PocketLockKeyController mKeys;

        Screen(PocketLockKeyController keys) { mKeys = keys; }

        @Override public boolean isActive() { return locked; }
        @Override public void onVolumeUpEvent(boolean isDown) { mKeys.onVolumeUpEvent(isDown, 0); }
        @Override public void onVolumeDownPress() {
            mKeys.onVolumeDownPress(false);
            mTasks.remove(mReplayTimer);
            mReplayTimer = later(PocketLockKeys.REPLAY_HOLD_MS, () -> {
                if (locked && this == mLockScreen) PocketLockKeys.volumeDownTimer(mKeys);
            });
        }
        @Override public void onVolumeDownRelease() { mKeys.onVolumeDownRelease(); }
        @Override public void onDpadDownPress(long at) { mKeys.onDpadDownPress(0, at); }
        @Override public void onDpadDownRelease(long pressedAt, long at) { mKeys.onDpadDownRelease(pressedAt, at); }
        @Override public void onOtherKeyPress(int keyCode) { mKeys.onOtherKeyPress(keyCode); }
    }

    private void onMain(Runnable task) {
        if (mNow >= mMainBusyUntil) task.run(); else later(mMainBusyUntil - mNow, task);
    }

    private Task later(long ms, Runnable run) {
        Task task = new Task(mNow + ms, mOrder++, run);
        mTasks.add(task);
        return task;
    }

    private void runUntil(long at) {
        while (!mTasks.isEmpty() && mTasks.peek().at <= at) {
            Task task = mTasks.remove();
            mNow = task.at;
            task.run.run();
        }
        mNow = at;
    }
}
