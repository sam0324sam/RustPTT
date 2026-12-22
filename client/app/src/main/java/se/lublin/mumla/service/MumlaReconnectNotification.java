/*
 * Copyright (C) 2015 Andrew Comminos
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
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import se.lublin.mumla.R;

/**
 * A notification indicating disconnection / prompt to reconnect with the error message.
 * Uses {@link NotificationIds#RECONNECT} to avoid colliding with chat notifications.
 */
public class MumlaReconnectNotification {
    private static final String BROADCAST_DISMISS = "b_dismiss";
    private static final String BROADCAST_RECONNECT = "b_reconnect";
    private static final String BROADCAST_CANCEL_RECONNECT = "b_cancel_reconnect";

    private final Context mContext;
    private final OnActionListener mListener;
    private boolean mReceiverRegistered = false;

    private final BroadcastReceiver mNotificationReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (BROADCAST_DISMISS.equals(action)) {
                mListener.onReconnectNotificationDismissed();
            } else if (BROADCAST_RECONNECT.equals(action)) {
                mListener.reconnect();
            } else if (BROADCAST_CANCEL_RECONNECT.equals(action)) {
                mListener.cancelReconnect();
            }
        }
    };

    public static MumlaReconnectNotification show(Context context,
                                                  String error,
                                                  boolean autoReconnect,
                                                  OnActionListener listener) {
        MumlaReconnectNotification notification = new MumlaReconnectNotification(context, listener);
        notification.show(error, autoReconnect);
        return notification;
    }

    public MumlaReconnectNotification(Context context, OnActionListener listener) {
        mContext = context;
        mListener = listener;
    }

    public synchronized void show(String error, boolean autoReconnect) {
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BROADCAST_DISMISS);
            filter.addAction(BROADCAST_RECONNECT);
            filter.addAction(BROADCAST_CANCEL_RECONNECT);
            try {
                ContextCompat.registerReceiver(mContext, mNotificationReceiver, filter,
                        ContextCompat.RECEIVER_NOT_EXPORTED);
                mReceiverRegistered = true;
            } catch (IllegalArgumentException ignored) {
                mReceiverRegistered = true;
            }
        }

        String channelId = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            channelId = "reconnecting_channel";
            String channelName = "Reconnecting";
            NotificationChannel chan = new NotificationChannel(channelId, channelName,
                    NotificationManager.IMPORTANCE_DEFAULT);
            NotificationManager manager = mContext.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(chan);
            }
        }
        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(mContext, channelId);

        builder.setSmallIcon(R.drawable.ic_stat_notify);
        builder.setPriority(NotificationCompat.PRIORITY_MAX);
        builder.setDefaults(NotificationCompat.DEFAULT_VIBRATE | NotificationCompat.DEFAULT_LIGHTS);
        builder.setContentTitle(mContext.getString(R.string.mumlaDisconnected));
        builder.setContentText(error);

        Intent dismissIntent = new Intent(BROADCAST_DISMISS);
        dismissIntent.setPackage(mContext.getPackageName());
        builder.setDeleteIntent(PendingIntent.getBroadcast(mContext, 20,
                dismissIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));

        if (autoReconnect) {
            Intent cancelIntent = new Intent(BROADCAST_CANCEL_RECONNECT);
            cancelIntent.setPackage(mContext.getPackageName());
            builder.addAction(R.drawable.ic_action_delete_dark,
                    mContext.getString(R.string.cancel_reconnect), PendingIntent.getBroadcast(mContext, 21,
                            cancelIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));
            builder.setOngoing(true);
        } else {
            Intent reconnectIntent = new Intent(BROADCAST_RECONNECT);
            reconnectIntent.setPackage(mContext.getPackageName());
            builder.addAction(R.drawable.ic_action_move,
                    mContext.getString(R.string.reconnect), PendingIntent.getBroadcast(mContext, 22,
                            reconnectIntent, FLAG_CANCEL_CURRENT | FLAG_IMMUTABLE));
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(mContext, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        notifyCompat(builder.build());
    }

    @SuppressLint("MissingPermission")
    private void notifyCompat(Notification notification) {
        try {
            NotificationManagerCompat nmc = NotificationManagerCompat.from(mContext);
            nmc.notify(NotificationIds.RECONNECT, notification);
        } catch (SecurityException ignored) {
            // POST_NOTIFICATIONS not granted on Android 13+
        }
    }

    public synchronized void hide() {
        if (mReceiverRegistered) {
            try {
                mContext.unregisterReceiver(mNotificationReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mReceiverRegistered = false;
        }
        NotificationManagerCompat nmc = NotificationManagerCompat.from(mContext);
        nmc.cancel(NotificationIds.RECONNECT);
    }

    public interface OnActionListener {
        void onReconnectNotificationDismissed();
        void reconnect();
        void cancelReconnect();
    }
}
