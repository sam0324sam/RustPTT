package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** {@link FloorPress}: the press decisions (the server judges every press). */
public class FloorPressTest {

    /** Records the actions a press asks for, in order. */
    private static final class Recorder implements FloorPress.Actions {
        final List<String> calls = new ArrayList<>();

        @Override
        public void sendRequest(int requestId) {
            calls.add("REQUEST " + requestId);
        }

        @Override
        public void playPermit() {
            calls.add("beep");
        }

        @Override
        public void deny(int holderSession, @NonNull String reason) {
            calls.add("deny " + holderSession + " " + reason);
        }

        @Override
        public void serverDown(long elapsedMs) {
            calls.add("server-down " + elapsedMs);
        }

        @Override
        public void revoke(@NonNull String reason) {
            calls.add("revoke " + reason);
        }

        @Override
        public void sendRelease(int requestId) {
            calls.add("RELEASE " + requestId);
        }
    }

    private final Recorder rec = new Recorder();

    private FloorPress press() {
        return new FloorPress(7, 1_000L, rec);
    }

    @Test
    public void requestGoesOutAtOnce() {
        press();
        assertEquals(List.of("REQUEST 7"), rec.calls);
    }

    @Test
    public void grantBeforeMicReadyBeepsOnceTheMicIsReady() {
        FloorPress p = press();
        assertTrue(p.onGranted(7, 1_080L));
        assertEquals(List.of("REQUEST 7"), rec.calls);
        p.onMicReady();
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
        assertEquals("granted@80", p.diag());
    }

    @Test
    public void micReadyBeforeGrantBeepsOnTheGrant() {
        FloorPress p = press();
        p.onMicReady();
        assertEquals(List.of("REQUEST 7"), rec.calls);
        p.onGranted(7, 1_120L);
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
        p.onMicReady(); // a second report never beeps twice
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
    }

    /** Warm mic (reply in the warm window, key pre-warm): ready before the press even asks. */
    @Test
    public void micAlreadyWarmWhenThePressStartsBeepsOnTheGrant() {
        FloorPress p = press();
        p.onMicReady(); // reported from the arm result, right after REQUEST
        assertTrue(p.onGranted(7, 1_030L));
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
        assertTrue(p.mayTransmit());
    }

