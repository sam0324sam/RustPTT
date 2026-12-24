package se.lublin.mumla.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

/** Turns the screen off at once. There is no public API for it. */
final class ScreenOff {
    private static final String TAG = "ScreenOff";

    private ScreenOff() {
    }

    /**
     * The G393 firmware lets any app do this. Where it is refused, the screen goes off by its
     * timeout. Never throws.
     */
    @SuppressLint("DiscouragedPrivateApi")
    static void now(@NonNull Context context) {
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        try {
            PowerManager.class.getMethod("goToSleep", long.class).invoke(power, SystemClock.uptimeMillis());
            Log.i(TAG, "Screen turned off");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not turn the screen off: " + e + ", " + e.getCause());
        }
    }
}
