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
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
import se.lublin.mumla.audio.PttSoundManager;
import se.lublin.mumla.logging.LogUploadClient;
import se.lublin.mumla.logging.RemoteLogUploader;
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
    /**
     * True if an error causing disconnection has been dismissed by the user.
     * This should serve as a hint not to bother the user.
     */
    private boolean mErrorShown;
    private boolean mSuppressNotifications;

    /** What the pocket lock screen asks of this service. */
    private final PocketLockState.Actions mPocketLockActions = new PocketLockState.Actions() {
        @Override
        public void announceTime() {
            announceCurrentTime();
        }

        @Override
        public void adjustVolume(int delta) {
            adjustPocketLockedVolume(delta);
        }

        @Override
        public void playUnlockAck() {
            playPocketUnlockAckTone();
        }
    };

    private BroadcastReceiver mTalkReceiver;
    private PttSoundManager mPttSoundManager;
    private Handler mUiHandler;
    /**
     * The PTT state machine runs here, not on the main looper: a screen wake or a busy UI can
     * block the main thread for ~100 ms right when a press is granted and its TX gate opens.
     * Owns mPendingPermitTx, the permit gate times, the liveness probe sequence, the debouncer
     * decisions, the key pre-warm state and the PTT timers (TOT, gate fallback).
     */
    private HandlerThread mPttThread;
    private Handler mPttHandler;
    private IdlePocketLock mIdlePocketLock;
    private BroadcastReceiver mScreenOnReceiver;
    private volatile long mLastIncomingVoiceEndTime = 0;
    private volatile long mLastBusyToastTime = 0;
    private volatile long mLastLocalSoundEndTime = 0;
    private boolean mPttWatchdogHeld = false;

    public synchronized void markLocalSoundPlaying(long durationMs) {
        long end = SystemClock.elapsedRealtime() + durationMs;
        if (end > mLastLocalSoundEndTime) {
            mLastLocalSoundEndTime = end;
        }
    }

    // Cached ALSA playback status probe (zero-allocation scan + Move-to-Front)
    private final AlsaPlaybackProbe mAlsaProbe = new AlsaPlaybackProbe();
    private final SessionGateway mSessionGateway = new SessionGateway(this);

    // Dedicated in-memory WAV player for time & battery voice announcements
    private VoiceAnnouncementPlayer mVoiceAnnouncementPlayer;
    // Short CPU wakelock for lock tone playback while screen turns off
    private PowerManager.WakeLock mToneWakeLock;

    // Battery & voltage monitor (unplug settle window, TX-sag debounce, PTT deferral)
    private BatteryMonitor mBatteryMonitor;

    // Decoupled hardware key bridge (WindowManager logcat) + dual-path PTT debouncer
    private HardwareKeyBridge mHardwareKeyBridge;
    private PttEventDebouncer mPttDebouncer;
    /** Speculative speaker pre-warm on the system's PTT key log line; main thread only. */
    private final PttKeyPrewarm mPttKeyPrewarm = new PttKeyPrewarm();
    /** After a pre-warm's hold ends the stopped track still drains its buffer (up to ~80 ms). */
    private static final long PREWARM_ALSA_DRAIN_MS = 100L;
    private final Runnable mPttKeyPrewarmTimeout = () -> {
        if (mPttKeyPrewarm.onTimeout(SystemClock.elapsedRealtime())) {
            Log.i("MumlaPttDiag", "key pre-warm lapsed: no PTT press within "
                    + PttKeyPrewarm.PREWARM_TIMEOUT_MS + " ms");
        }
    };
    private BroadcastReceiver mAuxCommandReceiver;

    // Time-Out Timer (TOT 60s)
    private static final long TOT_TIMEOUT_MS = 60000;
    // Guard so the transmitter's own 50 ms 900->1200 Hz permit tone finishes cleanly before TX
    // starts (tone + the same 45 ms margin the old 100 ms tone had); used when the tone cannot
    // report its end (Java fallback tone, AAudio TX path).
    private static final long PERMIT_TONE_MIC_GUARD_MS = 95L;
    /** Local-sound guard for the native permit tone: 50 ms tone + 100 ms drain tail + margin. */
    private static final long PERMIT_TONE_LOCAL_SOUND_MS = 230L;
    /**
     * With a gated mic the TX gate is the permit tone's acoustic end as the output reports it
     * (onPermitToneAcousticEnd). If no report has come this long after the tone was queued, the
     * gate is estimated from the queue time instead (see {@link #PERMIT_TONE_FALLBACK_LATENCY_MS}).
     */
    private static final long PERMIT_TONE_END_REPORT_MAX_WAIT_MS = 400L;
    /**
     * Output latency assumed by that estimate. Deliberately short: a gate that opens a few ms
     * early lets at most the tail of the beep into TX, while one that opens late would cut the
     * first word. Encoding starts at the gate's capture time whenever the decision arrives.
     * This early bias is a deliberate trade-off that applies only without output timestamps;
     * see PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS.
     */
    private static final long PERMIT_TONE_FALLBACK_LATENCY_MS = 10L;
    /**
     * Added to the tone's acoustic end before the gate opens. Zero on purpose: a person needs
     * at least ~150 ms after hearing a 50 ms beep before speech starts, so opening right at the
     * measured end (or a little early) loses nothing, while any margin here risks the first
     * syllable of a fast talker if the measurement runs late.
     */
    private static final long PERMIT_TONE_ACOUSTIC_TAIL_MS = 0L;
    /** PTT thread: {@link System#nanoTime()} of the gate, or 0 for "estimate when it fires". */
    private long mPermitGateNanos = 0L;
    private long mPermitGrantNanos = 0L;
    /** PTT thread: when this press's permit tone went into the mixer, or 0. */
    private long mPermitToneQueuedNanos = 0L;
    /** PTT thread: ordinal of this press's permit tone, or -1 (see PermitToneSequence). */
    private long mPermitToneOrdinal = -1L;
    private static final long LED_BUSY_FLASH_MS = 500L;
    private static final long LED_KEY_RESYNC_MS = 80L;
    /** Written on the PTT thread; read by the LED and floor logic on the main thread too. */
    private volatile boolean mPendingPermitTx = false;
    /**
     * UDP voice to a dead server fails silently, so every granted press also checks the server
     * answers; no answer within this time plays the server-down tone and reconnects.
     */
    private static final long PTT_LIVENESS_TIMEOUT_MS = 2_000L;
    /** Only the latest press's probe counts; PTT thread only. */
    private long mLivenessProbeSeq = 0L;
    /** Main thread writes (talk-state callbacks); the PTT thread reads it for floor checks. */
    private final Set<Integer> mActiveRemoteSpeakers = ConcurrentHashMap.newKeySet();
    private volatile boolean mLowBatteryLedActive = false;
    private volatile long mLedBusyUntilMs = 0L;
    private final Runnable mLedResyncRunnable = () -> updateHardwareLed(true);
    /** Set once by onDestroy after its last LED write; no LED write or resync may follow. */
    private volatile boolean mLedShutdown = false;
    private final Object mLedLock = new Object();
    /** Longest onDestroy waits for the PTT thread's final cleanup. */
    private static final long PTT_CLEANUP_WAIT_MS = 1_000L;
    private final Runnable mTotRunnable = new Runnable() {
        @Override
        public void run() {
            if (isTalking()) {
                Log.w(TAG, "TOT Limit (60s) reached! Force talk OFF to free channel");
                TelemetryStore telemetry = TelemetryStore.getInstance(MumlaService.this);
                telemetry.incrementCounter(TelemetryCodes.PTT_TOT_CUTOFF_TOTAL);
                telemetry.recordEvent(TelemetryCodes.PTT_TOT_CUTOFF, 60, 0);
                onTalkKeyUp();
                playTotWarningTone();
                triggerBusyLed();
                showFloorBusyToast(R.string.ptt_toast_tot_cutoff);
            }
        }
    };
    private final Runnable mDelayedPermitTxRunnable = () -> {
        if (!mPendingPermitTx) return;
        mPendingPermitTx = false;
        if (!isConnected()) {
            disarmPttCapture();
            return;
        }
        long nowNanos = System.nanoTime();
        long gateNanos;
        String source;
        if (mPermitGateNanos != 0L) {
            gateNanos = mPermitGateNanos;
            source = "tone end";
        } else if (mPermitToneQueuedNanos != 0L) {
            gateNanos = mPermitToneQueuedNanos + (se.lublin.humla.audio.NativeAudio.PERMIT_TONE_DURATION_MS
                    + PERMIT_TONE_FALLBACK_LATENCY_MS) * 1_000_000L;
            source = "timer";
        } else {
            gateNanos = nowNanos;
            source = "guard";
        }
        Log.i("MumlaPttDiag", "TX gate opens " + (gateNanos - mPermitGrantNanos) / 1_000_000L
                + " ms after the grant (" + source
                + ", talk-on " + (nowNanos - mPermitGrantNanos) / 1_000_000L + " ms after the grant)");
        openTxGate(gateNanos, source);
        if (!mPttWatchdogHeld) {
            mPttWatchdogHeld = true;
            TelemetryStore.getInstance(this).startMainLooperWatchdog();
        }
        mPttHandler.removeCallbacks(mTotRunnable);
        mPttHandler.postDelayed(mTotRunnable, TOT_TIMEOUT_MS);
    };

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

            mErrorShown = false;
            updateHardwareLed(true);
            GpsBeaconManager.getInstance(MumlaService.this).onConnectionStateChanged();
        }

        @Override
        public void onConnected() {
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
                mStartupAutoConnector.connectNow("config");
            }
            mActiveRemoteSpeakers.clear();
            if (mIdlePocketLock != null) {
                mIdlePocketLock.reschedule(); // not in a channel any more: disarms
            }
            detachMapState();
            runOnPtt(MumlaService.this::stopTalkingAndCleanup);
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
                // Incoming voice from another user in current channel
                IChannel currentChannel = getSessionChannel();
                if (currentChannel != null && user.getChannel() != null &&
                        user.getChannel().getId() == currentChannel.getId()) {
                    if (user.getTalkState() != TalkState.PASSIVE) {
                        // Someone else is speaking in our channel -> yield floor immediately!
                        // Incoming start/end signaling tones are synthesized directly in Rust RxMixerEngine.
                        mActiveRemoteSpeakers.add(user.getSession());
                        final int remoteSession = user.getSession();
                        final String remoteName = user.getName();
                        runOnPtt(() -> {
                            if (isTalking() || mPendingPermitTx) {
                                Log.w(TAG, "Floor conflict detected! Yielding floor to remote user: " + remoteName);
                                TelemetryStore telemetry = TelemetryStore.getInstance(MumlaService.this);
                                telemetry.incrementCounter(TelemetryCodes.PTT_FLOOR_YIELD_TOTAL);
                                telemetry.recordEvent(TelemetryCodes.PTT_FLOOR_YIELD, remoteSession, 0);
                                stopTalkingAndCleanup();
                                if (mPttSoundManager != null) {
                                    mPttSoundManager.playBusyTone();
                                }
                                triggerBusyLed();
                                showFloorBusyToast(R.string.ptt_toast_floor_lost);
                            } else {
                                updateHardwareLed(false);
                            }
                        });
                    } else {
                        // Remote speaker stopped speaking -> record floor release cooldown; Rust RxMixerEngine plays the roger beep.
                        mLastIncomingVoiceEndTime = SystemClock.elapsedRealtime();
                        mActiveRemoteSpeakers.remove(user.getSession());
                        updateHardwareLed(false);
                    }
                }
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
        switch (ServerConfigSync.reconnectAction(getConnectionState())) {
            case CONNECT:
                mStartupAutoConnector.schedule("config");
                break;
            case RECONNECT:
                Log.i(TAG, "Server config changed while connected: reconnecting (" + change + ")");
                mReconnectAfterConfigChange = true;
                disconnect();
                break;
            default:
                break;
        }
    };

    private final StartupAutoConnector.Host mStartupAutoConnectHost = new StartupAutoConnector.Host() {
        @Override
        public boolean isIdle() {
            return getConnectionState() == ConnectionState.DISCONNECTED;
        }

        @Override
        public void connect(@NonNull Server server) {
            if (server.isSaved()) {
                mRuntimeState.setLastServer(server.getId());
            }
            MumlaSQLiteDatabase db = MumlaSQLiteDatabase.getInstance(getApplicationContext());
            new ServerConnectTask(getApplicationContext(), db, db).execute(server);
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
        mPttThread = new HandlerThread("MumlaPtt", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        mPttThread.start();
        mPttHandler = new Handler(mPttThread.getLooper());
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

        // Initialize zero-latency PTT sound synthesizer (async pre-warm), voice player & cached ALSA paths
        mPttSoundManager = new PttSoundManager(this::markLocalSoundPlaying, this::playNativePttTone);
        mVoiceAnnouncementPlayer = new VoiceAnnouncementPlayer(
                this,
                this::markLocalSoundPlaying,
                new VoiceAnnouncementPlayer.NativeVoiceRouter() {
                    @Override
                    public int playNativeMop1(byte[] packedClips, float gain) {
                        return playNativeMop1Announcement(packedClips, gain);
                    }

                    @Override
                    public void stopNative() {
                        playNativePttTone(se.lublin.humla.audio.NativeAudio.RX_LOCAL_TONE_STOP);
                    }
                });
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mToneWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:TonePlayback");
                mToneWakeLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {}
        AppExecutors.io().execute(mAlsaProbe::scanPlaybackPaths);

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

        mHardwareKeyBridge = new HardwareKeyBridge(this, mUiHandler, mPttHandler, new HardwareKeyBridge.Callback() {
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
                onPttKeyLineSeen();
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
            public void onPocketVolUpEvent(boolean isDown) {
                PocketLockState.notifyVolumeUpEvent(isDown);
            }

            @Override
            public void onPocketDpadDownPress() {
                PocketLockState.notifyDpadDownPress();
            }

            @Override
            public void onPocketOtherKeyPress(int keyCode) {
                PocketLockState.notifyOtherKeyPress(keyCode);
            }
        });
        mHardwareKeyBridge.start();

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
        if (mHardwareKeyBridge != null) {
            mHardwareKeyBridge.stop();
            mHardwareKeyBridge = null;
        }
        // The cleanup finishes (its LED writes included) before the final LED_OFF; if the PTT
        // thread is stuck, mLedShutdown still keeps any later write off the LED.
        runOnPttAndWait(this::stopTalkingAndCleanup, PTT_CLEANUP_WAIT_MS);
        if (mPttThread != null) {
            mPttThread.quitSafely(); // pending PTT timers are dropped
        }
        synchronized (mLedLock) {
            mLedShutdown = true;
            se.lublin.humla.audio.NativeAudio.setHardwareLedState(
                    se.lublin.humla.audio.NativeAudio.LED_OFF, true);
        }
        if (mUiHandler != null) {
            mUiHandler.removeCallbacks(mLedResyncRunnable);
        }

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
    }

    @Override
    public void onConnectionDisconnected(HumlaException e) {
        runOnPtt(this::stopTalkingAndCleanup);
        super.onConnectionDisconnected(e);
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
            case Settings.PREF_USE_TOR:
                requiresReconnect = true;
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
        mErrorShown = true;
    }

    @Override
    public void reconnect() {
        connect();
    }

    @Override
    public void cancelReconnect() {
        hideReconnectNotification();
        super.cancelReconnect();
        if (!isConnected() && mNotification != null) {
            mNotification.hide();
            mNotification = null;
        }
    }

    @Override
    public void clearChatNotifications() {
        if (mMessageNotification != null) {
            mMessageNotification.dismiss();
        }
    }

    @Override
    public void markErrorShown() {
        mErrorShown = true;
        if (mReconnectNotification != null && !isReconnecting()) {
            hideReconnectNotification();
        }
    }

    @Override
    public boolean isErrorShown() {
        return mErrorShown;
    }

    private void showFloorBusyToast(@StringRes final int message) {
        long now = SystemClock.elapsedRealtime();
        if (now - mLastBusyToastTime > 1500) {
            mLastBusyToastTime = now;
            mUiHandler.post(() -> Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show());
        }
    }

    /**
     * Zero-allocation, sub-millisecond hardware ALSA playback status check with Move-to-Front caching.
     */
    public boolean isAlsaBusy() {
        if (SystemClock.elapsedRealtime() < mLastLocalSoundEndTime) {
            return false;
        }
        return mAlsaProbe.isPlaybackRunning();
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
     * Checks if any other user in the current channel is actively talking (not PASSIVE).
     */
    public boolean isChannelBusy() {
        try {
            if (!isSynchronized()) return false;
            IChannel channel = getSessionChannel();
            if (channel == null) return false;
            int selfSession = getSessionId();
            for (IUser user : channel.getUsers()) {
                if (user.getSession() != selfSession && user.getTalkState() != TalkState.PASSIVE) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Error checking channel talk state", e);
        }
        return false;
    }

    /**
     * Comprehensive 4-tier check to determine if the channel floor is busy:
     * 1. Channel state: Any remote user in the current channel is speaking.
     * 2. AudioOutput state: Actively decoding or playing voice stream packets within last 400ms.
     * 3. Hardware ALSA state: Linux sound card playback is in RUNNING state.
     * 4. Floor Hang Time: Guard interval (300ms) after the last speaker stopped.
     */
    public boolean isFloorBusy() {
        if (isChannelBusy()) {
            Log.w(TAG, "Floor busy: Channel has active remote speaker");
            return true;
        }
        if (isAudioOutputActive()) {
            Log.w(TAG, "Floor busy: AudioOutput is receiving/playing remote voice");
            return true;
        }
        if (isAlsaBusy()) {
            Log.w(TAG, "Floor busy: Hardware ALSA playback is RUNNING");
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - mLastIncomingVoiceEndTime < 300) {
            Log.w(TAG, "Floor busy: Floor Hang Time cooldown (300ms)");
            return true;
        }
        return false;
    }

    /**
     * Source-aware entry point for hardware PTT DOWN events (BroadcastReceiver & Logcat bridge).
     * Deduplicates dual-path triggers within 80ms to eliminate double busy tones and state races.
     */
    public void onPttDownFromSource(@NonNull PttEventDebouncer.Source source) {
        runOnPtt(() -> pttDownFromSource(source));
    }

    private void pttDownFromSource(@NonNull PttEventDebouncer.Source source) {
        if (mPttDebouncer != null && !mPttDebouncer.shouldAcceptDown(source)) {
            TelemetryStore telemetry = TelemetryStore.getInstance(this);
            telemetry.incrementCounter(TelemetryCodes.PTT_DUPLICATE_DEDUPED_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_DUPLICATE, source.ordinal(), 1);
            Log.d(TAG, "Suppressed duplicate PTT DOWN from " + source);
            return;
        }
        onTalkKeyDown();
    }

    /**
     * Source-aware entry point for hardware PTT UP events (BroadcastReceiver & Logcat bridge).
     */
    public void onPttUpFromSource(@NonNull PttEventDebouncer.Source source) {
        runOnPtt(() -> pttUpFromSource(source));
    }

    private void pttUpFromSource(@NonNull PttEventDebouncer.Source source) {
        if (mPttDebouncer != null && !mPttDebouncer.shouldAcceptUp(source)) {
            TelemetryStore telemetry = TelemetryStore.getInstance(this);
            telemetry.incrementCounter(TelemetryCodes.PTT_DUPLICATE_DEDUPED_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_DUPLICATE, source.ordinal(), 0);
            Log.d(TAG, "Suppressed duplicate PTT UP from " + source);
            return;
        }
        onTalkKeyUp();
    }

    /**
     * The system logged the PTT key before the vendor's broadcast (screen off: ~47 ms before).
     * Powers the speaker path up silently so the permit tone is not held up by it; grants and
     * sends nothing. See {@link PttKeyPrewarm}.
     */
    private void onPttKeyLineSeen() {
        boolean pressed = mPttDebouncer != null && mPttDebouncer.isPressed();
        if (!mPttKeyPrewarm.onKeyLine(pressed, SystemClock.elapsedRealtime())) {
            return;
        }
        if (!isConnectionEstablished() || !isSynchronized()) {
            return;
        }
        boolean primed = prewarmPttKey(PttKeyPrewarm.PREWARM_TIMEOUT_MS);
        if (primed) {
            // Our own (silent) stream now runs the ALSA PCM: keep the floor check's ALSA probe
            // from taking it for someone else's audio and rejecting the press it is for.
            markLocalSoundPlaying(PttKeyPrewarm.PREWARM_TIMEOUT_MS + PREWARM_ALSA_DRAIN_MS);
        }
        Log.i("MumlaPttDiag", "key pre-warm: PTT key line seen; speaker "
                + (primed ? "primed" : "not primed (no native output)"));
        mPttHandler.removeCallbacks(mPttKeyPrewarmTimeout);
        mPttHandler.postDelayed(mPttKeyPrewarmTimeout, PttKeyPrewarm.PREWARM_TIMEOUT_MS);
    }

    /** Runs {@code r} on the PTT thread and waits for it, at most {@code timeoutMs}. */
    private void runOnPttAndWait(Runnable r, long timeoutMs) {
        Handler h = mPttHandler;
        if (h == null || Looper.myLooper() == h.getLooper()) {
            r.run();
            return;
        }
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        if (!h.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        })) {
            r.run(); // the thread has quit
            return;
        }
        try {
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "PTT cleanup did not finish within " + timeoutMs + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs {@code r} on the PTT thread (inline if already there). */
    private void runOnPtt(Runnable r) {
        Handler h = mPttHandler;
        if (h == null || Looper.myLooper() == h.getLooper()) {
            r.run();
        } else {
            h.post(r);
        }
    }

    @Override
    public void onTalkKeyDown() {
        final long pressNanos = System.nanoTime();
        runOnPtt(() -> talkKeyDown(pressNanos));
    }

    private void talkKeyDown(long pressNanos) {
        if (mUiHandler != null) {
            mUiHandler.post(this::notifyUserActivity);
        }
        long pttStartMs = SystemClock.elapsedRealtime();
        Log.d(TAG, "onTalkKeyDown triggered");
        long prewarmLead = mPttKeyPrewarm.onPress(pttStartMs);
        if (prewarmLead >= 0L) {
            Log.i("MumlaPttDiag", "key pre-warm led the press by " + prewarmLead + " ms");
        }

        // 0. Auto-switch to PTT mode defensively if not already in PTT
        if (getTransmitMode() != Constants.TRANSMIT_PUSH_TO_TALK) {
            Log.i(TAG, "onTalkKeyDown: Auto-correcting transmit mode to PUSH_TO_TALK");
            try {
                mSettings.setInputMethod(Settings.ARRAY_INPUT_METHOD_PTT);
                Bundle extras = new Bundle();
                extras.putInt(EXTRAS_TRANSMIT_MODE, Constants.TRANSMIT_PUSH_TO_TALK);
                configureExtras(extras);
            } catch (Exception e) {
                Log.w(TAG, "Error switching to PTT mode", e);
            }
        }

        TelemetryStore telemetry = TelemetryStore.getInstance(this);

        // 1. Connection check: if not established or synchronized, reject with busy/reject tone
        if (!isConnectionEstablished() || !isSynchronized()) {
            Log.w(TAG, "PTT rejected: Client not connected or not synchronized yet; reconnecting now");
            telemetry.incrementCounter(TelemetryCodes.PTT_REJECT_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_REJECT_NOT_CONNECTED, 0, 0);
            if (mPttSoundManager != null) {
                mPttSoundManager.playServerDownTone();
            }
            showFloorBusyToast(R.string.ptt_toast_not_connected);
            reconnectNow();
            return;
        }

        // 2. Strict Exclusive Floor Control (搶MIC機制): prevent interrupting active incoming voice
        if (isFloorBusy()) {
            Log.w(TAG, "PTT rejected: Channel is busy with active speaker");
            telemetry.incrementCounter(TelemetryCodes.PTT_REJECT_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_REJECT_FLOOR_BUSY, 0, 0);
            if (mPttSoundManager != null) {
                mPttSoundManager.playBusyTone();
            }
            triggerBusyLed();
            showFloorBusyToast(R.string.ptt_toast_floor_busy);
            return;
        }

        // 3. Grant at once, then check the server answers (see PTT_LIVENESS_TIMEOUT_MS).
        if (isTalking() || mPendingPermitTx) {
            return;
        }
        grantTalkPermit(pttStartMs, pressNanos);
        startPttLivenessProbe();
    }

    private void startPttLivenessProbe() {
        final long seq = ++mLivenessProbeSeq;
        long sinceServerMs = getMsSinceServerData();
        Log.i(TAG, "PTT liveness probe: last server data "
                + (sinceServerMs == Long.MAX_VALUE ? "unknown" : sinceServerMs + " ms ago"));
        probeServerLiveness(PTT_LIVENESS_TIMEOUT_MS,
                (alive, elapsedMs) -> mPttHandler.post(
                        () -> onPttLivenessResult(seq, alive, elapsedMs)));
    }

    private void onPttLivenessResult(long seq, boolean alive, long elapsedMs) {
        if (seq != mLivenessProbeSeq) {
            return; // a newer press started its own probe
        }
        TelemetryStore telemetry = TelemetryStore.getInstance(this);
        if (alive) {
            telemetry.recordLatencyMs(TelemetryCodes.PTT_LIVENESS_PROBE_MS, elapsedMs);
            Log.i(TAG, "PTT liveness probe: server answered in " + elapsedMs + " ms");
            return;
        }
        // The connection is being torn down (probe timeout or disconnect), which ends any TX.
        telemetry.incrementCounter(TelemetryCodes.PTT_SERVER_DOWN_TOTAL);
        Log.w(TAG, "PTT liveness probe: no answer from the server after " + elapsedMs
                + " ms; playing the server-down tone and reconnecting now");
        // Voice held back for a dead server would only arrive stale.
        dropQueuedVoice();
        if (mPttSoundManager != null) {
            mPttSoundManager.stopAllActiveTones();
            mPttSoundManager.playServerDownTone();
        }
        showFloorBusyToast(R.string.ptt_toast_server_down);
        reconnectNow();
    }

    /** Plays the permit tone and opens the mic after its guard (step 3 of onTalkKeyDown). */
    private void grantTalkPermit(long pttStartMs, long pressNanos) {
        TelemetryStore telemetry = TelemetryStore.getInstance(this);
        if (mVoiceAnnouncementPlayer != null) {
            mVoiceAnnouncementPlayer.stop();
        }
        if (mPttSoundManager != null) {
            mPttSoundManager.stopAllActiveTones();
        }
        telemetry.incrementCounter(TelemetryCodes.PTT_GRANTED_TOTAL);
        telemetry.recordLatencyMs(TelemetryCodes.PTT_KEYDOWN_TO_TX_MS, SystemClock.elapsedRealtime() - pttStartMs);

        // Walkie-talkie PTT always plays the 900->1200Hz permit tone (Rust pipeline, PttSoundManager
        // fallback) and keeps it out of TX: the native tone reports when it leaves the speaker and
        // the pre-warmed mic drops everything captured before that; the Java tone keeps a guard.
        mPermitGrantNanos = System.nanoTime();
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        int arm = armPttCapture(pressNanos);
        boolean playedNative = (arm & AudioHandler.ARM_NATIVE_TONE) != 0;
        boolean gated = (arm & AudioHandler.ARM_GATED) != 0;
        if (playedNative) {
            markLocalSoundPlaying(PERMIT_TONE_LOCAL_SOUND_MS);
        } else if (mPttSoundManager != null) {
            mPttSoundManager.playPermitTone();
        }
        if (mPttHandler != null) {
            mPendingPermitTx = true;
            mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
            if (gated) {
                // The tone waits for the mic; its queue time arms the fallback
                // (onPermitToneQueued) and its measured end opens the gate.
                Log.i(TAG, "PTT granted: Rust DMR permit tone once the mic delivers;"
                        + " TX gate at the tone's measured end");
            } else {
                mPttHandler.postDelayed(mDelayedPermitTxRunnable, PERMIT_TONE_MIC_GUARD_MS);
                Log.i(TAG, "PTT granted: Playing " + (playedNative ? "Rust" : "Java")
                        + " DMR permit tone (" + PERMIT_TONE_MIC_GUARD_MS + "ms guard before TX)");
            }
        } else {
            setTalkingState(true);
            if (!mPttWatchdogHeld) {
                mPttWatchdogHeld = true;
                telemetry.startMainLooperWatchdog();
            }
            Log.i(TAG, "PTT granted: Transmitting immediately (no UI handler)");
        }
        updateHardwareLed(true);
        scheduleHardwareLedResync(LED_KEY_RESYNC_MS);
    }

    @Override
    protected void onPermitToneQueued(long nanoTime, long toneOrdinal) {
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        // Always posted: when the mic was already warm this runs inside grantTalkPermit.
        h.post(() -> {
            if (!mPendingPermitTx || nanoTime < mPermitGrantNanos || mPermitGateNanos != 0L) {
                return;
            }
            mPermitToneQueuedNanos = nanoTime;
            mPermitToneOrdinal = toneOrdinal;
            h.removeCallbacks(mDelayedPermitTxRunnable);
            h.postDelayed(mDelayedPermitTxRunnable, PERMIT_TONE_END_REPORT_MAX_WAIT_MS);
        });
    }

    @Override
    protected void onAudioHandlerRebuilt() {
        runOnPtt(() -> {
            if (!mPendingPermitTx && !isTalking()) {
                return;
            }
            // The press's arm, tone and gate went with the old handler: end it cleanly
            // instead of leaving it pending (no TX, LED on TX) until the key is released.
            Log.w(TAG, "PTT cancelled: the audio handler was rebuilt during the press");
            stopTalkingAndCleanup();
        });
    }

    @Override
    protected void onPttMicFailed() {
        runOnPtt(() -> {
            if (!mPendingPermitTx) {
                return;
            }
            Log.w(TAG, "PTT failed: the mic did not start; playing the error tone");
            TelemetryStore.getInstance(this).incrementCounter(TelemetryCodes.PTT_MIC_FAILED_TOTAL);
            stopTalkingAndCleanup();
            if (mPttSoundManager != null) {
                mPttSoundManager.playServerDownTone();
            }
            showFloorBusyToast(R.string.ptt_toast_mic_failed);
        });
    }

    @Override
    protected void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
        final long gateNanos = nanoTime + PERMIT_TONE_ACOUSTIC_TAIL_MS * 1_000_000L;
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            // Only the current press's tone counts: a late report of an earlier press's beep
            // names another tone and would open this gate before this press's beep.
            if (!mPendingPermitTx || gateNanos < mPermitGrantNanos
                    || toneOrdinal < 0L || toneOrdinal != mPermitToneOrdinal) {
                if (mPendingPermitTx && toneOrdinal != mPermitToneOrdinal) {
                    Log.i("MumlaPttDiag", "ignored the end of permit tone " + toneOrdinal
                            + " (this press's tone is " + mPermitToneOrdinal + ")");
                }
                return;
            }
            mPermitGateNanos = gateNanos;
            h.removeCallbacks(mDelayedPermitTxRunnable);
            // Talk-on now with the gate time (past or future): the record thread starts encoding
            // at the first frame captured at the gate, out of the frames it kept, so a late
            // decision never costs speech.
            mDelayedPermitTxRunnable.run();
        });
    }

    @Override
    public void onTalkKeyUp() {
        runOnPtt(this::talkKeyUp);
    }

    private void talkKeyUp() {
        if (mUiHandler != null) {
            mUiHandler.post(this::notifyUserActivity);
        }
        Log.d(TAG, "onTalkKeyUp triggered");
        mPttKeyPrewarm.onRelease(SystemClock.elapsedRealtime());
        boolean wasActive = isTalking() || mPendingPermitTx;
        stopTalkingAndCleanup();
        if (wasActive) {
            boolean playedNative = playNativePttTone(se.lublin.humla.audio.NativeAudio.RX_LOCAL_TONE_END);
            if (playedNative) {
                markLocalSoundPlaying(220L);
            } else if (mPttSoundManager != null) {
                mPttSoundManager.playReleaseTone();
            }
            Log.i(TAG, "PTT released: TX stopped immediately and played "
                    + (playedNative ? "Rust" : "Java") + " roger tone");
        }
    }

    /**
     * Unified cleanup whenever PTT transmission ends (normal release, TOT timeout, floor yield, or disconnect).
     */
    private void stopTalkingAndCleanup() {
        mPendingPermitTx = false;
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        disarmPttCapture();
        if (mPttHandler != null) {
            mPttHandler.removeCallbacks(mTotRunnable);
            mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
        }
        if (mPttDebouncer != null) {
            mPttDebouncer.clearPressedState();
        }
        if (mPttWatchdogHeld) {
            mPttWatchdogHeld = false;
            TelemetryStore.getInstance(this).stopMainLooperWatchdog();
        }
        boolean wasTalking = false;
        try {
            wasTalking = isTalking();
            if (wasTalking) {
                setTalkingState(false);
            }
        } catch (Exception ignored) {
        }
        if (wasTalking) {
            if (mBatteryMonitor != null) {
                mBatteryMonitor.onTalkEnded();
            }
            GpsBeaconManager.getInstance(this).onPttActivity();
        }
        updateHardwareLed(true);
        scheduleHardwareLedResync(LED_KEY_RESYNC_MS);
    }

    /**
     * Synchronizes the walkie-talkie top hardware LED via Rust sysfs controller using
     * international two-way radio (DMR/LMR/PoC) conventions.
     */
    private void updateHardwareLed(boolean force) {
        long now = SystemClock.elapsedRealtime();
        int state;
        if (now < mLedBusyUntilMs) {
            state = se.lublin.humla.audio.NativeAudio.LED_BUSY_ERROR;
        } else if (isTalking() || mPendingPermitTx) {
            state = se.lublin.humla.audio.NativeAudio.LED_TX_TALKING;
        } else if (!mActiveRemoteSpeakers.isEmpty()) {
            state = se.lublin.humla.audio.NativeAudio.LED_RX_RECEIVING;
        } else if (!isConnected()) {
            state = se.lublin.humla.audio.NativeAudio.LED_DISCONNECTED;
        } else if (mLowBatteryLedActive) {
            state = se.lublin.humla.audio.NativeAudio.LED_LOW_BATTERY_IDLE;
        } else {
            state = se.lublin.humla.audio.NativeAudio.LED_IDLE_CONNECTED;
        }
        synchronized (mLedLock) {
            if (mLedShutdown) {
                return; // the service is gone: LED_OFF must stay
            }
            se.lublin.humla.audio.NativeAudio.setHardwareLedState(state, force);
        }
    }

    private void triggerBusyLed() {
        mLedBusyUntilMs = SystemClock.elapsedRealtime() + LED_BUSY_FLASH_MS;
        updateHardwareLed(true);
        scheduleHardwareLedResync(LED_BUSY_FLASH_MS + 20L);
    }

    private void scheduleHardwareLedResync(long delayMs) {
        if (mUiHandler != null && !mLedShutdown) {
            mUiHandler.removeCallbacks(mLedResyncRunnable);
            mUiHandler.postDelayed(mLedResyncRunnable, delayMs);
        }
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

    private void playTotWarningTone() {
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
                if (mIdlePocketLock != null) {
                    mIdlePocketLock.onScreenOn();
                }
            }
        };
        // A system broadcast: registering it needs no export flag on any API level.
        registerReceiver(mScreenOnReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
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

    private void acquireToneWakeLock(long timeoutMs) {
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
                if (lowBatt != mLowBatteryLedActive) {
                    mLowBatteryLedActive = lowBatt;
                    updateHardwareLed(false);
                }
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