    /** A late terminator of an older spurt freed our floor: IDLE naming ourselves ends TX. */
    @Test
    public void idleNamingOurselvesWhileHoldingEndsTxAsLost() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        assertTrue(p.onFloorChanged(true, 3, 3));
        assertEquals(List.of("REQUEST 7", "beep", "revoke lost"), rec.calls);
        assertFalse(p.mayTransmit());
        assertEquals("revoked:lost(granted@50)", p.diag());
        // The floor is not ours: no RELEASE at key up.
        assertFalse(p.onKeyUp());
        assertEquals(List.of("REQUEST 7", "beep", "revoke lost"), rec.calls);
    }

    @Test
    public void takenNamingAnotherSessionWhileHoldingEndsTxAsLost() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        assertFalse(p.onFloorChanged(false, 3, 3)); // our own TAKEN: still ours
        assertTrue(p.onFloorChanged(false, 9, 3));
        assertEquals(List.of("REQUEST 7", "beep", "revoke lost"), rec.calls);
    }

    @Test
    public void idleOrTakenBeforeTheGrantChangesNothing() {
        FloorPress p = press();
        // The IDLE of our previous press, sent before this REQUEST's GRANTED.
        assertFalse(p.onFloorChanged(true, 3, 3));
        assertFalse(p.onFloorChanged(false, 9, 3));
        p.onMicReady();
        p.onGranted(7, 1_050L);
        assertTrue(p.mayTransmit());
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
    }

    @Test
    public void grantedPressReleasesAfterItsTerminator() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        assertTrue(p.onKeyUp());
        assertTrue(p.awaitsTerminator());
        assertEquals(List.of("REQUEST 7", "beep"), rec.calls);
        p.onTerminatorSent();
        p.onReleaseDeadline();
        assertEquals(List.of("REQUEST 7", "beep", "RELEASE 7"), rec.calls);
    }

    /** After a no-answer, a late GRANTED (TCP delivered the stalled REQUEST) is unwanted. */
    @Test
    public void aLateGrantAfterNoAnswerIsNotWanted() {
        FloorPress p = press();
        assertTrue(p.wantsFloor());
        p.onAnswerTimeout(3_000L);
        assertFalse(p.wantsFloor());
        assertFalse(p.onGranted(7, 9_000L));
    }

    @Test
    public void aPressWaitingForItsTerminatorStillWantsTheFloor() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        assertTrue(p.wantsFloor());
        p.onKeyUp();
        assertTrue(p.wantsFloor()); // a duplicate GRANTED must not release before the terminator
        p.onTerminatorSent();
        assertFalse(p.wantsFloor());
    }

    @Test
    public void aTapReleasedBeforeTheGrantNoLongerWantsTheFloor() {
        FloorPress p = press();
        p.onKeyUp();
        assertFalse(p.wantsFloor());
    }

    /** A warm tap: GRANTED and the beep came, the key went up before the TX gate opened. */
    @Test
    public void keyUpBeforeTheTxGateReleasesAtOnce() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_020L);
        assertTrue(p.onKeyUp(false)); // the beep played: the roger tone still follows
        assertFalse(p.awaitsTerminator());
        assertEquals(List.of("REQUEST 7", "beep", "RELEASE 7"), rec.calls);
        p.onTerminatorSent();
        p.onReleaseDeadline();
        assertEquals(List.of("REQUEST 7", "beep", "RELEASE 7"), rec.calls);
    }

    @Test
    public void releaseDeadlineReleasesWithoutATerminator() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        p.onKeyUp();
        p.onReleaseDeadline();
        assertEquals(List.of("REQUEST 7", "beep", "RELEASE 7"), rec.calls);
    }

    @Test
    public void deniedGivesBusyFeedbackAndNoBeep() {
        FloorPress p = press();
        p.onMicReady();
        assertTrue(p.onDenied(7, 42, "busy"));
        assertEquals(List.of("REQUEST 7", "deny 42 busy"), rec.calls);
        assertFalse(p.onKeyUp());
        p.onAnswerTimeout(3_000L);
        assertEquals(List.of("REQUEST 7", "deny 42 busy"), rec.calls);
        assertEquals("denied", p.diag());
    }

    @Test
    public void noAnswerWithinTwoSecondsIsServerDown() {
        FloorPress p = press();
        p.onMicReady();
        p.onAnswerTimeout(1_000L + FloorPress.ANSWER_TIMEOUT_MS);
        assertEquals(List.of("REQUEST 7", "server-down 2000"), rec.calls);
        assertFalse(p.onGranted(7, 3_500L)); // a late grant changes nothing
        assertEquals(List.of("REQUEST 7", "server-down 2000"), rec.calls);
        assertEquals("no-answer", p.diag());
    }

    @Test
    public void anAnswerStopsTheTimeout() {
        FloorPress p = press();
        p.onGranted(7, 1_100L);
        p.onAnswerTimeout(3_000L);
        assertEquals(List.of("REQUEST 7"), rec.calls);
    }

    /** The server is there, it only said no: nothing to check and nothing to reconnect. */
    @Test
    public void aRefusalStopsTheTimeoutToo() {
        FloorPress p = press();
        p.onDenied(7, 9, "taken");
        rec.calls.clear();
        p.onAnswerTimeout(3_000L);
        assertEquals(List.of(), rec.calls);
    }

    @Test
    public void revokedMidSpurtEndsTxWithoutRelease() {
        FloorPress p = press();
        p.onMicReady();
        p.onGranted(7, 1_050L);
        p.onRevoked("tot");
        assertEquals(List.of("REQUEST 7", "beep", "revoke tot"), rec.calls);
        assertFalse(p.onKeyUp());
        p.onTerminatorSent();
        p.onReleaseDeadline();
        assertEquals(List.of("REQUEST 7", "beep", "revoke tot"), rec.calls);
        assertEquals("revoked:tot(granted@50)", p.diag());
    }

    @Test
    public void revokedBeforeTheGrantIsIgnored() {
        FloorPress p = press();
        p.onRevoked("silence");
        assertEquals(List.of("REQUEST 7"), rec.calls);
    }

    @Test
    public void quickTapReleasesBeforeTheGrantWithoutTxOrBeep() {
        FloorPress p = press();
        p.onMicReady();
        assertFalse(p.onKeyUp());
        assertEquals(List.of("REQUEST 7", "RELEASE 7"), rec.calls);
        p.onGranted(7, 1_200L);
        p.onTerminatorSent();
        p.onReleaseDeadline();
        p.onAnswerTimeout(3_000L);
        assertEquals(List.of("REQUEST 7", "RELEASE 7"), rec.calls);
        assertFalse(p.permitPlayed());
    }

    @Test
    public void quickTapWithoutAnyAnswerStillDetectsAServerDown() {
        FloorPress p = press();
        p.onKeyUp();
        p.onAnswerTimeout(3_000L);
        assertEquals(List.of("REQUEST 7", "RELEASE 7", "server-down 2000"), rec.calls);
    }

    @Test
    public void grantedButMicNeverReadyReleasesAtKeyUp() {
        FloorPress p = press();
        p.onGranted(7, 1_050L);
        assertFalse(p.onKeyUp());
        assertEquals(List.of("REQUEST 7", "RELEASE 7"), rec.calls);
    }

    @Test
    public void answersForAnotherRequestAreIgnored() {
        FloorPress p = press();
        p.onMicReady();
        assertFalse(p.onGranted(6, 1_050L));
        assertFalse(p.onDenied(8, 1, "busy"));
        assertEquals(List.of("REQUEST 7"), rec.calls);
    }

    @Test
    public void noTransmitBeforeTheGrantEvenWithTheMicReady() {
        FloorPress p = press();
        assertFalse(p.mayTransmit());
        p.onMicReady();
        assertFalse(p.mayTransmit()); // the mic captures, but nothing may go on the wire
        p.onGranted(7, 1_060L);
        assertTrue(p.mayTransmit());
    }

    @Test
    public void grantedButMicNotReadyMayNotTransmitYet() {
        FloorPress p = press();
        p.onGranted(7, 1_060L);
        assertFalse(p.mayTransmit()); // the beep has not played
        p.onMicReady();
        assertTrue(p.mayTransmit());
    }

    @Test
    public void deniedNoAnswerAndQuickTapNeverTransmit() {
        FloorPress denied = press();
        denied.onMicReady();
        denied.onDenied(7, 4, "busy");
        assertFalse(denied.mayTransmit());

        FloorPress silent = new FloorPress(8, 1_000L, rec);
        silent.onMicReady();
        silent.onAnswerTimeout(3_000L);
        assertFalse(silent.mayTransmit());

        FloorPress tap = new FloorPress(9, 1_000L, rec);
        tap.onMicReady();
        tap.onKeyUp();
        tap.onGranted(9, 1_100L); // the grant lands after the release
        assertFalse(tap.mayTransmit());
    }

    @Test
    public void transmitEndsWithTheKeyOrARevoke() {
        FloorPress up = press();
        up.onMicReady();
        up.onGranted(7, 1_050L);
        up.onKeyUp();
        assertFalse(up.mayTransmit());

        FloorPress revoked = new FloorPress(8, 1_000L, rec);
        revoked.onMicReady();
        revoked.onGranted(8, 1_050L);
        revoked.onRevoked("silence");
        assertFalse(revoked.mayTransmit());
    }
}
