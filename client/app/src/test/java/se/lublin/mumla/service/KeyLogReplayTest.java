package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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

    /** Waking up, the radio logs the first press late, so the second seems to come after 78 ms. */
    @Test
    public void fiveQuickPressesUnlockThoughTheFirstIsLoggedLate() {
        assertEquals(List.of("638 unlock"), lockedRadio().play("unlock-5-waking").thenNothing().actions);
    }

    /** Not recorded: the same presses if the radio had stayed dark, as it does now. */
    @Test
    public void fiveQuickPressesUnlockInTheDarkThoughTheFirstIsLoggedLate() {
        assertEquals(List.of("638 unlock"), lockedRadio().play(wakingInTheDark()).thenNothing().actions);
        assertEquals(List.of("638 unlock"),
                lockedRadio().logdHoldsRepeats().play(wakingInTheDark()).thenNothing().actions);
    }

    /** Not recorded: the last press of the two above left out. */
    @Test
    public void fourPressesDoNotThoughTheFirstIsLoggedLate() {
        List<String> lit = KeyLogReplay.read("unlock-5-waking");
        assertEquals(List.of(), lockedRadio().play(lit.subList(0, lit.size() - 3)).thenNothing().actions);
        List<String> dark = wakingInTheDark();
        assertEquals(List.of(), lockedRadio().play(dark.subList(0, dark.size() - 2)).thenNothing().actions);
    }

    /** Not recorded: with the screen on all along, a second press after 78 ms is a bounce as before. */
    @Test
    public void withTheScreenOnOnlyTheTimeBetweenPressesCounts() {
        List<String> lit = new ArrayList<>();
        for (String line : KeyLogReplay.read("unlock-5-waking")) {
            lit.add(line.replace("interactive=false", "interactive=true"));
        }
        lit.add(1, "0 @key 20 down");
        assertEquals(List.of(), lockedRadio().play(lit).thenNothing().actions);
        lit.add("838 @key 20 down");
        assertEquals(List.of("838 unlock"), lockedRadio().play(lit).thenNothing().actions);
    }

    /** Not recorded: the contact of every press opens again for a moment. */
    @Test
    public void bouncesAreNoPresses() {
        for (int bounceMs : new int[]{1, 5, 14}) {
            for (String recording : List.of("unlock-4-dark", "unlock-5-dark")) {
                List<String> lines = new ArrayList<>();
                List<String> recorded = KeyLogReplay.read(recording);
                for (int i = 0; i < recorded.size(); i++) {
                    lines.add(recorded.get(i));
                    if (i % 2 == 0) {
                        lines.add(moved(recorded.get(i), bounceMs));
                        lines.add(moved(recorded.get(i), 2 * bounceMs));
                    }
                }
                assertEquals(recording + ", " + bounceMs + " ms",
                        recording.equals("unlock-4-dark") ? List.of() : List.of("unlock"),
                        lockedRadio().play(lines).thenNothing().what());
            }
        }
    }

    /** Not recorded: one press now and then, each logged late as the radio wakes up for it. */
    @Test
    public void pressesNowAndThenDoNotAddUp() {
        List<String> lines = new ArrayList<>();
        String press = KeyLogReplay.read("unlock-4-dark").get(0);
        for (int i = 0; i < 20; i++) {
            lines.add(moved(press, i * 900));
            lines.add(moved(press, i * 900 + 10));
        }
        assertEquals(List.of(), lockedRadio().play(lines).thenNothing().actions);
    }

    private static List<String> wakingInTheDark() {
        List<String> lines = new ArrayList<>();
        for (String line : KeyLogReplay.read("unlock-5-waking")) {
            if (line.contains("@key")) continue;
            lines.add(line.replace("interactive=true", "interactive=false"));
        }
        lines.add(3, moved(lines.get(0), 188)); // the line that logd dropped
        return lines;
    }

    private static String moved(String line, int ms) {
        int space = line.indexOf(' ');
        return Integer.parseInt(line.substring(0, space)) + ms + line.substring(space);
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
        List<String> held = new ArrayList<>(KeyLogReplay.read("volume-down-tap-dark"));
        String release = held.remove(2);
        held.add(release.replaceFirst("^\\d+", "1500"));
        assertEquals(List.of("1000 lock"), radio().play(held).thenNothing().actions);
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
