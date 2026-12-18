/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.service;

import static android.app.PendingIntent.FLAG_CANCEL_CURRENT;
import static android.app.PendingIntent.FLAG_IMMUTABLE;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;

import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import se.lublin.mumla.R;
import se.lublin.mumla.app.DrawerAdapter;
import se.lublin.mumla.app.MumlaActivity;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * Single persistent foreground-service notification state machine for MumlaService.
 * Keeps the FGS alive across automatic reconnect transitions by updating via
 * {@link NotificationManager#notify(int, Notification)} rather than dropping foreground state.
 */
public class MumlaConnectionNotification {
    private static final String TAG = "MumlaConnNotif";
    private static final String BROADCAST_MUTE = "b_mute";
    private static final String BROADCAST_DEAFEN = "b_deafen";
    private static final String BROADCAST_CANCEL_RECONNECT = "b_fgs_cancel_reconnect";

    private final Service mService;
    private final OnActionListener mListener;
    private String mCustomContentText;
    private boolean mActionsShown;
    private boolean mReconnecting;
    private boolean mShowing;
    private boolean mForegroundActive;
    private boolean mReceiverRegistered;
    private boolean mChannelCreated;
    private String mLastRenderedContentText;
    private boolean mLastRenderedActionsShown;
    private boolean mLastRenderedReconnecting;

    private final BroadcastReceiver mNotificationReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (BROADCAST_MUTE.equals(action)) {
                mListener.onMuteToggled();
            } else if (BROADCAST_DEAFEN.equals(action)) {
                mListener.onDeafenToggled();
            } else if (BROADCAST_CANCEL_RECONNECT.equals(action)) {
                mListener.onCancelReconnect();
            }
        }
    };

    public static MumlaConnectionNotification create(Service service, String contentText,
                                                     OnActionListener listener) {
        return new MumlaConnectionNotification(service, contentText, listener);
    }

    private MumlaConnectionNotification(Service service, String contentText,
                                        OnActionListener listener) {
        mService = service;
        mListener = listener;
        mCustomContentText = contentText;
        mActionsShown = false;
        mReconnecting = false;
    }

    public void setCustomContentText(String text) {
        mCustomContentText = text;
    }

    public void setActionsShown(boolean actionsShown) {
        mActionsShown = actionsShown;
    }

    public void setReconnecting(boolean reconnecting) {
        mReconnecting = reconnecting;
    }

    public boolean isForegroundActive() {
        return mForegroundActive;
    }

    /**
     * Shows or updates the persistent foreground notification.
     * Once FGS is active, subsequent updates use {@link NotificationManager#notify} so the
     * foreground service is never stopped/restarted across reconnect cycles.
     */
    public void show() {
        boolean contentUnchanged = (mCustomContentText == null)
                ? (mLastRenderedContentText == null)
                : mCustomContentText.equals(mLastRenderedContentText);
        if (mShowing && contentUnchanged
                && mActionsShown == mLastRenderedActionsShown
                && mReconnecting == mLastRenderedReconnecting) {
            return;
        }

        Notification notification = buildNotification();
        if (mForegroundActive) {
            notifyInPlace(notification);
        } else {
            startForegroundSafely(notification);
        }

        mShowing = true;
        mLastRenderedContentText = mCustomContentText;
        mLastRenderedActionsShown = mActionsShown;
        mLastRenderedReconnecting = mReconnecting;

        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BROADCAST_DEAFEN);
            filter.addAction(BROADCAST_MUTE);
            filter.addAction(BROADCAST_CANCEL_RECONNECT);
            try {
                ContextCompat.registerReceiver(mService, mNotificationReceiver, filter,
                        ContextCompat.RECEIVER_NOT_EXPORTED);
                mReceiverRegistered = true;
            } catch (IllegalArgumentException e) {
                mReceiverRegistered = true;
            }
        }
    }

    /**
     * Hides the notification, stops foreground mode, and unregisters the action receiver.
     * Should only be called on user-initiated disconnect, cancelReconnect, or service destroy.
     */
    public void hide() {
        if (mReceiverRegistered) {
            try {
                mService.unregisterReceiver(mNotificationReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mReceiverRegistered = false;
        }
        mShowing = false;
        mForegroundActive = false;
        mReconnecting = false;
        mLastRenderedContentText = null;
        try {
            mService.stopForeground(true);
        } catch (RuntimeException e) {
            Log.w(TAG, "stopForeground failed", e);
        }
        NotificationManager manager = (NotificationManager) mService.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NotificationIds.CONNECTION);
        }
    }

    private Notification buildNotification() {
        String channelId = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            channelId = "connected_channel";
            if (!mChannelCreated) {
                String channelName = mService.getString(R.string.connected);
                NotificationChannel chan = new NotificationChannel(channelId, channelName,
                        NotificationManager.IMPORTANCE_LOW);
                chan.setSound(null, null);
                chan.enableVibration(false);
                NotificationManager manager = mService.getSystemService(NotificationManager.class);
                if (manager != null) {
                    manager.createNotificationChannel(chan);
                }
                mChannelCreated = true;
            }
        }
        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(mService, channelId);

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.M) {
            builder.setContentTitle(mService.getString(R.string.app_name));
        }
        builder.setContentText(mCustomContentText);
        builder.setSmallIcon(R.drawable.ic_stat_notify);
        builder.setPriority(NotificationCompat.PRIORITY_LOW);
        builder.setCategory(NotificationCompat.CATEGORY_CALL);
        builder.setShowWhen(false);
        builder.setOngoing(true);
        builder.setOnlyAlertOnce(true);
        builder.setSound(null);
        builder.setVibrate(null);

        if (mReconnecting) {
            Intent cancelIntent = new Intent(BROADCAST_CANCEL_RECONNECT);
            cancelIntent.setPackage(mService.getPackageName());
            builder.addAction(R.drawable.ic_action_delete_dark,
                    mService.getString(R.string.cancel_reconnect),
                    PendingIntent.getBroadcast(mService, 3, cancelIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));
        } else if (mActionsShown) {
            Intent muteIntent = new Intent(BROADCAST_MUTE);
            muteIntent.setPackage(mService.getPackageName());
            Intent deafenIntent = new Intent(BROADCAST_DEAFEN);
            deafenIntent.setPackage(mService.getPackageName());

            builder.addAction(R.drawable.ic_action_microphone,
                    mService.getString(R.string.mute), PendingIntent.getBroadcast(mService, 1,
                            muteIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));
            builder.addAction(R.drawable.ic_action_audio,
                    mService.getString(R.string.deafen), PendingIntent.getBroadcast(mService, 2,
                            deafenIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));
        }

        Intent channelListIntent = new Intent(mService, MumlaActivity.class);
        channelListIntent.putExtra(MumlaActivity.EXTRA_DRAWER_FRAGMENT, DrawerAdapter.ITEM_SERVER);
        PendingIntent pendingIntent = PendingIntent.getActivity(mService, 0,
                channelListIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE);
        builder.setContentIntent(pendingIntent);

        return builder.build();
    }

    private void notifyInPlace(Notification notification) {
        try {
            NotificationManager manager = (NotificationManager) mService.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NotificationIds.CONNECTION, notification);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to update FGS notification in place", e);
        }
    }

    /**
     * Foreground service type masks to try on API 34+, best first: microphone (media playback without
     * the mic grant), with location added only while a location permission is granted. Each later
     * entry drops one type, so a refusal caused by one type does not cost the others.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    static int[] foregroundServiceTypeCandidates(boolean micGranted, boolean locationGranted) {
        int mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        int media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        int location = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        if (micGranted && locationGranted) {
            return new int[]{mic | location, mic, media | location, media};
        }
        if (micGranted) {
            return new int[]{mic, media};
        }
        if (locationGranted) {
            return new int[]{media | location, media};
        }
        return new int[]{media};
    }

    private void startForegroundSafely(Notification notification) {
        TelemetryStore telemetry = TelemetryStore.getInstance(mService);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            boolean hasMicPermission = ContextCompat.checkSelfPermission(
                    mService, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            // API 34+ throws SecurityException for a location FGS without a location grant at this moment.
            boolean hasLocationPermission = ContextCompat.checkSelfPermission(
                    mService, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(
                    mService, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            for (int types : foregroundServiceTypeCandidates(hasMicPermission, hasLocationPermission)) {
                try {
                    mService.startForeground(NotificationIds.CONNECTION, notification, types);
                    mForegroundActive = true;
                    telemetry.incrementCounter((types & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
                            ? "fgs_start_mic_total" : "fgs_start_media_total");
                    return;
                } catch (SecurityException | IllegalStateException e) {
                    Log.w(TAG, "Failed to start FGS with types 0x" + Integer.toHexString(types)
                            + ", trying the next fallback", e);
                }
            }
        } else {
            try {
                mService.startForeground(NotificationIds.CONNECTION, notification);
                mForegroundActive = true;
                telemetry.incrementCounter("fgs_start_mic_total");
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to start foreground service, posting regular notification instead", e);
            }
        }

        mForegroundActive = false;
        telemetry.incrementCounter("fgs_fallback_notif_total");
        telemetry.recordEvent(TelemetryStore.EVENT_SYS_FGS_FALLBACK, Build.VERSION.SDK_INT, 0);
        notifyInPlace(notification);
    }

    public interface OnActionListener {
        void onMuteToggled();
        void onDeafenToggled();
        default void onCancelReconnect() {}
    }
}
