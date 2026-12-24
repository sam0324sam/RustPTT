package se.lublin.mumla.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;

import java.io.File;

/**
 * What became of a {@link SelfInstaller} session. In the manifest, not registered by code, so an
 * answer that arrives after the app was killed is not lost.
 */
public class InstallResultReceiver extends BroadcastReceiver {
    private static final String TAG = "InstallResult";

    @Override
    public void onReceive(Context context, Intent intent) {
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        Log.i(TAG, "Session " + sessionId + ": status " + status + " "
                + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        if (status == PackageInstaller.STATUS_SUCCESS) {
            return; // BootReceiver restarts the app
        }
        String path = intent.getStringExtra(SelfInstaller.EXTRA_APK_PATH);
        if (path != null) {
            AppUpdaterManager.onSelfInstallFailed(context.getApplicationContext(), sessionId, new File(path));
        }
    }
}
