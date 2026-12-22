package se.lublin.mumla.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.mumla.app.MumlaActivity;
import se.lublin.mumla.util.AppExecutors;

/**
 * High-reliability BootReceiver for dedicated walkie-talkie devices.
 * Uses {@link #goAsync()} to protect boot-time timezone sync from premature process reclaim,
 * starts {@link MumlaService} as a foreground service, and launches {@link MumlaActivity}
 * on pre-Android 10 devices (e.g., Anysecu G393 / Android 8.1) without triggering BAL crashes.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "MumlaBootReceiver";
    private static final long GO_ASYNC_SAFETY_TIMEOUT_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        Log.i(TAG, "Received system boot broadcast: " + action);

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {

            final Context appCtx = context.getApplicationContext();

            // 1. Start MumlaService via ForegroundService so background services come up immediately
            try {
                Intent serviceIntent = new Intent(appCtx, MumlaService.class);
                serviceIntent.setAction(MumlaService.ACTION_BOOT_START);
                ContextCompat.startForegroundService(appCtx, serviceIntent);
            } catch (Exception e) {
                Log.w(TAG, "Failed to start MumlaService FGS on boot", e);
            }

            // 2. On Android <= 9 (including Anysecu G393 Android 8.1), also auto-launch UI for auto-connect
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                try {
                    Intent launchIntent = new Intent(appCtx, MumlaActivity.class);
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    appCtx.startActivity(launchIntent);
                    Log.i(TAG, "Successfully launched MumlaActivity on system boot");
                } catch (Exception e) {
                    Log.e(TAG, "Failed to launch MumlaActivity on boot", e);
                }
            }

            // 3. Keep receiver alive via goAsync() while immediate timezone sync runs on background pool
            final PendingResult pendingResult = goAsync();
            final AtomicBoolean finished = new AtomicBoolean(false);
            final Runnable finishOnce = () -> {
                if (finished.compareAndSet(false, true)) {
                    try {
                        pendingResult.finish();
                    } catch (Exception ignored) {}
                }
            };
            AppExecutors.scheduled().schedule(finishOnce, GO_ASYNC_SAFETY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            AppExecutors.io().execute(() -> {
                try {
                    TimezoneGuardianManager.getInstance(appCtx).syncNowBlocking();
                } catch (Exception e) {
                    Log.w(TAG, "Boot timezone sync failed", e);
                } finally {
                    finishOnce.run();
                }
            });
        }
    }
}
