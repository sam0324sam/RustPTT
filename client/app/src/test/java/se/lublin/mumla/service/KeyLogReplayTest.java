package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Key logs recorded on a G393, from the raw lines to what the radio does. */
public class KeyLogReplayTest {
    private static KeyLogReplay radio() {
        return new KeyLogReplay();
    }

    private static KeyLogReplay lockedRadio() {
        return new KeyLogReplay().locked();
    }

    // Unlocking

    @Test
    public void fiveQuickPressesUnlock() {
        assertEquals(List.of("699 unlock"), lockedRadio().play("unlock-5-dark").thenNothing().actions);
    }

    @Test
    public void fourPressesDoNot() {
        assertEquals(List.of(), lockedRadio().play("unlock-4-dark").thenNothing().actions);
    }

    /** The second press then comes only 109 ms after the first was handled: no bounce. */
    @Test
    public void fiveQuickPressesUnlockThoughTheFirstIsHandledLate() {
        assertEquals(List.of("unlock"),
                lockedRadio().mainThreadBusyFor(60).play("unlock-5-dark").thenNothing().what());
    }

    /** The key lines of all presses are the same: only our own lines between them get them through. */
    @Test
    public void fiveQuickPressesUnlockThoughLogdHoldsRepeatsBack() {
        assertEquals(List.of("699 unlock"),
                lockedRadio().logdHoldsRepeats().play("unlock-5-dark").thenNothing().actions);
        assertEquals("without our lines", List.of(),
                lockedRadio().logdHoldsRepeats().withoutOwnLines().play("unlock-5-dark").thenNothing().actions);
    }

    /**
     * The one recorded failure. Waking up, the radio logs the first press late, so the second seems to
     * come after 78 ms and counts as a bounce of the first (under 120 ms).
     */
    @Ignore("Known gap: a first press that is logged late swallows the second")
    @Test
    public void fiveQuickPressesUnlockThoughTheFirstIsLoggedLate() {
        assertEquals(List.of("638 unlock"), lockedRadio().play("unlock-5-waking").thenNothing().actions);
    }

    // Volume

    @Test
    public void volumeDownTwiceIsOneStep() {
        assertEquals(List.of("519 volume -1"), lockedRadio().play("volume-down-twice-dark").thenNothing().actions);
    }

    /** The second "p3.down" then comes half a second late, with the firmware's next message. */
    @Test
    public void volumeDownTwiceIsOneStepThoughLogdHoldsRepeatsBack() {
        assertEquals(List.of("519 volume -1"),
                lockedRadio().logdHoldsRepeats().play("volume-down-twice-dark").thenNothing().actions);
    }

    @Test
    public void volumeUpTwiceIsOneStep() {
        assertEquals(List.of("728 volume +1"),
                lockedRadio().logdHoldsRepeats().play("volume-up-twice-dark").thenNothing().actions);
    }

    // Locking

    @Test
    public void holdingVolumeDownLocksOnce() {
        assertEquals(List.of("1001 lock"), radio().play("volume-down-held-lit").thenNothing().actions);
    }

    /** The firmware reports a long press for it all the same. */
    @Test
    public void aTapOfVolumeDownWithTheScreenOffDoesNotLock() {
        assertEquals(List.of(), radio().play("volume-down-tap-dark").thenNothing().actions);
    }

    /** Not recorded: the tap above with its release moved to 1.5 s. */
    @Test
    public void holdingVolumeDownWithTheScreenOffLocks() {
        assertEquals(List.of("1000 lock"),
                radio().play(releasedAt("volume-down-tap-dark", 1_500)).thenNothing().actions);
    }

    // Replaying the last talk. No replay was recorded yet: these are the presses above, released later.

    @Test
    public void holdingVolumeDownOnTheLockedRadioReplaysOnce() {
        for (int release : new int[] {700, 1_500, 4_000, 8_000}) {
            List<String> held = releasedAt("volume-down-tap-dark", release);
            assertEquals("released at " + release, List.of("600 replay"),
                    lockedRadio().play(held).thenNothing().actions);
            assertEquals("released at " + release + ", logd holds repeats back", List.of("600 replay"),
                    lockedRadio().logdHoldsRepeats().play(held).thenNothing().actions);
        }
    }

    /** As recorded. */
    @Test
    public void aTapOfVolumeDownOnTheLockedRadioDoesNothing() {
        assertEquals(List.of(), lockedRadio().play("volume-down-tap-dark").thenNothing().actions);
        assertEquals(List.of(),
                lockedRadio().mainThreadBusyFor(900).play("volume-down-tap-dark").thenNothing().actions);
    }

    /** Locking turns the screen off, so the release looks just like a press of the locked radio. */
    @Test
    public void theHoldThatLocksDoesNotReplay() {
        for (int release : new int[] {1_500, 4_000, 8_000}) {
            assertEquals("screen on, released at " + release, List.of("1001 lock"),
                    radio().play(releasedAt("volume-down-held-lit", release)).thenNothing().actions);
            assertEquals("screen off, released at " + release, List.of("1000 lock"),
                    radio().play(releasedAt("volume-down-tap-dark", release)).thenNothing().actions);
        }
    }

    @Test
    public void aReplayLeavesTheNextKeysAlone() {
        KeyLogReplay radio = lockedRadio().play(releasedAt("volume-down-tap-dark", 1_500)).thenNothing();
        radio.play("volume-down-twice-dark").thenNothing().play("unlock-5-dark").thenNothing();
        assertEquals(List.of("replay", "volume -1", "unlock"), radio.what());
    }

    /** The recording with its last Volume- line, the release, moved to {@code ms}. */
    private static List<String> releasedAt(String recording, int ms) {
        List<String> lines = new ArrayList<>(KeyLogReplay.read(recording));
        int release = lines.size() - 1;
        while (!lines.get(release).contains("keycode=134")) release--;
        String line = lines.remove(release);
        int at = 0;
        while (at < lines.size() && Integer.parseInt(lines.get(at).split(" ")[0]) <= ms) at++;
        lines.add(at, line.replaceFirst("^\\d+", String.valueOf(ms)));
        return lines;
    }

    // PTT

    @Test
    public void pttWithTheScreenOnFollowsTheFirmware() {
        assertEquals(List.of("34 PTT down", "867 PTT up"), radio().play("ptt-lit").thenNothing().actions);
    }

    /** No "ptt.up" is logged. */
    @Test
    public void pttWithTheScreenOffEndsAtTheReleaseLine() {
        for (KeyLogReplay radio : List.of(radio(), lockedRadio(), lockedRadio().logdHoldsRepeats())) {
            assertEquals(List.of("8 PTT down", "2228 PTT up"), radio.play("ptt-dark").thenNothing().actions);
        }
    }

    @Test
    public void pttEndsWhenTheLogIsLost() {
        List<String> pressed = KeyLogReplay.read("ptt-dark").subList(0, 2);
        assertEquals(List.of("8 PTT down", "8 PTT up"), radio().play(pressed).readerLost().actions);
    }

    // Power key

    /** The backlight comes on about a second after the press, the broadcast after 2.5 s. */
    @Test
    public void thePowerKeyDoesNotLightTheLockedRadioThoughTheBroadcastIsLate() {
        KeyLogReplay radio = lockedRadio().play("power-dark-slow-broadcast").thenNothing();
        assertEquals(List.of("20 screen off"), radio.actions);
        assertTrue(radio.locked);
    }

    @Test
    public void thePowerKeyWorksWhenNotLocked() {
        assertEquals(List.of(), radio().play("power-dark-slow-broadcast").thenNothing().actions);
    }
}
