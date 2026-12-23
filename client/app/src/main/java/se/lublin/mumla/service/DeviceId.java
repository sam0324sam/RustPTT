package se.lublin.mumla.service;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * This install's random id, sent at login so the server can tell two devices with the same name
 * apart. It is not a password, but it stays private: never log it or show it. Kept in the no-backup
 * folder, so a copied config file or a restored backup does not make two devices look like one; an
 * app update keeps it, clearing the app's data makes a new one.
 */
public final class DeviceId {
    private static final String TAG = "DeviceId";
    private static final int LENGTH = 32;
    private static String sId;

    private DeviceId() {
    }

    /** Reads or creates the id. Does file I/O the first time: call it off the main thread. */
    @NonNull
    public static synchronized String get(@NonNull Context context) {
        if (sId == null) {
            sId = loadOrCreate(new File(context.getNoBackupFilesDir(), "device_id"));
        }
        return sId;
    }

    /**
     * The id in {@code file}, or a new one written to it. When it cannot be written the new id is
     * still returned (the server refuses a login without one); it then lasts until the app restarts.
     * So it is when a file is there but cannot be read: it may be good, so it is never replaced.
     */
    @NonNull
    static String loadOrCreate(@NonNull File file) {
        boolean replace = true;
        try {
            String stored = readWithRetry(file);
            if (stored != null) {
                return stored;
            }
        } catch (IOException e) {
            Log.e(TAG, "Device id not readable; a temporary one lasts until the app restarts: " + e.getMessage());
            replace = false;
        }
        byte[] random = new byte[LENGTH / 2];
        new SecureRandom().nextBytes(random);
        StringBuilder id = new StringBuilder(LENGTH);
        for (byte b : random) {
            id.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        if (!replace) {
            return id.toString();
        }
        File tmp = new File(file.getPath() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(id.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            file.delete(); // only a damaged one can be there
            if (!tmp.renameTo(file)) {
                throw new IOException("rename failed");
            }
        } catch (IOException e) {
            Log.e(TAG, "Device id not saved; it lasts until the app restarts: " + e.getMessage());
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
        return id.toString();
    }

    /** {@link #read}, tried a few times: a failure may pass, and a new id means a new name. */
    @Nullable
    private static String readWithRetry(@NonNull File file) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                return read(file);
            } catch (IOException e) {
                if (attempt == 3) throw e;
                SystemClock.sleep(100);
            }
        }
    }

    /** The id in {@code file}; null when there is no file or it holds no id. */
    @Nullable
    private static String read(@NonNull File file) throws IOException {
        if (!file.exists()) {
            return null;
        }
        byte[] buf = new byte[LENGTH + 1];
        int n = 0;
        try (InputStream in = new FileInputStream(file)) {
            int r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) {
                n += r;
            }
        }
        String id = new String(buf, 0, n, StandardCharsets.UTF_8);
        return id.matches("[0-9a-f]{" + LENGTH + "}") ? id : null;
    }
}
