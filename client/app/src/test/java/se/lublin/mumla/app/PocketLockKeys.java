package se.lublin.mumla.app;

import java.util.function.LongSupplier;

/** Lets tests of the service build the lock screen's key logic with their own clock. */
public final class PocketLockKeys {
    private PocketLockKeys() {
    }

    public static PocketLockKeyController create(PocketLockKeyController.Callback callback, LongSupplier clock) {
        return new PocketLockKeyController(callback, clock);
    }
}
