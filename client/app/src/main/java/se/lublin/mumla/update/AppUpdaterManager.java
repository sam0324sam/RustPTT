package se.lublin.mumla.update;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.service.PocketLockState;
import se.lublin.mumla.update.OtaClient;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import se.lublin.mumla.R;
import se.lublin.mumla.util.AppExecutors;

/**
 * Checks for and downloads APK updates over the Mumble connection ({@link OtaClient}), then
 * installs them ({@link SelfInstaller}), falling back to the standard Android package installer.
 * Only the user starts a check, from settings.
 *
 * <p>All OTA work (the client's state, file writes, hashing and cleanup) runs on one serial
 * background thread; UI listeners are called on the main thread.
 */
public final class AppUpdaterManager {
    private static final String TAG = "AppUpdaterManager";
    /** Intent.EXTRA_ORIGINATING_UID, which the SDK hides. */
    private static final String EXTRA_ORIGINATING_UID = "android.intent.extra.ORIGINATING_UID";
    private static final long PROGRESS_NOTIFY_INTERVAL_MS = 350L;
    private static final long STALE_UPDATE_FILE_MS = 24 * 3600 * 1000L;
    private static final long INSTALL_POLL_MS = 1_000L;
    /** No answer from the system by then: open its installer. Installing took about 5 s on a G393. */
    private static final long INSTALL_TIMEOUT_MS = 120_000L;
    private static final long STALE_PART_FILE_MS = 7 * 24 * 3600 * 1000L;

    public enum State {
        IDLE,
        CHECKING,
        DOWNLOADING,
        VERIFYING,
        /** Waiting for a quiet moment, or being installed. */
        INSTALLING
    }

    public interface UpdateListener {
        void onStateChanged(@NonNull State state, @NonNull String statusMessage);

        /** The server offers a newer version; the UI asks whether to {@link #download} it. */
        default void onUpdateOffered(@NonNull OtaClient.Info info) {
        }
    }

    /** Owns the OTA client: every call into it, and all update file I/O, runs here. */
    private static final ExecutorService OTA_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MumlaOta");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final CopyOnWriteArraySet<UpdateListener> sListeners = new CopyOnWriteArraySet<>();
    private static volatile State sState = State.IDLE;
    private static volatile String sCurrentStatus = "";
    private static boolean sStartupCleanupScheduled = false;
    private static WeakReference<Toast> sActiveToastRef = new WeakReference<>(null);
    /** Created and used only on {@link #OTA_EXECUTOR}. */
    private static OtaClient sClient;
    private static volatile Context sAppContext;
    private static volatile String sDownloadName = "";
    private static long sLastProgressMs;
    private static final SelfInstaller.Settled sSettled = new SelfInstaller.Settled();

    private AppUpdaterManager() {
    }

    public static void addListener(@NonNull UpdateListener listener) {
        sListeners.add(listener);
        final State snapshotState = sState;
        final String snapshotStatus = sCurrentStatus;
        AppExecutors.mainHandler().post(() -> listener.onStateChanged(snapshotState, snapshotStatus));
    }

    public static void removeListener(@NonNull UpdateListener listener) {
        sListeners.remove(listener);
    }

    /** Removes leftover update files once per app start. Does not check for updates. */
    public static void cleanupOnStartup(@NonNull Context context) {
        if (sStartupCleanupScheduled) {
            return;
        }
        sStartupCleanupScheduled = true;
        final Context appCtx = context.getApplicationContext();
        OTA_EXECUTOR.execute(() -> cleanupStaleUpdateFiles(appCtx));
    }

