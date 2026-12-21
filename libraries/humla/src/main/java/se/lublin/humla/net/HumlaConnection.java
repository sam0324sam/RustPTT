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

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import se.lublin.humla.exception.NotConnectedException;
import se.lublin.humla.exception.NotSynchronizedException;
import se.lublin.humla.model.HumlaCoreMetrics;
import se.lublin.humla.model.Server;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.humla.protocol.HumlaTCPMessageListener;
import se.lublin.humla.protocol.HumlaUDPMessageListener;
import se.lublin.humla.util.HumlaException;

public class HumlaConnection implements HumlaTCP.TCPConnectionListener, HumlaUDP.UDPConnectionListener {
    private static final String TAG = HumlaConnection.class.getName();
    // Paired with RustPTT-Server timeout=900s (stock Murmur at timeout=75s still works for the 45s/25s modes,
    // but cellular TCP standby needs timeout >= 270s):
    // - Wi-Fi (45s): clears Qualcomm's 15s Wi-Fi active-tail timer (~66% radio sleep vs ~4% at 16s)
    // - Cellular (25s): preserves carrier 4G UDP NAT mappings (~30s) while allowing RRC_IDLE sleep
    public static final int PING_INTERVAL_WIFI_SECONDS = 45;
    public static final int PING_INTERVAL_CELLULAR_SECONDS = 25;
    // Cellular TCP standby: UDP is not kept alive, so only the carrier's TCP CGNAT mapping (typically
    // several minutes) has to survive. 120s is the safe starting point (~5x fewer LTE RRC wakeups than 25s,
    // 2 missed pings = 240s < 270s minimum server timeout); KeepaliveTuner then learns a longer interval
    // per carrier, capped at (serverTimeout - 30) / 2 = 435s on RustPTT-Server's default 900s.
    public static final int PING_INTERVAL_CELLULAR_TCP_STANDBY_SECONDS = 120;
    public static final int PING_INTERVAL_SECONDS = PING_INTERVAL_CELLULAR_SECONDS;
    static final int MIN_PING_INTERVAL_SECONDS = 10;
    // Learned cellular standby intervals (KeepaliveLearner) are further capped by the server timeout.
    static final int MAX_PING_INTERVAL_SECONDS = 600;
    private static final int MAX_MISSED_TCP_PINGS = 2;
    /** Return to cellular TCP standby after 10 seconds with no TX/RX voice activity. */
    static final long VOICE_UDP_IDLE_TIMEOUT_SECONDS = 10L;

    public interface VoiceActivityChecker {
        boolean isVoiceActive();
    }
    private static final long NETWORK_PROBE_TIMEOUT_MS = 3_000L;
    private static final HumlaUDPMessageType[] UDP_MESSAGE_TYPES = HumlaUDPMessageType.values();

    private volatile int mPingIntervalSeconds = PING_INTERVAL_CELLULAR_SECONDS;

    /**
     * Message types that aren't shown in logcat.
     * For annoying types like UDPTunnel.
     */
    public static final Set<HumlaTCPMessageType> UNLOGGED_MESSAGES;

    static {
        UNLOGGED_MESSAGES = new HashSet<>();
        UNLOGGED_MESSAGES.add(HumlaTCPMessageType.UDPTunnel);
        UNLOGGED_MESSAGES.add(HumlaTCPMessageType.Ping);
    }

    private volatile HumlaConnectionListener mListener;

    // Tor connection details
    public static final String TOR_HOST = "localhost";
    public static final int TOR_PORT = 9050;

    // Authentication
    private byte[] mCertificate;
    private String mCertificatePassword;
    private String mTrustStorePath;
    private String mTrustStorePassword;
    private String mTrustStoreFormat;

    // Threading
    private ScheduledExecutorService mPingExecutorService;
    private final Handler mMainHandler;

    // Networking and protocols
    private volatile HumlaTCP mTCP;
    private volatile HumlaUDP mUDP;
    private final UdpStartGuard mUdpStartGuard = new UdpStartGuard();
    private volatile long mPendingRxMixerHandle = 0L;
    private ScheduledFuture<?> mPingTask;

    /** Told when the next TCP heartbeat is expected, so location fixes can be timed to ride it. */
    public interface HeartbeatListener {
        /** @param elapsedRealtimeMs {@link SystemClock#elapsedRealtime()} of the expected next heartbeat */
        void onNextHeartbeat(long elapsedRealtimeMs, int intervalS);
    }

    private volatile HeartbeatListener mHeartbeatListener;

    /** Result of {@link #probeLiveness(long, LivenessCallback)}; may be called on any thread. */
    public interface LivenessCallback {
        /**
         * @param alive     true if the server sent anything after the probe started
         * @param elapsedMs time from the probe start to the result
         */
        void onLivenessResult(boolean alive, long elapsedMs);
    }

    private static final class LivenessProbe {
        final LivenessCallback callback;
        final long startMs;
        volatile ScheduledFuture<?> timeout;

        LivenessProbe(LivenessCallback callback, long startMs) {
            this.callback = callback;
            this.startMs = startMs;
        }

        void finish(boolean alive) {
            ScheduledFuture<?> t = timeout;
            if (t != null) {
                t.cancel(false);
            }
            callback.onLivenessResult(alive, SystemClock.elapsedRealtime() - startMs);
        }
    }

    /** elapsedRealtime of the last data of any kind from the server, or 0 before any. */
    private volatile long mLastServerRxMs = 0L;
    private final AtomicReference<LivenessProbe> mLivenessProbe = new AtomicReference<>();
    private volatile RustpttPingAttacher mRustpttAttacher;
    private ScheduledFuture<?> mProbeTask;
    private ScheduledFuture<?> mVoiceUdpIdleTask;
    private final TransportController mTransport = new TransportController();
    private volatile VoiceActivityChecker mVoiceActivityChecker;
    private volatile boolean mConnected;
    private volatile boolean mSynchronized;
    private volatile HumlaException mError;
    private final AtomicBoolean mExceptionHandled = new AtomicBoolean(false);
    private volatile long mStartTimestamp; // Time that the connection was initiated in nanoseconds
    private final CryptState mCryptState = new CryptState();

    // Ping watchdog
    private volatile boolean mAwaitingTcpPong = false;
    private final AtomicInteger mConsecutiveMissedTcpPings = new AtomicInteger(0);
    private final AtomicLong mLastPongToken = new AtomicLong(0);
    /** Notified on every TCP pong; see {@link #pingMainAndAwaitPong(long)}. */
    private final Object mPongMonitor = new Object();
    /** elapsedRealtime of the last scheduled keepalive tick, or 0 before the first. */
    private volatile long mLastPingTickMs = 0L;

    // Core metrics (hot-path lock-free counters / EMA)
    private volatile long mLastUDPPing;
    private volatile long mLastTCPPing;
    private final AtomicLong mTcpRttAvgUs = new AtomicLong(0);
    private final AtomicLong mTcpRttVarUs = new AtomicLong(0);
    private final AtomicLong mUdpRttAvgUs = new AtomicLong(0);
    private final AtomicLong mUdpRttVarUs = new AtomicLong(0);
    private final AtomicInteger mTcpPingCount = new AtomicInteger(0);
    private final AtomicInteger mUdpPingCount = new AtomicInteger(0);
    private final AtomicLong mPingTimeoutCount = new AtomicLong(0);

