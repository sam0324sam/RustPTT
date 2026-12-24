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

package se.lublin.humla.net;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;

import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.humla.exception.NotConnectedException;
import se.lublin.humla.exception.NotSynchronizedException;
import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.Server;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.humla.protocol.HumlaTCPMessageListener;
import se.lublin.humla.util.HumlaException;

/**
 * The connection to a RustPTT server, as the rest of the app sees it. The connection itself
 * (TLS, framing, UDP and its crypto, keepalive, the TCP/UDP transport rules) runs in Rust
 * ({@code client/native/rustptt-link}, through {@link LinkNative}); this class keeps the
 * Java-side contract: listener callbacks and message handlers on the main thread, the session
 * values from the handshake, and the RustPTT payload riding each TCP ping.
 */
public class HumlaConnection {
    private static final String TAG = HumlaConnection.class.getName();
    // Paired with RustPTT-Server timeout=900s:
    // - Wi-Fi (45s): clears Qualcomm's 15s Wi-Fi active-tail timer (~66% radio sleep vs ~4% at 16s)
    // - Cellular (25s): preserves carrier 4G UDP NAT mappings (~30s) while allowing RRC_IDLE sleep
    public static final int PING_INTERVAL_WIFI_SECONDS = 45;
    public static final int PING_INTERVAL_CELLULAR_SECONDS = 25;
    // Cellular TCP standby: UDP is not kept alive, so only the carrier's TCP CGNAT mapping (typically
    // several minutes) has to survive. 120s is the safe starting point; KeepaliveTuner then learns a
    // longer interval per carrier, capped at (serverTimeout - 30) / 2 = 435s on the default 900s.
    public static final int PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS = 120;
    static final int MIN_PING_INTERVAL_SECONDS = 10;
    // Learned cellular standby intervals (KeepaliveLearner) are further capped by the server timeout.
    static final int MAX_PING_INTERVAL_SECONDS = 600;

    public interface VoiceActivityChecker {
        boolean isVoiceActive();
    }

    /** Told when the next TCP heartbeat is expected, so location fixes can be timed to ride it. */
    public interface HeartbeatListener {
        /** @param elapsedRealtimeMs {@link SystemClock#elapsedRealtime()} of the expected next heartbeat */
        void onNextHeartbeat(long elapsedRealtimeMs, int intervalS);
    }

    public interface HumlaConnectionListener {
        void onConnectionEstablished();
        void onConnectionSynchronized();
        void onConnectionDisconnected(HumlaException e);
        void onConnectionWarning(String warning);
    }

    private final Handler mMainHandler;
    private volatile HumlaConnectionListener mListener;
    private volatile HeartbeatListener mHeartbeatListener;
    private volatile VoiceActivityChecker mVoiceActivityChecker;
    private volatile RustpttPingAttacher mRustpttAttacher;
    private final ConcurrentLinkedQueue<HumlaTCPMessageListener> mTCPHandlers = new ConcurrentLinkedQueue<>();

    /** The native link, 0 when not connected. Guarded by {@code this} for connect/free. */
    private volatile long mLink;
    /** Set once the user (or a fatal error) ended this connection: no second disconnect report. */
    private final AtomicBoolean mDisconnectReported = new AtomicBoolean(false);

    // Settings applied at connect and forwarded while connected.
    private volatile int mPingIntervalSeconds = PING_INTERVAL_CELLULAR_SECONDS;
    private volatile boolean mTcpStandby;
    private volatile long mRxMixerHandle;

    private volatile boolean mConnected;
    private volatile boolean mSynchronized;
    private volatile HumlaException mError;
    private volatile String mHost;
    private volatile int mPort;

    // From the handshake.
    private volatile int mSession;
    private volatile int mMaxBandwidth;
    private volatile int mServerVersion;
    private volatile String mServerRelease;
    private volatile String mServerOSName;
    private volatile String mServerOSVersion;
    /** The last Reject / UserRemove, so a REJECT / USER_REMOVE disconnect can carry it. */
    private volatile Mumble.Reject mLastReject;
    private volatile Mumble.UserRemove mLastUserRemove;

    public HumlaConnection(HumlaConnectionListener listener) {
        mListener = listener;
        mMainHandler = new Handler(Looper.getMainLooper());
    }

    /**
     * Calculates the bandwidth required to send audio with the given parameters.
     * Includes packet overhead.
     */
    public static int calculateAudioBandwidth(int bitrate, int framesPerPacket) {
        int overhead = 20 + 8 + 4 + 1 + 2 + 12 + framesPerPacket;
        overhead *= (800 / framesPerPacket);
        return overhead + bitrate;
    }

