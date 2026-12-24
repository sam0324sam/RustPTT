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
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.util.ServerConfigSync;
import se.lublin.mumla.RuntimeState;
import se.lublin.mumla.db.ServerStore;

/**
 * The single owner of the connect a freshly started app makes by itself. {@link MumlaService} owns
 * one; everybody else only asks:
 * <ul>
 *   <li>a boot, an app update, a process restart or an app start ask through the service's start
 *       command, which calls {@link #schedule} (connects after {@link StartupAutoConnect#DELAY_MS});</li>
 *   <li>a visible activity calls {@link #checkDueForActivity}, asks for its runtime permissions,
 *       then calls {@link #connectNowForActivity}.</li>
 * </ul>
 * Whether to connect is decided here, from {@link Settings#isAutoConnectOnStartEnabled()}, a
 * "user disconnected" flag, the connection state and the microphone permission (see
 * {@link StartupAutoConnect#shouldConnect}). The service paths honour the persisted
 * {@link RuntimeState#isUserDisconnected()}; the activity path honours only the activity's own
 * flag (a manual disconnect in that activity), as the screen always did, so reopening the app
 * from the launcher connects again.
 */
public final class StartupAutoConnector {
    private static final String TAG = "StartupAutoConnector";

    /** What the connector needs from the service. Called on the main thread. */
    public interface Host {
        /** True when nothing is connected or connecting. */
        boolean isIdle();

        /** Connects to {@code server}. */
        void connect(@NonNull Server server);

        /** True when the user disconnected or cancelled the reconnect. */
        boolean isStoppedByUser();
    }

    private final Context mContext;
    private final Settings mSettings;
    private final RuntimeState mRuntimeState;
    private final Host mHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private String mReason = "";
    private final Runnable mScheduled = () -> run(mReason, null);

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
        run(reason, null);
    }

    /**
     * Connects to the default server now, in place of the attempt or the retry under way: the
     * service ends the old one before it starts the new one. Cancels a scheduled connect. Unlike
     * the start-up connect it needs neither an idle connection nor the auto-connect setting,
     * since a connection was already wanted.
     */
    public void restartNow(@NonNull String reason) {
        mMain.removeCallbacks(mScheduled);
        AppExecutors.io().execute(() -> {
            final Server target = pickTarget(false);
            mMain.post(() -> {
                if (target == null || !isRestartDue(mHost.isStoppedByUser(), isMicGranted())) {
                    return;
                }
                Log.i(TAG, "Restarting the connection (" + reason + ") with " + target.getName());
                mHost.connect(target);
            });
        });
    }

    /**
     * The activity's start-up connect: connects now if a connect is due, honouring only
     * {@code activityUserDisconnected} (not the persisted flag). Cancels a scheduled one. Like a
     * hand-made connect, it clears the persisted flag when it connects.
     */
    public void connectNowForActivity(boolean activityUserDisconnected) {
        mMain.removeCallbacks(mScheduled);
        run("activity", activityUserDisconnected);
    }

    /**
     * Runs {@code onDue} on the main thread if the activity's start-up connect would be made,
     * ignoring the microphone permission: the activity can ask for it, then call
     * {@link #connectNowForActivity}. Honours only {@code activityUserDisconnected}.
     */
    public void checkDueForActivity(boolean activityUserDisconnected, @NonNull Runnable onDue) {
        AppExecutors.io().execute(() -> {
            final Server target = pickTarget(false);
            mMain.post(() -> {
                if (target != null && isDue(true, activityUserDisconnected)) {
                    onDue.run();
                }
            });
        });
    }

    public void cancel() {
        mMain.removeCallbacks(mScheduled);
    }

    private void run(@NonNull String reason, @Nullable Boolean activityUserDisconnected) {
        AppExecutors.io().execute(() -> {
            final Server target = pickTarget(true);
            mMain.post(() -> {
                if (target == null || !isDue(isMicGranted(), activityUserDisconnected)) {
                    return;
                }
                if (activityUserDisconnected != null) {
                    mRuntimeState.setUserDisconnected(false);  // as a hand-made connect does
                }
                Log.i(TAG, "Startup auto-connect (" + reason + "): connecting to " + target.getName()
                        + " (" + target.getHost() + ")");
                mHost.connect(target);
            });
        });
    }

    private boolean isMicGranted() {
        return ContextCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isDue(boolean micGranted, @Nullable Boolean activityUserDisconnected) {
        return isDue(mSettings.isAutoConnectOnStartEnabled(), mRuntimeState.isUserDisconnected(),
                activityUserDisconnected, mHost.isIdle(), micGranted);
    }

    /**
     * {@code activityUserDisconnected} is null on the service paths, which honour
     * {@code persistedUserDisconnected}; on the activity path it is the activity's own flag and
     * the persisted one is ignored.
     */
    static boolean isDue(boolean autoConnectOnStart, boolean persistedUserDisconnected,
                         @Nullable Boolean activityUserDisconnected, boolean idle, boolean micGranted) {
        boolean userDisconnected = activityUserDisconnected != null
                ? activityUserDisconnected : persistedUserDisconnected;
        return StartupAutoConnect.shouldConnect(autoConnectOnStart, userDisconnected, idle, micGranted);
    }

    static boolean isRestartDue(boolean stoppedByUser, boolean micGranted) {
        return !stoppedByUser && micGranted;
    }

    /** Off the main thread. {@code syncConfig}: read the config file first (the activity may not have run). */
    @Nullable
    private Server pickTarget(boolean syncConfig) {
        try {
            if (syncConfig) {
                ServerConfigSync.getInstance(mContext).syncBlocking(false);
            }
            ServerStore db = MumlaSQLiteDatabase.getInstance(mContext);
            return StartupAutoConnect.pickTarget(db.getServers(), mRuntimeState.getLastServer());
        } catch (Exception e) {
            Log.w(TAG, "Could not read the servers", e);
            return null;
        }
    }
}