    // Server
    private volatile String mHost;
    private volatile int mPort;
    private volatile int mServerVersion;
    private volatile String mServerRelease;
    private volatile String mServerOSName;
    private volatile String mServerOSVersion;
    private volatile int mMaxBandwidth;
    private volatile HumlaUDPMessageType mCodec;

    // Session
    private volatile int mSession;

    // Message handlers
    private final ConcurrentLinkedQueue<HumlaTCPMessageListener> mTCPHandlers = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<HumlaUDPMessageListener> mUDPHandlers = new ConcurrentLinkedQueue<>();

    /**
     * Handles packets received that are critical to the connection state.
     */
    private final HumlaTCPMessageListener mConnectionMessageHandler = new HumlaTCPMessageListener.Stub() {

        @Override
        public void messageServerSync(Mumble.ServerSync msg) {
            // Protocol says we're supposed to send a dummy UDPTunnel packet here to let the server know we don't like UDP.
            if (shouldForceTCP()) {
                enableForceTCP();
            }

            // Start TCP/UDP ping thread using current transport-aware interval (Wi-Fi 45s / Cellular 25s or 120s TCP standby)
            synchronized (HumlaConnection.this) {
                try {
                    int interval = mPingIntervalSeconds;
                    KeepaliveLog.onSessionStart("synced interval=" + interval + "s standby=" + mTransport.isTcpStandby());
                    if (mPingExecutorService != null && !mPingExecutorService.isShutdown()) {
                        mPingTask = mPingExecutorService.scheduleWithFixedDelay(mPingRunnable, 0, interval, TimeUnit.SECONDS);
                        notifyNextHeartbeat(interval * 1000L, interval);
                        Log.i(TAG, "Started keepalive ping scheduler (interval=" + interval + "s)");
                    }
                } catch (RejectedExecutionException e) {
                    Log.w(TAG, "failed to start ping thread, in \"shutdown\"? ", e);
                }
            }

            mSession = msg.getSession();
            mMaxBandwidth = msg.hasMaxBandwidth() ? msg.getMaxBandwidth() : -1;
            mSynchronized = true;

            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    HumlaConnectionListener listener = mListener;
                    if (listener != null) {
                        listener.onConnectionSynchronized();
                    }
                }
            });
        }

        @Override
        public void messageCodecVersion(Mumble.CodecVersion msg) {
            if (msg.hasOpus() && msg.getOpus()) {
                mCodec = HumlaUDPMessageType.UDPVoiceOpus;
            } else if (msg.hasBeta() && !msg.getPreferAlpha()) {
                mCodec = HumlaUDPMessageType.UDPVoiceCELTBeta;
            } else {
                mCodec = HumlaUDPMessageType.UDPVoiceCELTAlpha;
            }
        }

        @Override
        public void messageReject(final Mumble.Reject msg) {
            mConnected = false;
            handleFatalException(new HumlaException(msg));
        }

        @Override
        public void messageUserRemove(final Mumble.UserRemove msg) {
            if (msg.getSession() == mSession) {
                mConnected = false;
                handleFatalException(new HumlaException(msg));
            }
        }

        @Override
        public void messageCryptSetup(Mumble.CryptSetup msg) {
            try {
                byte[] reply = CryptSetupHandler.apply(mCryptState, mUDP,
                        msg.hasKey() ? msg.getKey().toByteArray() : null,
                        msg.hasClientNonce() ? msg.getClientNonce().toByteArray() : null,
                        msg.hasServerNonce() ? msg.getServerNonce().toByteArray() : null);
                if (reply != null) {
                    Mumble.CryptSetup.Builder csb = Mumble.CryptSetup.newBuilder();
                    csb.setClientNonce(ByteString.copyFrom(reply));
                    sendTCPMessage(csb.build(), HumlaTCPMessageType.CryptSetup);
                }
            } catch (InvalidKeyException e) {
                handleFatalException(new HumlaException("Received invalid cryptographic nonce from server", e,
                        HumlaException.HumlaDisconnectReason.CONNECTION_ERROR));
            }
        }

        @Override
        public void messageVersion(Mumble.Version msg) {
            mServerVersion = msg.getVersion();
            mServerRelease = msg.getRelease();
            mServerOSName = msg.getOs();
            mServerOSVersion = msg.getOsVersion();
        }

        @Override
        public void messagePing(Mumble.Ping msg) {
            RustpttPingAttacher attacher = mRustpttAttacher;
            if (attacher != null) {
                attacher.onPong(msg);
            }
            mAwaitingTcpPong = false;
            mConsecutiveMissedTcpPings.set(0);
            mLastPongToken.incrementAndGet();
            synchronized (mPongMonitor) {
                mPongMonitor.notifyAll();
            }

            mCryptState.setRemoteStats(msg.getGood(), msg.getLate(), msg.getLost(), msg.getResync());
            syncNativeUdpStats();

            // In microseconds
            long elapsed = getElapsed();
            long rttUs = Math.max(0L, elapsed - msg.getTimestamp());
            mLastTCPPing = rttUs;
            KeepaliveLog.onPong(rttUs);
            mTcpPingCount.incrementAndGet();
            updateRttEma(mTcpRttAvgUs, mTcpRttVarUs, rttUs);

            // Initial uplink/downlink UDP connectivity check (skip while in cellular TCP standby)
            String udpWarn = mTransport.evaluateInitialUdpCheck(
                    elapsed, mCryptState.getRemoteGood(), mCryptState.getGood());
            if (udpWarn != null) {
                enableForceTCP();
                HumlaConnectionListener listener = mListener;
                if (listener != null) {
                    listener.onConnectionWarning(udpWarn);
                }
            }
        }
    };

    private final HumlaUDPMessageListener mUDPPingListener = new HumlaUDPMessageListener.Stub() {

        @Override
        public void messageUDPPing(byte[] data) {
            long timestamp = decodeUdpPingTimestamp(data);
            if (timestamp < 0L) return;
            syncNativeUdpStats();

            long now = getElapsed();
            long rttUs = Math.max(0L, now - timestamp);
            mLastUDPPing = rttUs;
            mUdpPingCount.incrementAndGet();
            updateRttEma(mUdpRttAvgUs, mUdpRttVarUs, rttUs);

            // Recover back to UDP once we observe consecutive healthy UDP ping round-trips
            HumlaUDP udp = mUDP;
            if (mTransport.onUdpPongReceived(udp != null && udp.isRunning(), mCryptState.getRemoteGood())) {
                notifyWarningOnMain("UDP packets can be sent to and received from the server. Switching back to UDP mode.");
            }
        }
    };

    private final Runnable mPingRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mConnected || !mSynchronized) {
                return;
            }

            mLastPingTickMs = SystemClock.elapsedRealtime();
            notifyNextHeartbeat(mPingIntervalSeconds * 1000L, mPingIntervalSeconds);
            KeepaliveLog.onPingTick(mPingIntervalSeconds, mTransport.isTcpStandby(), shouldForceTCP(),
                    mAwaitingTcpPong ? mConsecutiveMissedTcpPings.get() + 1 : mConsecutiveMissedTcpPings.get());

            // TCP Ping Watchdog: detect half-open/zombie TCP sockets across Wi-Fi/4G handoffs
            if (mAwaitingTcpPong) {
                int missed = mConsecutiveMissedTcpPings.incrementAndGet();
                Log.w(TAG, "TCP ping watchdog: missed pong count=" + missed);
                if (missed >= MAX_MISSED_TCP_PINGS) {
                    mPingTimeoutCount.incrementAndGet();
                    handleFatalException(new HumlaException(
                            "Server ping timeout (" + missed + " missed pings)",
                            HumlaException.HumlaDisconnectReason.PING_TIMEOUT));
                    return;
                }
            }

            // In microseconds
            long t = getElapsed();

            // Sliding-window UDP liveness check: fallback to TCP if mid-session UDP becomes unreachable
            if (!shouldForceTCP()) {
                if (mTransport.onUdpPingTickCheckFallback()) {
                    enableForceTCP();
                    Log.w(TAG, "UDP ping timeout; falling back to TCP tunnel");
                    notifyWarningOnMain("UDP link lost. Switching to TCP mode.");
                }
                HumlaUDP udp = mUDP;
                if (udp != null && udp.isRunning()) {
                    mTransport.markUdpPingSent();
                    sendUdpPingPacket(t);
                }
            }

            mAwaitingTcpPong = true;
            sendTcpPingPacket(t);
        }
    };

    private static void updateRttEma(AtomicLong avgUs, AtomicLong varUs, long sampleUs) {
        long prevAvg = avgUs.get();
        if (prevAvg == 0L) {
            avgUs.lazySet(sampleUs);
            varUs.lazySet(0L);
            return;
        }
        long nextAvg = (prevAvg * 7L + sampleUs) / 8L;
        long diff = Math.abs(sampleUs - prevAvg);
        long prevVar = varUs.get();
        long nextVar = (prevVar * 7L + diff) / 8L;
        avgUs.lazySet(nextAvg);
        varUs.lazySet(nextVar);
    }

    static byte[] encodeUdpPingPacket(long timestampUs) {
        byte[] buf = new byte[10]; // 1-byte header + up to 9-byte Mumble varint (Mumble 1.5/1.7 requires payload <= 9 bytes)
        PacketBuffer pb = new PacketBuffer(buf, buf.length);
        pb.append((HumlaUDPMessageType.UDPPing.ordinal() << 5) & 0xFF);
        pb.writeLong(Math.max(0L, timestampUs));
        return java.util.Arrays.copyOf(buf, pb.size());
    }

    static long decodeUdpPingTimestamp(byte[] data) {
        if (data == null || data.length < 2) {
            return -1L;
        }
        try {
            PacketBuffer pb = new PacketBuffer(data, 1, data.length - 1);
            return pb.readLong();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    private void syncNativeUdpStats() {
        HumlaUDP udp = mUDP;
        if (udp != null) {
            udp.syncNativeCryptStats();
        }
    }

    private void sendUdpPingPacket(long timestampUs) {
        byte[] packet = encodeUdpPingPacket(timestampUs);
        sendUDPMessage(packet, packet.length, true);
    }

    private void sendTcpPingPacket(long timestampUs) {
        syncNativeUdpStats();
        Mumble.Ping.Builder pb = Mumble.Ping.newBuilder();
        pb.setTimestamp(timestampUs);
        pb.setGood((int) mCryptState.getGood());
        pb.setLate((int) mCryptState.getLate());
        pb.setLost((int) mCryptState.getLost());
        pb.setResync((int) mCryptState.getResync());
        pb.setUdpPackets(mUdpPingCount.get());
        pb.setTcpPackets(mTcpPingCount.get());
        pb.setUdpPingAvg(mUdpRttAvgUs.get() / 1000.0f);
        pb.setUdpPingVar(mUdpRttVarUs.get() / 1000.0f);
        pb.setTcpPingAvg(mTcpRttAvgUs.get() / 1000.0f);
        pb.setTcpPingVar(mTcpRttVarUs.get() / 1000.0f);
        RustpttPingAttacher attacher = mRustpttAttacher;
        if (attacher != null) {
            attacher.attach(pb);
        }
        sendTCPMessage(pb.build(), HumlaTCPMessageType.Ping);
    }

    /** Best effort: the next heartbeat is expected delayMs from now. */
    private void notifyNextHeartbeat(long delayMs, int intervalS) {
        HeartbeatListener l = mHeartbeatListener;
        if (l != null) {
            l.onNextHeartbeat(SystemClock.elapsedRealtime() + delayMs, intervalS);
        }
    }

    public void setRustpttPayloadProvider(RustpttPingPayloadProvider provider) {
        mRustpttAttacher = provider != null ? new RustpttPingAttacher(provider) : null;
    }

    public void setHeartbeatListener(HeartbeatListener listener) {
        mHeartbeatListener = listener;
    }

    /** Sends a TCP Ping (with any queued RustPTT payload) right now, on the ping thread. */
    public void sendTcpPingNow() {
        ScheduledExecutorService executor = mPingExecutorService;
        if (executor == null || executor.isShutdown()) {
            return;
        }
        try {
            executor.execute(() -> {
                if (mConnected && mSynchronized) {
                    sendTcpPingPacket(getElapsed());
                }
            });
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "sendTcpPingNow rejected, in \"shutdown\"? ", e);
        }
    }

    private void notifyWarningOnMain(final String warning) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                HumlaConnectionListener listener = mListener;
                if (listener != null) {
                    listener.onConnectionWarning(warning);
                }
            }
        });
    }

    /**
     * Triggers an immediate TCP/UDP ping probe (e.g. when the OS switches active networks).
     * If no TCP pong arrives within 3 seconds, tears down the connection with NETWORK_LOST
     * so HumlaService can immediately reconnect instead of stalling on a half-open socket.
     */
    public synchronized void triggerNetworkProbe() {
        if (!mConnected || !mSynchronized || mPingExecutorService == null || mPingExecutorService.isShutdown()) {
            return;
        }
        final long baselineToken = mLastPongToken.get();
        final long nowUs = getElapsed();
        Log.i(TAG, "Triggering rapid network switch ping probe (timeout=" + NETWORK_PROBE_TIMEOUT_MS + "ms)");

        if (mProbeTask != null) {
            mProbeTask.cancel(false);
        }

        try {
            mPingExecutorService.execute(new Runnable() {
                @Override
                public void run() {
                    if (!mConnected || !mSynchronized) {
                        return;
                    }
                    if (!shouldForceTCP()) {
                        HumlaUDP udp = mUDP;
                        if (udp != null && udp.isRunning()) {
                            sendUdpPingPacket(nowUs);
                        }
                    }
                    sendTcpPingPacket(nowUs);
                }
            });
            mProbeTask = mPingExecutorService.schedule(new Runnable() {
                @Override
                public void run() {
                    if (mConnected && mSynchronized && mLastPongToken.get() == baselineToken) {
                        Log.w(TAG, "Rapid network switch ping probe timed out; forcing reconnect.");
                        mPingTimeoutCount.incrementAndGet();
                        handleFatalException(new HumlaException(
                                "Network switch ping probe timed out",
                                HumlaException.HumlaDisconnectReason.NETWORK_LOST));
                    }
                }
            }, NETWORK_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "Failed scheduling network probe", e);
        }
    }

    /**
     * Records that the server sent something (TCP message, UDP packet, or voice the native
     * engine decoded) and answers a pending liveness probe.
     */
    public void noteServerDataReceived() {
        mLastServerRxMs = SystemClock.elapsedRealtime();
        LivenessProbe probe = mLivenessProbe.get();
        if (probe != null && mLivenessProbe.compareAndSet(probe, null)) {
            probe.finish(true);
        }
    }

    /** Milliseconds since the server last sent anything, or {@link Long#MAX_VALUE} if never. */
    public long getMsSinceServerData() {
        long last = mLastServerRxMs;
        return last == 0L ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - last;
    }

    /**
     * Asks the server for a sign of life right now: a TCP ping, plus a UDP ping when voice uses
     * UDP. The first data back from the server answers alive. If nothing arrives within
     * timeoutMs, answers dead and tears the connection down (NETWORK_LOST) so it reconnects;
     * a disconnect while waiting also answers dead. A newer probe replaces an older one.
     *
     * @return false if not connected, in which case the callback is never called.
     */
    public boolean probeLiveness(long timeoutMs, LivenessCallback callback) {
        ScheduledExecutorService executor = mPingExecutorService;
        if (!mConnected || !mSynchronized || executor == null || executor.isShutdown()) {
            return false;
        }
        final LivenessProbe probe = new LivenessProbe(callback, SystemClock.elapsedRealtime());
        LivenessProbe previous = mLivenessProbe.getAndSet(probe);
        if (previous != null) {
            ScheduledFuture<?> t = previous.timeout;
            if (t != null) {
                t.cancel(false);
            }
        }
        try {
            executor.execute(() -> {
                if (!mConnected || !mSynchronized) {
                    return;
                }
                long nowUs = getElapsed();
                if (!shouldForceTCP()) {
                    HumlaUDP udp = mUDP;
                    if (udp != null && udp.isRunning()) {
                        sendUdpPingPacket(nowUs);
                    }
                }
                sendTcpPingPacket(nowUs);
            });
            probe.timeout = executor.schedule(() -> {
                if (!mLivenessProbe.compareAndSet(probe, null)) {
                    return;
                }
                Log.w(TAG, "Liveness probe: no answer in " + timeoutMs + " ms; forcing reconnect");
                probe.callback.onLivenessResult(false, SystemClock.elapsedRealtime() - probe.startMs);
                if (mConnected) {
                    mPingTimeoutCount.incrementAndGet();
                    handleFatalException(new HumlaException(
                            "Liveness probe timed out",
                            HumlaException.HumlaDisconnectReason.NETWORK_LOST));
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            mLivenessProbe.compareAndSet(probe, null);
            Log.w(TAG, "Liveness probe rejected", e);
            return false;
        }
        return true;
    }

    /**
     * Sends an extra TCP ping on the main connection and waits for the next pong. This is the
     * control sample for a keepalive probe check: if the main connection answers but the probe
     * does not, the probe's NAT entry expired; if neither answers, the network itself is bad.
     * Blocking; call only from a background thread (never the ping executor or main thread).
     *
     * @return round-trip time in milliseconds, or -1 if no pong arrived within the timeout.
     */
    public long pingMainAndAwaitPong(long timeoutMs) throws InterruptedException {
        ScheduledExecutorService executor = mPingExecutorService;
        if (!mConnected || !mSynchronized || executor == null || executor.isShutdown()) {
            return -1L;
        }
        final long baselineToken = mLastPongToken.get();
        final long start = SystemClock.elapsedRealtime();
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    if (mConnected && mSynchronized) {
                        sendTcpPingPacket(getElapsed());
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            return -1L;
        }
        synchronized (mPongMonitor) {
            while (mLastPongToken.get() == baselineToken) {
                long left = start + timeoutMs - SystemClock.elapsedRealtime();
                if (left <= 0) {
                    return -1L;
                }
                mPongMonitor.wait(left);
            }
        }
        return SystemClock.elapsedRealtime() - start;
    }

    /**
     * Opens a keepalive probe connection to the current server.
     *
     * @return the probe, or null if not connected, connected over Tor, or the server does not
     *         support probing (stock Mumble).
     * @throws IOException if the server could not be reached.
     */
    KeepaliveProbe openKeepaliveProbe(int timeoutMs) throws IOException {
        String host = mHost;
        int port = mPort;
        if (!mConnected || !mSynchronized || host == null || port <= 0 || mTransport.isUseTor()) {
            return null;
        }
        HumlaSSLSocketFactory factory;
        try {
            factory = createSocketFactory();
        } catch (HumlaException e) {
            throw new IOException("probe socket factory: " + e.getMessage(), e);
        }
        return KeepaliveProbe.open(factory, host, port, timeoutMs);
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

    /**
     * Creates a new HumlaConnection object to facilitate server connections.
     */
    public HumlaConnection(HumlaConnectionListener listener) {
        mListener = listener;
        mMainHandler = new Handler(Looper.getMainLooper());
        mTCPHandlers.add(mConnectionMessageHandler);
        mUDPHandlers.add(mUDPPingListener);
    }

    public void connect(String host, int port) throws HumlaException {
        prepareConnect(host, port);
        HumlaSSLSocketFactory socketFactory = createSocketFactory();

        try {
            HumlaTCP tcp = new HumlaTCP(socketFactory);
            tcp.setSoTimeoutMs(computeTcpSoTimeoutMs(mPingIntervalSeconds));
            tcp.setTCPConnectionListener(this);
            mTCP = tcp;
            tcp.connect(host, port, mTransport.isUseTor());
        } catch (ConnectException e) {
            throw new HumlaException(e, HumlaException.HumlaDisconnectReason.CONNECTION_ERROR);
        }
    }

    /**
     * Connects to the provided {@link Server}, resolving any DNS SRV record on the background TCP thread.
     */
    public void connect(Server server) throws HumlaException {
        prepareConnect(server.getHost(), server.getPort());
        HumlaSSLSocketFactory socketFactory = createSocketFactory();

        try {
            HumlaTCP tcp = new HumlaTCP(socketFactory);
            tcp.setSoTimeoutMs(computeTcpSoTimeoutMs(mPingIntervalSeconds));
            tcp.setTCPConnectionListener(this);
            mTCP = tcp;
            tcp.connect(server, mTransport.isUseTor());
        } catch (ConnectException e) {
            throw new HumlaException(e, HumlaException.HumlaDisconnectReason.CONNECTION_ERROR);
        }
    }

    private void prepareConnect(String host, int port) {
        mUdpStartGuard.reset();
        mHost = host;
        mPort = port;
        mConnected = false;
        mSynchronized = false;
        mError = null;
        mExceptionHandled.set(false);
        mTransport.resetForNewConnection();
        mAwaitingTcpPong = false;
        mConsecutiveMissedTcpPings.set(0);
        RustpttPingAttacher attacher = mRustpttAttacher;
        if (attacher != null) {
            attacher.reset();
        }
        mStartTimestamp = System.nanoTime();
        mPingExecutorService = Executors.newSingleThreadScheduledExecutor();
    }

    private static int computeTcpSoTimeoutMs(int pingIntervalSeconds) {
        return pingIntervalSeconds * 2 * 1000 + 10_000;
    }

    public boolean isConnected() {
        return mConnected;
    }

    public boolean isSynchronized() {
        return mSynchronized;
    }

    public boolean isUsingUDP() {
        return mTransport.isUsingUdp() && !mTransport.shouldForceTcp();
    }

    public long getElapsed() {
        return (System.nanoTime() - mStartTimestamp) / 1000L;
    }

    public void addTCPMessageHandlers(HumlaTCPMessageListener... handlers) {
        Collections.addAll(mTCPHandlers, handlers);
    }

    public void removeTCPMessageHandler(HumlaTCPMessageListener handler) {
        mTCPHandlers.remove(handler);
    }

    public void addUDPMessageHandlers(HumlaUDPMessageListener... handlers) {
        Collections.addAll(mUDPHandlers, handlers);
    }

    public void removeUDPMessageHandler(HumlaUDPMessageListener handler) {
        mUDPHandlers.remove(handler);
    }

    public void setUseTor(boolean useTor) {
        mTransport.setUseTor(useTor);
    }

    public void setForceTCP(boolean forceTcp) {
        mTransport.setForceTcp(forceTcp);
    }

    public void setVoiceActivityChecker(VoiceActivityChecker checker) {
        mVoiceActivityChecker = checker;
    }

    /**
     * Enables/disables cellular TCP standby (Plan A hybrid transport):
     * - Idle standby: stays on TCP (120s keepalive, zero UDP pings) for battery savings.
     * - Active voice (TX or RX): {@link #onVoiceActivity(boolean)} promotes immediately to UDP
     *   with a single authenticated UDP ping, then returns to TCP standby 10s after voice ends.
     */
    public void setTcpStandby(boolean tcpStandby) {
        if (mTransport.isTcpStandby() == tcpStandby) {
            return;
        }
        Log.i(TAG, "Cellular TCP standby " + (tcpStandby ? "enabled" : "disabled"));
        KeepaliveLog.event("STANDBY " + tcpStandby);
        HumlaUDP udp = mUDP;
        boolean udpRunning = udp != null && udp.isRunning();
        TransportController.StandbyTransition action =
                mTransport.setTcpStandby(tcpStandby, mConnected && mSynchronized, udpRunning);
        if (action == TransportController.StandbyTransition.SWITCH_TO_TCP) {
            synchronized (this) {
                cancelVoiceUdpIdleTaskLocked();
            }
            enableForceTCP();
        } else if (action == TransportController.StandbyTransition.PROMOTE_TO_UDP) {
            synchronized (this) {
                cancelVoiceUdpIdleTaskLocked();
            }
            sendUdpPingPacket(getElapsed());
        }
    }

    /**
     * Called when TX or RX voice becomes active. In cellular TCP standby mode, immediately
     * promotes voice transport to UDP (eliminating 4G TCP head-of-line blocking) and schedules
     * automatic demotion back to TCP standby after {@link #VOICE_UDP_IDLE_TIMEOUT_SECONDS}s idle.
     */
    public void onVoiceActivity(boolean localTx) {
        HumlaUDP udp = mUDP;
        boolean udpRunning = udp != null && udp.isRunning();
        boolean promoted = mTransport.onVoiceActivity(mConnected && mSynchronized, udpRunning);
        if (mTransport.isTcpStandby() && mTransport.isUsingUdp() && mConnected && mSynchronized && udpRunning) {
            synchronized (this) {
                rescheduleVoiceUdpIdleTaskLocked();
            }
        }
        if (promoted) {
            Log.i(TAG, "Voice active (" + (localTx ? "TX" : "RX") + "): promoting cellular transport to UDP");
            sendUdpPingPacket(getElapsed());
        }
    }

    private void rescheduleVoiceUdpIdleTaskLocked() {
        cancelVoiceUdpIdleTaskLocked();
        if (mPingExecutorService != null && !mPingExecutorService.isShutdown()) {
            try {
                mVoiceUdpIdleTask = mPingExecutorService.schedule(
                        this::checkVoiceUdpIdle, VOICE_UDP_IDLE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (RejectedExecutionException e) {
                Log.w(TAG, "Failed to schedule voice UDP idle return", e);
            }
        }
    }

    private void cancelVoiceUdpIdleTaskLocked() {
        if (mVoiceUdpIdleTask != null) {
            mVoiceUdpIdleTask.cancel(false);
            mVoiceUdpIdleTask = null;
        }
    }

    private void checkVoiceUdpIdle() {
        VoiceActivityChecker checker = mVoiceActivityChecker;
        boolean voiceStillActive = checker != null && checker.isVoiceActive();
        TransportController.IdleTimeoutAction action =
                mTransport.onVoiceUdpIdleTimeout(mConnected && mSynchronized, voiceStillActive);
        if (action == TransportController.IdleTimeoutAction.RESCHEDULE) {
            synchronized (this) {
                rescheduleVoiceUdpIdleTaskLocked();
            }
        } else if (action == TransportController.IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY) {
            synchronized (this) {
                mVoiceUdpIdleTask = null;
            }
            enableForceTCP();
            Log.i(TAG, "Voice idle " + VOICE_UDP_IDLE_TIMEOUT_SECONDS + "s: returning to cellular TCP standby");
        }
    }

    public boolean isTcpStandby() {
        return mTransport.isTcpStandby();
    }

    public int getPingIntervalSeconds() {
        return mPingIntervalSeconds;
    }

    static int clampPingIntervalSeconds(int seconds) {
        return Math.max(MIN_PING_INTERVAL_SECONDS, Math.min(MAX_PING_INTERVAL_SECONDS, seconds));
    }

    /**
     * Dynamically updates the keepalive ping interval (45s Wi-Fi, 25s cellular UDP, 120s cellular TCP standby).
     * Safely reschedules the active ping timer and updates TCP SO_TIMEOUT if already connected.
     */
    public synchronized void setPingIntervalSeconds(int seconds) {
        int clamped = clampPingIntervalSeconds(seconds);
        if (mPingIntervalSeconds == clamped) {
            return;
        }
        mPingIntervalSeconds = clamped;
        HumlaTCP tcp = mTCP;
        if (tcp != null) {
            tcp.setSoTimeoutMs(computeTcpSoTimeoutMs(clamped));
        }
        Log.i(TAG, "Updated keepalive ping interval to " + clamped + "s");
        KeepaliveLog.event("INTERVAL " + clamped + "s");
        if (mSynchronized && mPingExecutorService != null && !mPingExecutorService.isShutdown()) {
            if (mPingTask != null) {
                mPingTask.cancel(false);
            }
            try {
                // Count the time already idle since the last ping, so switching intervals never leaves
                // a gap longer than the new interval (which could outlive the carrier NAT entry).
                long sinceLastMs = mLastPingTickMs > 0 ? SystemClock.elapsedRealtime() - mLastPingTickMs : 0L;
                long initialDelayMs = Math.max(0L, Math.min(clamped * 1000L, clamped * 1000L - sinceLastMs));
                mPingTask = mPingExecutorService.scheduleWithFixedDelay(
                        mPingRunnable, initialDelayMs, clamped * 1000L, TimeUnit.MILLISECONDS);
                notifyNextHeartbeat(initialDelayMs, clamped);
            } catch (RejectedExecutionException e) {
                Log.w(TAG, "Failed to reschedule ping task", e);
            }
        }
    }

    public void setKeys(byte[] certificate, String password) {
        mCertificate = certificate;
        mCertificatePassword = password;
    }

    public void setTrustStore(String path, String password, String format) {
        mTrustStorePath = path;
        mTrustStorePassword = password;
        mTrustStoreFormat = format;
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
        return mLastTCPPing;
    }

    public long getUDPLatency() throws NotConnectedException {
        if (!isConnected()) throw new NotConnectedException();
        return mLastUDPPing;
    }

    public int getSession() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException("Session is set during synchronization");
        return mSession;
    }

    public int getMaxBandwidth() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mMaxBandwidth;
    }

    public HumlaUDPMessageType getCodec() throws NotSynchronizedException {
        if (!isSynchronized()) throw new NotSynchronizedException();
        return mCodec;
    }

    /**
     * Constructs an immutable snapshot of core network, cryptographic, and audio metrics.
     */
    public HumlaCoreMetrics getCoreMetricsSnapshot(AudioHandler audioHandler) {
        syncNativeUdpStats();
        long audioInputReadErrors = audioHandler != null ? audioHandler.getAudioInputReadErrors() : 0L;
        long audioTrackUnderrunCount = audioHandler != null ? audioHandler.getAudioTrackUnderrunCount() : 0L;
        long audioTrackWriteErrors = audioHandler != null ? audioHandler.getAudioTrackWriteErrors() : 0L;
        long opusEncodeAvgUs = audioHandler != null ? audioHandler.getOpusEncodeAvgUs() : 0L;
        long opusDecodeAvgUs = audioHandler != null ? audioHandler.getOpusDecodeAvgUs() : 0L;
        long jitterMissingFrames = audioHandler != null ? audioHandler.getJitterMissingFrames() : 0L;

        return new HumlaCoreMetrics(
                mLastTCPPing,
                mTcpRttAvgUs.get(),
                mLastUDPPing,
                mUdpRttAvgUs.get(),
                isUsingUDP(),
                mTransport.getUdpFallbackCount(),
                mPingTimeoutCount.get(),
                mCryptState.getGood(),
                mCryptState.getLate(),
                mCryptState.getLost(),
                mCryptState.getResync(),
                mCryptState.getRxDecryptErrors(),
                mCryptState.getRemoteGood(),
                mCryptState.getRemoteLate(),
                mCryptState.getRemoteLost(),
                audioInputReadErrors,
                audioTrackUnderrunCount,
                audioTrackWriteErrors,
                opusEncodeAvgUs,
                opusDecodeAvgUs,
                jitterMissingFrames
        );
    }

    public boolean shouldForceTCP() {
        return mTransport.shouldForceTcp();
    }

    public void detachListener() {
        mListener = null;
    }

    /**
     * Gracefully shuts down all networking.
     */
    public synchronized void disconnect() {
        mConnected = false;
        mSynchronized = false;
        mHost = null;
        mPort = 0;

        if (mProbeTask != null) {
            mProbeTask.cancel(true);
            mProbeTask = null;
        }
        LivenessProbe liveness = mLivenessProbe.getAndSet(null);
        if (liveness != null) {
            liveness.finish(false);
        }
        if (mPingTask != null) {
            mPingTask.cancel(true);
            mPingTask = null;
        }
        cancelVoiceUdpIdleTaskLocked();
        mTransport.resetForDisconnect();
        HumlaTCP tcp = mTCP;
        mTCP = null;
        if (tcp != null) {
            tcp.disconnect();
        }
        HumlaUDP udp = mUDP;
        mUDP = null;
        if (udp != null) {
            udp.disconnect();
        }
        if (mPingExecutorService != null) {
            mPingExecutorService.shutdownNow();
            mPingExecutorService = null;
        }
        mCryptState.close();
    }

    /**
     * Handles an exception that causes termination of the connection.
     * Safe to invoke from any thread (e.g. ping watchdog, TCP thread, or main thread).
     */
    private void handleFatalException(final HumlaException e) {
        if (!mExceptionHandled.compareAndSet(false, true)) {
            return;
        }
        mError = e;
        Log.w(TAG, "Fatal connection exception (" + e.getReason() + "): " + e.getMessage(), e);
        KeepaliveLog.event("FATAL " + e.getReason() + ": " + e.getMessage());

        disconnect();

        final HumlaConnectionListener listener = mListener;
        if (listener != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onConnectionDisconnected(e);
            } else {
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onConnectionDisconnected(e);
                    }
                });
            }
        }
    }

    private HumlaSSLSocketFactory createSocketFactory() throws HumlaException {
        try {
            if (mCertificate != null) {
                Pkcs12CertStore.DecodedIdentity identity =
                        Pkcs12CertStore.decode(mCertificate, mCertificatePassword);
                return new HumlaSSLSocketFactory(identity.privateKey, identity.certificateChain,
                        mTrustStorePath, mTrustStorePassword, mTrustStoreFormat);
            }

            return new HumlaSSLSocketFactory((PrivateKey) null, (X509Certificate[]) null,
                    mTrustStorePath, mTrustStorePassword, mTrustStoreFormat);
        } catch (KeyManagementException | KeyStoreException e) {
            throw new HumlaException("Could not initialize TLS context", e,
                    HumlaException.HumlaDisconnectReason.OTHER_ERROR);
        } catch (IOException e) {
            throw new HumlaException("Could not read certificate file", e,
                    HumlaException.HumlaDisconnectReason.OTHER_ERROR);
        } catch (CertificateException e) {
            throw new HumlaException("Could not read certificate", e,
                    HumlaException.HumlaDisconnectReason.OTHER_ERROR);
        } catch (NoSuchAlgorithmException | NoSuchProviderException e) {
            throw new RuntimeException("SSL context initialization failed", e);
        }
    }

    public void sendTCPMessage(MessageLite message, HumlaTCPMessageType messageType) {
        HumlaTCP tcp = mTCP;
        if (!mConnected || tcp == null) return;
        tcp.sendMessage(message, messageType);
    }

    /**
     * Sends a datagram message over UDP. Can silently fail, or be tunneled through TCP unless forced.
     */
    public void sendUDPMessage(final byte[] data, final int length, final boolean force) {
        if (!mConnected) return;
        if (length > data.length) {
            throw new IllegalArgumentException("Requested length " + length + " is longer than " +
                    "available data length " + data.length + "!");
        }
        if (mServerVersion == 0x10202) applyLegacyCodecWorkaround(data);
        HumlaTCP tcp = mTCP;
        HumlaUDP udp = mUDP;
        if (!force && (shouldForceTCP() || !mTransport.isUsingUdp() || udp == null) && tcp != null) {
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                tcp.sendTunnelDirect(data, length);
            } else {
                tcp.sendMessage(data, length, HumlaTCPMessageType.UDPTunnel);
            }
        } else if (!shouldForceTCP() && udp != null) {
            udp.sendMessage(data, length);
        }
    }

    /**
     * Sends a message to the server, asking it to tunnel future voice packets over TCP.
     */
    private void enableForceTCP() {
        if (!mConnected) return;
        Mumble.UDPTunnel.Builder utb = Mumble.UDPTunnel.newBuilder();
        utb.setPacket(ByteString.copyFrom(new byte[3]));
        sendTCPMessage(utb.build(), HumlaTCPMessageType.UDPTunnel);
    }

    public void sendAccessTokens(Collection<String> tokens) {
        if (!mConnected) return;
        Mumble.Authenticate.Builder ab = Mumble.Authenticate.newBuilder();
        ab.addAllTokens(tokens);
        sendTCPMessage(ab.build(), HumlaTCPMessageType.Authenticate);
    }

    @Override
    public void onTCPMessageReceived(HumlaTCPMessageType type, int length, byte[] data) {
        noteServerDataReceived();
        if (!UNLOGGED_MESSAGES.contains(type)) {
            Log.v(TAG, "IN: " + type);
        }

        if (type == HumlaTCPMessageType.UDPTunnel) {
            if (length >= 3 && ((data[0] >> 5) & 0x7) == 4) {
                onVoiceActivity(false);
            }
            long rxHandle = mPendingRxMixerHandle;
            if (rxHandle != 0L && length >= 3 && ((data[0] >> 5) & 0x7) == 4
                    && mServerVersion != 0x10202
                    && se.lublin.humla.audio.NativeAudio.rxMixerPushRawVoicePacket(rxHandle, data, length)) {
                return;
            }
            onUDPDataReceived(data, length);
            return;
        }

        try {
            MessageLite message = getProtobufMessage(data, type);
            for (HumlaTCPMessageListener handler : mTCPHandlers) {
                broadcastTCPMessage(handler, message, type);
            }
        } catch (InvalidProtocolBufferException e) {
            Log.w(TAG, "Failed parsing protobuf TCP message of type " + type, e);
        }
    }

    @Override
    public void onTCPConnectionEstablished() {
        mConnected = true;
        HumlaTCP tcp = mTCP;
        if (tcp != null) {
            mHost = tcp.getHost();
            mPort = tcp.getPort();
        }

        // Start UDP listener unless user hard-forced TCP/Tor. In cellular TCP standby, the idle
        // UDP socket costs 0 CPU/radio wakeups and lets active voice promote to UDP in 0 ms.
        // INVARIANT: UDP is never restarted within one TCP connection. After onUDPConnectionError
        // the Java TX IV is stale (Rust advanced its own), so a second engine would reuse nonces.
        if (!mTransport.isHardTcpOnly() && mHost != null && mPort > 0
                && mUdpStartGuard.tryStart()) {
            HumlaUDP udp = new HumlaUDP(mCryptState, this, mMainHandler);
            udp.setNativeRxMixerHandle(mPendingRxMixerHandle);
            mUDP = udp;
            udp.connect(mHost, mPort);
        }

        HumlaConnectionListener listener = mListener;
        if (listener != null) {
            listener.onConnectionEstablished();
        }
    }

    @Override
    public void onTLSHandshakeFailed(X509Certificate[] chain) {
        HumlaException tlsError = new HumlaException("TLS handshake failed",
                HumlaException.HumlaDisconnectReason.TLS_HANDSHAKE_FAILED);
        mExceptionHandled.set(true);
        mError = tlsError;
        disconnect();
        HumlaConnectionListener listener = mListener;
        if (listener != null) {
            listener.onConnectionHandshakeFailed(chain);
            listener.onConnectionDisconnected(tlsError);
        }
    }

    @Override
    public void onTCPConnectionFailed(HumlaException e) {
        handleFatalException(e);
    }

    @Override
    public void onTCPConnectionDisconnect() {
        HumlaConnectionListener listener = mListener;
        if (listener != null && mExceptionHandled.compareAndSet(false, true)) {
            listener.onConnectionDisconnected(mError);
        }
        disconnect();
    }

    @Override
    public void onUDPDataReceived(byte[] data) {
        onUDPDataReceived(data, data != null ? data.length : 0);
    }

    @Override
    public void onUDPDataReceived(byte[] data, int length) {
        if (data == null || length <= 0 || length > data.length) {
            return;
        }
        noteServerDataReceived();
        if (mServerVersion == 0x10202) applyLegacyCodecWorkaround(data);
        int dataType = (data[0] >> 5) & 0x7;
        if (dataType < 0 || dataType >= UDP_MESSAGE_TYPES.length) return; // Discard invalid data types
        HumlaUDPMessageType udpDataType = UDP_MESSAGE_TYPES[dataType];

        for (HumlaUDPMessageListener handler : mUDPHandlers) {
            broadcastUDPMessage(handler, data, length, udpDataType);
        }
    }

    @Override
    public void onUDPConnectionError(Exception e) {
        // INVARIANT: do not start UDP again on this TCP connection (stale Java TX IV; see UdpStartGuard).
        Log.w(TAG, "UDP connection failed; switching immediately to TCP tunnel", e);
        mTransport.onUdpConnectionError();
        HumlaUDP oldUdp = mUDP;
        mUDP = null;
        if (oldUdp != null) {
            oldUdp.disconnect();
        }
        HumlaConnectionListener listener = mListener;
        if (listener != null) {
            listener.onConnectionWarning("UDP connection thread failed. Falling back to TCP.");
        }
        enableForceTCP();
    }

    @Override
    public void resyncCryptState() {
        HumlaTCP tcp = mTCP;
        if (tcp != null) {
            Mumble.CryptSetup.Builder csb = Mumble.CryptSetup.newBuilder();
            tcp.sendMessage(csb.build(), HumlaTCPMessageType.CryptSetup);
        }
    }

    private void applyLegacyCodecWorkaround(byte[] data) {
        int ordinal = (data[0] >> 5) & 0x7;
        if (ordinal < 0 || ordinal >= UDP_MESSAGE_TYPES.length) {
            return;
        }
        HumlaUDPMessageType dataType = UDP_MESSAGE_TYPES[ordinal];
        if (dataType == HumlaUDPMessageType.UDPVoiceCELTBeta) {
            dataType = HumlaUDPMessageType.UDPVoiceCELTAlpha;
        } else if (dataType == HumlaUDPMessageType.UDPVoiceCELTAlpha) {
            dataType = HumlaUDPMessageType.UDPVoiceCELTBeta;
        }
        data[0] = (byte) ((dataType.ordinal() << 5) & 0xFF);
    }

    public static MessageLite getProtobufMessage(byte[] data, HumlaTCPMessageType messageType) throws InvalidProtocolBufferException {
        switch (messageType) {
            case Authenticate:
                return Mumble.Authenticate.parseFrom(data);
            case BanList:
                return Mumble.BanList.parseFrom(data);
            case Reject:
                return Mumble.Reject.parseFrom(data);
            case ServerSync:
                return Mumble.ServerSync.parseFrom(data);
            case ServerConfig:
                return Mumble.ServerConfig.parseFrom(data);
            case PermissionDenied:
                return Mumble.PermissionDenied.parseFrom(data);
            case UDPTunnel:
                return Mumble.UDPTunnel.parseFrom(data);
            case UserState:
                return Mumble.UserState.parseFrom(data);
            case UserRemove:
                return Mumble.UserRemove.parseFrom(data);
            case ChannelState:
                return Mumble.ChannelState.parseFrom(data);
            case ChannelRemove:
                return Mumble.ChannelRemove.parseFrom(data);
            case TextMessage:
                return Mumble.TextMessage.parseFrom(data);
            case ACL:
                return Mumble.ACL.parseFrom(data);
            case QueryUsers:
                return Mumble.QueryUsers.parseFrom(data);
            case Ping:
                return Mumble.Ping.parseFrom(data);
            case CryptSetup:
                return Mumble.CryptSetup.parseFrom(data);
            case ContextAction:
                return Mumble.ContextAction.parseFrom(data);
            case ContextActionModify:
                return Mumble.ContextActionModify.parseFrom(data);
            case Version:
                return Mumble.Version.parseFrom(data);
            case UserList:
                return Mumble.UserList.parseFrom(data);
            case PermissionQuery:
                return Mumble.PermissionQuery.parseFrom(data);
            case CodecVersion:
                return Mumble.CodecVersion.parseFrom(data);
            case UserStats:
                return Mumble.UserStats.parseFrom(data);
            case RequestBlob:
                return Mumble.RequestBlob.parseFrom(data);
            case SuggestConfig:
                return Mumble.SuggestConfig.parseFrom(data);
            case VoiceTarget:
                return Mumble.VoiceTarget.parseFrom(data);
            case RustpttLocation:
                return Mumble.RustpttLocation.parseFrom(data);
            case RustpttOta:
                return Mumble.RustpttOta.parseFrom(data);
            case RustpttLog:
                return Mumble.RustpttLog.parseFrom(data);
            default:
                throw new InvalidProtocolBufferException("Unknown TCP data passed.");
        }
    }

    public final void broadcastTCPMessage(HumlaTCPMessageListener handler, MessageLite msg, HumlaTCPMessageType messageType) {
        switch (messageType) {
            case Authenticate:
                handler.messageAuthenticate((Mumble.Authenticate) msg);
                break;
            case BanList:
                handler.messageBanList((Mumble.BanList) msg);
                break;
            case Reject:
                handler.messageReject((Mumble.Reject) msg);
                break;
            case ServerSync:
                handler.messageServerSync((Mumble.ServerSync) msg);
                break;
            case ServerConfig:
                handler.messageServerConfig((Mumble.ServerConfig) msg);
                break;
            case PermissionDenied:
                handler.messagePermissionDenied((Mumble.PermissionDenied) msg);
                break;
            case UDPTunnel:
                handler.messageUDPTunnel((Mumble.UDPTunnel) msg);
                break;
            case UserState:
                handler.messageUserState((Mumble.UserState) msg);
                break;
            case UserRemove:
                handler.messageUserRemove((Mumble.UserRemove) msg);
                break;
            case ChannelState:
                handler.messageChannelState((Mumble.ChannelState) msg);
                break;
            case ChannelRemove:
                handler.messageChannelRemove((Mumble.ChannelRemove) msg);
                break;
            case TextMessage:
                handler.messageTextMessage((Mumble.TextMessage) msg);
                break;
            case ACL:
                handler.messageACL((Mumble.ACL) msg);
                break;
            case QueryUsers:
                handler.messageQueryUsers((Mumble.QueryUsers) msg);
                break;
            case Ping:
                handler.messagePing((Mumble.Ping) msg);
                break;
            case CryptSetup:
                handler.messageCryptSetup((Mumble.CryptSetup) msg);
                break;
            case ContextAction:
                handler.messageContextAction((Mumble.ContextAction) msg);
                break;
            case ContextActionModify:
                Mumble.ContextActionModify actionModify = (Mumble.ContextActionModify) msg;
                if (actionModify.getOperation() == Mumble.ContextActionModify.Operation.Add) {
                    handler.messageContextActionModify(actionModify);
                } else if (actionModify.getOperation() == Mumble.ContextActionModify.Operation.Remove) {
                    handler.messageRemoveContextAction(actionModify);
                }
                break;
            case Version:
                handler.messageVersion((Mumble.Version) msg);
                break;
            case UserList:
                handler.messageUserList((Mumble.UserList) msg);
                break;
            case PermissionQuery:
                handler.messagePermissionQuery((Mumble.PermissionQuery) msg);
                break;
            case CodecVersion:
                handler.messageCodecVersion((Mumble.CodecVersion) msg);
                break;
            case UserStats:
                handler.messageUserStats((Mumble.UserStats) msg);
                break;
            case RequestBlob:
                handler.messageRequestBlob((Mumble.RequestBlob) msg);
                break;
            case SuggestConfig:
                handler.messageSuggestConfig((Mumble.SuggestConfig) msg);
                break;
            case VoiceTarget:
                handler.messageVoiceTarget((Mumble.VoiceTarget) msg);
                break;
            case RustpttLocation:
                handler.messageRustpttLocation((Mumble.RustpttLocation) msg);
                break;
            case RustpttOta:
                handler.messageRustpttOta((Mumble.RustpttOta) msg);
                break;
            case RustpttLog:
                handler.messageRustpttLog((Mumble.RustpttLog) msg);
                break;
        }
    }

    public final void broadcastUDPMessage(HumlaUDPMessageListener handler, byte[] data, HumlaUDPMessageType messageType) {
        broadcastUDPMessage(handler, data, data != null ? data.length : 0, messageType);
    }

    public final void broadcastUDPMessage(HumlaUDPMessageListener handler, byte[] data, int length, HumlaUDPMessageType messageType) {
        switch (messageType) {
            case UDPPing:
                handler.messageUDPPing(data);
                break;
            case UDPVoiceCELTAlpha:
            case UDPVoiceSpeex:
            case UDPVoiceCELTBeta:
            case UDPVoiceOpus:
                handler.messageVoiceData(data, length, messageType);
                break;
        }
    }

    public HumlaException getError() {
        return mError;
    }

    public void setNativeRxMixerHandle(long rxHandle) {
        mPendingRxMixerHandle = rxHandle;
        HumlaUDP udp = mUDP;
        if (udp != null) {
            udp.setNativeRxMixerHandle(rxHandle);
        }
    }

    public long getActiveNativeUdpHandle() {
        HumlaUDP udp = mUDP;
        if (isUsingUDP() && udp != null && udp.isRunning()) {
            return udp.getNativeUdpHandle();
        }
        return 0L;
    }

    public interface HumlaConnectionListener {
        void onConnectionEstablished();
        void onConnectionSynchronized();
        void onConnectionHandshakeFailed(X509Certificate[] chain);
        void onConnectionDisconnected(HumlaException e);
        void onConnectionWarning(String warning);
    }
}
