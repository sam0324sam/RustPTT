package se.lublin.mumla.app;

import java.util.function.LongSupplier;

/** Lets tests of the service build the lock screen's key logic with their own clock. */
public final class PocketLockKeys {
    public static final long REPLAY_HOLD_MS = PocketLockKeyController.VOL_DOWN_LONG_PRESS_MS;

    private PocketLockKeys() {
    }

    public static PocketLockKeyController create(PocketLockKeyController.Callback callback, LongSupplier clock) {
        return new PocketLockKeyController(callback, clock);
    }

    /** What the controller's own timer does {@link #REPLAY_HOLD_MS} after a press: no timer runs in a unit test. */
    public static void volumeDownTimer(PocketLockKeyController controller) {
        controller.onVolumeDownHeld();
    }
}
