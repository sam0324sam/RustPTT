package se.lublin.humla.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.net.TransportController.Standby;
import se.lublin.humla.net.TransportController.State;
import se.lublin.humla.net.TransportController.UdpPath;

/**
 * The transition table of {@link TransportController}, and proof that the enum state machine
 * behaves exactly like the seven-boolean version it replaced: a breadth-first walk over every
 * reachable state of both, applying every event with every argument combination, comparing each
 * return value and every getter.
 */
public class TransportStateMachineTest {

    // --- transition table -------------------------------------------------------------------

    @Test
    public void standbyOnWhileConnectedForcesTcpAndOffPromotesUdp() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();
        assertSame(State.of(UdpPath.ACTIVE, Standby.OFF), tc.state());

        assertEquals(TransportController.StandbyTransition.SWITCH_TO_TCP, tc.setTcpStandby(true, true, true));
        assertSame(State.of(UdpPath.TCP, Standby.IDLE), tc.state());

        assertEquals(TransportController.StandbyTransition.PROMOTE_TO_UDP, tc.setTcpStandby(false, true, true));
        assertSame(State.of(UdpPath.ACTIVE, Standby.OFF), tc.state());
    }

    @Test
    public void voiceActivityPromotesIdleStandbyAndTheIdleTimerDemotesIt() {
        TransportController tc = new TransportController();
        tc.setTcpStandby(true, true, true);
        assertTrue(tc.onVoiceActivity(true, true));
        assertSame(State.of(UdpPath.ACTIVE, Standby.VOICE_UDP), tc.state());
        assertEquals(TransportController.IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY,
                tc.onVoiceUdpIdleTimeout(true, false));
        assertSame(State.of(UdpPath.TCP, Standby.IDLE), tc.state());
    }

    @Test
    public void missedPongsBlockUdpAndPongsUnblockIt() {
        TransportController tc = new TransportController();
        tc.resetForNewConnection();
        tc.markUdpPingSent();
        tc.onUdpPingTickCheckFallback();
        tc.markUdpPingSent();
        assertTrue(tc.onUdpPingTickCheckFallback());
        assertSame(UdpPath.BLOCKED, tc.state().udp);
        tc.onUdpPongReceived(false, 1L);
        assertSame(UdpPath.TCP, tc.state().udp);
    }

    @Test
    public void standbyOffWhileDisconnectedKeepsThePendingVoicePromotion() {
        TransportController tc = new TransportController();
        tc.setTcpStandby(true, true, true);
        tc.onVoiceActivity(true, true);
        tc.setTcpStandby(false, false, true); // e.g. after a kick, before disconnect()
        assertSame(Standby.OFF_VOICE_UDP, tc.state().standby);
        tc.setTcpStandby(true, false, true);
        assertSame(Standby.VOICE_UDP, tc.state().standby);
        tc.resetForDisconnect();
        assertSame(Standby.IDLE, tc.state().standby);
    }

    // --- equivalence with the former boolean implementation ---------------------------------

    @Test
    public void behavesExactlyLikeTheBooleanImplementationInEveryReachableState() throws Exception {
        List<int[]> events = allEvents();
        Set<String> seen = new HashSet<>();
        ArrayDeque<List<int[]>> queue = new ArrayDeque<>();
        queue.add(new ArrayList<>());
        seen.add(key(new Legacy(), new TransportController()));
        int states = 0;
        while (!queue.isEmpty()) {
            List<int[]> path = queue.poll();
            states++;
            for (int[] e : events) {
                Legacy legacy = new Legacy();
                TransportController tc = new TransportController();
                for (int[] p : path) {
                    apply(legacy, tc, p, null);
                }
                apply(legacy, tc, e, path);
                String k = key(legacy, tc);
                if (seen.add(k)) {
                    List<int[]> next = new ArrayList<>(path);
                    next.add(e);
                    queue.add(next);
                }
            }
        }
        assertTrue("explored " + states + " states", states > 500);
    }

    private static List<int[]> allEvents() {
        List<int[]> ev = new ArrayList<>();
        for (int b = 0; b < 2; b++) {
            ev.add(new int[]{0, b});      // setForceTcp
            ev.add(new int[]{1, b});      // setUseTor
        }
        ev.add(new int[]{2});             // resetForNewConnection
        ev.add(new int[]{3});             // resetForDisconnect
        for (int m = 0; m < 8; m++) {
            ev.add(new int[]{4, m & 1, (m >> 1) & 1, (m >> 2) & 1}); // setTcpStandby
            ev.add(new int[]{7, m & 1, (m >> 1) & 1, (m >> 2) & 1}); // evaluateInitialUdpCheck
        }
        for (int m = 0; m < 4; m++) {
            ev.add(new int[]{5, m & 1, (m >> 1) & 1}); // onVoiceActivity
            ev.add(new int[]{6, m & 1, (m >> 1) & 1}); // onVoiceUdpIdleTimeout
            ev.add(new int[]{10, m & 1, (m >> 1) & 1}); // onUdpPongReceived
        }
        ev.add(new int[]{8});             // onUdpPingTickCheckFallback
        ev.add(new int[]{9});             // markUdpPingSent
        ev.add(new int[]{11});            // onUdpConnectionError
        return ev;
    }

    private static void apply(Legacy l, TransportController t, int[] e, List<int[]> pathForMessage) {
        Object a;
        Object b;
        switch (e[0]) {
            case 0: l.setForceTcp(e[1] == 1); t.setForceTcp(e[1] == 1); a = b = null; break;
            case 1: l.setUseTor(e[1] == 1); t.setUseTor(e[1] == 1); a = b = null; break;
            case 2: l.resetForNewConnection(); t.resetForNewConnection(); a = b = null; break;
            case 3: l.resetForDisconnect(); t.resetForDisconnect(); a = b = null; break;
            case 4:
                a = l.setTcpStandby(e[1] == 1, e[2] == 1, e[3] == 1);
                b = t.setTcpStandby(e[1] == 1, e[2] == 1, e[3] == 1);
                break;
            case 5:
                a = l.onVoiceActivity(e[1] == 1, e[2] == 1);
                b = t.onVoiceActivity(e[1] == 1, e[2] == 1);
                break;
            case 6:
                a = l.onVoiceUdpIdleTimeout(e[1] == 1, e[2] == 1);
                b = t.onVoiceUdpIdleTimeout(e[1] == 1, e[2] == 1);
                break;
            case 7: {
                long elapsed = e[1] == 1 ? 25_000_000L : 10_000_000L;
                a = l.evaluateInitialUdpCheck(elapsed, e[2], e[3]);
                b = t.evaluateInitialUdpCheck(elapsed, e[2], e[3]);
                break;
            }
            case 8: a = l.onUdpPingTickCheckFallback(); b = t.onUdpPingTickCheckFallback(); break;
            case 9: l.markUdpPingSent(); t.markUdpPingSent(); a = b = null; break;
            case 10:
                a = l.onUdpPongReceived(e[1] == 1, e[2]);
                b = t.onUdpPongReceived(e[1] == 1, e[2]);
                break;
            case 11: l.onUdpConnectionError(); t.onUdpConnectionError(); a = b = null; break;
            default: throw new AssertionError();
        }
        if (pathForMessage == null) {
            return;
        }
        String where = describe(pathForMessage) + " then " + Arrays.toString(e);
        assertEquals("return value after " + where, a, b);
        assertEquals("isUsingUdp after " + where, l.isUsingUdp(), t.isUsingUdp());
        assertEquals("isUdpBlocked after " + where, l.isUdpBlocked(), t.isUdpBlocked());
        assertEquals("isTcpStandby after " + where, l.isTcpStandby(), t.isTcpStandby());
        assertEquals("shouldForceTcp after " + where, l.shouldForceTcp(), t.shouldForceTcp());
        assertEquals("isHardTcpOnly after " + where, l.isHardTcpOnly(), t.isHardTcpOnly());
        assertEquals("isUseTor after " + where, l.isUseTor(), t.isUseTor());
        assertEquals("fallback count after " + where, l.getUdpFallbackCount(), t.getUdpFallbackCount());
    }

    private static String describe(List<int[]> path) {
        StringBuilder sb = new StringBuilder();
        for (int[] p : path) {
            sb.append(Arrays.toString(p));
        }
        return sb.toString();
    }

    /** Both machines' full state; counters capped where only the threshold matters. */
    private static String key(Legacy l, TransportController t) {
        try {
            return l.key() + "|" + t.state() + "," + bool(t, "mForceTcp") + bool(t, "mUseTor")
                    + bool(t, "mAwaitingUdpPong")
                    + Math.min(TransportController.MAX_MISSED_UDP_PINGS,
                    ((AtomicInteger) field(t, "mConsecutiveMissedUdpPings")).get())
                    + Math.min(TransportController.UDP_RECOVERY_PING_THRESHOLD,
                    ((AtomicInteger) field(t, "mConsecutiveGoodUdpPings")).get());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String bool(Object o, String name) throws ReflectiveOperationException {
        return Objects.equals(field(o, name), Boolean.TRUE) ? "1" : "0";
    }

    private static Object field(Object o, String name) throws ReflectiveOperationException {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    /** The seven-boolean TransportController as it was before the enum state machine. */
    private static final class Legacy {
        private boolean mForceTcp;
        private boolean mUseTor;
        private boolean mUsingUdp = true;
        private boolean mTcpStandby;
        private boolean mVoiceUdpActive;
        private boolean mUdpBlocked;
        private boolean mAwaitingUdpPong;
        private final AtomicInteger mConsecutiveMissedUdpPings = new AtomicInteger(0);
        private final AtomicInteger mConsecutiveGoodUdpPings = new AtomicInteger(0);
        private final AtomicLong mUdpFallbackCount = new AtomicLong(0);

        String key() {
            return "" + b(mForceTcp) + b(mUseTor) + b(mUsingUdp) + b(mTcpStandby) + b(mVoiceUdpActive)
                    + b(mUdpBlocked) + b(mAwaitingUdpPong)
                    + Math.min(TransportController.MAX_MISSED_UDP_PINGS, mConsecutiveMissedUdpPings.get())
                    + Math.min(TransportController.UDP_RECOVERY_PING_THRESHOLD, mConsecutiveGoodUdpPings.get());
        }

        private static int b(boolean v) {
            return v ? 1 : 0;
        }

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

        TransportController.StandbyTransition setTcpStandby(boolean tcpStandby, boolean connectedAndSynced,
                                                            boolean udpRunning) {
            if (mTcpStandby == tcpStandby) {
                return TransportController.StandbyTransition.NONE;
            }
            mTcpStandby = tcpStandby;
            if (!connectedAndSynced) {
                return TransportController.StandbyTransition.NONE;
            }
            if (tcpStandby) {
                mVoiceUdpActive = false;
                mUsingUdp = false;
                mAwaitingUdpPong = false;
                mConsecutiveGoodUdpPings.set(0);
                return TransportController.StandbyTransition.SWITCH_TO_TCP;
            }
            mVoiceUdpActive = false;
            if (!isHardTcpOnly() && !mUdpBlocked && udpRunning) {
                mUsingUdp = true;
                return TransportController.StandbyTransition.PROMOTE_TO_UDP;
            }
            return TransportController.StandbyTransition.NONE;
        }

        boolean onVoiceActivity(boolean connectedAndSynced, boolean udpRunning) {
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

        TransportController.IdleTimeoutAction onVoiceUdpIdleTimeout(boolean connectedAndSynced,
                                                                    boolean voiceStillActive) {
            if (!connectedAndSynced || !mTcpStandby || !mVoiceUdpActive) {
                return TransportController.IdleTimeoutAction.NONE;
            }
            if (voiceStillActive) {
                return TransportController.IdleTimeoutAction.RESCHEDULE;
            }
            mVoiceUdpActive = false;
            mUsingUdp = false;
            mAwaitingUdpPong = false;
            mConsecutiveGoodUdpPings.set(0);
            return TransportController.IdleTimeoutAction.DEMOTE_TO_TCP_STANDBY;
        }

        String evaluateInitialUdpCheck(long elapsedUs, long remoteGood, long localGood) {
            if (shouldForceTcp() || mTcpStandby || !mUsingUdp
                    || elapsedUs <= TransportController.INITIAL_UDP_CHECK_DELAY_US) {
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

        boolean onUdpPingTickCheckFallback() {
            if (shouldForceTcp()) {
                return false;
            }
            if (mAwaitingUdpPong) {
                int missedUdp = mConsecutiveMissedUdpPings.incrementAndGet();
                mConsecutiveGoodUdpPings.set(0);
                if (mUsingUdp && missedUdp >= TransportController.MAX_MISSED_UDP_PINGS) {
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

        boolean onUdpPongReceived(boolean udpRunning, long remoteGood) {
            mAwaitingUdpPong = false;
            mConsecutiveMissedUdpPings.set(0);
            mUdpBlocked = false;
            int goodStreak = mConsecutiveGoodUdpPings.incrementAndGet();
            if (!mUsingUdp && !shouldForceTcp() && udpRunning
                    && goodStreak >= TransportController.UDP_RECOVERY_PING_THRESHOLD && remoteGood > 0) {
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
}