    static int clampPingIntervalSeconds(int seconds) {
        return Math.max(MIN_PING_INTERVAL_SECONDS, Math.min(MAX_PING_INTERVAL_SECONDS, seconds));
    }

    /** Connects to {@code server} (host and port as stored; no SRV lookup). */
    public void connect(Server server) throws HumlaException {
        connect(server.getHost(), server.getEffectivePort());
    }

    public synchronized void connect(String host, int port) throws HumlaException {
        if (mLink != 0L) {
            throw new HumlaException("Already connected", HumlaException.HumlaDisconnectReason.OTHER_ERROR);
        }
        if (!LinkNative.isAvailable()) {
            throw new HumlaException("Native link library not loaded",
                    HumlaException.HumlaDisconnectReason.OTHER_ERROR);
        }
        mHost = host;
        mPort = port;
        mConnected = false;
        mSynchronized = false;
        mError = null;
        mLastReject = null;
        mLastUserRemove = null;
        mDisconnectReported.set(false);
        RustpttPingAttacher attacher = mRustpttAttacher;
        if (attacher != null) {
            attacher.reset();
        }
        long link = LinkNative.connect(host, port, false, mPingIntervalSeconds, mTcpStandby, mCallbacks);
        if (link == 0L) {
            throw new HumlaException("Could not start the connection to " + host + ":" + port,
                    HumlaException.HumlaDisconnectReason.CONNECTION_ERROR);
        }
        mLink = link;
        if (mRxMixerHandle != 0L) {
            LinkNative.setRxMixer(link, mRxMixerHandle);
        }
    }

    /**
     * Ends the connection. Reports {@code onConnectionDisconnected(null)} (on the main thread) to
     * a still attached listener, unless the connection already reported its end.
     */
    public void disconnect() {
        boolean wasOpen = freeLink();
        if (wasOpen && mDisconnectReported.compareAndSet(false, true)) {
            mMainHandler.post(() -> {
                HumlaConnectionListener listener = mListener;
                if (listener != null) {
                    listener.onConnectionDisconnected(mError);
                }
            });
        }
    }

    /** Stops and frees the native link; true if there was one. */
    private boolean freeLink() {
        long link;
        synchronized (this) {
            link = mLink;
            mLink = 0L;
            mConnected = false;
            mSynchronized = false;
        }
        if (link == 0L) {
            return false;
        }
        LinkNative.disconnect(link);
        return true;
    }

    public void detachListener() {
        mListener = null;
    }

    public HumlaException getError() {
        return mError;
    }

    public boolean isConnected() {
        return mConnected;
    }

    public boolean isSynchronized() {
        return mSynchronized;
    }

    public boolean isUsingUDP() {
        long link = mLink;
        return link != 0L && LinkNative.isUsingUdp(link);
    }

    public void addTCPMessageHandlers(HumlaTCPMessageListener... handlers) {
        Collections.addAll(mTCPHandlers, handlers);
    }

    public void removeTCPMessageHandler(HumlaTCPMessageListener handler) {
        mTCPHandlers.remove(handler);
    }

    public void setVoiceActivityChecker(VoiceActivityChecker checker) {
        mVoiceActivityChecker = checker;
    }

    public void setRustpttPayloadProvider(RustpttPingPayloadProvider provider) {
        mRustpttAttacher = provider != null ? new RustpttPingAttacher(provider) : null;
    }

    public void setHeartbeatListener(HeartbeatListener listener) {
        mHeartbeatListener = listener;
    }

    /**
     * Cellular TCP standby (idle on TCP with a long keepalive, voice promotes to UDP and returns
     * 10 s after it ends). Before connect it only sets the starting mode.
     */
    public void setTcpStandby(boolean tcpStandby) {
        mTcpStandby = tcpStandby;
        long link = mLink;
        if (link != 0L) {
            LinkNative.setTcpStandby(link, tcpStandby);
        }
    }

    public boolean isTcpStandby() {
        long link = mLink;
        return link != 0L ? LinkNative.isTcpStandby(link) : mTcpStandby;
    }

    /** Keepalive ping interval (45s Wi-Fi, 25s cellular UDP, learned for cellular TCP standby). */
    public void setPingIntervalSeconds(int seconds) {
        int clamped = clampPingIntervalSeconds(seconds);
        mPingIntervalSeconds = clamped;
        long link = mLink;
        if (link != 0L) {
            LinkNative.setPingInterval(link, clamped);
        }
    }

    public int getPingIntervalSeconds() {
        long link = mLink;
        int s = link != 0L ? LinkNative.pingIntervalS(link) : 0;
        return s > 0 ? s : mPingIntervalSeconds;
    }

