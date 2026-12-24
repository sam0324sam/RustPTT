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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import se.lublin.humla.Constants;
import se.lublin.humla.HumlaService;
import se.lublin.humla.exception.AudioException;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IMessage;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.Message;
import se.lublin.humla.model.Server;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.net.HumlaTCPMessageType;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.humla.protocol.HumlaTCPMessageListener;
import se.lublin.humla.util.HumlaException;
import se.lublin.humla.util.HumlaObserver;
import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.app.ServerConnectTask;
import se.lublin.mumla.db.MumlaSQLiteDatabase;
import se.lublin.mumla.service.ipc.TalkBroadcastReceiver;
import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.util.AppExecutors;
import se.lublin.mumla.map.MapState;
import se.lublin.mumla.update.AppUpdaterManager;
import se.lublin.mumla.audio.LastTalkPlayer;
import se.lublin.mumla.audio.PttSoundManager;
import se.lublin.mumla.logging.LogUploadClient;
import se.lublin.mumla.logging.RemoteLogUploader;
import se.lublin.mumla.servers.RenameNotice;
import se.lublin.mumla.audio.VoiceAnnouncementPlayer;
import se.lublin.humla.model.HumlaCoreMetrics;
import androidx.annotation.Nullable;
import se.lublin.humla.IHumlaSession;
import se.lublin.mumla.util.ServerConfigSync;
import se.lublin.mumla.RuntimeState;
import se.lublin.humla.ConnectionState;
import se.lublin.mumla.telemetry.TelemetryCodes;

/**
 * An extension of the Humla service with some added Mumla-exclusive non-standard Mumble features.
 * Created by andrew on 28/07/13.
 */
