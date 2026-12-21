package se.lublin.humla.audio;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MicWarmWindowTest {
    private static final long W = MicWarmWindow.WINDOW_MS;

    @Test
    public void windowIsTenSeconds() {
        assertTrue(W == 10_000L);
    }

    @Test
    public void noActivityMeansColdAndTheMicMaySuspend() {
        MicWarmWindow w = new MicWarmWindow();
        assertFalse(w.isWarm(1_000L));
        assertTrue(w.mayCool(1_000L));
    }

    @Test
    public void ownReleaseKeepsTheMicWarmUntilTheWindowEnds() {
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(1_000L);
        assertTrue(w.isWarm(1_000L));
        assertFalse(w.mayCool(1_000L + W - 1));
        assertTrue(w.isWarm(1_000L + W - 1));
        assertFalse(w.isWarm(1_000L + W));
        assertTrue(w.mayCool(1_000L + W));
        // Expired windows stay expired: a later check does not revive them.
        assertFalse(w.isWarm(1_000L + W + 1));
    }

    @Test
    public void aSecondReleaseRestartsTheWindow() {
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(0L);
        w.onLocalRelease(8_000L);
        assertTrue(w.isWarm(8_000L + W - 1));
        assertFalse(w.mayCool(12_000L));
        assertTrue(w.mayCool(8_000L + W));
    }

    @Test
    public void pressInsideTheWindowFindsTheMicWarm() {
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(0L);
        // Reply press 3 s later: the mic never suspended, so no mic start is needed.
        assertTrue(w.isWarm(3_000L));
        w.onLocalPress();
        assertTrue(w.isWarm(3_000L));
    }

    @Test
    public void pressOutsideTheWindowFindsTheMicCold() {
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(0L);
        assertTrue(w.mayCool(W + 5_000L));
        assertFalse(w.isWarm(W + 5_000L));
    }

    @Test
    public void remoteEndWithAWarmMicRestartsTheWindowAtOnce() {
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(0L);
        w.onRemoteSpurtStart(5_000L);
        assertTrue(w.onRemoteSpurtEnd(6_000L));
        assertFalse(w.isAwaitingDrain());
        assertTrue(w.isWarm(6_000L + W - 1));
        // Nothing to start: a drain afterwards changes nothing.
        assertFalse(w.onOutputDrained(6_200L));
    }

    @Test
    public void remoteEndWithAColdMicWaitsForTheSpeakerToDrain() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        assertFalse(w.onRemoteSpurtEnd(1_000L));
        // The roger beep and tail are still playing: the mic must not start yet.
        assertTrue(w.isAwaitingDrain());
        assertFalse(w.isWarm(1_000L));
        // ...and a running mic must not cool either: its stop would cut that tail.
        assertFalse(w.mayCool(1_100L));
        // Speaker quiet: start the mic now, window from here.
        assertTrue(w.onOutputDrained(1_400L));
        assertFalse(w.isAwaitingDrain());
        assertTrue(w.mayStartForWindow(1_405L));
        assertTrue(w.isWarm(1_400L + W - 1));
        assertFalse(w.isWarm(1_400L + W));
    }

    @Test
    public void aDrainOnlyStartsTheMicOnce() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        assertTrue(w.onOutputDrained(300L));
        assertFalse(w.onOutputDrained(400L));
    }

    @Test
    public void aDrainWithoutARemoteEndStartsNothing() {
        MicWarmWindow w = new MicWarmWindow();
        // e.g. our own release tone or a primed track stopping
        assertFalse(w.onOutputDrained(500L));
        assertFalse(w.isWarm(500L));
    }

    @Test
    public void aNewRemoteSpurtBeforeTheDrainCancelsTheMicStart() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        w.onRemoteSpurtStart(100L);
        assertFalse(w.isAwaitingDrain());
        assertFalse(w.onOutputDrained(300L));
        // When that spurt ends the wait starts over.
        assertFalse(w.onRemoteSpurtEnd(2_000L));
        assertTrue(w.onOutputDrained(2_300L));
    }

    @Test
    public void ownPressBeforeTheDrainCancelsTheMicStart() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        w.onLocalPress();
        assertFalse(w.onOutputDrained(300L));
    }

    @Test
    public void remoteSpeechBetweenTheWakeAndTheMicStartKeepsTheMicOff() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        assertTrue(w.onOutputDrained(300L));
        w.onRemoteSpurtStart(305L);
        assertFalse(w.mayStartForWindow(310L));
        // The refusal ended the window.
        assertFalse(w.isWarm(310L));
    }

    @Test
    public void aWakeAfterTheWindowRanOutDoesNotStartTheMic() {
        MicWarmWindow w = new MicWarmWindow(1_000L);
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        assertTrue(w.onOutputDrained(100L));
        assertFalse(w.mayStartForWindow(1_100L));
    }

    @Test
    public void ownReleaseReplacesAPendingRemoteDrainWait() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(0L);
        w.onLocalRelease(100L);
        assertFalse(w.isAwaitingDrain());
        assertTrue(w.isWarm(100L + W - 1));
    }

    @Test
    public void theWindowNeverCoolsTheMicDuringRemoteSpeech() {
        // Review case: our release starts the window; the reply starts at 5 s and lasts 6 s.
        MicWarmWindow w = new MicWarmWindow();
        w.onLocalRelease(0L);
        w.onRemoteSpurtStart(5_000L);
        assertFalse(w.mayCool(W + 400L)); // expired, but the reply is still playing
        assertFalse(w.mayCool(10_900L));
        // The reply ends with the window already over: the mic waits for the drain...
        assertFalse(w.onRemoteSpurtEnd(11_000L));
        assertFalse(w.mayCool(11_100L));
        // ...then the drain restarts the window as usual, and only its expiry cools the mic.
        assertTrue(w.onOutputDrained(11_300L));
        assertFalse(w.mayCool(11_300L + W - 1));
        assertTrue(w.mayCool(11_300L + W));
    }

    @Test
    public void aThirdSpeakerInsideAListenOnlyWindowKeepsTheMicUntilTheyAreDone() {
        MicWarmWindow w = new MicWarmWindow();
        w.onRemoteSpurtStart(0L);
        w.onRemoteSpurtEnd(1_000L);
        assertTrue(w.onOutputDrained(1_300L)); // window 1.3 s .. 11.3 s
        w.onRemoteSpurtStart(9_000L);           // someone else talks past the window
        assertFalse(w.mayCool(12_000L));
        assertFalse(w.onRemoteSpurtEnd(14_000L)); // window over: wait for the drain
        assertFalse(w.mayCool(14_100L));
    }

    @Test
    public void aLostSpurtEndCannotKeepTheMicOnForever() {
        MicWarmWindow w = new MicWarmWindow(1_000L);
        w.onLocalRelease(0L);
        w.onRemoteSpurtStart(500L);
        assertFalse(w.mayCool(500L + MicWarmWindow.MAX_REMOTE_SPURT_HOLD_MS - 1));
        assertTrue(w.mayCool(500L + MicWarmWindow.MAX_REMOTE_SPURT_HOLD_MS));
    }

    @Test
    public void aLostDrainCannotKeepTheMicOnForever() {
        MicWarmWindow w = new MicWarmWindow(1_000L);
        w.onLocalRelease(0L);
        w.onRemoteSpurtStart(500L);
        assertFalse(w.onRemoteSpurtEnd(2_000L));
        assertFalse(w.mayCool(2_000L + MicWarmWindow.MAX_DRAIN_HOLD_MS - 1));
        assertTrue(w.mayCool(2_000L + MicWarmWindow.MAX_DRAIN_HOLD_MS));
    }
}
