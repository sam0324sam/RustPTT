package se.lublin.mumla.servers;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.util.Locale;

import se.lublin.humla.model.Server;
import se.lublin.mumla.R;
import se.lublin.mumla.service.NotificationIds;

/**
 * Tells the user once per server, as a quiet notification, that the server gave this device another
 * name than the one asked for. No dialog and no sound.
 */
public final class RenameNotice {
    private static final String PREFS = "rename_notice";
    private static final String CHANNEL = "rename_channel";

    private RenameNotice() {
    }

    /** Call after every login. {@code server} is the one connected to, {@code given} our name there. */
    public static void onLoggedIn(@NonNull Context context, @Nullable Server server, @Nullable String given) {
        if (server == null || given == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String key = server.getHost().toLowerCase(Locale.ROOT) + ":" + server.getEffectivePort()
                + "|" + LoginName.clean(server.getUsername());
        String notice = LoginName.noticeKey(server.getUsername(), given);
        if (notice.equals(prefs.getString(key, ""))) return;
        NotificationManagerCompat manager = NotificationManagerCompat.from(context);
        if (notice.isEmpty()) {
            prefs.edit().remove(key).apply();
            manager.cancel(NotificationIds.RENAMED); // we have the asked-for name again
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager system = context.getSystemService(NotificationManager.class);
            if (system != null) {
                system.createNotificationChannel(new NotificationChannel(CHANNEL,
                        context.getString(R.string.server_username), NotificationManager.IMPORTANCE_LOW));
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return; // told at a later login, once it is allowed
        }
        prefs.edit().putString(key, notice).apply();
        String text = context.getString(R.string.renamed_by_server, LoginName.clean(server.getUsername()), given);
        manager.notify(NotificationIds.RENAMED, new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentTitle(context.getString(R.string.renamed_title, given))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build());
    }
}
