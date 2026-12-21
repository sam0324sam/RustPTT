package se.lublin.mumla.app;

import android.os.SystemClock;
import android.view.KeyEvent;

import androidx.annotation.NonNull;

/**
 * Where a hardware key pressed in MumlaActivity goes: swallowed while the pocket lock is up, used
 * to move the focus into or out of the open drawer, forwarded to the PTT, or handed back to the
 * activity. The PTT calls themselves are the activity's (see {@link Host#onTalkKeyDown()}).
 */
public final class HardwareKeyRouter {

    /** What the router needs from the activity. */
    public interface Host {
        /** A key went down: restarts the idle pocket-lock count. */
        void notifyUserActivity();

        boolean isPocketLockedOrRecentlyUnlocked();

        boolean isDrawerOpen();

        void closeDrawer();

        boolean drawerListHasFocus();

        void focusFirstDrawerItem();

        /** Nothing (or only the drawer layout) has the focus. */
        boolean isFocusStuck();

        /** Puts the focus back on the page; false if nothing could take it. */
        boolean recoverPageFocus();

        /** The configured PTT key code, or null when settings are not ready. */
        Integer pttKeyCode();

        /** False when the service is not bound: the PTT key then goes to the activity as usual. */
        boolean canTalk();

        void onTalkKeyDown();

        void onTalkKeyUp();
    }

    private static volatile long sLastPttKeyDownElapsedMs = 0L;

    /** When the PTT key last went down (0 if never or already taken), for the UI feedback latency. */
    public static long consumeLastPttKeyDownElapsedMs() {
        long ts = sLastPttKeyDownElapsedMs;
        sLastPttKeyDownElapsedMs = 0L;
        return ts;
    }

    /** Keys the pocket lock handles itself (PTT side key, volume, D-pad down): MumlaActivity drops them. */
    public static boolean isPocketLockKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_F4
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
    }

    /** Keys that move the focus into the open drawer when it does not have it yet. */
    public static boolean isDrawerNavigationKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER;
    }

    private final Host mHost;

    public HardwareKeyRouter(@NonNull Host host) {
        mHost = host;
    }

    /**
     * From dispatchKeyEvent: true when the key is consumed here; false to pass it on (super).
     */
    public boolean dispatch(int keyCode, int action) {
        // Some branches below consume the key before super (and so onUserInteraction) sees it.
        if (action == KeyEvent.ACTION_DOWN) {
            mHost.notifyUserActivity();
        }
        if (mHost.isPocketLockedOrRecentlyUnlocked() && isPocketLockKey(keyCode)) {
            return true;
        }
        boolean drawerOpen = mHost.isDrawerOpen();
        if (drawerOpen) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && action == KeyEvent.ACTION_DOWN) {
                mHost.closeDrawer();
                return true;
            }
            if (isDrawerNavigationKey(keyCode) && !mHost.drawerListHasFocus()) {
                mHost.focusFirstDrawerItem();
            }
        }
        Integer pttKey = mHost.pttKeyCode();
        if (pttKey == null || keyCode != pttKey) {
            return KeyFocusRecovery.shouldRecover(keyCode, action, drawerOpen, mHost.isFocusStuck())
                    && mHost.recoverPageFocus();
        }
        return false;
    }

    /** From onKeyDown: true when it was the PTT key and went to the PTT. */
    public boolean onKeyDown(int keyCode, int repeatCount) {
        if (isPttKey(keyCode)) {
            if (repeatCount == 0) {
                sLastPttKeyDownElapsedMs = SystemClock.elapsedRealtime();
            }
            mHost.onTalkKeyDown();
            return true;
        }
        return false;
    }

    /** From onKeyUp: true when it was the PTT key and went to the PTT. */
    public boolean onKeyUp(int keyCode) {
        if (isPttKey(keyCode)) {
            mHost.onTalkKeyUp();
            return true;
        }
        return false;
    }

    private boolean isPttKey(int keyCode) {
        Integer pttKey = mHost.pttKeyCode();
        return mHost.canTalk() && pttKey != null && keyCode == pttKey;
    }
}
