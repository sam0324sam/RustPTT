package se.lublin.mumla.service;

import android.content.Context;

import androidx.annotation.Nullable;

/**
 * The pocket lock as the service sees it: whether the lock screen is up, the hardware keys it
 * forwards to that screen, and how to show it. The lock screen attaches itself while it is up and
 * the app installs the launcher, so the service never references the Activity class.
 */
public final class PocketLockState {
    /** The lock screen while it is shown. */
    public interface Screen {
        boolean isActive();

        void onVolumeUpEvent(boolean isDown);

        void onVolumeDownPress();

        void onVolumeDownRelease();

        /** @param pressUptimeMs when it was pressed, on the {@code SystemClock.uptimeMillis} clock */
        void onDpadDownPress(long pressUptimeMs);

        /** The release of the press at {@code pressUptimeMs}. */
        void onDpadDownRelease(long pressUptimeMs, long releaseUptimeMs);

        void onOtherKeyPress(int keyCode);
    }

    /** What the lock screen asks of the running service. */
    public interface Actions {
        void announceTime();

        /** Plays the last thing somebody else said. */
        void replayLastTalk();

        void adjustVolume(int delta);

        void playUnlockAck();

        /** A short tick: one more press towards unlocking counted. */
        void playUnlockProgress();

        /** A low tone: the unlock presses have to start again. */
        void playUnlockBroken();

        /** The lock screen is up. */
        void onLocked();

        /** Unlocking begins; the lock screen goes away shortly after. */
        void onUnlocking();

        /** Whether the locked screen stays dark whatever key is pressed. */
        boolean isScreenKeptDark();

        /** The lock screen is gone (unlocked or dismissed). */
        void onUnlocked();
    }

    /** Shows the lock screen. */
    public interface Launcher {
        void show(Context context);
    }

    private static volatile Screen sScreen;
    private static volatile Actions sActions;
    private static volatile Launcher sLauncher;

    private PocketLockState() {
    }

    public static void attach(Screen screen) {
        sScreen = screen;
        Actions actions = sActions;
        if (actions != null) {
            actions.onLocked();
        }
    }

    public static void detach(Screen screen) {
        if (sScreen == screen) {
            sScreen = null;
            Actions actions = sActions;
            if (actions != null) {
                actions.onUnlocked();
            }
        }
    }

    public static void setActions(@Nullable Actions actions) {
        sActions = actions;
    }

    /** The running service's actions, or null when it is not running. */
    @Nullable
    public static Actions actions() {
        return sActions;
    }

    public static void setLauncher(@Nullable Launcher launcher) {
        sLauncher = launcher;
    }

    public static boolean isLocked() {
        Screen screen = sScreen;
        return screen != null && screen.isActive();
    }

    /** Shows the lock screen; false when no launcher is installed. */
    public static boolean show(Context context) {
        Launcher launcher = sLauncher;
        if (launcher == null) {
            return false;
        }
        launcher.show(context);
        return true;
    }

    public static void notifyVolumeUpEvent(boolean isDown) {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onVolumeUpEvent(isDown);
        }
    }

    public static void notifyVolumeDownPress() {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onVolumeDownPress();
        }
    }

    public static void notifyVolumeDownRelease() {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onVolumeDownRelease();
        }
    }

    public static void notifyDpadDownPress(long pressUptimeMs) {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onDpadDownPress(pressUptimeMs);
        }
    }

    public static void notifyDpadDownRelease(long pressUptimeMs, long releaseUptimeMs) {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onDpadDownRelease(pressUptimeMs, releaseUptimeMs);
        }
    }

    public static void notifyOtherKeyPress(int keyCode) {
        Screen screen = sScreen;
        if (screen != null) {
            screen.onOtherKeyPress(keyCode);
        }
    }
}