    /**
     * Deletes finished APKs older than a day and {@code .part} downloads older than 7 days
     * (a {@code .part} is kept that long so an interrupted download can resume).
     */
    private static void cleanupStaleUpdateFiles(@NonNull Context context) {
        try {
            File[] dirs = new File[] {
                    context.getExternalCacheDir(),
                    context.getCacheDir()
            };
            long now = System.currentTimeMillis();
            for (File base : dirs) {
                if (base == null) continue;
                File updateDir = new File(base, "updates");
                if (!updateDir.exists() || !updateDir.isDirectory()) continue;
                File[] files = updateDir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    long age = now - f.lastModified();
                    boolean stale = f.getName().endsWith(".part")
                            ? age > STALE_PART_FILE_MS
                            : f.getName().endsWith(".tmp") || age > STALE_UPDATE_FILE_MS;
                    if (stale) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /** Asks the server what it offers. The caller has checked that the service is in a channel. */
    public static void checkForUpdate(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        if (sState == State.VERIFYING || sState == State.INSTALLING) {
            showSingleToast(appCtx, sCurrentStatus.isEmpty()
                            ? appCtx.getString(R.string.update_verifying) : sCurrentStatus,
                    Toast.LENGTH_SHORT);
            return;
        }
        // A press while CHECKING or DOWNLOADING asks again: an unanswered CHECK is retried, and an
        // INFO for the version being downloaded makes OtaClient re-send GET from the .part size,
        // which recovers a stalled stream without any timer.
        String checking = appCtx.getString(R.string.update_checking);
        updateState(State.CHECKING, checking);
        showSingleToast(appCtx, checking, Toast.LENGTH_SHORT);
        OTA_EXECUTOR.execute(() -> client(appCtx).check());
    }

    /** Downloads (or resumes) the offered version, then installs it. */
    public static void download(@NonNull Context context, @NonNull OtaClient.Info info) {
        if (sState == State.INSTALLING) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        sDownloadName = info.versionName();
        updateState(State.DOWNLOADING, formatDownloadProgress(appCtx, info.versionName(), 0, info.size()));
        OTA_EXECUTOR.execute(() -> client(appCtx).download(info));
    }

    /** A RustpttOta message from the server; called on the main thread (HumlaConnection posts server messages to the main looper). */
    public static void onOtaMessage(@NonNull Mumble.RustpttOta msg) {
        OTA_EXECUTOR.execute(() -> {
            if (sClient != null) {
                sClient.onMessage(msg);
            }
        });
    }

    /** The Mumble connection dropped: stops a running download (its .part stays for resuming). */
    public static void onDisconnected() {
        OTA_EXECUTOR.execute(() -> {
            if (sClient != null) {
                sClient.onDisconnected();
            }
            // An unanswered CHECK will never be answered on this connection.
            if (sState == State.CHECKING) {
                updateState(State.IDLE, "");
            }
        });
    }

    private static OtaClient client(@NonNull Context appCtx) {
        if (sClient == null) {
            sAppContext = appCtx;
            File cacheBase = appCtx.getExternalCacheDir();
            if (cacheBase == null) {
                cacheBase = appCtx.getCacheDir();
            }
            // Calls arrive on OTA_EXECUTOR already, so the client runs them inline.
            sClient = new OtaClient(AppUpdaterManager::send, new File(cacheBase, "updates"),
                    BuildConfig.VERSION_CODE, new ClientListener(), Runnable::run);
        }
        return sClient;
    }

    /** How OTA messages reach the server; installed by the service while it is connected. */
    public interface OtaSender {
        boolean send(@NonNull Mumble.RustpttOta msg);
    }

    private static volatile OtaSender sSender;

    /** What the connected service knows about the channel; installed next to {@link OtaSender}. */
    public interface VoiceActivity {
        boolean isSelfTalking();

        boolean isSomebodyTalking();
    }

    private static volatile VoiceActivity sVoice;

    /** Null when disconnected: then nobody is talking. */
    public static void setVoiceActivity(@Nullable VoiceActivity voice) {
        sVoice = voice;
    }

    /** The service sets this on connect and clears it (null) on disconnect, like MapState.setSender. */
    public static void setSender(@Nullable OtaSender sender) {
        sSender = sender;
    }

    private static boolean send(@NonNull Mumble.RustpttOta msg) {
        OtaSender sender = sSender;
        return sender != null && sender.send(msg);
    }

    /** Called on OTA_EXECUTOR. */
    private static final class ClientListener implements OtaClient.Listener {
        @Override
        public void onInfo(OtaClient.Info info, boolean newer) {
            updateState(State.IDLE, "");
            if (!newer) {
                toast(info.size() == 0
                        ? sAppContext.getString(R.string.update_none_offered)
                        : sAppContext.getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME));
                return;
            }
            Log.i(TAG, "Update offered: " + info.versionName() + " (" + info.versionCode()
                    + ") > " + BuildConfig.VERSION_CODE);
            AppExecutors.mainHandler().post(() -> {
                if (sListeners.isEmpty()) {
                    showSingleToast(sAppContext,
                            sAppContext.getString(R.string.update_offered_toast, info.versionName()),
                            Toast.LENGTH_LONG);
                }
                for (UpdateListener listener : sListeners) {
                    listener.onUpdateOffered(info);
                }
            });
        }

        @Override
        public void onProgress(long have, long size) {
            if (have >= size) {
                updateState(State.VERIFYING, sAppContext.getString(R.string.update_verifying));
                return;
            }
            long now = System.currentTimeMillis();
            // Throttle only while already DOWNLOADING, so a (re)started download shows at once.
            if (sState != State.DOWNLOADING || now - sLastProgressMs >= PROGRESS_NOTIFY_INTERVAL_MS) {
                sLastProgressMs = now;
                updateState(State.DOWNLOADING, formatDownloadProgress(sAppContext, sDownloadName, have, size));
            }
        }

        @Override
        public void onReady(File apk, String sha256) {
            Log.i(TAG, "Update verified: " + apk.getName());
            switch (SelfInstaller.checkArchive(sAppContext, apk, BuildConfig.VERSION_CODE)) {
                case OK:
                    updateState(State.INSTALLING, sAppContext.getString(R.string.update_waiting));
                    AppExecutors.mainHandler().post(() -> installWhenQuiet(
                            new InstallGate(SystemClock.elapsedRealtime()), apk, sha256));
                    break;
                case REFUSED:
                    Log.w(TAG, "The APK is not a newer version of this app");
                    updateState(State.IDLE, "");
                    toast(sAppContext.getString(R.string.update_failed_refused));
                    break;
                default:
                    Log.w(TAG, "Cannot read the APK, leaving it to the system installer");
                    updateState(State.IDLE, "");
                    AppExecutors.mainHandler().post(() -> launchInstaller(sAppContext, apk));
                    break;
            }
        }

        @Override
        public void onFailed(String reason) {
            Log.w(TAG, "Update failed: " + reason);
            // A malformed sha in an automatic INFO (state IDLE) must not toast on every connect;
            // a manual check, a download or any other failure still reports.
            boolean userInitiated = sState != State.IDLE
                    || !OtaClient.FAIL_BAD_SHA256.equals(reason);
            updateState(State.IDLE, "");
            if (userInitiated) {
                toast(sAppContext.getString(failureMessage(reason)));
            }
        }
    }

    @StringRes
    private static int failureMessage(@NonNull String reason) {
        switch (reason) {
            case OtaClient.FAIL_UNAVAILABLE:
                return R.string.update_failed_unavailable;
            case OtaClient.FAIL_CHANGED:
                return R.string.update_failed_changed;
            case OtaClient.FAIL_BAD_SHA256:
                return R.string.update_failed_bad_sha;
            case OtaClient.FAIL_DISCONNECTED:
                return R.string.update_failed_disconnected;
            default:
                return R.string.update_failed_write;
        }
    }

    private static String formatDownloadProgress(@NonNull Context context,
                                                 @NonNull String versionName,
                                                 long downloadedBytes,
                                                 long totalBytes) {
        double downloadedMb = downloadedBytes / (1024.0 * 1024.0);
        // Empty after an app restart when INFO resumes an earlier .part on its own.
        String label = versionName.isEmpty()
                ? context.getString(R.string.update_download_label)
                : context.getString(R.string.update_download_label_version, versionName);
        if (totalBytes > 0) {
            int percent = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
            double totalMb = totalBytes / (1024.0 * 1024.0);
            return String.format(Locale.US, "%s %d%% (%.1f/%.1f MB)",
                    label, percent, downloadedMb, totalMb);
        }
        return String.format(Locale.US, "%s %.1f MB…", label, downloadedMb);
    }

    /** Main thread only. */
    private static void installWhenQuiet(@NonNull InstallGate gate, @NonNull File apk,
                                         @NonNull String sha256) {
        VoiceActivity voice = sVoice;
        boolean selfBusy = PocketLockState.isLocked() || (voice != null && voice.isSelfTalking());
        boolean remoteBusy = voice != null && voice.isSomebodyTalking();
        if (!gate.mayStart(SystemClock.elapsedRealtime(), selfBusy, remoteBusy)) {
            AppExecutors.mainHandler().postDelayed(
                    () -> installWhenQuiet(gate, apk, sha256), INSTALL_POLL_MS);
            return;
        }
        String installing = sAppContext.getString(R.string.update_installing);
        updateState(State.INSTALLING, installing);
        showSingleToast(sAppContext, installing, Toast.LENGTH_LONG);
        OTA_EXECUTOR.execute(() -> selfInstall(apk, sha256));
    }

    /** Called on OTA_EXECUTOR. */
    private static void selfInstall(@NonNull File apk, @NonNull String sha256) {
        final Context context = sAppContext;
        try {
            int sessionId = SelfInstaller.install(context, apk, sha256);
            AppExecutors.mainHandler().postDelayed(
                    () -> onSelfInstallFailed(context, sessionId, apk), INSTALL_TIMEOUT_MS);
        } catch (SelfInstaller.HashMismatchException e) {
            Log.w(TAG, "The APK changed after it was verified", e);
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
            updateState(State.IDLE, "");
            toast(context.getString(R.string.update_failed_bad_sha));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Cannot install by ourselves, opening the system installer", e);
            updateState(State.IDLE, "");
            AppExecutors.mainHandler().post(() -> launchInstaller(context, apk));
        }
    }

    /**
     * The system wants the user to confirm, refused, or did not answer: its own installer takes over,
     * as it did before the app installed updates itself. Main thread only.
     */
    static void onSelfInstallFailed(@NonNull Context context, int sessionId, @NonNull File apk) {
        if (!sSettled.settle(sessionId)) {
            return;
        }
        Log.w(TAG, "Session " + sessionId + " did not install, opening the system installer");
        SelfInstaller.abandon(context, sessionId);
        updateState(State.IDLE, "");
        launchInstaller(context, apk);
    }

    private static void launchInstaller(@NonNull Context context, @NonNull File apkFile) {
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    context,
                    BuildConfig.APPLICATION_ID + ".fileprovider",
                    apkFile);

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            // A fresh installer task every time. Without CLEAR_TASK the installer task of the previous update
            // (its "App installed" screen never closed) is reused and grows, and its new screen can lose the
            // read grant: "Permission Denial ... requires grantUriPermission()", seen on a G393.
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // Grant the installer itself too, so reading the APK does not hang on one activity's grant.
            for (ResolveInfo ri : context.getPackageManager()
                    .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
                context.grantUriPermission(ri.activityInfo.packageName, apkUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            // Names us as the source. A stock Android ignores it; the G393 firmware believes it, and then
            // skips the "unknown app" warning it shows for a source it cannot identify.
            intent.putExtra(EXTRA_ORIGINATING_UID, Process.myUid());
            context.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch APK installer", e);
            showSingleToast(context, context.getString(R.string.update_installer_failed, e.getMessage()),
                    Toast.LENGTH_LONG);
        }
    }

    private static void updateState(@NonNull State state, @NonNull String statusMessage) {
        sState = state;
        sCurrentStatus = statusMessage;
        AppExecutors.mainHandler().post(() -> {
            for (UpdateListener listener : sListeners) {
                listener.onStateChanged(state, statusMessage);
            }
        });
    }

    private static void toast(@NonNull String msg) {
        AppExecutors.mainHandler().post(() -> showSingleToast(sAppContext, msg, Toast.LENGTH_SHORT));
    }

    /** Main thread only. */
    private static void showSingleToast(@NonNull Context context, @NonNull String msg, int duration) {
        Toast prev = sActiveToastRef.get();
        if (prev != null) {
            prev.cancel();
        }
        Toast next = Toast.makeText(context.getApplicationContext(), msg, duration);
        sActiveToastRef = new WeakReference<>(next);
        next.show();
    }
}
