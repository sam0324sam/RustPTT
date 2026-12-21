package se.lublin.mumla.util;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import se.lublin.mumla.Settings;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.RuntimeState;
import se.lublin.humla.ConnectionState;
import se.lublin.mumla.servers.ServerConfigFileManager;

/**
 * The one way into {@link ServerConfigFileManager#syncFromConfigFile}. It holds the config-file
 * fingerprint (path, mtime, length) so repeated calls do not re-parse an unchanged file, and raises
 * one {@link Listener#onServerConfigChanged} event when the sync changed the presets or the default
 * server. Whether to (re)connect after a change is decided by {@link #reconnectAction}, which the
 * service applies.
 */
public final class ServerConfigSync {
    private static final String TAG = "ServerConfigSync";

    /** What a sync changed. {@code defaultServerId} is {@link Settings#getLastServer()} after it. */
    public record Change(boolean defaultServerChanged, long defaultServerId) {}

    /** Called on the main thread. */
    public interface Listener {
        void onServerConfigChanged(@NonNull Change change);
    }

    /** What the connection should do after a config change. */
    public enum Action {
        /** Leave the connection alone. */
        NONE,
        /** Nothing is connected: make the start-up connect (to the new default). */
        CONNECT,
        /** Connected: disconnect, then make the start-up connect (to the new default). */
        RECONNECT
    }

    /**
     * Connected: reconnect so the new default and new server details apply. Idle: connect. While
     * connecting or auto-reconnecting the connection is left alone, as before.
     */
    @NonNull
    public static Action reconnectAction(@Nullable ConnectionState state) {
        if (state == null) {
            return Action.NONE;
        }
        switch (state) {
            case DISCONNECTED:
                return Action.CONNECT;
            case CONNECTED:
                return Action.RECONNECT;
            default:
                return Action.NONE;
        }
    }

    private static volatile ServerConfigSync sInstance;

    @NonNull
    public static ServerConfigSync getInstance(@NonNull Context context) {
        ServerConfigSync instance = sInstance;
        if (instance == null) {
            synchronized (ServerConfigSync.class) {
                instance = sInstance;
                if (instance == null) {
                    final Context app = context.getApplicationContext();
                    final Handler main = new Handler(Looper.getMainLooper());
                    instance = new ServerConfigSync(
                            () -> fingerprint(app),
                            () -> ServerConfigFileManager.syncFromConfigFile(app,
                                    MumlaSQLiteDatabase.getInstance(app), Settings.getInstance(app)),
                            () -> RuntimeState.getInstance(app).getLastServer(),
                            main::post);
                    sInstance = instance;
                }
            }
        }
        return instance;
    }

    private final Supplier<String> mFingerprint;
    private final Supplier<ServerConfigFileManager.SyncReport> mSync;
    private final LongSupplier mDefaultServer;
    private final Executor mMain;
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final Object mLock = new Object();
    private String mLastFingerprint;  // guarded by mLock

    @VisibleForTesting
    ServerConfigSync(@NonNull Supplier<String> fingerprint,
                     @NonNull Supplier<ServerConfigFileManager.SyncReport> sync,
                     @NonNull LongSupplier defaultServer, @NonNull Executor main) {
        mFingerprint = fingerprint;
        mSync = sync;
        mDefaultServer = defaultServer;
        mMain = main;
    }

    public void addListener(@NonNull Listener listener) {
        mListeners.add(listener);
    }

    public void removeListener(@NonNull Listener listener) {
        mListeners.remove(listener);
    }

    /**
     * Syncs from the config file. Off the main thread.
     *
     * @param force sync even if the file looks unchanged since the last sync (the settings "reload")
     * @return the report, or null when skipped because the file is unchanged
     */
    @Nullable
    @WorkerThread
    public ServerConfigFileManager.SyncReport syncBlocking(boolean force) {
        synchronized (mLock) {
            String fingerprint = mFingerprint.get();
            if (!force && fingerprint != null && fingerprint.equals(mLastFingerprint)) {
                return null;
            }
            long before = mDefaultServer.getAsLong();
            ServerConfigFileManager.SyncReport report = mSync.get();
            mLastFingerprint = fingerprint != null ? fingerprint : mFingerprint.get();
            if (report != null && report.configChanged()) {
                long after = mDefaultServer.getAsLong();
                Change change = new Change(before != after, after);
                Log.i(TAG, "Server config changed: " + change);
                mMain.execute(() -> {
                    for (Listener listener : mListeners) {
                        listener.onServerConfigChanged(change);
                    }
                });
            }
            return report;
        }
    }

    /** {@link #syncBlocking} on a background thread; {@code onResult} (may get null) runs on the main thread. */
    public void syncAsync(boolean force, @Nullable Consumer<ServerConfigFileManager.SyncReport> onResult) {
        AppExecutors.io().execute(() -> {
            ServerConfigFileManager.SyncReport report = null;
            try {
                report = syncBlocking(force);
            } catch (Exception e) {
                Log.w(TAG, "Config sync failed", e);
            }
            if (onResult != null) {
                final ServerConfigFileManager.SyncReport result = report;
                mMain.execute(() -> onResult.accept(result));
            }
        });
    }

    @Nullable
    private static String fingerprint(@NonNull Context context) {
        for (File candidate : ServerConfigFileManager.getCandidateConfigFiles(context)) {
            if (candidate != null && candidate.exists() && candidate.isFile() && candidate.canRead()) {
                return candidate.getAbsolutePath() + "|" + candidate.lastModified() + "|" + candidate.length();
            }
        }
        return null;
    }
}
