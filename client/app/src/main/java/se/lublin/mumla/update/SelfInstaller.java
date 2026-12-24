package se.lublin.mumla.update;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.pm.PackageInfoCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Installs an update of this app through a {@link PackageInstaller} session, without a system
 * screen. Android asks the user unless the app holds INSTALL_PACKAGES; the G393 firmware is
 * expected to say it does. Everywhere else the session answers STATUS_PENDING_USER_ACTION and
 * {@link InstallResultReceiver} opens the system installer instead.
 *
 * <p>Whoever installs, the system still refuses an APK signed with another key and a downgrade.
 */
final class SelfInstaller {
    private static final String TAG = "SelfInstaller";
    static final String EXTRA_APK_PATH = "se.lublin.mumla.extra.APK_PATH";

    enum Archive { OK, REFUSED, UNREADABLE }

    static final class HashMismatchException extends IOException {
        HashMismatchException(String message) {
            super(message);
        }
    }

    /** Remembers the last session that was dealt with: a session can report more than one failure. */
    static final class Settled {
        private int mLast = -1;

        synchronized boolean settle(int sessionId) {
            if (sessionId == mLast) {
                return false;
            }
            mLast = sessionId;
            return true;
        }
    }

    private SelfInstaller() {
    }

    /** Reads the APK itself: the version the server announced is only a claim. */
    @NonNull
    static Archive checkArchive(@NonNull Context context, @NonNull File apk, int currentVersion) {
        PackageInfo info = context.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
        return checkArchive(context.getPackageName(), currentVersion,
                info == null ? null : info.packageName,
                info == null ? 0 : PackageInfoCompat.getLongVersionCode(info));
    }

    @NonNull
    static Archive checkArchive(@NonNull String ownPackage, int currentVersion,
                                @Nullable String packageName, long versionCode) {
        if (packageName == null) {
            return Archive.UNREADABLE;
        }
        return ownPackage.equals(packageName) && versionCode > currentVersion
                ? Archive.OK : Archive.REFUSED;
    }

    /**
     * Hands the APK to the system; the answer goes to {@link InstallResultReceiver}. On success this
     * process is killed.
     *
     * @return the session id
     * @throws HashMismatchException the file is not the one that was verified
     */
    static int install(@NonNull Context context, @NonNull File apk, @NonNull String sha256)
            throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName()); // the system refuses any other package
        params.setSize(apk.length());
        params.setInstallReason(PackageManager.INSTALL_REASON_USER);
        params.setOriginatingUid(Process.myUid());
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                copyVerified(in, out, sha256);
                session.fsync(out);
            }
            Intent result = new Intent(context, InstallResultReceiver.class)
                    .putExtra(EXTRA_APK_PATH, apk.getPath());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags |= PendingIntent.FLAG_MUTABLE; // the system adds the status
            }
            session.commit(PendingIntent.getBroadcast(context, sessionId, result, flags)
                    .getIntentSender());
            Log.i(TAG, "Session " + sessionId + " committed");
            return sessionId;
        } catch (IOException | RuntimeException e) {
            abandon(context, sessionId);
            throw e;
        }
    }

    static void abandon(@NonNull Context context, int sessionId) {
        try {
            context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
        } catch (RuntimeException e) {
            Log.d(TAG, "Session " + sessionId + " is already gone: " + e);
        }
    }

    /** Copies and hashes the same bytes, so what gets installed is what was checked. */
    static void copyVerified(@NonNull InputStream in, @NonNull OutputStream out,
                             @NonNull String sha256) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            digest.update(buf, 0, n);
            out.write(buf, 0, n);
        }
        String actual = OtaClient.hex(digest.digest());
        if (!actual.equals(sha256)) {
            throw new HashMismatchException("expected " + sha256 + ", got " + actual);
        }
    }
}
