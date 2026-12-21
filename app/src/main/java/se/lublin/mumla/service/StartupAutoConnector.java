package se.lublin.mumla.service;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import se.lublin.humla.model.Server;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.util.ServerConfigSync;
import se.lublin.mumla.RuntimeState;

/**
 * The single owner of the connect a freshly started app makes by itself. {@link MumlaService} owns
 * one; everybody else only asks:
 * <ul>
 *   <li>a boot, an app update, a process restart or an app start ask through the service's start
 *       command, which calls {@link #schedule} (connects after {@link StartupAutoConnect#DELAY_MS});</li>
 *   <li>a visible activity calls {@link #checkDue}, asks for its runtime permissions, then calls
 *       {@link #connectNow}.</li>
 * </ul>
 * Whether to connect is decided here, from {@link Settings#isAutoConnectOnStartEnabled()},
 * {@link RuntimeState#isUserDisconnected()}, the connection state and the microphone permission (see
 * {@link StartupAutoConnect#shouldConnect}).
 */
public final class StartupAutoConnector {
    private static final String TAG = "StartupAutoConnector";

    /** What the connector needs from the service. Called on the main thread. */
    public interface Host {
        /** True when nothing is connected or connecting. */
        boolean isIdle();

        /** Connects to {@code server}. */
        void connect(@NonNull Server server);
    }

    private final Context mContext;
    private final Settings mSettings;
    private final RuntimeState mRuntimeState;
    private final Host mHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private String mReason = "";
    private final Runnable mScheduled = () -> run(mReason);

    public StartupAutoConnector(@NonNull Context context, @NonNull Settings settings, @NonNull Host host) {
        mContext = context.getApplicationContext();
        mSettings = settings;
        mRuntimeState = RuntimeState.getInstance(mContext);
        mHost = host;
    }

    /** Connects after {@link StartupAutoConnect#DELAY_MS}, if a connect is still due then. */
    public void schedule(@NonNull String reason) {
        mReason = reason;
        mMain.removeCallbacks(mScheduled);
        mMain.postDelayed(mScheduled, StartupAutoConnect.DELAY_MS);
    }

    /** Connects now, if a connect is due. Cancels a scheduled one. */
    public void connectNow(@NonNull String reason) {
        mMain.removeCallbacks(mScheduled);
        run(reason);
    }

    /**
     * Runs {@code onDue} on the main thread if a connect would be made, ignoring the microphone
     * permission: the caller can ask for it, then call {@link #connectNow}.
     */
    public void checkDue(@NonNull Runnable onDue) {
        AppExecutors.io().execute(() -> {
            final Server target = pickTarget(false);
            mMain.post(() -> {
                if (target != null && isDue(true)) {
                    onDue.run();
                }
            });
        });
    }

    public void cancel() {
        mMain.removeCallbacks(mScheduled);
    }

    private void run(@NonNull String reason) {
        AppExecutors.io().execute(() -> {
            final Server target = pickTarget(true);
            mMain.post(() -> {
                boolean mic = ContextCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                if (target == null || !isDue(mic)) {
                    return;
                }
                Log.i(TAG, "Startup auto-connect (" + reason + "): connecting to " + target.getName()
                        + " (" + target.getHost() + ")");
                mHost.connect(target);
            });
        });
    }

    private boolean isDue(boolean micGranted) {
        return StartupAutoConnect.shouldConnect(mSettings.isAutoConnectOnStartEnabled(),
                mRuntimeState.isUserDisconnected(), mHost.isIdle(), micGranted);
    }

    /** Off the main thread. {@code syncConfig}: read the config file first (the activity may not have run). */
    @Nullable
    private Server pickTarget(boolean syncConfig) {
        try {
            if (syncConfig) {
                ServerConfigSync.getInstance(mContext).syncBlocking(false);
            }
            MumlaDatabase db = MumlaSQLiteDatabase.getInstance(mContext);
            return StartupAutoConnect.pickTarget(db.getServers(), mRuntimeState.getLastServer());
        } catch (Exception e) {
            Log.w(TAG, "Could not read the servers", e);
            return null;
        }
    }
}
