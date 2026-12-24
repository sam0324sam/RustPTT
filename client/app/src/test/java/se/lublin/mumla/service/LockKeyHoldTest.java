package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/** Whether Volume- (F4) is held long enough to lock. */
public class LockKeyHoldTest {
    private final KeyLogReplay h = new KeyLogReplay();

    private void press() {
        line("interceptKeyTq keycode=134 interactive=false");
        line("unipro.hotkey.p3.down");
    }

    private void line(String line) {
        h.play(List.of("0 " + line));
    }

    private boolean isFirmwareLongPressReal() {
        line("MSG_KEY_F4_LONG_PRESS_TIMEOUTmWakeUp =");
        return h.locked;
    }

    @Test
    public void aShortPressWithTheScreenOffDoesNotLock() {
        press();
        line("interceptKeyTq keycode=134 interactive=false");
        assertFalse(h.isTimingLock());
        assertFalse("the firmware reports it as long a second later", isFirmwareLongPressReal());
    }

    @Test
    public void aLongPressWithTheScreenOffLocksByOurOwnTimer() {
        press();
        assertTrue(h.isTimingLock());
        assertFalse("not twice", isFirmwareLongPressReal());
    }

    @Test
    public void withTheScreenOnTheFirmwareIsRight() {
        assertTrue("no key line seen yet", new LockKeyHoldTest().isFirmwareLongPressReal());
        press();
        line("interceptKeyTq keycode=134 interactive=false");
        line("interceptKeyTq keycode=134 interactive=true");
        assertFalse(h.isTimingLock());
        assertTrue(isFirmwareLongPressReal());
    }

    @Test
    public void aReleaseAfterTheScreenLitUpEndsThePress() {
        press();
        line("interceptKeyTq keycode=134 interactive=true");
        assertFalse(h.isTimingLock());
    }

    /** The press line of the key itself is lost, see {@link KeyLogReplayTest}. */
    @Test
    public void aPressKnownOnlyByItsOwnLineIsNotLongForTheFirmware() {
        line("interceptKeyTq keycode=134 interactive=true");
        line("interceptKeyTq keycode=131 interactive=false");
        line("unipro.hotkey.p3.down");
        assertTrue(h.isTimingLock());
        assertFalse(isFirmwareLongPressReal());
    }

    @Test
    public void aLostKeyReaderEndsThePress() {
        press();
        h.readerLost();
        assertFalse(h.isTimingLock());
    }
}