    /** TX or RX voice became active (promotes cellular standby to UDP). */
    public void onVoiceActivity(boolean localTx) {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onVoiceActivity(link, localTx);
        }
    }

    /** A PTT press: proves UDP fresh before the first voice packet. */
    public void onTxPress() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onTxPress(link);
        }
    }

    public void onTxTalkStart() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onTxTalk(link, true);
        }
    }

    public void onTxTalkEnd() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onTxTalk(link, false);
        }
    }

    /** Floor control: another session took the floor, so its voice is about to arrive. */
    public void onRemoteFloorTaken() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onRemoteFloorTaken(link);
        }
    }

    /** A remote session's talk state changed (RX). */
    public void onRemoteTalkState(int session, boolean talking) {
        long link = mLink;
        if (link != 0L) {
            LinkNative.onRemoteTalkState(link, session, talking);
        }
    }

    /** Sends a TCP Ping (with any queued RustPTT payload) right now. */
    public void sendTcpPingNow() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.pingNow(link);
        }
    }

    /**
     * Pings at once (e.g. when the OS switches active networks, or a lost one is back). A newer
     * probe replaces one still waiting for its pong, so there is never more than one. Without a pong within 3 s the
     * connection ends with NETWORK_LOST so HumlaService reconnects instead of stalling.
     */
    public void triggerNetworkProbe() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.probeNetwork(link);
        }
    }

    /**
     * The same probe after a PTT press that got no answer. While one still waits for its pong
     * this does nothing, so repeated presses neither stack probes nor put off the verdict.
     */
    public void checkLink() {
        long link = mLink;
        if (link != 0L) {
            LinkNative.checkLink(link);
        }
    }

    /**
     * Sends an extra TCP ping on the main connection and waits for the next pong. Blocking; call
     * only from a background thread.
     *
     * @return round-trip time in milliseconds, or -1 if no pong arrived within the timeout.
     */
    public long pingMainAndAwaitPong(long timeoutMs) {
        long link = mLink;
        return link != 0L ? LinkNative.pingAndAwaitPongMs(link, timeoutMs) : -1L;
    }

    /**
     * Opens a keepalive probe connection to the current server.
     *
     * @return the probe, or null if not connected or the server does not support probing.
     * @throws IOException if the server could not be reached.
     */
    KeepaliveProbe openKeepaliveProbe(int timeoutMs) throws IOException {
        String host = mHost;
        int port = mPort;
        if (!mConnected || !mSynchronized || host == null || port <= 0) {
            return null;
        }
        return KeepaliveProbe.open(host, port, timeoutMs);
    }

    public int getServerVersion() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mServerVersion;
    }

    public String getServerRelease() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mServerRelease;
    }

    public String getServerOSName() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mServerOSName;
    }

    public String getServerOSVersion() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mServerOSVersion;
    }

    public long getTCPLatency() throws NotConnectedException {
        if (!isConnected()) throw new NotConnectedException();
        return metrics()[LinkNative.M_TCP_RTT_US];
    }

    public long getUDPLatency() throws NotConnectedException {
        if (!isConnected()) throw new NotConnectedException();
        return metrics()[LinkNative.M_UDP_RTT_US];
    }

    public int getSession() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException("Session is set during synchronization");
        return mSession;
    }

    public int getMaxBandwidth() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mMaxBandwidth;
    }

    /** RustPTT is Opus only. */
    public HumlaUDPMessageType getCodec() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return HumlaUDPMessageType.UDPVoiceOpus;
    }

    private long[] metrics() {
        long[] m = new long[LinkNative.METRICS_LEN];
        long link = mLink;
        if (link != 0L) {
            LinkNative.metrics(link, m);
        }
        return m;
    }

    /** An immutable snapshot of network, crypto and audio metrics. */
    public HumlaCoreMetrics getCoreMetricsSnapshot(AudioHandler audioHandler) {
        long[] m = metrics();
        long audioInputReadErrors = audioHandler != null ? audioHandler.getAudioInputReadErrors() : 0L;
        long audioTrackUnderrunCount = audioHandler != null ? audioHandler.getAudioTrackUnderrunCount() : 0L;
        long audioTrackWriteErrors = audioHandler != null ? audioHandler.getAudioTrackWriteErrors() : 0L;
        long opusEncodeAvgUs = audioHandler != null ? audioHandler.getOpusEncodeAvgUs() : 0L;
        long opusDecodeAvgUs = audioHandler != null ? audioHandler.getOpusDecodeAvgUs() : 0L;
        long jitterMissingFrames = audioHandler != null ? audioHandler.getJitterMissingFrames() : 0L;
        return new HumlaCoreMetrics(
                m[LinkNative.M_TCP_RTT_US],
                m[LinkNative.M_TCP_RTT_AVG_US],
                m[LinkNative.M_UDP_RTT_US],
                m[LinkNative.M_UDP_RTT_AVG_US],
                m[LinkNative.M_USING_UDP] != 0L,
                m[LinkNative.M_UDP_FALLBACKS],
                m[LinkNative.M_PING_TIMEOUTS],
                m[LinkNative.M_GOOD],
                m[LinkNative.M_LATE],
                m[LinkNative.M_LOST],
                m[LinkNative.M_RESYNC],
                m[LinkNative.M_RX_DECRYPT_ERRORS],
                m[LinkNative.M_REMOTE_GOOD],
                m[LinkNative.M_REMOTE_LATE],
                m[LinkNative.M_REMOTE_LOST],
                audioInputReadErrors,
                audioTrackUnderrunCount,
                audioTrackWriteErrors,
                opusEncodeAvgUs,
                opusDecodeAvgUs,
                jitterMissingFrames);
    }

    public void sendTCPMessage(MessageLite message, HumlaTCPMessageType messageType) {
        long link = mLink;
        if (!mConnected || link == 0L) return;
        byte[] body = message.toByteArray();
        LinkNative.send(link, messageType.wireId(), body, body.length);
    }

    /** One encoded voice packet; Rust sends it over UDP or the TCP tunnel. */
    public void sendVoice(byte[] data, int length) {
        long link = mLink;
        if (!mConnected || link == 0L) return;
        if (length > data.length) {
            throw new IllegalArgumentException("Requested length " + length + " is longer than "
                    + "available data length " + data.length + "!");
        }
        LinkNative.sendVoice(link, data, length);
    }

    /**
     * Sends {@code msg} once over UDP as well, whatever the voice path (the TCP copy still goes
     * through when UDP is blocked).
     *
     * @return false when there is no UDP (TCP only) or no valid crypto yet
     */
    public boolean sendFloorDatagram(Mumble.RustpttFloor msg) {
        long link = mLink;
        if (!mConnected || link == 0L) return false;
        byte[] body = msg.toByteArray();
        return LinkNative.sendFloorDatagram(link, body, body.length);
    }

    public void sendAccessTokens(Collection<String> tokens) {
        if (!mConnected) return;
        Mumble.Authenticate.Builder ab = Mumble.Authenticate.newBuilder();
        ab.addAllTokens(tokens);
        sendTCPMessage(ab.build(), HumlaTCPMessageType.Authenticate);
    }

    /** The native UDP engine handle the TX engine sends on, or 0 when TX voice goes by TCP now. */
    public long getActiveNativeUdpHandle() {
        long link = mLink;
        return link != 0L ? LinkNative.activeUdpHandle(link) : 0L;
    }

    /** Where received voice goes (the native rx mixer), 0 = nowhere. */
    public void setNativeRxMixerHandle(long rxHandle) {
        mRxMixerHandle = rxHandle;
        long link = mLink;
        if (link != 0L) {
            LinkNative.setRxMixer(link, rxHandle);
        }
    }

    public static MessageLite getProtobufMessage(byte[] data, HumlaTCPMessageType messageType)
            throws InvalidProtocolBufferException {
        return TcpMessageTable.parse(data, messageType);
    }

    /** A message from the server, on the main thread: connection bookkeeping, then the handlers. */
    private void onMessageOnMain(HumlaTCPMessageType type, byte[] body) {
        MessageLite message;
        try {
            message = getProtobufMessage(body, type);
        } catch (InvalidProtocolBufferException e) {
            Log.w(TAG, "Failed parsing protobuf TCP message of type " + type, e);
            return;
        }
        boolean synced = false;
        switch (type) {
            case ServerSync: {
                Mumble.ServerSync msg = (Mumble.ServerSync) message;
                mSession = msg.getSession();
                mMaxBandwidth = msg.hasMaxBandwidth() ? msg.getMaxBandwidth() : -1;
                synced = mConnected && !mSynchronized;
                if (synced) {
                    mSynchronized = true;
                }
                break;
            }
            case Version: {
                Mumble.Version msg = (Mumble.Version) message;
                mServerVersion = msg.getVersionV1();
                mServerRelease = msg.getRelease();
                mServerOSName = msg.getOs();
                mServerOSVersion = msg.getOsVersion();
                break;
            }
            case Ping: {
                RustpttPingAttacher attacher = mRustpttAttacher;
                if (attacher != null) {
                    attacher.onPong((Mumble.Ping) message);
                }
                break;
            }
            case Reject:
                mLastReject = (Mumble.Reject) message;
                break;
            case UserRemove:
                mLastUserRemove = (Mumble.UserRemove) message;
                break;
            default:
                break;
        }
        for (HumlaTCPMessageListener handler : mTCPHandlers) {
            TcpMessageTable.dispatch(handler, message, type);
        }
        if (synced) {
            // As before: the handlers (ModelHandler) see ServerSync first, the listener after.
            mMainHandler.post(() -> {
                HumlaConnectionListener listener = mListener;
                if (listener != null && mSynchronized) {
                    listener.onConnectionSynchronized();
                }
            });
        }
    }

    /** The link ended on its own (error, reject, kick, timeout), or is no use. On the main thread. */
    public void onLinkEndedOnMain(HumlaException e) {
        if (!mDisconnectReported.compareAndSet(false, true)) {
            return;
        }
        mError = e;
        Log.w(TAG, "Fatal connection exception (" + e.getReason() + "): " + e.getMessage());
        KeepaliveLog.event("FATAL " + e.getReason() + ": " + e.getMessage());
        freeLink();
        HumlaConnectionListener listener = mListener;
        if (listener != null) {
            listener.onConnectionDisconnected(e);
        }
    }

    private HumlaException toException(String reason, String message) {
        HumlaException.HumlaDisconnectReason r;
        try {
            r = HumlaException.HumlaDisconnectReason.valueOf(reason);
        } catch (IllegalArgumentException | NullPointerException e) {
            r = HumlaException.HumlaDisconnectReason.OTHER_ERROR;
        }
        if (r == HumlaException.HumlaDisconnectReason.REJECT && mLastReject != null) {
            return new HumlaException(mLastReject);
        }
        if (r == HumlaException.HumlaDisconnectReason.USER_REMOVE && mLastUserRemove != null) {
            return new HumlaException(mLastUserRemove);
        }
        return new HumlaException(message != null ? message : r.name(), r);
    }

    /** Native callbacks, on Rust threads. Each checks it still belongs to the current link. */
    private final LinkCallbacks mCallbacks = new LinkCallbacks() {
        @Override
        public void onConnected() {
            mConnected = true;
            mMainHandler.post(() -> {
                HumlaConnectionListener listener = mListener;
                if (listener != null && mConnected) {
                    listener.onConnectionEstablished();
                }
            });
        }

        @Override
        public void onSynchronized(int session, int maxBandwidth) {
            // The ServerSync message itself (onMessage) drives the state, so the handlers and the
            // listener keep their order; this only logs.
            Log.i(TAG, "Synchronized: session " + session);
        }

        @Override
        public void onMessage(int msgType, byte[] body) {
            final HumlaTCPMessageType type = HumlaTCPMessageType.fromWireId(msgType);
            if (type == null || type == HumlaTCPMessageType.UDPTunnel) {
                return;
            }
            mMainHandler.post(() -> onMessageOnMain(type, body));
        }

        @Override
        public void onNextHeartbeat(long delayMs, int intervalS) {
            HeartbeatListener l = mHeartbeatListener;
            if (l != null) {
                l.onNextHeartbeat(SystemClock.elapsedRealtime() + delayMs, intervalS);
            }
        }

        @Override
        public void onWarning(String text) {
            mMainHandler.post(() -> {
                HumlaConnectionListener listener = mListener;
                if (listener != null) {
                    listener.onConnectionWarning(text);
                }
            });
        }

        @Override
        public void onLog(boolean keepalive, String line) {
            if (keepalive) {
                KeepaliveLog.fromLink(line);
            } else {
                Log.i(TAG, line);
            }
        }

        @Override
        public void onDisconnected(String reason, String message) {
            mConnected = false;
            mSynchronized = false;
            mMainHandler.post(() -> onLinkEndedOnMain(toException(reason, message)));
        }

        @Override
        public byte[] pingExtras() {
            RustpttPingAttacher attacher = mRustpttAttacher;
            if (attacher == null) {
                return null;
            }
            Mumble.Ping.Builder b = Mumble.Ping.newBuilder();
            attacher.attach(b);
            Mumble.Ping extras = b.build();
            return extras.getSerializedSize() > 0 ? extras.toByteArray() : null;
        }

        @Override
        public boolean isVoiceActive() {
            VoiceActivityChecker checker = mVoiceActivityChecker;
            return checker != null && checker.isVoiceActive();
        }
    };
}
