package se.lublin.mumla.location;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.content.ContextCompat;

/**
 * One place for the foreground location checks.
 *
 * <p>Use {@link #hasAny} unless the call really needs precise location: the network provider, a
 * location foreground service and osmdroid's my-location overlay all work with COARSE. Callers that
 * use {@link #hasFine} say why next to the call.
 */
public final class LocationPermissions {
    private LocationPermissions() {
    }

    /** ACCESS_FINE_LOCATION is granted. */
    public static boolean hasFine(Context context) {
        return granted(context, Manifest.permission.ACCESS_FINE_LOCATION);
    }

    /** ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION is granted. */
    public static boolean hasAny(Context context) {
        return hasFine(context) || granted(context, Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private static boolean granted(Context context, String permission) {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED;
    }
}
