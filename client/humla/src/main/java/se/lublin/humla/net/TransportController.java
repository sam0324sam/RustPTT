package se.lublin.humla.net;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single source of truth for voice transport selection (UDP vs. TCP tunnel),
 * sliding-window UDP liveness checks, and cellular TCP-standby on-demand UDP promotion.
 *
 * <p>The transport state is one immutable {@link State} ({@link UdpPath} x {@link Standby}) held
 * in one volatile field; every transition is a synchronized method that replaces it whole, so
 * readers on the ping, TCP and UDP threads never see half of a transition. Exactly the twelve
 * combinations the former seven booleans could reach exist (UDP in use while marked blocked
 * could not happen). Forcing TCP and Tor are configuration, not state. Pure Java, no
 * Android/socket dependencies.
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

    /** Whether voice goes over UDP. */
    enum UdpPath {
        /** Voice uses UDP. */
        ACTIVE,
        /** Voice is tunnelled over TCP (forced, standby, or before UDP came up). */
        TCP,
        /** UDP failed its liveness checks; TCP until enough pongs come back. */
        BLOCKED;

        /** UDP stops being used; a blocked path stays blocked. */
        UdpPath withoutUdp() {
            return this == ACTIVE ? TCP : this;
        }

        /** A pong arrived: UDP is no longer considered blocked. */
        UdpPath unblocked() {
            return this == BLOCKED ? TCP : this;
        }
    }

    /** Cellular TCP standby and its on-demand voice-UDP promotion. */
    enum Standby {
        /** Standby off. */
        OFF(false, false),
        /** Standby on, idle: voice is forced onto TCP. */
        IDLE(true, false),
        /** Standby on, voice promoted to UDP until the idle timeout. */
        VOICE_UDP(true, true),
        /**
         * Standby turned off while not connected and synced, during a voice-UDP promotion: the
         * promotion flag is only cleared by the next connect/disconnect reset (or by a
         * standby change while connected), so turning standby back on before that resumes
         * VOICE_UDP.
         */
        OFF_VOICE_UDP(false, true);

        final boolean standby;
        final boolean voiceUdp;

        Standby(boolean standby, boolean voiceUdp) {
            this.standby = standby;
            this.voiceUdp = voiceUdp;
        }

        static Standby of(boolean standby, boolean voiceUdp) {
            if (standby) {
                return voiceUdp ? VOICE_UDP : IDLE;
            }
            return voiceUdp ? OFF_VOICE_UDP : OFF;
        }

        Standby withStandby(boolean on) {
            return of(on, voiceUdp);
        }

        Standby withoutVoiceUdp() {
            return of(standby, false);
        }
    }

    /** The whole transport state. Instances are interned, so transitions allocate nothing. */
    static final class State {
        private static final State[][] ALL = new State[UdpPath.values().length][Standby.values().length];

        static {
            for (UdpPath p : UdpPath.values()) {
                for (Standby s : Standby.values()) {
                    ALL[p.ordinal()][s.ordinal()] = new State(p, s);
                }
            }
        }

        final UdpPath udp;
        final Standby standby;

        private State(UdpPath udp, Standby standby) {
            this.udp = udp;
            this.standby = standby;
        }

        static State of(UdpPath udp, Standby standby) {
            return ALL[udp.ordinal()][standby.ordinal()];
        }

        State with(UdpPath udp) {
            return of(udp, standby);
        }

        State with(Standby standby) {
            return of(udp, standby);
        }

        @Override
        public String toString() {
            return udp + "/" + standby;
        }
    }

    static final State INITIAL = State.of(UdpPath.ACTIVE, Standby.OFF);

    private volatile boolean mForceTcp;
    private volatile boolean mUseTor;
    private volatile State mState = INITIAL;
    private volatile boolean mAwaitingUdpPong;
    private final AtomicInteger mConsecutiveMissedUdpPings = new AtomicInteger(0);
    private final AtomicInteger mConsecutiveGoodUdpPings = new AtomicInteger(0);
    private final AtomicLong mUdpFallbackCount = new AtomicLong(0);

    State state() {
        return mState;
    }

    boolean isHardTcpOnly() {
        return mForceTcp || mUseTor;
    }

    boolean shouldForceTcp() {
        return isHardTcpOnly() || mState.standby == Standby.IDLE;
    }

    private static boolean shouldForceTcp(boolean hardTcpOnly, State s) {
        return hardTcpOnly || s.standby == Standby.IDLE;
    }

    boolean isUsingUdp() {
        return mState.udp == UdpPath.ACTIVE;
    }

    boolean isTcpStandby() {
        return mState.standby.standby;
    }

    boolean isUdpBlocked() {
        return mState.udp == UdpPath.BLOCKED;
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

    synchronized void resetForNewConnection() {
        State s = mState;
        Standby standby = s.standby.withoutVoiceUdp();
        UdpPath udp = shouldForceTcp(isHardTcpOnly(), s) ? UdpPath.TCP : UdpPath.ACTIVE;
        mState = State.of(udp, standby);
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        mConsecutiveGoodUdpPings.set(0);
    }

    synchronized void resetForDisconnect() {
        State s = mState;
        mState = State.of(s.udp.unblocked(), s.standby.withoutVoiceUdp());
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        mConsecutiveGoodUdpPings.set(0);
    }

    /**
     * Updates cellular TCP standby mode. Returns the transport action the caller must execute.
     */
    synchronized StandbyTransition setTcpStandby(boolean tcpStandby, boolean connectedAndSynced, boolean udpRunning) {
        State s = mState;
        if (s.standby.standby == tcpStandby) {
            return StandbyTransition.NONE;
        }
        s = s.with(s.standby.withStandby(tcpStandby));
        if (!connectedAndSynced) {
            mState = s;
            return StandbyTransition.NONE;
        }
        s = s.with(s.standby.withoutVoiceUdp());
        if (tcpStandby) {
            mState = s.with(s.udp.withoutUdp());
            mAwaitingUdpPong = false;
            mConsecutiveGoodUdpPings.set(0);
            return StandbyTransition.SWITCH_TO_TCP;
        }
        if (!isHardTcpOnly() && s.udp != UdpPath.BLOCKED && udpRunning) {
            mState = s.with(UdpPath.ACTIVE);
            return StandbyTransition.PROMOTE_TO_UDP;
        }
        mState = s;
        return StandbyTransition.NONE;
    }

    /**
     * Records TX or RX voice activity. Returns {@code true} if transport just promoted from
     * cellular TCP standby to active UDP (caller should send one UDP ping immediately).
     */
    synchronized boolean onVoiceActivity(boolean connectedAndSynced, boolean udpRunning) {
        State s = mState;
        if (!s.standby.standby || isHardTcpOnly() || s.udp == UdpPath.BLOCKED
                || !connectedAndSynced || !udpRunning) {
            return false;
        }
        if (s.standby == Standby.IDLE) {
            mState = State.of(UdpPath.ACTIVE, Standby.VOICE_UDP);
            return true;
        }
        return false;
    }

    /**
     * Evaluates the cellular voice-UDP idle timer firing.
     */
    synchronized IdleTimeoutAction onVoiceUdpIdleTimeout(boolean connectedAndSynced, boolean voiceStillActive) {
        State s = mState;
        if (!connectedAndSynced || s.standby != Standby.VOICE_UDP) {
            return IdleTimeoutAction.NONE;
        }
        if (voiceStillActive) {
            return IdleTimeoutAction.RESCHEDULE;
        }
        mState = State.of(s.udp.withoutUdp(), Standby.IDLE);
        mAwaitingUdpPong = false;
        mConsecutiveGoodUdpPings.set(0);
        return IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY;
    }

    /**
     * Evaluates the initial 20s uplink/downlink UDP connectivity check upon receiving a TCP Ping reply.
     * Returns a user-facing warning message if fallback to TCP was triggered, or {@code null} otherwise.
     */
    synchronized String evaluateInitialUdpCheck(long elapsedUs, long remoteGood, long localGood) {
        State s = mState;
        if (shouldForceTcp(isHardTcpOnly(), s) || s.standby.standby || s.udp != UdpPath.ACTIVE
                || elapsedUs <= INITIAL_UDP_CHECK_DELAY_US) {
            return null;
        }
        if (remoteGood > 0 && localGood > 0) {
            return null;
        }
        mState = s.with(UdpPath.BLOCKED);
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
    synchronized boolean onUdpPingTickCheckFallback() {
        State s = mState;
        if (shouldForceTcp(isHardTcpOnly(), s)) {
            return false;
        }
        if (mAwaitingUdpPong) {
            int missedUdp = mConsecutiveMissedUdpPings.incrementAndGet();
            mConsecutiveGoodUdpPings.set(0);
            if (s.udp == UdpPath.ACTIVE && missedUdp >= MAX_MISSED_UDP_PINGS) {
                mState = s.with(UdpPath.BLOCKED);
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
    synchronized boolean onUdpPongReceived(boolean udpRunning, long remoteGood) {
        mAwaitingUdpPong = false;
        mConsecutiveMissedUdpPings.set(0);
        State s = mState;
        s = s.with(s.udp.unblocked());
        int goodStreak = mConsecutiveGoodUdpPings.incrementAndGet();
        if (s.udp != UdpPath.ACTIVE && !shouldForceTcp(isHardTcpOnly(), s) && udpRunning
                && goodStreak >= UDP_RECOVERY_PING_THRESHOLD && remoteGood > 0) {
            mState = s.with(UdpPath.ACTIVE);
            return true;
        }
        mState = s;
        return false;
    }

    synchronized void onUdpConnectionError() {
        State s = mState;
        mState = s.with(s.udp.withoutUdp());
        mUdpFallbackCount.incrementAndGet();
    }
}