public class MumlaService extends HumlaService implements
        SharedPreferences.OnSharedPreferenceChangeListener,
        MumlaConnectionNotification.OnActionListener,
        MumlaReconnectNotification.OnActionListener, IMumlaService, RemoteOps {
    private static final String TAG = MumlaService.class.getName();

    /** In-app broadcast, received only while the service runs (receiver is registered in onCreate). */
    public static final String ACTION_ANNOUNCE_TIME = "se.lublin.mumla.action.ANNOUNCE_TIME";
    public static final String ACTION_BOOT_START = "se.lublin.mumla.action.BOOT_START";
    /** Sent by MumlaActivity.onCreate: connect by ourselves if the activity cannot (screen dark). */
    public static final String ACTION_AUTO_CONNECT = "se.lublin.mumla.action.AUTO_CONNECT";

    /** Undocumented constant that permits a proximity-sensing wake lock. */
    private static final int MAX_MESSAGE_LOG_SIZE = 200; // Prevent unbounded RAM growth during multi-week uptime

    private final Object mMessageLogLock = new Object();
    private final List<IChatMessage> mMessageLog = new ArrayList<>();

    private void appendMessageLog(IChatMessage msg) {
        synchronized (mMessageLogLock) {
            if (mMessageLog.size() >= MAX_MESSAGE_LOG_SIZE) {
                mMessageLog.remove(0);
            }
            mMessageLog.add(msg);
        }
    }

    private Settings mSettings;
    private RuntimeState mRuntimeState;
    private MumlaConnectionNotification mNotification;
    private MumlaMessageNotification mMessageNotification;
    private MumlaReconnectNotification mReconnectNotification;
    /** Proximity lock for handset mode. */
    /** What the user has already seen of the current error or outage. */
    private final OutageNotice mOutageNotice = new OutageNotice();
    private boolean mSuppressNotifications;

    /** What the pocket lock screen asks of this service. */
    private final PocketLockState.Actions mPocketLockActions = new PocketLockState.Actions() {
        @Override
        public void announceTime() {
            stopReplay(); // two voices at once: neither is understood
            announceCurrentTime();
        }

        @Override
        public void replayLastTalk() {
            MumlaService.this.replayLastTalk();
        }

        @Override
        public void adjustVolume(int delta) {
            adjustPocketLockedVolume(delta);
        }

        @Override
        public void playUnlockAck() {
            playPocketUnlockAckTone();
        }

        @Override
        public void playUnlockProgress() {
            if (mPttSoundManager != null) {
                mPttSoundManager.playUnlockProgressTone();
            }
        }

        @Override
        public void playUnlockBroken() {
            if (mPttSoundManager != null) {
                mPttSoundManager.playUnlockBrokenTone();
            }
        }

        @Override
        public void onLocked() {
            mTheater.onLocked();
        }

        @Override
        public void onUnlocking() {
            mTheater.onUnlocked();
        }

        @Override
        public boolean isScreenKeptDark() {
            return mTheater.isOn();
        }

        @Override
        public void onUnlocked() {
            mTheater.onUnlocked();
            notifyUserActivity(); // here, not in MumlaActivity: that one is not bound yet
        }
    };

    private static final long READER_CHECK_MS = 2_000L;
    /** Keeps the pocket-locked screen dark, whatever key is pressed. */
    private final PocketTheater mTheater = new PocketTheater(new PocketTheater.Host() {
        @Override
        public boolean isAllowed() {
            return mHardwareKeyBridge != null && TheaterSetting.isAllowed(MumlaService.this);
        }

        @Override
        public boolean write(boolean on) {
            return TheaterSetting.write(MumlaService.this, on);
        }

        @Override
        public void checkReader() {
            mUiHandler.removeCallbacks(mReaderSilent);
            mUiHandler.postDelayed(mReaderSilent, READER_CHECK_MS);
            mHardwareKeyBridge.checkReader();
        }

        @Override
        public void turnScreenOff() {
            ScreenOff.now(MumlaService.this);
        }

        @Override
        public boolean isScreenOn() {
            return ((PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
        }

        @Override
        public void retryDarken() {
            mUiHandler.postDelayed(mRetryDarken, PocketTheater.RETRY_MS);
        }

        @Override
        public void cancelRetry() {
            mUiHandler.removeCallbacks(mRetryDarken);
        }
    });
    private final Runnable mRetryDarken = mTheater::onRetryDarken;
    private final Runnable mReaderSilent = mTheater::onReaderSilent;

    private BroadcastReceiver mTalkReceiver;
    PttSoundManager mPttSoundManager;
    Handler mUiHandler;
    private IdlePocketLock mIdlePocketLock;
    private BroadcastReceiver mScreenOnReceiver; // on and off
    private volatile long mLastBusyToastTime = 0;
    private final SessionGateway mSessionGateway = new SessionGateway(this);
    /** The PTT state machine and its MumlaPtt thread (see {@link PttController}). */
    final PttController mPtt = new PttController(this);
    /** The top hardware LED (see {@link HardwareLedController}). */
    private final HardwareLedController mLed = new HardwareLedController(this);

    // Dedicated in-memory WAV player for time & battery voice announcements
    VoiceAnnouncementPlayer mVoiceAnnouncementPlayer;
    private LastTalkPlayer mLastTalkPlayer;
    // Short CPU wakelock for lock tone playback while screen turns off
    private PowerManager.WakeLock mToneWakeLock;

    // Battery & voltage monitor (unplug settle window, TX-sag debounce, PTT deferral)
    BatteryMonitor mBatteryMonitor;

    // Decoupled hardware key bridge (WindowManager logcat) + dual-path PTT debouncer
    private HardwareKeyBridge mHardwareKeyBridge;
    PttEventDebouncer mPttDebouncer;
    private BroadcastReceiver mAuxCommandReceiver;

    /** Remote users talking in our channel (talk-state callbacks, main thread); drives the RX LED. */
    final RemoteSpeakers mActiveRemoteSpeakers = new RemoteSpeakers();

    private final HumlaObserver mObserver = new HumlaObserver() {
        @Override
        public void onConnecting() {
            hideReconnectNotification();

            if (mNotification == null) {
                mNotification = MumlaConnectionNotification.create(MumlaService.this,
                        getString(R.string.mumlaConnecting),
                        MumlaService.this);
            } else {
                mNotification.setReconnecting(false);
                mNotification.setActionsShown(false);
                mNotification.setCustomContentText(getString(R.string.mumlaConnecting));
            }
            mNotification.show();

            if (isReconnecting()) {
                TelemetryStore.getInstance(MumlaService.this).incrementCounter(TelemetryCodes.RECONNECT_ATTEMPT_TOTAL);
            }

            mOutageNotice.onAttempt(isRetryAttempt());
            updateHardwareLed(true);
            GpsBeaconManager.getInstance(MumlaService.this).onConnectionStateChanged();
        }

        @Override
        public void onConnected() {
            mOutageNotice.onConnected();
            if (mNotification == null) {
                mNotification = MumlaConnectionNotification.create(MumlaService.this,
                        getString(R.string.connected),
                        MumlaService.this);
            }
            mNotification.setReconnecting(false);
            mNotification.setCustomContentText(getString(R.string.connected));
            mNotification.setActionsShown(true);
            mNotification.show();
            updateHardwareLed(true);
            GpsBeaconManager.getInstance(MumlaService.this).onConnectionStateChanged();
            autoJoinLastChannel();
        }

        @Override
        public void onDisconnected(HumlaException e) {
            mAutoJoinGeneration++;
            mPendingAutoJoinChannel = LastChannelStore.NONE;
            if (mReconnectAfterConfigChange) {
                mReconnectAfterConfigChange = false;
                if (e != null) {
                    // It was lost before our disconnect: without this, the retry uses the old server.
                    mStartupAutoConnector.restartNow("config");
                } else {
                    mStartupAutoConnector.connectNow("config");
                }
            }
            mActiveRemoteSpeakers.clear();
            if (mIdlePocketLock != null) {
                mIdlePocketLock.reschedule(); // not in a channel any more: disarms
            }
            detachMapState();
            mPtt.runOnPtt(mPtt::stopTalkingAndCleanup);
            updateHardwareLed(true);
            // Keeps GPS sampling (GPS only, queued) while auto-reconnecting; stops it when logged out.
            GpsBeaconManager.getInstance(MumlaService.this).onConnectionStateChanged();

            TelemetryStore telemetry = TelemetryStore.getInstance(MumlaService.this);
            if (e != null) {
                telemetry.incrementCounter(TelemetryCodes.DISCONNECT_TOTAL);
                int reasonOrd = e.getReason() != null ? e.getReason().ordinal() : -1;
                telemetry.recordEvent(TelemetryCodes.NET_DISCONNECTED, reasonOrd, isReconnecting() ? 1 : 0);
            }

            if (e != null && isReconnecting()) {
                // P0 FGS Keep-Alive: keep the single persistent FGS notification alive across
                // automatic reconnects by updating it in place (NEVER call stopForeground(true)!).
                hideReconnectNotification();
                if (mNotification == null) {
                    mNotification = MumlaConnectionNotification.create(MumlaService.this,
                            getString(R.string.mumlaConnecting),
                            MumlaService.this);
                }
                String reconnectText = (e.getMessage() != null && !e.getMessage().isEmpty())
                        ? getString(R.string.attempting_reconnect, e.getMessage())
                        : getString(R.string.mumlaConnecting);
                mNotification.setReconnecting(true);
                mNotification.setActionsShown(false);
                mNotification.setCustomContentText(reconnectText);
                mNotification.show();
                return;
            }

            mOutageNotice.onStopped();
            if (keepRadioAwakeForPtt()) {
                return;
            }

            // User-initiated disconnect (e == null) or auto-reconnect disabled: drop FGS cleanly
            if (mNotification != null) {
                mNotification.hide();
                mNotification = null;
            }
            hideReconnectNotification();
            if (e != null && !mSuppressNotifications) {
                mReconnectNotification =
                        MumlaReconnectNotification.show(MumlaService.this,
                                e.getMessage(),
                                false, MumlaService.this);
            }
        }

        @Override
        public void onUserConnected(IUser user) {
            // Skip automatic avatar and comment blob fetching on walkie-talkie to save bandwidth and RAM
        }

        @Override
        public void onUserStateUpdated(IUser user) {
            if (user == null) {
                return;
            }

            int selfSession;
            try {
                selfSession = getSessionId();
            } catch (IllegalStateException e) {
                Log.d(TAG, "exception in onUserStateUpdated: " + e);
                return;
            }

            if (user.getSession() == selfSession) {
                if (user.getChannel() != null && user.getChannel().getId() >= 0) {
                    mLastChannelStore.save(getTargetServer(), user.getChannel().getId(),
                            mPendingAutoJoinChannel);
                }
                // A radio has no mute or deafen (removed: a stray key press silenced PTT with no sign of it).
                // Undo one an older version or another client left on the server.
                if (user.isSelfMuted() || user.isSelfDeafened()) {
                    Log.i(TAG, "Self mute/deafen found on the server: clearing it");
                    setSelfMuteDeafState(false, false);
                }
                if (mNotification != null) {
                    mNotification.setCustomContentText(getString(R.string.connected));
                    mNotification.show();
                }
            }
        }

        @Override
        public void onMessageLogged(IMessage message) {
            if (mSettings.isChatNotifyEnabled()) {
                mMessageNotification.show(message);
            }

            appendMessageLog(new IChatMessage.TextMessage(message));
        }

        @Override
        public void onLogInfo(String message) {
            appendMessageLog(new IChatMessage.InfoMessage(IChatMessage.InfoMessage.Type.INFO, message));
        }

        @Override
        public void onLogWarning(String message) {
            appendMessageLog(new IChatMessage.InfoMessage(IChatMessage.InfoMessage.Type.WARNING, message));
        }

        @Override
        public void onLogError(String message) {
            appendMessageLog(new IChatMessage.InfoMessage(IChatMessage.InfoMessage.Type.ERROR, message));
        }

        @Override
        public void onPermissionDenied(String reason) {
            if (mNotification != null && !mSuppressNotifications) {
                mNotification.show();
            }
        }

        @Override
        public void onUserTalkStateUpdated(IUser user) {
            if (user == null) return;
            int selfSession = -1;
            try {
                selfSession = getSessionId();
            } catch (IllegalStateException e) {
                Log.d(TAG, "exception in onUserTalkStateUpdated: " + e);
            }

            if (user.getSession() != selfSession) {
                IChannel currentChannel = mSessionGateway.selfChannel();
                boolean inOurChannel = currentChannel != null && user.getChannel() != null
                        && user.getChannel().getId() == currentChannel.getId();
                // The server judges the floor; this only drives the RX LED. The start and end
                // tones are synthesized in the Rust RxMixerEngine.
                mActiveRemoteSpeakers.onTalkState(user.getSession(),
                        user.getTalkState() != TalkState.PASSIVE, inOurChannel);
                updateHardwareLed(false);
            }
        }
    };

    /** Asks the service to make the start-up connect itself (see {@link StartupAutoConnect}). */
    public static void requestAutoConnect(Context context) {
        try {
            context.startService(new Intent(context, MumlaService.class).setAction(ACTION_AUTO_CONNECT));
        } catch (IllegalStateException e) {  // not allowed from the background on Android 8+: nothing to do then
            Log.w(TAG, "Startup auto-connect request refused: " + e.getMessage());
        }
    }

    private StartupAutoConnector mStartupAutoConnector;
    private LastChannelStore mLastChannelStore;
    /** Channel an auto-join is about to enter; other channels are not saved until it runs. */
    private volatile int mPendingAutoJoinChannel = LastChannelStore.NONE;
    /** Bumped per auto-join and on disconnect so a stale delayed join does nothing. Main thread. */
    private int mAutoJoinGeneration = 0;

    /** Goes back to the channel last confirmed on this server (walkie-talkie behaviour). */
    private void autoJoinLastChannel() {
        final int lastChannel = mLastChannelStore.get(getTargetServer());
        if (lastChannel < 0) {
            return;
        }
        final int generation = ++mAutoJoinGeneration;
        mPendingAutoJoinChannel = lastChannel;
        mUiHandler.postDelayed(() -> {
            if (generation != mAutoJoinGeneration) {
                return; // disconnected or superseded by a newer connection
            }
            mPendingAutoJoinChannel = LastChannelStore.NONE;
            if (isSynchronized()) {
                Log.i(TAG, "Auto-joining remembered channel ID: " + lastChannel);
                if (!mSessionGateway.join(lastChannel)) {
                    Log.w(TAG, "Could not auto-join channel " + lastChannel);
                }
            }
        }, LastChannelStore.AUTO_JOIN_DELAY_MS);
    }
    /** Set when a config change disconnected us: connect to the new default once the disconnect lands. */
    private boolean mReconnectAfterConfigChange;

    /** The one place that decides what a changed server config file does to the connection. */
    private final ServerConfigSync.Listener mServerConfigListener = change -> {
        switch (ServerConfigSync.reconnectAction(getConnectionState(), isStoppedByUser())) {
            case CONNECT:
                mStartupAutoConnector.schedule("config");
                break;
            case RECONNECT:
                Log.i(TAG, "Server config changed while connected: reconnecting (" + change + ")");
                mReconnectAfterConfigChange = true;
                disconnect();
                break;
            case RESTART:
                Log.i(TAG, "Server config changed while connecting or lost: starting over (" + change + ")");
                mStartupAutoConnector.restartNow("config");
                break;
            default:
                break;
        }
    };

    /** The user disconnected, or cancelled the reconnect: a config change does not connect again. */
    private boolean isStoppedByUser() {
        return mRuntimeState.isUserDisconnected() || isReconnectPaused();
    }

    private final StartupAutoConnector.Host mStartupAutoConnectHost = new StartupAutoConnector.Host() {
        @Override
        public boolean isIdle() {
            return getConnectionState() == ConnectionState.DISCONNECTED;
        }

        @Override
        public boolean isStoppedByUser() {
            return MumlaService.this.isStoppedByUser();
        }

        @Override
        public void connect(@NonNull Server server) {
            if (server.isSaved()) {
                mRuntimeState.setLastServer(server.getId());
            }
            MumlaSQLiteDatabase db = MumlaSQLiteDatabase.getInstance(getApplicationContext());
            new ServerConnectTask(getApplicationContext(), db).execute(server);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_BOOT_START.equals(action)) {
            mRuntimeState.setUserDisconnected(false);  // a boot or an app update starts afresh, as the screen always did
        }
        if (intent == null || ACTION_BOOT_START.equals(action) || ACTION_AUTO_CONNECT.equals(action)) {
            // intent == null: the system restarted us after killing the process (START_STICKY below)
            mStartupAutoConnector.schedule(intent == null ? "restarted" : action.substring(action.lastIndexOf('.') + 1));
        }
        if (intent != null && (ACTION_BOOT_START.equals(intent.getAction())
                || ACTION_CONNECT.equals(intent.getAction()))) {
            // Honor Android 8+ startForegroundService() 5s contract synchronously
            if (mNotification == null) {
                mNotification = MumlaConnectionNotification.create(
                        this, getString(R.string.mumlaConnecting), this);
            }
            if (!mNotification.isForegroundActive()) {
                mNotification.show();
            }
        }
        super.onStartCommand(intent, flags, startId);
        // Sticky: if the system kills the process, it restarts the service and the start-up connect runs again.
        return START_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mUiHandler = new Handler(Looper.getMainLooper());
        mPtt.start();
        TelemetryStore.getInstance(this).markSessionAlive(BuildConfig.GIT_SHA);
        registerObserver(mObserver);

        // Register for preference changes
        mSettings = Settings.getInstance(this);
        mRuntimeState = RuntimeState.getInstance(this);
        mStartupAutoConnector = new StartupAutoConnector(this, mSettings, mStartupAutoConnectHost);
        mLastChannelStore = new LastChannelStore(this);
        // HumlaService applies this wiring to every new connection (each reconnect builds one).
        GpsBeaconManager gps = GpsBeaconManager.getInstance(this);
        getRustpttLink().setPingPayloadProvider(gps.payloadProvider());
        getRustpttLink().setHeartbeatListener(gps.heartbeatListener());
        getRustpttLink().addMessageHandler(mRustpttLocationHandler);
        ServerConfigSync.getInstance(this).addListener(mServerConfigListener);
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        preferences.registerOnSharedPreferenceChangeListener(this);
        startIdlePocketLock();

        mMessageNotification = new MumlaMessageNotification(MumlaService.this);
        mPttDebouncer = new PttEventDebouncer();

        // Initialize zero-latency PTT sound synthesizer (async pre-warm) and voice player
        mPttSoundManager = new PttSoundManager(this::playNativePttTone);
        mVoiceAnnouncementPlayer = new VoiceAnnouncementPlayer(
                this,
                new VoiceAnnouncementPlayer.NativeVoiceRouter() {
                    @Override
                    public int playNativeMop1(byte[] packedClips, float gain) {
                        return playNativeMop1Announcement(packedClips, gain);
                    }

                    @Override
                    public void stopNative() {
                        playNativePttTone(se.lublin.humla.audio.RxEngineNative.RX_LOCAL_TONE_STOP);
                    }
                });
        mLastTalkPlayer = LastTalkPlayer.create(this);
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mToneWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:TonePlayback");
                mToneWakeLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {}

        // Register PTT broadcast receiver (Anysecu hardware key + Mumla standard IPC)
        mTalkReceiver = new TalkBroadcastReceiver(this);
        IntentFilter pttFilter = new IntentFilter();
        pttFilter.addAction(TalkBroadcastReceiver.BROADCAST_TALK);
        pttFilter.addAction(TalkBroadcastReceiver.BROADCAST_PTT_DOWN);
        pttFilter.addAction(TalkBroadcastReceiver.BROADCAST_PTT_UP);
        pttFilter.addAction("android.intent.action.PTT.down");
        pttFilter.addAction("android.intent.action.PTT.up");
        ContextCompat.registerReceiver(this, mTalkReceiver, pttFilter, ContextCompat.RECEIVER_EXPORTED);

        PocketLockState.setActions(mPocketLockActions);
        initBatteryMonitoring();

        mHardwareKeyBridge = new HardwareKeyBridge(this, mUiHandler, mPtt.handler(), new HardwareKeyBridge.Callback() {
            @Override
            public void onPttDown(@NonNull PttEventDebouncer.Source source) {
                onPttDownFromSource(source);
            }

            @Override
            public void onPttUp(@NonNull PttEventDebouncer.Source source) {
                onPttUpFromSource(source);
            }

            @Override
            public void onPttKeyLine() {
                mPtt.onPttKeyLineSeen();
            }

            @Override
            public void onPocketLockTriggered() {
                triggerPocketLock();
            }

            @Override
            public boolean isPocketLocked() {
                return PocketLockState.isLocked();
            }

            @Override
            public void onPocketVolDownPress() {
                PocketLockState.notifyVolumeDownPress();
            }

            @Override
            public void onPocketVolDownRelease() {
                PocketLockState.notifyVolumeDownRelease();
            }

            @Override
            public void onPocketVolUpEvent(boolean isDown) {
                PocketLockState.notifyVolumeUpEvent(isDown);
            }

            @Override
            public void onPocketDpadDownPress(long pressUptimeMs) {
                PocketLockState.notifyDpadDownPress(pressUptimeMs);
            }

            @Override
            public void onPocketDpadDownRelease(long pressUptimeMs, long releaseUptimeMs) {
                PocketLockState.notifyDpadDownRelease(pressUptimeMs, releaseUptimeMs);
            }

            @Override
            public void onPocketPowerKeyPress() {
                mTheater.onPowerKey();
            }

            @Override
            public void onPocketOtherKeyPress(int keyCode) {
                PocketLockState.notifyOtherKeyPress(keyCode);
            }

            @Override
            public void onReaderStarted() {
                mUiHandler.post(mTheater::onReaderStarted);
            }

            @Override
            public void onReaderAnswered() {
                mUiHandler.post(mTheater::onReaderAnswered);
            }

            @Override
            public void onReaderLost() {
                if (mTheater.isOn()) {
                    // Nobody would see the release of a press now, whoever reported it.
                    onPttUpFromSource(PttEventDebouncer.Source.LOGCAT);
                }
                mUiHandler.post(mTheater::onReaderLost);
            }
        });
        mHardwareKeyBridge.start();
        if (PocketLockState.isLocked()) {
            mTheater.onLocked(); // locked under an earlier instance of this service
        }

        // Register auxiliary broadcast commands (ANNOUNCE_TIME, POCKET_LOCK)
        mAuxCommandReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String action = intent.getAction();
                if (ACTION_ANNOUNCE_TIME.equals(action)) {
                    announceCurrentTime();
                } else if ("se.lublin.mumla.action.POCKET_LOCK".equals(action)) {
                    triggerPocketLock();
                }
            }
        };
        IntentFilter auxFilter = new IntentFilter();
        auxFilter.addAction(ACTION_ANNOUNCE_TIME);
        auxFilter.addAction("se.lublin.mumla.action.POCKET_LOCK");
        ContextCompat.registerReceiver(this, mAuxCommandReceiver, auxFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        // Start Timezone Guardian (IP auto-calibration & hourly system timezone guard)
        TimezoneGuardianManager.getInstance(this).start();
        // Start Low-Power GPS Beacon Manager
        GpsBeaconManager.getInstance(this).start(new ConnectionView() {
            @Override
            public boolean isConnected() {
                return MumlaService.this.isConnected();
            }

            @Override
            public boolean isOffline() {
                return BeaconScheduler.wantsOfflineSampling(getConnectionState(), isReconnecting());
            }

            @Override
            public void requestHeartbeatNow() {
                getRustpttLink().requestHeartbeatNow();
            }

            @Override
            public HumlaCoreMetrics coreMetrics() {
                return getCoreMetricsSnapshot();
            }
        });
        SessionIdentity.setSource(new SessionIdentity.Source() {
            @Override
            public String selfName() {
                IUser self = mSessionGateway.selfUser();
                return self != null ? self.getName() : null;
            }

            @Override
            public String targetUsername() {
                Server target = getTargetServer();
                return target != null ? target.getUsername() : null;
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new MumlaBinder(this);
    }

    @Override
    public void onDestroy() {
        if (mStartupAutoConnector != null) {
            mStartupAutoConnector.cancel();
        }
        ServerConfigSync.getInstance(this).removeListener(mServerConfigListener);
        // HumlaService detaches observers before disconnecting, so no disconnect callback reaches us.
        detachMapState();
        GpsBeaconManager.getInstance(this).stop();
        SessionIdentity.setSource(null);
        TimezoneGuardianManager.getInstance(this).stop();
        mTheater.onUnlocked(); // no key gets through without the service
        mUiHandler.removeCallbacks(mReaderSilent);
        if (mHardwareKeyBridge != null) {
            mHardwareKeyBridge.stop();
            mHardwareKeyBridge = null;
        }
        // The cleanup finishes (its LED writes included) before the final LED_OFF; if the PTT
        // thread is stuck, mLedShutdown still keeps any later write off the LED.
        mPtt.shutdown();
        mLed.shutdown();

        if (mBatteryMonitor != null) {
            mBatteryMonitor.stop();
            mBatteryMonitor = null;
        }
        if (mAuxCommandReceiver != null) {
            try { unregisterReceiver(mAuxCommandReceiver); } catch (Exception ignored) {}
            mAuxCommandReceiver = null;
        }
        if (mUiHandler != null) {
            mUiHandler.removeCallbacksAndMessages(null);
        }
        stopReplay();
        if (mVoiceAnnouncementPlayer != null) {
            mVoiceAnnouncementPlayer.release();
            mVoiceAnnouncementPlayer = null;
        }
        releaseToneWakeLock();
        if (PocketLockState.actions() == mPocketLockActions) {
            PocketLockState.setActions(null);
        }

        if (mNotification != null) {
            mNotification.hide();
            mNotification = null;
        }
        hideReconnectNotification();

        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        preferences.unregisterOnSharedPreferenceChangeListener(this);
        stopIdlePocketLock();
        if (mTalkReceiver != null) {
            try {
                unregisterReceiver(mTalkReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mTalkReceiver = null;
        }

        if (mPttSoundManager != null) {
            mPttSoundManager.release();
            mPttSoundManager = null;
        }

        unregisterObserver(mObserver);
        clearMessageLog();
        if (mMessageNotification != null) {
            mMessageNotification.dismiss();
        }
        TelemetryStore.getInstance(this).markSessionCleanExit();
        super.onDestroy();
    }

    /** Log uploads over the Mumble connection (crash, manual, server-requested). */
    private LogUploadClient mLogUploaderInstance;

    private synchronized LogUploadClient logUploader() {
        if (mLogUploaderInstance == null) {
            mLogUploaderInstance = new LogUploadClient(this::sendRustpttLog,
                    (task, ms) -> AppExecutors.scheduled().schedule(task, ms, TimeUnit.MILLISECONDS));
        }
        return mLogUploaderInstance;
    }

    /** Server asks every reporter for its position now (RustPTT LOCATE_NOW fan-out). Runs on the main thread. */
    private final HumlaTCPMessageListener mRustpttLocationHandler = new HumlaTCPMessageListener.Stub() {
        @Override
        public void messageRustpttLocation(Mumble.RustpttLocation msg) {
            if (msg.getKind() == Mumble.RustpttLocation.Kind.REPORT_NOW) {
                GpsBeaconManager.getInstance(MumlaService.this).reportNow();
            } else if (msg.getKind() == Mumble.RustpttLocation.Kind.SNAPSHOT
                    || msg.getKind() == Mumble.RustpttLocation.Kind.UPDATE) {
                MapState.get().onLocationMessage(msg);
            }
        }

        /** Floor control (any kind marks the server floor-capable). Runs on the main thread. */
        @Override
        public void messageRustpttFloor(Mumble.RustpttFloor msg) {
            mPtt.onFloorMessage(msg);
        }

        /** Server answer to an OTA CHECK/GET. Runs on the main thread; AppUpdaterManager hands it off. */
        @Override
        public void messageRustpttOta(Mumble.RustpttOta msg) {
            AppUpdaterManager.onOtaMessage(msg);
        }

        /** REQUEST asks for a log now; ACK answers one of our uploads. Runs on the main thread. */
        @Override
        public void messageRustpttLog(Mumble.RustpttLog msg) {
            switch (msg.getKind()) {
                case REQUEST:
                    // Building and compressing the log is slow: never on the main thread.
                    RemoteLogUploader.uploadDiagnosticLogAsync(MumlaService.this, logUploader(),
                            RemoteLogUploader.REASON_REMOTE, msg.getRequestId(),
                            coreMetricsSnapshot(), null);
                    break;
                case ACK:
                    // The next queued upload is sent from the ACK, so hand off the main thread.
                    AppExecutors.io().execute(() -> logUploader().onMessage(msg));
                    break;
                default:
                    break;
            }
        }
    };

    @Override
    public void onConnectionSynchronized() {
        try {
            super.onConnectionSynchronized();
        } catch (RuntimeException e) {
            Log.d(TAG, "exception in onConnectionSynchronized: " + e);
            return;
        }

        // Cache active username for crash-safe reporting (zero SQLite in CrashLogHandler)
        try {
            IUser self = getSessionUser();
            if (self != null && self.getName() != null) {
                RemoteLogUploader.cacheUsername(this, self.getName());
                RenameNotice.onLoggedIn(this, getTargetServer(), self.getName());
            }
        } catch (Exception ignored) {}

        if (mIdlePocketLock != null) {
            mIdlePocketLock.onUserActivity(); // joining a channel starts the idle count
        }

        // Ensure proximity lock is never left active (handset mode removed)

        RemoteLogUploader.uploadPendingCrashIfAny(this, logUploader());
        Server target = getTargetServer();
        if (target != null) {
            MapState.get().onServerConnected(target.getHost().toLowerCase(Locale.ROOT) + ":" + target.getPort());
        }
        MapState.get().setSender(this::sendRustpttLocation);
        MapState.get().subscription().onConnected();
        AppUpdaterManager.setSender(this::sendRustpttOta);
        AppUpdaterManager.setVoiceActivity(new AppUpdaterManager.VoiceActivity() {
            @Override
            public boolean isSelfTalking() {
                return isTalking() || mPtt.isPendingPermitTx();
            }

            @Override
            public boolean isSomebodyTalking() {
                return !mActiveRemoteSpeakers.isEmpty();
            }
        });
    }

    @Override
    public void onConnectionDisconnected(HumlaException e) {
        mPtt.onConnectionEnding(e == null);
        mPtt.runOnPtt(mPtt::onConnectionReset);
        super.onConnectionDisconnected(e);
        mPtt.onAudioReleased();
        AppUpdaterManager.onDisconnected();
        logUploader().onDisconnected();
        detachMapState();


        clearMessageLog();
        if (mMessageNotification != null) {
            mMessageNotification.dismiss();
        }
    }

    /**
     * Called when the user makes a change to their preferences.
     * Should update all preferences relevant to the service.
     */
    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key == null) {
            return;
        }
        Bundle changedExtras = new Bundle();
        boolean requiresReconnect = false;
        switch (key) {
            case Settings.PREF_IDLE_POCKET_LOCK:
                if (mIdlePocketLock != null) {
                    mIdlePocketLock.onUserActivity(); // the new time counts from now
                }
                break;
            case Settings.PREF_AMPLITUDE_BOOST:
                changedExtras.putFloat(EXTRAS_AMPLITUDE_BOOST,
                        mSettings.getAmplitudeBoostMultiplier());
                break;
            case Settings.PREF_INPUT_QUALITY:
                changedExtras.putInt(EXTRAS_INPUT_QUALITY, mSettings.getInputQuality());
                break;
            case Settings.PREF_FRAMES_PER_PACKET:
                changedExtras.putInt(EXTRAS_FRAMES_PER_PACKET, mSettings.getFramesPerPacket());
                break;
            default:
                break;
        }
        if (changedExtras.size() > 0) {
            try {
                requiresReconnect |= configureExtras(changedExtras);
            } catch (AudioException e) {
                Log.w(TAG, "Failed to reconfigure audio extras", e);
            }
        }

        if (requiresReconnect && isConnectionEstablished()) {
            Toast.makeText(this, R.string.change_requires_reconnect, Toast.LENGTH_LONG).show();
        }
    }

    private void hideReconnectNotification() {
        if (mReconnectNotification != null) {
            mReconnectNotification.hide();
            mReconnectNotification = null;
        }
    }

    @Override
    public void onCancelReconnect() {
        cancelReconnect();
    }

    @Override
    public void onReconnectNotificationDismissed() {
        mOutageNotice.markErrorShown();
    }

    @Override
    public void reconnect() {
        connect();
    }

    @Override
    public void cancelReconnect() {
        hideReconnectNotification();
        super.cancelReconnect();
        mOutageNotice.onStopped();
        GpsBeaconManager.getInstance(this).onConnectionStateChanged(); // no offline sampling now
        if (!isConnected() && !keepRadioAwakeForPtt() && mNotification != null) {
            mNotification.hide();
            mNotification = null;
        }
    }

    /**
     * A cancelled reconnect is resumed by the PTT key, which only a running service hears: on the
     * radio the foreground notification stays, and says so. False: nothing to keep.
     */
    private boolean keepRadioAwakeForPtt() {
        if (!isReconnectPaused() || DeviceRole.current(this) != DeviceRole.RADIO) {
            return false;
        }
        if (mNotification == null) {
            mNotification = MumlaConnectionNotification.create(this,
                    getString(R.string.reconnect_paused), this);
        }
        mNotification.setReconnecting(false);
        mNotification.setActionsShown(false);
        mNotification.setCustomContentText(getString(R.string.reconnect_paused));
        mNotification.show();
        return true;
    }

    @Override
    public void clearChatNotifications() {
        if (mMessageNotification != null) {
            mMessageNotification.dismiss();
        }
    }

    @Override
    public void markErrorShown() {
        mOutageNotice.markErrorShown();
        if (mReconnectNotification != null && !isReconnecting()) {
            hideReconnectNotification();
        }
    }

    @Override
    public boolean isErrorShown() {
        return mOutageNotice.isErrorShown(isReconnecting());
    }

    @Override
    public void acknowledgeOutage() {
        mOutageNotice.acknowledge();
    }

    @Override
    public boolean isOutageAcknowledged() {
        return mOutageNotice.isAcknowledged();
    }

    void showFloorBusyToast(@StringRes final int message) {
        long now = SystemClock.elapsedRealtime();
        if (now - mLastBusyToastTime > 1500) {
            mLastBusyToastTime = now;
            showPttToast(message);
        }
    }

    /** Like {@link #showFloorBusyToast}, but never dropped because another one was just shown. */
    void showPttToast(@StringRes final int message) {
        mUiHandler.post(() -> Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show());
    }

    /** True when connected, synchronized and in a channel: the only state that allows OTA. */
    public boolean isInChannel() {
        try {
            return isConnectionEstablished() && isSynchronized() && getSessionChannel() != null;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    /** Sends an OTA request to the server; false when there is no synchronized connection. */
    public boolean sendRustpttOta(Mumble.RustpttOta msg) {
        return getRustpttLink().send(msg, HumlaTCPMessageType.RustpttOta);
    }

    /** Sends a log message to the server; false when there is no synchronized connection. */
    public boolean sendRustpttLog(Mumble.RustpttLog msg) {
        return getRustpttLink().send(msg, HumlaTCPMessageType.RustpttLog);
    }

    /** Marks the map subscription disconnected and drops the sender so MapState keeps no reference to this service. */
    private void detachMapState() {
        MapState.get().subscription().onDisconnected();
        MapState.get().setSender(null);
        AppUpdaterManager.setSender(null);
        AppUpdaterManager.setVoiceActivity(null);
    }

    /** Sends a floor message (REQUEST, RELEASE) to the server; false when not synchronized. */
    public boolean sendRustpttFloor(Mumble.RustpttFloor msg) {
        return getRustpttLink().send(msg, HumlaTCPMessageType.RustpttFloor);
    }

    /** The UDP copy of a floor message; false without a synchronized connection or UDP engine. */
    public boolean sendRustpttFloorDatagram(Mumble.RustpttFloor msg) {
        return getRustpttLink().sendFloorDatagram(msg);
    }

    /** Sends a location message (subscribe, locate-now) to the server; false when not synchronized. */
    public boolean sendRustpttLocation(Mumble.RustpttLocation msg) {
        return getRustpttLink().send(msg, HumlaTCPMessageType.RustpttLocation);
    }

    /** Uploads the diagnostic log over the connection; {@code cb} gets null or an error text. */
    public void uploadDebugLog(String reason, LogUploadClient.Callback cb) {
        RemoteLogUploader.uploadDiagnosticLogAsync(this, logUploader(), reason, "",
                coreMetricsSnapshot(), cb);
    }

    @Nullable
    private HumlaCoreMetrics coreMetricsSnapshot() {
        return mSessionGateway.query(IHumlaSession::getCoreMetricsSnapshot, null);
    }

    /**
     * Source-aware entry point for hardware PTT DOWN events (BroadcastReceiver & Logcat bridge).
     * Deduplicates dual-path triggers within 80ms to eliminate double busy tones and state races.
     */
    public void onPttDownFromSource(@NonNull PttEventDebouncer.Source source) {
        HardwareKeyBridge bridge = mHardwareKeyBridge;
        if (source == PttEventDebouncer.Source.BROADCAST && bridge != null && bridge.isLateBroadcast()) {
            return;
        }
        mPtt.onPttDownFromSource(source);
    }

    /**
     * Source-aware entry point for hardware PTT UP events (BroadcastReceiver & Logcat bridge).
     */
    public void onPttUpFromSource(@NonNull PttEventDebouncer.Source source) {
        mPtt.onPttUpFromSource(source);
    }

    @Override
    public void onTalkKeyDown() {
        mPtt.onTalkKeyDown();
    }

    @Override
    protected void onPermitToneQueued(long nanoTime, long toneOrdinal) {
        mPtt.onPermitToneQueued(nanoTime, toneOrdinal);
    }

    @Override
    protected void onAudioHandlerRebuilt() {
        mPtt.onAudioHandlerRebuilt();
    }

    @Override
    protected void onPttMicFailed() {
        mPtt.onPttMicFailed();
    }

    @Override
    protected void onPttMicReady(long nanoTime) {
        mPtt.onPttMicReady();
    }

    @Override
    protected void onVoiceTerminatorSent() {
        mPtt.onVoiceTerminatorSent();
    }

    @Override
    protected void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
        mPtt.onPermitToneAcousticEnd(nanoTime, toneOrdinal);
    }

    @Override
    public void onTalkKeyUp() {
        mPtt.onTalkKeyUp();
    }

    void updateHardwareLed(boolean force) {
        mLed.updateHardwareLed(force);
    }

    void triggerBusyLed() {
        mLed.triggerBusyLed();
    }

    void scheduleHardwareLedResync(long delayMs) {
        mLed.scheduleHardwareLedResync(delayMs);
    }

    @Override
    public List<IChatMessage> getMessageLog() {
        synchronized (mMessageLogLock) {
            return Collections.unmodifiableList(new ArrayList<>(mMessageLog));
        }
    }

    @Override
    public void clearMessageLog() {
        synchronized (mMessageLogLock) {
            mMessageLog.clear();
        }
    }

    @Override
    public void setSuppressNotifications(boolean suppressNotifications) {
        mSuppressNotifications = suppressNotifications;
    }

    public static class MumlaBinder extends Binder {
        private final MumlaService mService;

        private MumlaBinder(MumlaService service) {
            mService = service;
        }

        public IMumlaService getService() {
            return mService;
        }

        public RemoteOps getRemoteOps() {
            return mService;
        }
    }

    @Override
    public Message sendUserTextMessage(int session, String message) {
        Message msg = super.sendUserTextMessage(session, message);
        appendMessageLog(new IChatMessage.TextMessage(msg));
        return msg;
    }

    @Override
    public Message sendChannelTextMessage(int channel, String message, boolean tree) {
        Message msg = super.sendChannelTextMessage(channel, message, tree);
        appendMessageLog(new IChatMessage.TextMessage(msg));
        return msg;
    }

    // =========================================================================
    // Anysecu PTT Hardware Integration & Auxiliary Functions
    // =========================================================================

    void playTotWarningTone() {
        if (mPttSoundManager != null) {
            mPttSoundManager.playTotWarningTone();
        }
    }

    public void playPocketUnlockAckTone() {
        if (mPttSoundManager != null) {
            mPttSoundManager.playUnlockAckTone();
        }
    }

    /** A key press, touch or PTT: restarts the idle pocket-lock count. Any thread. */
    @Override
    public void notifyUserActivity() {
        if (mIdlePocketLock != null) {
            mIdlePocketLock.onUserActivity();
        }
    }

    @Override
    public void notifyAppShown() {
        if (mIdlePocketLock != null) {
            mIdlePocketLock.onAppShown();
        }
    }

    @Override
    public SessionGateway getSessionGateway() {
        return mSessionGateway;
    }

    @Override
    public StartupAutoConnector getStartupAutoConnector() {
        return mStartupAutoConnector;
    }

    private void startIdlePocketLock() {
        mIdlePocketLock = new IdlePocketLock(mUiHandler, new IdlePocketLock.Host() {
            @Override public boolean isRadio() { return DeviceRole.current(MumlaService.this) == DeviceRole.RADIO; }
            @Override public boolean isInChannel() { return MumlaService.this.isInChannel(); }
            @Override public boolean isPocketLocked() { return PocketLockState.isLocked(); }
            @Override public int idleLockMinutes() { return IdlePocketLock.parseMinutes(mSettings.getIdlePocketLockRaw()); }
            @Override public void lock() { triggerPocketLock(); }
        });
        mScreenOnReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    mTheater.onScreenOff();
                } else {
                    mTheater.onScreenOn();
                    if (mIdlePocketLock != null) {
                        mIdlePocketLock.onScreenOn();
                    }
                }
            }
        };
        // A system broadcast: registering it needs no export flag on any API level.
        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(mScreenOnReceiver, screen);
    }

    private void stopIdlePocketLock() {
        if (mIdlePocketLock != null) {
            mIdlePocketLock.stop();
            mIdlePocketLock = null;
        }
        if (mScreenOnReceiver != null) {
            try { unregisterReceiver(mScreenOnReceiver); } catch (IllegalArgumentException ignored) {}
            mScreenOnReceiver = null;
        }
    }

    public synchronized void triggerPocketLock() {
        if (PocketLockState.isLocked()) {
            return;
        }
        Log.i(TAG, "Triggering Pocket Lock Mode");
        acquireToneWakeLock(800);

        if (mPttSoundManager != null) {
            mPttSoundManager.playLockTone();
        }

        if (!PocketLockState.show(this)) {
            Log.w(TAG, "Pocket lock screen not installed");
        }
    }

    public void adjustPocketLockedVolume(int delta) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int newVol = Math.max(0, Math.min(maxVol, curVol + delta));
            if (newVol != curVol) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0);
            }
            int spokenLevel = (maxVol > 15 && maxVol > 0)
                    ? Math.round(newVol * 15.0f / maxVol)
                    : newVol;
            Log.i(TAG, "Pocket-locked volume adjusted: " + curVol + " -> " + newVol + "/" + maxVol + " (spoken=" + spokenLevel + ")");
            if (mVoiceAnnouncementPlayer != null) {
                mVoiceAnnouncementPlayer.announceVolumeLevel(spokenLevel, isTalking());
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to adjust pocket-locked volume: " + e.getMessage());
        }
    }

    void acquireToneWakeLock(long timeoutMs) {
        PowerManager.WakeLock wl = mToneWakeLock;
        if (wl != null) {
            try {
                wl.acquire(timeoutMs);
            } catch (Exception ignored) {}
        }
    }

    private void releaseToneWakeLock() {
        PowerManager.WakeLock wl = mToneWakeLock;
        if (wl != null) {
            try {
                if (wl.isHeld()) {
                    wl.release();
                }
            } catch (Exception ignored) {}
        }
    }

    /** Plays the last thing somebody else said, connected or not. Whoever talks now goes first. */
    private void replayLastTalk() {
        if (mLastTalkPlayer == null || mPttSoundManager == null || isTalking() || mPtt.isPendingPermitTx()) {
            return;
        }
        LastTalkPlayer.Result result = mLastTalkPlayer.play();
        Log.i(TAG, "Replay of the last talk: " + result);
        switch (result) {
            case PLAYING:
                if (mVoiceAnnouncementPlayer != null) {
                    mVoiceAnnouncementPlayer.stop();
                }
                mPttSoundManager.playReplayTone();
                break;
            case NOTHING_TO_PLAY:
                acquireToneWakeLock(800);
                mPttSoundManager.playNothingToReplayTone();
                break;
            case SOMEBODY_TALKS:
                break;
        }
    }

    /** Any thread. */
    void stopReplay() {
        LastTalkPlayer player = mLastTalkPlayer;
        if (player != null) {
            player.stop();
        }
    }

    public void announceCurrentTime() {
        if (mVoiceAnnouncementPlayer != null) {
            mVoiceAnnouncementPlayer.announceCurrentTime(isTalking());
        }
    }

    private void initBatteryMonitoring() {
        if (mBatteryMonitor != null) return;
        mBatteryMonitor = new BatteryMonitor(this, mUiHandler, new BatteryMonitor.Listener() {
            @Override
            public void onBatteryStatusChanged(@NonNull BatteryMonitor.Snapshot snapshot) {
                GpsBeaconManager.getInstance(MumlaService.this)
                        .updateBatteryStatus(snapshot.percent, snapshot.isCharging);
                boolean lowBatt = BatteryPolicy.isLedLow(snapshot.percent, snapshot.isCharging);
                mLed.onLowBatteryLed(lowBatt);
            }

            @Override
            public boolean isTalking() {
                return MumlaService.this.isTalking();
            }

            @Override
            public void onAnnounceThreshold(int threshold, int audioResId,
                                            @NonNull BatteryMonitor.Snapshot snapshot) {
                playBatteryVoice(audioResId);
                if (threshold <= 20) {
                    GpsBeaconManager.getInstance(MumlaService.this)
                            .triggerImmediateBeacon("低電量" + threshold + "%告警");
                }
            }
        });
        mBatteryMonitor.start();
    }

    private void playBatteryVoice(final int resId) {
        if (mVoiceAnnouncementPlayer != null) {
            mVoiceAnnouncementPlayer.playBatteryVoice(resId);
        }
    }
}
