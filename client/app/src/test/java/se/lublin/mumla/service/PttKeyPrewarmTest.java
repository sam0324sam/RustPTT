package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PttKeyPrewarmTest {
    private static final String KEY_LINE_SCREEN_OFF =
            "interceptKeyTq keycode=131 interactive=false keyguardActive=false policyFlags=2000000";
    private static final String KEY_LINE_SCREEN_ON =
            "interceptKeyTq keycode=131 interactive=true keyguardActive=false policyFlags=22000000";

    @Test
    public void recognisesOnlyThePttKeyLine() {
        assertEquals(131, PttKeyPrewarm.PTT_KEYCODE);
        assertTrue(PttKeyPrewarm.isPttKeyLine(KEY_LINE_SCREEN_OFF));
        assertTrue(PttKeyPrewarm.isPttKeyLine(KEY_LINE_SCREEN_ON));
        assertFalse(PttKeyPrewarm.isPttKeyLine(
                "interceptKeyTq keycode=1310 interactive=true keyguardActive=false policyFlags=0"));
        assertFalse(PttKeyPrewarm.isPttKeyLine(
                "interceptKeyTq keycode=24 interactive=false keyguardActive=false policyFlags=0"));
        assertFalse(PttKeyPrewarm.isPttKeyLine("unipro.hotkey.ptt.down"));
        assertFalse(PttKeyPrewarm.isPttKeyLine(null));
    }

    @Test
    public void keyLineWhileIdlePrewarmsAndThePressReportsTheLead() {
        PttKeyPrewarm p = new PttKeyPrewarm();
        assertTrue(p.onKeyLine(false, 10_000L));
        assertEquals(47L, p.onPress(10_047L));
        // The timeout firing afterwards finds nothing to undo.
        assertFalse(p.onTimeout(10_150L));
    }

    @Test
    public void keyLineWhilePressedIsTheKeyUpAndIsIgnored() {
        PttKeyPrewarm p = new PttKeyPrewarm();
        assertFalse(p.onKeyLine(true, 10_000L));
        assertEquals(-1L, p.onPress(10_010L));
    }

    @Test
    public void keyUpLineReadJustAfterTheReleaseIsIgnored() {
        PttKeyPrewarm p = new PttKeyPrewarm();
        p.onRelease(10_000L);
        assertFalse(p.onKeyLine(false, 10_000L + PttKeyPrewarm.AFTER_RELEASE_GUARD_MS - 1));
        assertTrue(p.onKeyLine(false, 10_000L + PttKeyPrewarm.AFTER_RELEASE_GUARD_MS));
    }

    @Test
    public void unconfirmedPrewarmLapsesAfterTheTimeout() {
        PttKeyPrewarm p = new PttKeyPrewarm();
        assertTrue(p.onKeyLine(false, 0L));
        assertFalse(p.onTimeout(PttKeyPrewarm.PREWARM_TIMEOUT_MS - 1));
        assertTrue(p.onTimeout(PttKeyPrewarm.PREWARM_TIMEOUT_MS));
        assertFalse(p.onTimeout(PttKeyPrewarm.PREWARM_TIMEOUT_MS + 10));
        // A press after the lapse is a plain cold press.
        assertEquals(-1L, p.onPress(PttKeyPrewarm.PREWARM_TIMEOUT_MS + 20));
    }

    @Test
    public void aRepeatedLineDuringAPrewarmDoesNotRestartIt() {
        PttKeyPrewarm p = new PttKeyPrewarm();
        assertTrue(p.onKeyLine(false, 0L));
        assertFalse(p.onKeyLine(false, 30L));
        assertEquals(60L, p.onPress(60L));
    }

    @Test
    public void timeoutIsShort() {
        assertTrue(PttKeyPrewarm.PREWARM_TIMEOUT_MS <= 200L);
    }
}
