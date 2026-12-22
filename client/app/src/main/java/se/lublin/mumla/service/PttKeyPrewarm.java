package se.lublin.mumla.service;

/**
 * Speculative pre-warm on the system's own PTT key log line.
 *
 * <p>On the Anysecu G393 WindowManager logs {@code interceptKeyTq keycode=131 ...} as soon as
 * the PTT key arrives. With the screen off the vendor then waits ~47 ms for the screen to wake
 * before it sends {@code unipro.hotkey.ptt.down}, so reacting to the key line lets the speaker
 * path power up that much earlier. The line carries no down/up flag (it is logged for both),
 * so a line is only a hint: it is ignored while the key is held and right after a release
 * (the key-up line may be read after the up broadcast), and a pre-warm that no press
 * confirms within {@link #PREWARM_TIMEOUT_MS} simply lapses. The pre-warm itself must stay
 * silent; nothing is granted or sent until the real press.
 *
 * <p>Pure state, no Android; times in {@code SystemClock.elapsedRealtime()} milliseconds.
 * Main thread only.
 */
final class PttKeyPrewarm {
    /** The G393 PTT key: {@code KeyEvent.KEYCODE_F1}, confirmed in the radio's WindowManager log. */
    static final int PTT_KEYCODE = 131;
    /** A pre-warm with no press within this lapses (the speaker hold runs out silently). */
    static final long PREWARM_TIMEOUT_MS = 150L;
    /** A key line this soon after a release is that release's key-up, not a new press. */
    static final long AFTER_RELEASE_GUARD_MS = 150L;

    private static final String INTERCEPT_PREFIX = "interceptKeyTq keycode=";

    private long mLastReleaseMs = Long.MIN_VALUE / 2;
    /** When the pending pre-warm started, or -1. */
    private long mPrewarmAtMs = -1L;

    /** True if {@code line} is WindowManager's key-intercept line for the PTT key. */
    static boolean isPttKeyLine(String line) {
        return line != null && line.contains(INTERCEPT_PREFIX)
                && HardwareKeyBridge.parseInterceptKeyCode(line) == PTT_KEYCODE;
    }

    /**
     * The PTT key line was seen.
     *
     * @return true if the caller should pre-warm now
     */
    boolean onKeyLine(boolean pressed, long nowMs) {
        if (pressed || nowMs - mLastReleaseMs < AFTER_RELEASE_GUARD_MS) {
            return false;
        }
        if (mPrewarmAtMs >= 0L && nowMs - mPrewarmAtMs < PREWARM_TIMEOUT_MS) {
            return false; // already pre-warming
        }
        mPrewarmAtMs = nowMs;
        return true;
    }

    /**
     * The real press arrived.
     *
     * @return how long ago the pre-warm started, or -1 if none was pending
     */
    long onPress(long nowMs) {
        long lead = mPrewarmAtMs >= 0L && nowMs - mPrewarmAtMs < PREWARM_TIMEOUT_MS
                ? nowMs - mPrewarmAtMs : -1L;
        mPrewarmAtMs = -1L;
        return lead;
    }

    void onRelease(long nowMs) {
        mLastReleaseMs = nowMs;
        mPrewarmAtMs = -1L;
    }

    /**
     * The timeout fired.
     *
     * @return true if a pre-warm was still unconfirmed and has now lapsed
     */
    boolean onTimeout(long nowMs) {
        if (mPrewarmAtMs >= 0L && nowMs - mPrewarmAtMs >= PREWARM_TIMEOUT_MS) {
            mPrewarmAtMs = -1L;
            return true;
        }
        return false;
    }
}
