package se.lublin.humla.net;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single source of truth for voice transport selection (UDP vs. TCP tunnel),
 * sliding-window UDP liveness checks, and cellular TCP-standby on-demand UDP promotion.
 *
 * Pure state machine with zero Android/socket dependencies so every transition is unit-testable.
 */
final class TransportController {
    static final int MAX_MISSED_UDP_PINGS = 2;
    static final int UDP_RECOVERY_PING_THRESHOLD = 3;
    static final long INITIAL_UDP_CHECK_DELAY_US = 20_000_000L;

    enum StandbyTransition {
        NONE,
        SWITCH_TO_TCP,
        PROMOTE_TO_UDP
    }

    enum IdleTimeoutAction {
        NONE,
        RESCHEDULE,
        DEMOTE_TO_TCP_STANDBY
    }

    private volatile boolean mForceTcp;
    private volatile boolean mUseTor;
    private volatile boolean mUsingUdp = true;
    private volatile boolean mTcpStandby;
    private volatile boolean mVoiceUdpActive;
    private volatile boolean mUdpBlocked;
    private volatile boolean mAwaitingUdpPong;
    private final AtomicInteger mConsecutiveMissedUdpPings = new AtomicInteger(0);
    private final AtomicInteger mConsecutiveGoodUdpPings = new AtomicInteger(0);
    private final AtomicLong mUdpFallbackCount = new AtomicLong(0);

    boolean isHardTcpOnly() {
        return mForceTcp || mUseTor;
    }

    boolean shouldForceTcp() {
        return isHardTcpOnly() || (mTcpStandby && !mVoiceUdpActive);
    }

    boolean isUsingUdp() {
        return mUsingUdp;
    }

    boolean isTcpStandby() {
        return mTcpStandby;
    }

    boolean isUdpBlocked() {
        return mUdpBlocked;
    }

    long getUdpFallbackCount() {
        return mUdpFallbackCount.get();
    }

    void setForceTcp(boolean forceTcp) {
        mForceTcp = forceTcp;
    }

    void setUseTor(boolean useTor) {
        mUseTor = useTor;
    }

    boolean isUseTor() {
        return mUseTor;
    }

    void resetForNewConnection() {
        mUsingUdp = !shouldForceTcp();
        mUdpBlocked = false;
        mVoiceUdpActive = false;
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        mConsecutiveGoodUdpPings.set(0);
    }

    void resetForDisconnect() {
        mVoiceUdpActive = false;
        mUdpBlocked = false;
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        mConsecutiveGoodUdpPings.set(0);
    }

    /**
     * Updates cellular TCP standby mode. Returns the transport action the caller must execute.
     */
    synchronized StandbyTransition setTcpStandby(boolean tcpStandby, boolean connectedAndSynced, boolean udpRunning) {
        if (mTcpStandby == tcpStandby) {
            return StandbyTransition.NONE;
        }
        mTcpStandby = tcpStandby;
        if (!connectedAndSynced) {
            return StandbyTransition.NONE;
        }
        if (tcpStandby) {
            mVoiceUdpActive = false;
            mUsingUdp = false;
            mAwaitingUdpPong = false;
            mConsecutiveGoodUdpPings.set(0);
            return StandbyTransition.SWITCH_TO_TCP;
        }
        mVoiceUdpActive = false;
        if (!isHardTcpOnly() && !mUdpBlocked && udpRunning) {
            mUsingUdp = true;
            return StandbyTransition.PROMOTE_TO_UDP;
        }
        return StandbyTransition.NONE;
    }

    /**
     * Records TX or RX voice activity. Returns {@code true} if transport just promoted from
     * cellular TCP standby to active UDP (caller should send one UDP ping immediately).
     */
    synchronized boolean onVoiceActivity(boolean connectedAndSynced, boolean udpRunning) {
        if (!mTcpStandby || isHardTcpOnly() || mUdpBlocked || !connectedAndSynced || !udpRunning) {
            return false;
        }
        if (!mVoiceUdpActive) {
            mVoiceUdpActive = true;
            mUsingUdp = true;
            return true;
        }
        return false;
    }

    /**
     * Evaluates the cellular voice-UDP idle timer firing.
     */
    synchronized IdleTimeoutAction onVoiceUdpIdleTimeout(boolean connectedAndSynced, boolean voiceStillActive) {
        if (!connectedAndSynced || !mTcpStandby || !mVoiceUdpActive) {
            return IdleTimeoutAction.NONE;
        }
        if (voiceStillActive) {
            return IdleTimeoutAction.RESCHEDULE;
        }
        mVoiceUdpActive = false;
        mUsingUdp = false;
        mAwaitingUdpPong = false;
        mConsecutiveGoodUdpPings.set(0);
        return IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY;
    }

    /**
     * Evaluates the initial 20s uplink/downlink UDP connectivity check upon receiving a TCP Ping reply.
     * Returns a user-facing warning message if fallback to TCP was triggered, or {@code null} otherwise.
     */
    String evaluateInitialUdpCheck(long elapsedUs, long remoteGood, long localGood) {
        if (shouldForceTcp() || mTcpStandby || !mUsingUdp || elapsedUs <= INITIAL_UDP_CHECK_DELAY_US) {
            return null;
        }
        if (remoteGood > 0 && localGood > 0) {
            return null;
        }
        mUsingUdp = false;
        mUdpBlocked = true;
        mUdpFallbackCount.incrementAndGet();
        if (remoteGood == 0 && localGood == 0) {
            return "UDP packets cannot be sent to or received from the server. Switching to TCP mode.";
        } else if (remoteGood == 0) {
            return "UDP packets cannot be sent to the server. Switching to TCP mode.";
        } else {
            return "UDP packets cannot be received from the server. Switching to TCP mode.";
        }
    }

    /**
     * Called on each keepalive ping tick before sending a UDP ping.
     * Returns {@code true} if consecutive missed UDP pongs just triggered TCP fallback.
     */
    boolean onUdpPingTickCheckFallback() {
        if (shouldForceTcp()) {
            return false;
        }
        if (mAwaitingUdpPong) {
            int missedUdp = mConsecutiveMissedUdpPings.incrementAndGet();
            mConsecutiveGoodUdpPings.set(0);
            if (mUsingUdp && missedUdp >= MAX_MISSED_UDP_PINGS) {
                mUsingUdp = false;
                mUdpBlocked = true;
                mUdpFallbackCount.incrementAndGet();
                return true;
            }
        }
        return false;
    }

    void markUdpPingSent() {
        mAwaitingUdpPong = true;
    }

    /**
     * Called when an authenticated UDP pong is received.
     * Returns {@code true} if UDP recovered from TCP fallback back to active UDP.
     */
    boolean onUdpPongReceived(boolean udpRunning, long remoteGood) {
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        mUdpBlocked = false;
        int goodStreak = mConsecutiveGoodUdpPings.incrementAndGet();
        if (!mUsingUdp && !shouldForceTcp() && udpRunning
                && goodStreak >= UDP_RECOVERY_PING_THRESHOLD && remoteGood > 0) {
            mUsingUdp = true;
            return true;
        }
        return false;
    }

    void onUdpConnectionError() {
        mUsingUdp = false;
        mUdpFallbackCount.incrementAndGet();
    }
}
