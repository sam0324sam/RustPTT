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

package se.lublin.humla;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.telephony.TelephonyManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.minidns.dnsserverlookup.android21.AndroidUsingLinkProperties;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import se.lublin.humla.audio.AudioOutput;
import se.lublin.humla.audio.BluetoothScoReceiver;
import se.lublin.humla.audio.inputmode.ActivityInputMode;
import se.lublin.humla.audio.inputmode.ContinuousInputMode;
import se.lublin.humla.audio.inputmode.IInputMode;
import se.lublin.humla.audio.inputmode.ToggleInputMode;
import se.lublin.humla.exception.AudioException;
import se.lublin.humla.exception.NotConnectedException;
import se.lublin.humla.exception.NotSynchronizedException;
import se.lublin.humla.model.Channel;
import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.IChannel;
import se.lublin.humla.model.IUser;
import se.lublin.humla.model.Message;
import se.lublin.humla.model.Server;
import se.lublin.humla.model.ServerSettings;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.model.User;
import se.lublin.humla.model.WhisperTarget;
import se.lublin.humla.model.WhisperTargetList;
import se.lublin.humla.net.HumlaConnection;
import se.lublin.humla.net.HumlaTCPMessageType;
import se.lublin.humla.net.KeepaliveLog;
import se.lublin.humla.net.KeepaliveTuner;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.humla.protocol.ModelHandler;
import se.lublin.humla.util.HumlaCallbacks;
import se.lublin.humla.util.HumlaDisconnectedException;
import se.lublin.humla.util.HumlaException;
import se.lublin.humla.util.HumlaLogger;
import se.lublin.humla.util.LastChannelPolicy;
import se.lublin.humla.util.IHumlaObserver;
import se.lublin.humla.util.VoiceTargetMode;

public class HumlaService extends Service implements IHumlaService, IHumlaSession, HumlaConnection.HumlaConnectionListener, HumlaLogger, BluetoothScoReceiver.Listener {
    private static final String TAG = HumlaService.class.getName();

    /**
     * An action to immediately connect to a given Mumble server.
     * Requires that {@link #EXTRAS_SERVER} is provided.
     */
    public static final String ACTION_CONNECT = "se.lublin.humla.CONNECT";

    /** A {@link Server} specifying the server to connect to. */
    public static final String EXTRAS_SERVER = "server";
    public static final String EXTRAS_AUTO_RECONNECT = "auto_reconnect";
    public static final String EXTRAS_CERTIFICATE = "certificate";
    public static final String EXTRAS_CERTIFICATE_PASSWORD = "certificate_password";
    public static final String EXTRAS_DETECTION_THRESHOLD = "detection_threshold";
    public static final String EXTRAS_AMPLITUDE_BOOST = "amplitude_boost";
    public static final String EXTRAS_TRANSMIT_MODE = "transmit_mode";
    public static final String EXTRAS_INPUT_RATE = "input_frequency";
    public static final String EXTRAS_INPUT_QUALITY = "input_quality";
    public static final String EXTRAS_FORCE_TCP = "force_tcp";
    /** Boolean: on cellular, tunnel voice over TCP and ping every 120s (server timeout must be >= 250s). */
    public static final String EXTRAS_CELLULAR_TCP_STANDBY = "cellular_tcp_standby";
    public static final String EXTRAS_USE_TOR = "use_tor";
    public static final String EXTRAS_CLIENT_NAME = "client_name";
    public static final String EXTRAS_ACCESS_TOKENS = "access_tokens";
    public static final String EXTRAS_AUDIO_SOURCE = "audio_source";
    public static final String EXTRAS_AUDIO_STREAM = "audio_stream";
    public static final String EXTRAS_FRAMES_PER_PACKET = "frames_per_packet";
    /** An optional path to a trust store for CA certificates. */
    public static final String EXTRAS_TRUST_STORE = "trust_store";
    /** The trust store's password. */
    public static final String EXTRAS_TRUST_STORE_PASSWORD = "trust_store_password";
    /** The trust store's format. */
    public static final String EXTRAS_TRUST_STORE_FORMAT = "trust_store_format";
    public static final String EXTRAS_HALF_DUPLEX = "half_duplex";
    /** RustPTT device role announced on Authenticate: 0 = undeclared, 1 = radio, 2 = phone. */
    public static final String EXTRAS_RUSTPTT_ROLE = "rustptt_role";
    /** A list of users that should be local muted upon connection. */
    public static final String EXTRAS_LOCAL_MUTE_HISTORY = "local_mute_history";
    /** A list of users that should be local ignored upon connection. */
    public static final String EXTRAS_LOCAL_IGNORE_HISTORY = "local_ignore_history";
    public static final String EXTRAS_ENABLE_PREPROCESSOR = "enable_preprocessor";
    public static final String EXTRAS_ECHO_CANCELLATION_METHOD = "echo_cancellation_method";

    // Service settings
    private Server mServer;
    private boolean mAutoReconnect;
    private byte[] mCertificate;
    private String mCertificatePassword;
    private boolean mForceTcpPref;
    private boolean mForceTcp;
    private boolean mCellularTcpStandbyPref;
    private boolean mUseTor;
    private boolean mHalfDuplexPref;
    private int mRustpttRole;
    private String mClientName;
    private List<String> mAccessTokens;
    private String mTrustStore;
    private String mTrustStorePassword;
    private String mTrustStoreFormat;
    private List<Integer> mLocalMuteHistory;
    private List<Integer> mLocalIgnoreHistory;
    private AudioHandler.Builder mAudioBuilder;
    private int mTransmitMode;

    private byte mVoiceTargetId;
    private WhisperTargetList mWhisperTargetList;

    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    private WifiManager.WifiLock mVoiceWifiLock;
    private volatile boolean mLocalTalking = false;
    private static final long VOICE_WIFI_BOOST_HOLD_MS = 5000L;
    private Handler mHandler;
    private KeepaliveTuner mKeepaliveTuner;
    private HumlaCallbacks mCallbacks;

    private volatile HumlaConnection mConnection;
    private volatile ConnectionState mConnectionState;
    private volatile ModelHandler mModelHandler;
    private volatile AudioHandler mAudioHandler;
    private BluetoothScoReceiver mBluetoothReceiver;

    private ActivityInputMode mActivityInputMode;
    private ToggleInputMode mToggleInputMode;
    private ContinuousInputMode mContinuousInputMode;

    private static final int INITIAL_RECONNECT_DELAY = 3000;
    /**
     * Cap on the reconnect backoff. Only a disconnected radio waits it, so a short cap costs a
     * connection attempt every 10 s while the server is away and nothing while connected. When a
     * spot server is reclaimed it drops every radio just before it goes (RustPTT-Server spot.rs),
     * so with this cap each radio is back within about 10 s of the rebuilt server answering.
     */
    static final int MAX_RECONNECT_DELAY = 10000;
    private int mReconnectDelay = INITIAL_RECONNECT_DELAY;
    /** Channel an auto-join is about to enter; other channels are not saved until it runs. */
    private volatile int mPendingAutoJoinChannel = LastChannelPolicy.NONE;
    /** Bumped per auto-join and on disconnect so a stale delayed join does nothing. */
    private volatile int mAutoJoinGeneration = 0;
    private volatile boolean mReconnecting;
    /** The next scheduled reconnect runs at once (see {@link #reconnectNow()}). Main thread only. */
    private boolean mReconnectWithoutDelay;
    private ConnectivityManager.NetworkCallback mNetworkCallback;
    /**
     * The default network is up, as last reported by the network callback (set on its binder
     * thread, not via the main looper). Voice waits in the send queue while it is down.
     */
    private volatile boolean mNetworkUp = true;
    private Network mActiveNetwork;

    private final Runnable mReleaseVoiceWifiBoostRunnable = new Runnable() {
        @Override
        public void run() {
            if (mLocalTalking || (mAudioHandler != null && mAudioHandler.isAudioOutputActive())) {
                mHandler.postDelayed(this, 2000L);
                return;
            }
            releaseVoiceWifiBoostNow();
        }
    };

