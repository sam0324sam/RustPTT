package se.lublin.mumla.service;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/** Android's hidden global setting "theater_mode_on". Never throws. */
public final class TheaterSetting {
    private static final String TAG = "TheaterSetting";
    private static final String KEY = "theater_mode_on";

    private TheaterSetting() {
    }

    /**
     * {@code adb shell pm grant se.lublin.mumla android.permission.WRITE_SECURE_SETTINGS} is what
     * switches the feature on for a device. The G393 firmware lets the app write without it, and
     * checkSelfPermission says granted either way; only the package record tells.
     */
    static boolean isAllowed(@NonNull Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), PackageManager.GET_PERMISSIONS);
            return isGranted(info.requestedPermissions, info.requestedPermissionsFlags);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "Could not read the granted permissions: " + e);
            return false;
        }
    }

    static boolean isGranted(@Nullable String[] requested, @Nullable int[] flags) {
        if (requested == null || flags == null) {
            return false;
        }
        int i = Arrays.asList(requested).indexOf(Manifest.permission.WRITE_SECURE_SETTINGS);
        return i >= 0 && (flags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
    }

    /** True when the setting then reads back as written. */
    static boolean write(@NonNull Context context, boolean on) {
        int value = on ? 1 : 0;
        try {
            Settings.Global.putInt(context.getContentResolver(), KEY, value);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not write " + KEY + "=" + value + ": " + e);
        }
        boolean ok = read(context) == value;
        Log.i(TAG, KEY + " -> " + value + (ok ? "" : " FAILED"));
        return ok;
    }

    /** At every app start: a crash or a reboot under the lock leaves it set, and the keys dead. */
    public static void clear(@NonNull Context context) {
        if (read(context) != 0) {
            write(context, false);
        }
    }

    private static int read(Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), KEY, 0);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read " + KEY + ": " + e);
            return 0;
        }
    }
}