    private void acquireVoiceWifiBoost() {
        if (mHandler != null) {
            mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
        }
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            try {
                mWakeLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire WakeLock for voice", e);
            }
        }
        if (mVoiceWifiLock != null && !mVoiceWifiLock.isHeld()) {
            try {
                mVoiceWifiLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire VoiceWifiLock", e);
            }
        }
    }

    private void scheduleVoiceWifiBoostRelease() {
        if (mHandler != null && ((mVoiceWifiLock != null && mVoiceWifiLock.isHeld())
                || (mWakeLock != null && mWakeLock.isHeld()))) {
            mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
            mHandler.postDelayed(mReleaseVoiceWifiBoostRunnable, VOICE_WIFI_BOOST_HOLD_MS);
        }
    }

    private void releaseVoiceWifiBoostNow() {
        if (mHandler != null) {
            mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
        }
        if (mVoiceWifiLock != null && mVoiceWifiLock.isHeld()) {
            try {
                mVoiceWifiLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release VoiceWifiLock", e);
            }
        }
        if (mWakeLock != null && mWakeLock.isHeld()) {
            try {
                mWakeLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release WakeLock", e);
            }
        }
    }

    private final Runnable mReconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mAutoReconnect || !mReconnecting) {
                return;
            }
            if (mConnectionState == ConnectionState.CONNECTED || mConnectionState == ConnectionState.CONNECTING) {
                return;
            }
            if (!isNetworkAvailable()) {
                Log.i(TAG, "Watchdog paused: network is offline, waiting for NetworkCallback.");
                return;
            }
            Log.i(TAG, "Watchdog triggered: attempting auto-reconnect...");
            connect();
        }
    };

    private boolean isActiveNetworkWifiOnly() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    return caps != null
                            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Cellular TCP standby applies whenever the preference is on and we are not on Wi-Fi. */
    private boolean shouldUseCellularTcpStandby(boolean wifiOnly) {
        return mCellularTcpStandbyPref && !wifiOnly;
    }

    private int resolveOptimalPingIntervalSeconds(boolean wifiOnly) {
        if (wifiOnly) {
            return HumlaConnection.PING_INTERVAL_WIFI_SECONDS;
        }
        if (!shouldUseCellularTcpStandby(false)) {
            return HumlaConnection.PING_INTERVAL_CELLULAR_SECONDS;
        }
        KeepaliveTuner tuner = mKeepaliveTuner;
        return tuner != null
                ? tuner.mainIntervalS(cellularNetworkKey(), serverKey())
                : HumlaConnection.PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS;
    }

    private void applyTransportKeepalivePolicy(HumlaConnection conn) {
        boolean wifiOnly = isActiveNetworkWifiOnly();
        boolean standby = shouldUseCellularTcpStandby(wifiOnly);
        KeepaliveLog.event("NETWORK " + (wifiOnly ? "wifi" : "cellular " + cellularNetworkKey()));
        // Standby first so the longer interval never runs while UDP still needs its 25s NAT keepalive.
        conn.setTcpStandby(standby);
        conn.setPingIntervalSeconds(resolveOptimalPingIntervalSeconds(wifiOnly));
        updateKeepaliveTuner(conn, standby);
    }

    /** Learns the carrier's NAT idle limit while idling in cellular TCP standby (see KeepaliveTuner). */
    private void updateKeepaliveTuner(HumlaConnection conn, boolean standby) {
        KeepaliveTuner tuner = mKeepaliveTuner;
        if (tuner == null) {
            return;
        }
        if (standby && conn.isSynchronized()) {
            tuner.start(conn, cellularNetworkKey(), serverKey());
        } else {
            tuner.stop();
        }
    }

    /** Carrier the phone is registered on (MCC-MNC); roaming is learned separately per home SIM. */
    private String cellularNetworkKey() {
        try {
            TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
            if (tm != null) {
                String op = tm.getNetworkOperator();
                String key = op == null || op.isEmpty() ? "unknown" : op;
                if (tm.isNetworkRoaming()) {
                    String sim = tm.getSimOperator();
                    key += "/roam/" + (sim == null || sim.isEmpty() ? "unknown" : sim);
                }
                return key;
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }

    private String serverKey() {
        Server server = mServer;
        return server != null ? server.getHost() + ":" + server.getPort() : "unknown";
    }

    private void updateActiveConnectionPingInterval() {
        HumlaConnection conn = mConnection;
        if (conn != null) {
            applyTransportKeepalivePolicy(conn);
        }
    }

    private boolean isNetworkAvailable() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception e) {
            return true;
        }
    }

    private final AudioHandler.AudioEncodeListener mAudioInputListener =
            new AudioHandler.AudioEncodeListener() {
                @Override
                public long getActiveNativeUdpHandle() {
                    final HumlaConnection conn = mConnection;
                    return (conn != null && conn.isSynchronized()) ? conn.getActiveNativeUdpHandle() : 0L;
                }

                @Override
                public void onAudioEncoded(byte[] data, int length) {
                    final HumlaConnection conn = mConnection;
                    if (conn != null && conn.isSynchronized()) {
                        conn.sendUDPMessage(data, length, false);
                    }
                }

                @Override
                public boolean isTransportReady() {
                    final HumlaConnection conn = mConnection;
                    return mNetworkUp && conn != null && conn.isSynchronized();
                }

                @Override
                public void onPttMicReady(long nanoTime) {
                    HumlaService.this.onPttMicReady(nanoTime);
                }

                @Override
                public void onPttMicFailed() {
                    HumlaService.this.onPttMicFailed();
                }

                @Override
                public void onPermitToneQueued(long nanoTime, long toneOrdinal) {
                    HumlaService.this.onPermitToneQueued(nanoTime, toneOrdinal);
                }

                @Override
                public void onTalkingStateChanged(final boolean talking) {
                    if (talking) {
                        final HumlaConnection activeConn = mConnection;
                        if (activeConn != null) {
                            activeConn.onVoiceActivity(true);
                        }
                    }
                    mHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (!isSynchronized()) {
                                    return;
                                }
                                final ModelHandler modelHandler = mModelHandler;
                                final HumlaConnection conn = mConnection;
                                if (modelHandler == null || conn == null) {
                                    return;
                                }
                                final User currentUser = modelHandler.getUser(conn.getSession());
                                if (currentUser == null) return;

                                currentUser.setTalkState(talking ? TalkState.TALKING : TalkState.PASSIVE);
                                mLocalTalking = talking;
                                if (talking) {
                                    acquireVoiceWifiBoost();
                                } else {
                                    scheduleVoiceWifiBoostRelease();
                                }
                                mCallbacks.onUserTalkStateUpdated(currentUser);
                            } catch (NotSynchronizedException e) {
                                Log.w(TAG, "Ignoring talking state update while not synchronized", e);
                            }
                        }
                    });
                }
            };

    private final AudioOutput.AudioOutputListener mAudioOutputListener = new AudioOutput.AudioOutputListener() {
        @Override
        public void onUserTalkStateUpdated(final User user) {
            if (user != null && user.getTalkState() != TalkState.PASSIVE) {
                final HumlaConnection activeConn = mConnection;
                if (activeConn != null) {
                    // Voice the native engine decoded never reaches Java as packets.
                    activeConn.noteServerDataReceived();
                    activeConn.onVoiceActivity(false);
                }
                acquireVoiceWifiBoost();
            } else {
                scheduleVoiceWifiBoostRelease();
            }
            mCallbacks.onUserTalkStateUpdated(user);
        }

        @Override
        public User getUser(int session) {
            final ModelHandler modelHandler = mModelHandler;
            if (modelHandler != null) {
                return modelHandler.getUser(session);
            }
            return null;
        }

        @Override
        public void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
            HumlaService.this.onPermitToneAcousticEnd(nanoTime, toneOrdinal);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            Bundle extras = intent.getExtras();
            if (extras != null) {
                try {
                    configureExtras(extras);
                } catch (AudioException e) {
                    Log.w(TAG, "Audio reconfiguration failed in onStartCommand: " + e.getMessage(), e);
                    onConnectionWarning(e.getMessage());
                }
            }

            if (ACTION_CONNECT.equals(intent.getAction())) {
                if (extras == null || !extras.containsKey(EXTRAS_SERVER)) {
                    throw new RuntimeException(ACTION_CONNECT + " requires a server provided in extras.");
                }
                connect();
            }
        }

        return START_NOT_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        KeepaliveLog.init(this);
        final SharedPreferences keepalivePrefs = getSharedPreferences("humla_keepalive", MODE_PRIVATE);
        mKeepaliveTuner = new KeepaliveTuner(new KeepaliveTuner.Store() {
            @Override
            public String load(String key) {
                return keepalivePrefs.getString(key, null);
            }

            @Override
            public void save(String key, String value) {
                keepalivePrefs.edit().putString(key, value).apply();
            }
        }, () -> mHandler.post(this::updateActiveConnectionPingInterval));
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        mWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Humla:HumlaService");
        mWakeLock.setReferenceCounted(false);
        try {
            WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifiManager != null) {
                // Use WIFI_MODE_FULL instead of WIFI_MODE_FULL_HIGH_PERF to allow 802.11 PSM DTIM sleep
                // while keeping the Wi-Fi link active during screen-off standby (~30-60mA savings).
                mWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL, "Humla:WifiLock");
                mWifiLock.setReferenceCounted(false);
                // Secondary lock acquired only during active voice TX/RX (+5s tail) to eliminate
                // 100-300ms 802.11 PSM DTIM jitter without affecting overnight standby power.
                mVoiceWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Humla:VoiceWifiLock");
                mVoiceWifiLock.setReferenceCounted(false);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to create WifiLock", e);
        }
        mHandler = new Handler(getMainLooper());
        mCallbacks = new HumlaCallbacks();
        mAudioBuilder = new AudioHandler.Builder()
                .setContext(this)
                .setLogger(this)
                .setEncodeListener(mAudioInputListener)
                .setTalkingListener(mAudioOutputListener);
        mConnectionState = ConnectionState.DISCONNECTED;
        mBluetoothReceiver = new BluetoothScoReceiver(this, this);
        registerReceiver(mBluetoothReceiver, new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED));
        mToggleInputMode = new ToggleInputMode();
        mActivityInputMode = new ActivityInputMode(0);
        mContinuousInputMode = new ContinuousInputMode();
        mWhisperTargetList = new WhisperTargetList();

        // initialize minidns dns lookup mechanisms
        AndroidUsingLinkProperties.setup(this);

        // Register NetworkCallback to trigger reconnection or rapid network-switch probe on main thread
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    mActiveNetwork = cm.getActiveNetwork();
                }
                mNetworkUp = isNetworkAvailable();
                mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(final Network network) {
                        mNetworkUp = true;
                        flushQueuedVoice();
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                Log.i(TAG, "NetworkCallback: System reported Internet network is available");
                                updateActiveConnectionPingInterval();
                                if (mConnectionState == ConnectionState.CONNECTED) {
                                    if (mActiveNetwork != null && !mActiveNetwork.equals(network)) {
                                        Log.i(TAG, "Underlying network switched while CONNECTED; triggering rapid ping probe");
                                        mActiveNetwork = network;
                                        HumlaConnection conn = mConnection;
                                        if (conn != null) {
                                            conn.triggerNetworkProbe();
                                        }
                                    } else {
                                        mActiveNetwork = network;
                                    }
                                } else {
                                    mActiveNetwork = network;
                                    // Only resume a pending reconnect: after a kick, a bad password or a
                                    // user disconnect there is none, and a network change must not revive it.
                                    if (mAutoReconnect && mReconnecting && mConnectionState != ConnectionState.CONNECTING) {
                                        Log.i(TAG, "Network restored. Resetting backoff and triggering immediate reconnect!");
                                        mReconnectDelay = INITIAL_RECONNECT_DELAY;
                                        mHandler.removeCallbacks(mReconnectRunnable);
                                        mHandler.post(mReconnectRunnable);
                                    }
                                }
                            }
                        });
                    }

                    @Override
                    public void onCapabilitiesChanged(final Network network, final NetworkCapabilities networkCapabilities) {
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                updateActiveConnectionPingInterval();
                            }
                        });
                    }

                    @Override
                    public void onLost(final Network network) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            // Default-network callback: losing it means no network until the
                            // next onAvailable.
                            mNetworkUp = false;
                        } else {
                            mNetworkUp = isNetworkAvailable();
                        }
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isNetworkAvailable()) {
                                    Log.i(TAG, "NetworkCallback: No active internet network, pausing reconnect timer.");
                                    mActiveNetwork = null;
                                    mHandler.removeCallbacks(mReconnectRunnable);
                                } else {
                                    updateActiveConnectionPingInterval();
                                }
                            }
                        });
                    }
                };
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    cm.registerDefaultNetworkCallback(mNetworkCallback);
                } else {
                    NetworkRequest request = new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build();
                    cm.registerNetworkCallback(request, mNetworkCallback);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to register NetworkCallback", e);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (mKeepaliveTuner != null) {
            mKeepaliveTuner.stop();
        }
        cancelPendingReconnect(true);
        mHandler.removeCallbacksAndMessages(null);

        HumlaConnection conn = mConnection;
        mConnection = null;
        if (conn != null) {
            conn.detachListener();
            conn.disconnect();
        }
        AudioHandler audio = mAudioHandler;
        mAudioHandler = null;
        if (audio != null) {
            audio.shutdown();
        }
        mModelHandler = null;
        mConnectionState = ConnectionState.DISCONNECTED;

        if (mNetworkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(mNetworkCallback);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to unregister NetworkCallback", e);
            }
            mNetworkCallback = null;
        }
        try {
            unregisterReceiver(mBluetoothReceiver);
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Error unregistering bluetooth receiver: " + e.getMessage());
        }
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
        }
        mLocalTalking = false;
        releaseVoiceWifiBoostNow();
        if (mWifiLock != null && mWifiLock.isHeld()) {
            try {
                mWifiLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release WifiLock on destroy", e);
            }
        }
    }

    public IBinder onBind(Intent intent) {
        return new HumlaBinder(this);
    }

    protected void connect() {
        try {
            // Stop pending reconnect callbacks without wiping exponential backoff delay;
            // delay is reset only upon successful synchronization, network restoration, or user cancel.
            cancelPendingReconnect(false);
            if (mKeepaliveTuner != null) {
                mKeepaliveTuner.stop();
            }
            if (mConnection != null) {
                mConnection.detachListener();
                mConnection.disconnect();
                mConnection = null;
            }
            if (mAudioHandler != null) {
                mAudioHandler.shutdown();
                mAudioHandler = null;
            }
            mModelHandler = null;
            mConnectionState = ConnectionState.DISCONNECTED;
            mVoiceTargetId = 0;
            mWhisperTargetList.clear();

            mConnection = new HumlaConnection(this);
            mConnection.setVoiceActivityChecker(
                    () -> mLocalTalking || (mAudioHandler != null && mAudioHandler.isAudioOutputActive()));
            applyTransportKeepalivePolicy(mConnection);
            mConnection.setForceTCP(mForceTcp);
            mConnection.setUseTor(mUseTor);
            mConnection.setKeys(mCertificate, mCertificatePassword);
            mConnection.setTrustStore(mTrustStore, mTrustStorePassword, mTrustStoreFormat);

            mModelHandler = new ModelHandler(this, mCallbacks, this,
                    mLocalMuteHistory, mLocalIgnoreHistory);
            mConnection.addTCPMessageHandlers(mModelHandler);
            onConnectionCreated(mConnection);

            mConnectionState = ConnectionState.CONNECTING;

            mCallbacks.onConnecting();

            mConnection.connect(mServer);
        } catch (HumlaException e) {
            Log.e(TAG, "Synchronous connect failed: " + e.getMessage(), e);
            mConnectionState = ConnectionState.CONNECTION_LOST;
            setReconnecting(mAutoReconnect);
            mCallbacks.onDisconnected(e);
        }
    }

    /**
     * Called for every new {@link HumlaConnection} (first connect and each reconnect) before it
     * connects, so subclasses can attach handlers and listeners that must be in place before the first
     * heartbeat.
     */
    protected void onConnectionCreated(HumlaConnection connection) {
    }

    public void disconnect() {
        if (mConnection != null) {
            mConnection.disconnect();
        }
    }

    public boolean isConnectionEstablished() {
        return mConnection != null && mConnection.isConnected();
    }

    /**
     * @return true if Humla has received the ServerSync message, indicating synchronization with
     * the server's model and settings. This is the main state of the service.
     */
    public boolean isSynchronized() {
        return mConnection != null && mConnection.isSynchronized();
    }

    @Override
    public void onConnectionEstablished() {
        // Send version information and authenticate.
        final Mumble.Version.Builder version = Mumble.Version.newBuilder();
        version.setRelease(mClientName);
        version.setVersion(Constants.PROTOCOL_VERSION);
        version.setOs("Android");
        version.setOsVersion(Build.VERSION.RELEASE);

        final Mumble.Authenticate.Builder auth = Mumble.Authenticate.newBuilder();
        auth.setUsername(mServer.getUsername());
        auth.setPassword(mServer.getPassword());
        // Modern Opus-only walkie-talkie client (legacy CELT7/11 codecs removed)
        auth.setOpus(true);
        auth.addAllTokens(mAccessTokens);
        auth.setRustpttRole(mRustpttRole);

        mConnection.sendTCPMessage(version.build(), HumlaTCPMessageType.Version);
        mConnection.sendTCPMessage(auth.build(), HumlaTCPMessageType.Authenticate);
    }

    @Override
    public void onConnectionSynchronized() {
        // early disconned?
        if (!mConnection.isConnected()) {
            return;
        }

        // TODO hackish, but this seems to happen?!
        if (mModelHandler == null) {
            Log.e(TAG, "onConnectionSynchronized: mAudioHandler is null");
            return;
        }

        mConnectionState = ConnectionState.CONNECTED;

        Log.v(TAG, "Connected");
        updateKeepaliveTuner(mConnection, mConnection.isTcpStandby());
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            // Brief 10s wake window for initial channel join; active voice bursts manage WakeLock on-demand.
            mWakeLock.acquire(10_000L);
        }
        if (mWifiLock != null && !mWifiLock.isHeld()) {
            try {
                mWifiLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire WifiLock", e);
            }
        }

        try {
            mAudioHandler = mAudioBuilder.initialize(
                    mModelHandler.getUser(mConnection.getSession()),
                    mConnection.getMaxBandwidth(), mConnection.getCodec(),
                    mVoiceTargetId);
            mConnection.addTCPMessageHandlers(mAudioHandler);
            mConnection.addUDPMessageHandlers(mAudioHandler);
            mConnection.setNativeRxMixerHandle(mAudioHandler.getOutputNativeRxHandle());
        } catch (AudioException e) {
            e.printStackTrace();
            onConnectionWarning(e.getMessage());
        } catch (NotSynchronizedException e) {
            throw new RuntimeException("Connection should be synchronized in callback for synchronization!", e);
        }

        mCallbacks.onConnected();

        // Reset reconnect delay on successful connection
        mReconnectDelay = INITIAL_RECONNECT_DELAY;
        mReconnectWithoutDelay = false;
        setReconnecting(false);

        // Auto-join previously remembered channel (Anysecu Walkie-Talkie feature)
        autoJoinLastChannel();
    }

    @Override
    public void onConnectionHandshakeFailed(X509Certificate[] chain) {
        mCallbacks.onTLSHandshakeFailed(chain);
    }

    @Override
    public void onConnectionDisconnected(HumlaException e) {
        mAutoJoinGeneration++;
        mPendingAutoJoinChannel = LastChannelPolicy.NONE;
        KeepaliveLog.event("DISCONNECTED "
                + (e != null ? e.getReason().name() + ": " + e.getMessage() : "by user"));
        HumlaConnection droppedConn = mConnection;
        if (mKeepaliveTuner != null) {
            mKeepaliveTuner.stop();
            // Two missed pongs while idling in cellular TCP standby: the carrier NAT may have expired the flow.
            if (e != null && e.getReason() == HumlaException.HumlaDisconnectReason.PING_TIMEOUT
                    && droppedConn != null && droppedConn.isTcpStandby()) {
                mKeepaliveTuner.onMainDropped(cellularNetworkKey(), droppedConn.getPingIntervalSeconds());
            }
        }
        if (e != null) {
            Log.e(TAG, "Connection lost: " + e.getMessage() + " (reason: " + e.getReason().name() + ")");
            mConnectionState = ConnectionState.CONNECTION_LOST;

            setReconnecting(mAutoReconnect && !needsUserAction(e));
        } else {
            Log.v(TAG, "Disconnected cleanly by user action");
            mConnectionState = ConnectionState.DISCONNECTED;
            setReconnecting(false);
        }

        if (mWakeLock.isHeld()) {
            mWakeLock.release();
        }
        mLocalTalking = false;
        releaseVoiceWifiBoostNow();
        if (mWifiLock != null && mWifiLock.isHeld()) {
            try {
                mWifiLock.release();
            } catch (Exception ex) {
                Log.w(TAG, "Failed to release WifiLock", ex);
            }
        }

        if (mAudioHandler != null) {
            mConnection.setNativeRxMixerHandle(0L);
            mAudioHandler.shutdown();
        }

        mModelHandler = null;
        mAudioHandler = null;
        mVoiceTargetId = 0;
        mWhisperTargetList.clear();

        // Halt SCO connection on shutdown.
        mBluetoothReceiver.stopBluetoothSco();

        mCallbacks.onDisconnected(e);
    }

    @Override
    public void onConnectionWarning(String warning) {
        logWarning(warning);
    }

    @Override
    public void logInfo(String message) {
        if (mConnection == null || !mConnection.isSynchronized())
            return; // don't log info prior to synchronization
        mCallbacks.onLogInfo(message);
    }

    @Override
    public void logWarning(String message) {
        mCallbacks.onLogWarning(message);
    }

    @Override
    public void logError(String message) {
        mCallbacks.onLogError(message);
    }

    /**
     * Disconnects that retrying cannot fix: being kicked (e.g. the same name logged in on another
     * device — reconnecting would kick that device back, and the two would fight forever), a wrong
     * password or username, or a TLS failure. These stop auto-reconnect and wait for the user.
     * "Username in use" keeps retrying: older servers refuse until a ghost session times out.
     */
    static boolean needsUserAction(HumlaException e) {
        switch (e.getReason()) {
            case USER_REMOVE:
            case TLS_HANDSHAKE_FAILED:
                return true;
            case REJECT:
                Mumble.Reject reject = e.getReject();
                if (reject == null) {
                    return false;
                }
                switch (reject.getType()) {
                    case WrongServerPW:
                    case WrongUserPW:
                    case InvalidUsername:
                        return true;
                    default:
                        return false;
                }
            default:
                return false;
        }
    }

    private void cancelPendingReconnect(boolean resetDelay) {
        mReconnecting = false;
        mHandler.removeCallbacks(mReconnectRunnable);
        if (resetDelay) {
            mReconnectDelay = INITIAL_RECONNECT_DELAY;
        }
    }

    /**
     * Skips the reconnect backoff: if a reconnect is waiting, it runs now; if the connection is
     * about to drop (e.g. a liveness probe just failed), the reconnect after it runs at once.
     * Does nothing for a user disconnect, a kick or a bad password (no reconnect pending).
     */
    public void reconnectNow() {
        mHandler.post(() -> {
            if (!mAutoReconnect) {
                return;
            }
            if (mReconnecting && mConnectionState != ConnectionState.CONNECTING
                    && mConnectionState != ConnectionState.CONNECTED) {
                Log.i(TAG, "Reconnect requested: skipping the backoff wait");
                mReconnectDelay = INITIAL_RECONNECT_DELAY;
                mHandler.removeCallbacks(mReconnectRunnable);
                mHandler.post(mReconnectRunnable);
            } else if (mConnectionState == ConnectionState.CONNECTED) {
                mReconnectWithoutDelay = true;
            }
        });
    }

    /** Milliseconds since the server last sent anything, or {@link Long#MAX_VALUE} if unknown. */
    public long getMsSinceServerData() {
        HumlaConnection conn = mConnection;
        return conn != null ? conn.getMsSinceServerData() : Long.MAX_VALUE;
    }

    /** See {@link HumlaConnection#probeLiveness(long, HumlaConnection.LivenessCallback)}. */
    public boolean probeServerLiveness(long timeoutMs, HumlaConnection.LivenessCallback callback) {
        HumlaConnection conn = mConnection;
        return conn != null && conn.probeLiveness(timeoutMs, callback);
    }

    /** Exponential backoff: 3, 6, then every 10 s (MAX_RECONNECT_DELAY). */
    static int nextReconnectDelay(int current) {
        return Math.min(current * 2, MAX_RECONNECT_DELAY);
    }

    public void setReconnecting(boolean reconnecting) {
        mReconnecting = reconnecting;
        mHandler.removeCallbacks(mReconnectRunnable);

        if (reconnecting && mAutoReconnect) {
            if (!isNetworkAvailable()) {
                Log.i(TAG, "Watchdog: Network offline; deferring reconnect until network returns.");
            } else {
                if (mReconnectWithoutDelay) {
                    mReconnectWithoutDelay = false;
                    mReconnectDelay = INITIAL_RECONNECT_DELAY;
                    Log.i(TAG, "Watchdog: reconnecting now (requested)");
                    mHandler.post(mReconnectRunnable);
                    return;
                }
                int delay = mReconnectDelay;
                Log.i(TAG, "Watchdog: Scheduling reconnect attempt in " + delay + " ms (exponential backoff)");
                mHandler.postDelayed(mReconnectRunnable, delay);
                mReconnectDelay = nextReconnectDelay(mReconnectDelay);
            }
        } else {
            cancelPendingReconnect(true);
        }
    }

    /**
     * Instantiates an audio handler with the current service settings, destroying any previous
     * handler. Requires synchronization with the server, as the maximum bandwidth and session must
     * be known.
     */
    private void createAudioHandler() throws AudioException {
        if (BuildConfig.DEBUG && mConnectionState != ConnectionState.CONNECTED) {
            throw new AssertionError("Attempted to instantiate audio handler when not connected!");
        }

        boolean rebuilt = mAudioHandler != null;
        if (rebuilt) {
            mConnection.removeTCPMessageHandler(mAudioHandler);
            mConnection.removeUDPMessageHandler(mAudioHandler);
            mAudioHandler.shutdown();
        }

        try {
            mAudioHandler = mAudioBuilder.initialize(
                    mModelHandler.getUser(mConnection.getSession()),
                    mConnection.getMaxBandwidth(), mConnection.getCodec(),
                    mVoiceTargetId);
            mConnection.addTCPMessageHandlers(mAudioHandler);
            mConnection.addUDPMessageHandlers(mAudioHandler);
            mConnection.setNativeRxMixerHandle(mAudioHandler.getOutputNativeRxHandle());
        } catch (NotSynchronizedException e) {
            throw new RuntimeException("Attempted to create audio handler when not synchronized!");
        }
        if (rebuilt) {
            onAudioHandlerRebuilt();
        }
    }

    /**
     * The audio handler was replaced (audio settings changed) while connected. A press in
     * progress belonged to the old one (its arm, tone and gate are gone) and must be ended.
     */
    protected void onAudioHandlerRebuilt() {
    }

    /**
     * Loads all defined settings from the given bundle into the HumlaService.
     * Some settings may only take effect after a reconnect.
     * @param extras A bundle with settings.
     * @return true if a reconnect is required for changes to take effect.
     * @see se.lublin.humla.HumlaService
     */
    /**
     * Extras whose change needs the AudioHandler rebuilt. The detection threshold is not one:
     * it is applied live to the shared ActivityInputMode.
     */
    private static final Set<String> AUDIO_EXTRAS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            EXTRAS_AMPLITUDE_BOOST,
            EXTRAS_TRANSMIT_MODE,
            EXTRAS_INPUT_RATE,
            EXTRAS_INPUT_QUALITY,
            EXTRAS_AUDIO_SOURCE,
            EXTRAS_AUDIO_STREAM,
            EXTRAS_FRAMES_PER_PACKET,
            EXTRAS_HALF_DUPLEX,
            EXTRAS_ENABLE_PREPROCESSOR,
            EXTRAS_ECHO_CANCELLATION_METHOD)));

    /** Whether any of the given extras keys needs the audio subsystem rebuilt. */
    static boolean touchesAudio(Collection<String> keys) {
        if (keys == null) return false;
        for (String key : keys) {
            if (AUDIO_EXTRAS.contains(key)) return true;
        }
        return false;
    }

    public boolean configureExtras(Bundle extras) throws AudioException {
        boolean reconnectNeeded = false;
        if (extras.containsKey(EXTRAS_SERVER)) {
            mServer = extras.getParcelable(EXTRAS_SERVER);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_AUTO_RECONNECT)) {
            mAutoReconnect = extras.getBoolean(EXTRAS_AUTO_RECONNECT);
        }
        if (extras.containsKey(EXTRAS_CERTIFICATE)) {
            mCertificate = extras.getByteArray(EXTRAS_CERTIFICATE);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_CERTIFICATE_PASSWORD)) {
            mCertificatePassword = extras.getString(EXTRAS_CERTIFICATE_PASSWORD);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_DETECTION_THRESHOLD)) {
            mActivityInputMode.setThreshold(extras.getFloat(EXTRAS_DETECTION_THRESHOLD));
        }
        if (extras.containsKey(EXTRAS_AMPLITUDE_BOOST)) {
            mAudioBuilder.setAmplitudeBoost(extras.getFloat(EXTRAS_AMPLITUDE_BOOST));
        }
        if (extras.containsKey(EXTRAS_TRANSMIT_MODE)) {
            mTransmitMode = extras.getInt(EXTRAS_TRANSMIT_MODE);
            IInputMode inputMode;
            switch (mTransmitMode) {
                case Constants.TRANSMIT_PUSH_TO_TALK:
                    inputMode = mToggleInputMode;
                    break;
                case Constants.TRANSMIT_CONTINUOUS:
                    inputMode = mContinuousInputMode;
                    break;
                case Constants.TRANSMIT_VOICE_ACTIVITY:
                    inputMode = mActivityInputMode;
                    break;
                default:
                    throw new IllegalArgumentException();
            }
            mAudioBuilder.setInputMode(inputMode);
            mAudioBuilder.setHalfDuplexEnabled(
                    mTransmitMode == Constants.TRANSMIT_PUSH_TO_TALK && mHalfDuplexPref);
        }
        if (extras.containsKey(EXTRAS_INPUT_RATE)) {
            mAudioBuilder.setInputSampleRate(extras.getInt(EXTRAS_INPUT_RATE));
        }
        if (extras.containsKey(EXTRAS_INPUT_QUALITY)) {
            mAudioBuilder.setTargetBitrate(extras.getInt(EXTRAS_INPUT_QUALITY));
        }
        if (extras.containsKey(EXTRAS_USE_TOR)) {
            mUseTor = extras.getBoolean(EXTRAS_USE_TOR);
            mForceTcp = mForceTcpPref || mUseTor;
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_FORCE_TCP)) {
            mForceTcpPref = extras.getBoolean(EXTRAS_FORCE_TCP);
            mForceTcp = mForceTcpPref || mUseTor;
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_CELLULAR_TCP_STANDBY)) {
            boolean standby = extras.getBoolean(EXTRAS_CELLULAR_TCP_STANDBY);
            if (standby != mCellularTcpStandbyPref) {
                mCellularTcpStandbyPref = standby;
                // Applied live (no reconnect): switches transport and ping interval in place.
                updateActiveConnectionPingInterval();
            }
        }
        if (extras.containsKey(EXTRAS_CLIENT_NAME)) {
            mClientName = extras.getString(EXTRAS_CLIENT_NAME);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_ACCESS_TOKENS)) {
            mAccessTokens = extras.getStringArrayList(EXTRAS_ACCESS_TOKENS);
            if (mConnection != null && mConnection.isConnected()) {
                mConnection.sendAccessTokens(mAccessTokens);
            }
        }
        if (extras.containsKey(EXTRAS_AUDIO_SOURCE)) {
            mAudioBuilder.setAudioSource(extras.getInt(EXTRAS_AUDIO_SOURCE));
        }
        if (extras.containsKey(EXTRAS_AUDIO_STREAM)) {
            mAudioBuilder.setAudioStream(extras.getInt(EXTRAS_AUDIO_STREAM));
        }
        if (extras.containsKey(EXTRAS_FRAMES_PER_PACKET)) {
            mAudioBuilder.setTargetFramesPerPacket(extras.getInt(EXTRAS_FRAMES_PER_PACKET));
        }
        if (extras.containsKey(EXTRAS_TRUST_STORE)) {
            mTrustStore = extras.getString(EXTRAS_TRUST_STORE);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_TRUST_STORE_PASSWORD)) {
            mTrustStorePassword = extras.getString(EXTRAS_TRUST_STORE_PASSWORD);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_TRUST_STORE_FORMAT)) {
            mTrustStoreFormat = extras.getString(EXTRAS_TRUST_STORE_FORMAT);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_RUSTPTT_ROLE)) {
            int role = extras.getInt(EXTRAS_RUSTPTT_ROLE, 0);
            if (role != mRustpttRole) {
                mRustpttRole = role;
                // The role is only announced on Authenticate.
                reconnectNeeded = true;
            }
        }
        if (extras.containsKey(EXTRAS_HALF_DUPLEX)) {
            mHalfDuplexPref = extras.getBoolean(EXTRAS_HALF_DUPLEX);
            mAudioBuilder.setHalfDuplexEnabled(
                    mTransmitMode == Constants.TRANSMIT_PUSH_TO_TALK && mHalfDuplexPref);
        }
        if (extras.containsKey(EXTRAS_LOCAL_MUTE_HISTORY)) {
            mLocalMuteHistory = extras.getIntegerArrayList(EXTRAS_LOCAL_MUTE_HISTORY);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_LOCAL_IGNORE_HISTORY)) {
            mLocalIgnoreHistory = extras.getIntegerArrayList(EXTRAS_LOCAL_IGNORE_HISTORY);
            reconnectNeeded = true;
        }
        if (extras.containsKey(EXTRAS_ENABLE_PREPROCESSOR)) {
            mAudioBuilder.setPreprocessorEnabled(extras.getBoolean(EXTRAS_ENABLE_PREPROCESSOR));
        }
        if (extras.containsKey(EXTRAS_ECHO_CANCELLATION_METHOD)) {
            mAudioBuilder.setEchoCancellationMethod(extras.getString(EXTRAS_ECHO_CANCELLATION_METHOD));
        }

        // Reload audio subsystem if initialized and an audio setting changed; rebuilding it
        // for any other key would cut off voice that is playing.
        if (touchesAudio(extras.keySet()) && mAudioHandler != null && mAudioHandler.isInitialized()) {
            createAudioHandler();
            Log.i(TAG, "Audio subsystem reloaded after settings change.");
        }
        return reconnectNeeded;
    }

    @Override
    public void onBluetoothScoConnected() {
        // After an SCO connection is established, audio is rerouted to be compatible with SCO.
        mAudioBuilder.setBluetoothEnabled(true);
        if (mAudioHandler != null) {
            try {
                createAudioHandler();
            } catch (AudioException e) {
                e.printStackTrace();
            }
        }
    }

    @Override
    public void onBluetoothScoDisconnected() {
        // Restore audio settings after disconnection.
        mAudioBuilder.setBluetoothEnabled(false);
        if (mAudioHandler != null) {
            try {
                createAudioHandler();
            } catch (AudioException e) {
                e.printStackTrace();
            }
        }
    }

    /**
     * Exposes the current connection. The current connection is set once an attempt to connect to
     * a server is made, and remains set until a subsequent connection. It remains available
     * after disconnection to provide information regarding the terminated connection.
     * @return The active {@link HumlaConnection}.
     */
    public HumlaConnection getConnection() {
        return mConnection;
    }

    /**
     * Returnes the current {@link AudioHandler}. An AudioHandler is instantiated upon connection
     * to a server, and destroyed upon disconnection.
     * @return the active AudioHandler, or null if there is no active connection.
     */
    private AudioHandler getAudioHandler() throws NotSynchronizedException {
        if (!isSynchronized())
            throw new NotSynchronizedException();
        if (mAudioHandler == null && mConnectionState == ConnectionState.CONNECTED)
            throw new RuntimeException("Audio handler should always be instantiated while connected!");
        return mAudioHandler;
    }

    /**
     * Returns the current {@link ModelHandler}, containing the channel tree. A model handler is
     * valid for the lifetime of a connection.
     * @return the active ModelHandler, or null if there is no active connection.
     */
    private ModelHandler getModelHandler() throws NotSynchronizedException {
        if (!isSynchronized())
            throw new NotSynchronizedException();
        if (mModelHandler == null && mConnectionState == ConnectionState.CONNECTED)
            throw new RuntimeException("Model handler should always be instantiated while connected!");
        return mModelHandler;
    }

    /**
     * Returns the bluetooth service provider, established after synchronization.
     * @return The {@link BluetoothScoReceiver} attached to this service.
     */
    private BluetoothScoReceiver getBluetoothReceiver() throws NotSynchronizedException {
        if (!isSynchronized())
            throw new NotSynchronizedException();
        return mBluetoothReceiver;
    }

    @Override
    public HumlaService.ConnectionState getConnectionState() {
        return mConnectionState;
    }

    @Override
    public HumlaException getConnectionError() {
        HumlaConnection connection = getConnection();
        return connection != null ? connection.getError() : null;
    }

    @Override
    public boolean isReconnecting() {
        return mReconnecting;
    }

    @Override
    public void cancelReconnect() {
        setReconnecting(false);
    }

    @Override
    public Server getTargetServer() {
        return mServer;
    }

    @Override
    public IHumlaSession HumlaSession() throws HumlaDisconnectedException {
        if (mConnectionState != ConnectionState.CONNECTED) {
            throw new HumlaDisconnectedException();
        }
        return this;
    }

    @Override
    public long getTCPLatency() {
        try {
            return getConnection().getTCPLatency();
        } catch (NotConnectedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public long getUDPLatency() {
        try {
            return getConnection().getUDPLatency();
        } catch (NotConnectedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public HumlaCoreMetrics getCoreMetricsSnapshot() {
        HumlaConnection connection = mConnection;
        if (connection == null) {
            return HumlaCoreMetrics.EMPTY;
        }
        return connection.getCoreMetricsSnapshot(mAudioHandler);
    }

    @Override
    public int getMaxBandwidth() {
        try {
            return getConnection().getMaxBandwidth();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int getCurrentBandwidth() {
        AudioHandler handler = mAudioHandler;
        if (handler == null) {
            return -1;
        }
        return handler.getCurrentBandwidth();
    }

    @Override
    public int getServerVersion() {
        try {
            return getConnection().getServerVersion();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String getServerRelease() {
        try {
            return getConnection().getServerRelease();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String getServerOSName() {
        try {
            return getConnection().getServerOSName();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String getServerOSVersion() {
        try {
            return getConnection().getServerOSVersion();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int getSessionId() {
        try {
            return getConnection().getSession();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public IUser getSessionUser() {
        try {
            return getModelHandler().getUser(getSessionId());
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public IChannel getSessionChannel() {
        IUser user = getSessionUser();
        if (user != null)
            return user.getChannel();
        throw new IllegalStateException("Session user should be set post-synchronization!");
    }

    @Override
    public IUser getUser(int session) {
        try {
            return getModelHandler().getUser(session);
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public IChannel getChannel(int id) {
        try {
            return getModelHandler().getChannel(id);
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public IChannel getRootChannel() {
        return getChannel(0);
    }

    @Override
    public int getPermissions() {
        try {
            return getModelHandler().getPermissions();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int getTransmitMode() {
        return mTransmitMode;
    }

    @Override
    public HumlaUDPMessageType getCodec() {
        try {
            return getConnection().getCodec();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean usingBluetoothSco() {
        try {
            return getBluetoothReceiver().isBluetoothScoOn();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void enableBluetoothSco() {
        try {
            getBluetoothReceiver().startBluetoothSco();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void disableBluetoothSco() {
        try {
            getBluetoothReceiver().stopBluetoothSco();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean isTalking() {
        return mToggleInputMode.isTalkingOn();
    }

    @Override
    public void setTalkingState(boolean talking) {
        mToggleInputMode.setTalkingOn(talking);
    }

    /**
     * Checks if AudioHandler is currently playing or actively receiving audio.
     */
    public boolean isAudioOutputActive() {
        if (mAudioHandler != null) {
            return mAudioHandler.isAudioOutputActive();
        }
        return false;
    }

    public boolean playNativePttTone(int toneType) {
        AudioHandler handler = mAudioHandler;
        return handler != null && handler.playNativeLocalTone(toneType);
    }

    /**
     * Starts a granted PTT press: native permit tone plus mic pre-warm behind a closed TX gate.
     * Open the gate with {@link #openTxGate(long)}; end with {@link #disarmPttCapture()}.
     *
     * @return {@link AudioHandler#ARM_GATED} and/or {@link AudioHandler#ARM_NATIVE_TONE};
     *         0 means nothing happened and the caller plays its own tone
     */
    public int armPttCapture(long pressNanos) {
        AudioHandler handler = mAudioHandler;
        return handler != null ? handler.armTransmit(pressNanos) : 0;
    }

    /**
     * Speculative, silent speaker pre-warm for a PTT press that may follow within
     * {@code holdMs}; see {@link AudioHandler#prewarmForPttKey(long)}.
     */
    public boolean prewarmPttKey(long holdMs) {
        AudioHandler handler = mAudioHandler;
        return handler != null && handler.prewarmForPttKey(holdMs);
    }

    public void disarmPttCapture() {
        AudioHandler handler = mAudioHandler;
        if (handler != null) {
            handler.disarmTransmit();
        } else {
            // The handler is gone (disconnect, rebuild) but the input mode is shared with the
            // next one: an arm left set would keep its mic, and the AudioIn wakelock, on.
            mToggleInputMode.setArmed(false);
        }
    }

    /**
     * Talk-on with a gate: frames captured before {@code gateOpenNanos}
     * ({@link System#nanoTime()}) are dropped.
     */
    public void openTxGate(long gateOpenNanos, String source) {
        AudioHandler handler = mAudioHandler;
        if (handler != null) {
            handler.noteTxGate(gateOpenNanos, source);
        }
        mToggleInputMode.setTalkingOn(true, gateOpenNanos);
    }

    /** Drops voice still waiting for the transport (the server is dead). */
    public void dropQueuedVoice() {
        AudioHandler handler = mAudioHandler;
        if (handler != null) {
            handler.dropQueuedVoice();
        }
    }

    private void flushQueuedVoice() {
        AudioHandler handler = mAudioHandler;
        if (handler != null) {
            handler.flushQueuedVoice();
        }
    }

    /**
     * A granted press's mic delivered its first frame; the permit tone is queued next.
     * Called on the record thread or the caller of {@link #armPttCapture}.
     */
    protected void onPttMicReady(long nanoTime) {
    }

    /** A granted press's mic delivered nothing in time; the permit tone was not played. */
    protected void onPttMicFailed() {
    }

    /** The native permit tone {@code toneOrdinal} went into the mixer at {@code nanoTime}. */
    protected void onPermitToneQueued(long nanoTime, long toneOrdinal) {
    }

    /**
     * The native permit tone leaves the speaker at {@code nanoTime} ({@link System#nanoTime()}).
     * Called on the audio playback thread.
     */
    protected void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
    }

    public int playNativeMop1Announcement(byte[] packedClips, float gain) {
        AudioHandler handler = mAudioHandler;
        return handler != null ? handler.playNativeMop1(packedClips, gain) : 0;
    }

    @Override
    public void joinChannel(int channel) {
        moveUserToChannel(getSessionId(), channel);
    }

    @Override
    public void moveUserToChannel(int session, int channel) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSession(session);
        usb.setChannelId(channel);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
        // The last channel is saved only once the server confirms the move (self UserState),
        // so a refused move (PermissionDenied, ChannelFull) is not remembered for reconnects.
    }

    private String getLastChannelPrefKey() {
        if (mServer != null) {
            return "last_chan_" + mServer.getHost() + "_" + mServer.getPort();
        }
        return "last_chan_default";
    }

    public void saveLastChannel(int channelId) {
        if (LastChannelPolicy.shouldSave(channelId, mPendingAutoJoinChannel)) {
            try {
                SharedPreferences prefs = getSharedPreferences("humla_channels", MODE_PRIVATE);
                prefs.edit().putInt(getLastChannelPrefKey(), channelId).apply();
                Log.i(TAG, "Saved last active channel ID: " + channelId + " for server: " + getLastChannelPrefKey());
            } catch (Exception e) {
                Log.w(TAG, "Failed to save last channel", e);
            }
        }
    }

    public int getLastSavedChannel() {
        try {
            SharedPreferences prefs = getSharedPreferences("humla_channels", MODE_PRIVATE);
            return prefs.getInt(getLastChannelPrefKey(), -1);
        } catch (Exception e) {
            return -1;
        }
    }

    private void autoJoinLastChannel() {
        final int lastChannel = getLastSavedChannel();
        if (lastChannel >= 0) {
            final int generation = ++mAutoJoinGeneration;
            mPendingAutoJoinChannel = lastChannel;
            mHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (generation != mAutoJoinGeneration) {
                        return; // disconnected or superseded by a newer connection
                    }
                    mPendingAutoJoinChannel = LastChannelPolicy.NONE;
                    if (isSynchronized()) {
                        Log.i(TAG, "Auto-joining remembered channel ID: " + lastChannel);
                        try {
                            joinChannel(lastChannel);
                        } catch (Exception e) {
                            Log.w(TAG, "Error auto-joining channel " + lastChannel, e);
                        }
                    }
                }
            }, 600);
        }
    }

    @Override
    public void createChannel(int parent, String name, String description, int position, boolean temporary) {
        Mumble.ChannelState.Builder csb = Mumble.ChannelState.newBuilder();
        csb.setParent(parent);
        csb.setName(name);
        csb.setDescription(description);
        csb.setPosition(position);
        csb.setTemporary(temporary);
        getConnection().sendTCPMessage(csb.build(), HumlaTCPMessageType.ChannelState);
    }

    @Override
    public void sendAccessTokens(final List<String> tokens) {
        getConnection().sendAccessTokens(tokens);
    }

    @Override
    public void requestBanList() {
        throw new UnsupportedOperationException("Not yet implemented"); // TODO
    }

    @Override
    public void requestUserList() {
        throw new UnsupportedOperationException("Not yet implemented"); // TODO
    }

    @Override
    public void requestPermissions(int channel) {
        Mumble.PermissionQuery.Builder pqb = Mumble.PermissionQuery.newBuilder();
        pqb.setChannelId(channel);
        getConnection().sendTCPMessage(pqb.build(), HumlaTCPMessageType.PermissionQuery);
    }

    @Override
    public void requestComment(int session) {
        Mumble.RequestBlob.Builder rbb = Mumble.RequestBlob.newBuilder();
        rbb.addSessionComment(session);
        getConnection().sendTCPMessage(rbb.build(), HumlaTCPMessageType.RequestBlob);
    }

    @Override
    public void requestAvatar(int session) {
        Mumble.RequestBlob.Builder rbb = Mumble.RequestBlob.newBuilder();
        rbb.addSessionTexture(session);
        getConnection().sendTCPMessage(rbb.build(), HumlaTCPMessageType.RequestBlob);
    }

    @Override
    public void requestChannelDescription(int channel) {
        Mumble.RequestBlob.Builder rbb = Mumble.RequestBlob.newBuilder();
        rbb.addChannelDescription(channel);
        getConnection().sendTCPMessage(rbb.build(), HumlaTCPMessageType.RequestBlob);
    }

    @Override
    public void registerUser(int session) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSession(session);
        usb.setUserId(0);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
    }

    @Override
    public void kickBanUser(int session, String reason, boolean ban) {
        Mumble.UserRemove.Builder urb = Mumble.UserRemove.newBuilder();
        urb.setSession(session);
        urb.setReason(reason);
        urb.setBan(ban);
        getConnection().sendTCPMessage(urb.build(), HumlaTCPMessageType.UserRemove);
    }

    @Override
    public Message sendUserTextMessage(int session, String message) {
        try {
            if (!isSynchronized())
                throw new NotSynchronizedException();

            Mumble.TextMessage.Builder tmb = Mumble.TextMessage.newBuilder();
            tmb.addSession(session);
            tmb.setMessage(message);
            getConnection().sendTCPMessage(tmb.build(), HumlaTCPMessageType.TextMessage);

            User self = getModelHandler().getUser(getSessionId());
            User user = getModelHandler().getUser(session);
            List<User> users = new ArrayList<User>(1);
            users.add(user);
            return new Message(getSessionId(), self.getName(), new ArrayList<Channel>(0), new ArrayList<Channel>(0), users, message);
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Message sendChannelTextMessage(int channel, String message, boolean tree) {
        try {
            if (!isSynchronized())
                throw new NotSynchronizedException();

            Mumble.TextMessage.Builder tmb = Mumble.TextMessage.newBuilder();
            if (tree) tmb.addTreeId(channel);
            else tmb.addChannelId(channel);
            tmb.setMessage(message);
            getConnection().sendTCPMessage(tmb.build(), HumlaTCPMessageType.TextMessage);

            User self = getModelHandler().getUser(getSessionId());
            Channel targetChannel = getModelHandler().getChannel(channel);
            List<Channel> targetChannels = new ArrayList<Channel>();
            targetChannels.add(targetChannel);
            return new Message(getSessionId(), self.getName(), targetChannels, tree ? targetChannels : new ArrayList<Channel>(0), new ArrayList<User>(0), message);
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void setUserComment(int session, String comment) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSession(session);
        usb.setComment(comment);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
    }

    @Override
    public void setChannelDescription(int channel, String description) {
        try {
            if (!isSynchronized() || getConnection() == null) return;
            Mumble.ChannelState.Builder csb = Mumble.ChannelState.newBuilder();
            csb.setChannelId(channel);
            csb.setDescription(description);
            getConnection().sendTCPMessage(csb.build(), HumlaTCPMessageType.ChannelState);
        } catch (Exception e) {
            Log.w(TAG, "Failed setting channel description for " + channel + ": " + e.getMessage());
        }
    }

    @Override
    public void setPrioritySpeaker(int session, boolean priority) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSession(session);
        usb.setPrioritySpeaker(priority);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
    }

    @Override
    public void removeChannel(int channel) {
        Mumble.ChannelRemove.Builder crb = Mumble.ChannelRemove.newBuilder();
        crb.setChannelId(channel);
        getConnection().sendTCPMessage(crb.build(), HumlaTCPMessageType.ChannelRemove);
    }

    @Override
    public void setMuteDeafState(int session, boolean mute, boolean deaf) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSession(session);
        usb.setMute(mute);
        usb.setDeaf(deaf);
        if (!mute) usb.setSuppress(false);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
    }

    @Override
    public void setSelfMuteDeafState(boolean mute, boolean deaf) {
        Mumble.UserState.Builder usb = Mumble.UserState.newBuilder();
        usb.setSelfMute(mute);
        usb.setSelfDeaf(deaf);
        getConnection().sendTCPMessage(usb.build(), HumlaTCPMessageType.UserState);
    }

    public void registerObserver(IHumlaObserver observer) {
        mCallbacks.registerObserver(observer);
    }

    public void unregisterObserver(IHumlaObserver observer) {
        mCallbacks.unregisterObserver(observer);
    }

    @Override
    public boolean isConnected() {
        return mConnectionState == ConnectionState.CONNECTED;
    }

    @Override
    public void linkChannels(IChannel channelA, IChannel channelB) {
        Mumble.ChannelState.Builder csb = Mumble.ChannelState.newBuilder();
        csb.setChannelId(channelA.getId());
        csb.addLinksAdd(channelB.getId());
        getConnection().sendTCPMessage(csb.build(), HumlaTCPMessageType.ChannelState);
    }

    @Override
    public void unlinkChannels(IChannel channelA, IChannel channelB) {
        Mumble.ChannelState.Builder csb = Mumble.ChannelState.newBuilder();
        csb.setChannelId(channelA.getId());
        csb.addLinksRemove(channelB.getId());
        getConnection().sendTCPMessage(csb.build(), HumlaTCPMessageType.ChannelState);
    }

    @Override
    public void unlinkAllChannels(IChannel channel) {
        Mumble.ChannelState.Builder csb = Mumble.ChannelState.newBuilder();
        csb.setChannelId(channel.getId());
        for (IChannel linked : channel.getLinks()) {
            csb.addLinksRemove(linked.getId());
        }
        getConnection().sendTCPMessage(csb.build(), HumlaTCPMessageType.ChannelState);
    }

    @Override
    public byte registerWhisperTarget(final WhisperTarget target) {
        byte id = mWhisperTargetList.append(target);
        if (id < 0) {
            return -1;
        }

        Mumble.VoiceTarget.Target voiceTarget = target.createTarget();
        Mumble.VoiceTarget.Builder vtb = Mumble.VoiceTarget.newBuilder();
        vtb.setId(id);
        vtb.addTargets(voiceTarget);
        getConnection().sendTCPMessage(vtb.build(), HumlaTCPMessageType.VoiceTarget);
        return id;
    }

    @Override
    public void unregisterWhisperTarget(byte targetId) {
        mWhisperTargetList.free(targetId);
    }

    @Override
    public void setVoiceTargetId(byte targetId) {
        if ((targetId & ~0x1F) > 0) {
            throw new IllegalArgumentException("Target ID must be at most 5 bits.");
        }
        mVoiceTargetId = targetId;
        AudioHandler handler = mAudioHandler;
        if (handler != null) {
            handler.setVoiceTargetId(targetId);
        }
        mCallbacks.onVoiceTargetChanged(VoiceTargetMode.fromId(targetId));
    }

    @Override
    public byte getVoiceTargetId() {
        return mVoiceTargetId;
    }

    @Override
    public VoiceTargetMode getVoiceTargetMode() {
        return VoiceTargetMode.fromId(mVoiceTargetId);
    }

    @Override
    public WhisperTarget getWhisperTarget() {
        if (VoiceTargetMode.fromId(mVoiceTargetId) == VoiceTargetMode.WHISPER) {
            return mWhisperTargetList.get(mVoiceTargetId);
        }
        return null;
    }

    @Override
    public ServerSettings getServerSettings() {
        try {
            return getModelHandler().getServerSettings();
        } catch (NotSynchronizedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The current connection state of the service.
     */
    public enum ConnectionState {
        /**
         * The default state of Humla, before connection to a server and after graceful/expected
         * disconnection from a server.
         */
        DISCONNECTED,
        /**
         * A connection to the server is currently in progress.
         */
        CONNECTING,
        /**
         * Humla has received all data necessary for normal protocol communication with the server.
         */
        CONNECTED,
        /**
         * The connection was lost due to either a kick/ban or socket I/O error.
         * Humla may be reconnecting in this state.
         * @see #isReconnecting()
         * @see #cancelReconnect()
         */
        CONNECTION_LOST
    }

    public static class HumlaBinder extends Binder {
        private final IHumlaService mService;

        private HumlaBinder(IHumlaService service) {
            mService = service;
        }

        public IHumlaService getService() {
            return mService;
        }
    }
}
