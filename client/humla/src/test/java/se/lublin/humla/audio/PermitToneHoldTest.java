package se.lublin.humla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link PermitToneHold}: the held permit tone plays once, on GRANTED and mic ready. */
public class PermitToneHoldTest {

    @Test
    public void warmMicPlaysOnTheGrant() {
        PermitToneHold h = new PermitToneHold();
        h.arm(false);
        assertEquals(PermitToneHold.Release.PLAY, h.onGranted());
        assertFalse(h.isPending());
        assertEquals(PermitToneHold.Release.GONE, h.onGranted()); // never twice
    }

    @Test
    public void startingMicPlaysOnWhicheverComesLast() {
        PermitToneHold grantFirst = new PermitToneHold();
        grantFirst.arm(true);
        assertEquals(PermitToneHold.Release.LATER, grantFirst.onGranted());
        assertTrue(grantFirst.onMicReady());

        PermitToneHold micFirst = new PermitToneHold();
        micFirst.arm(true);
        assertFalse(micFirst.onMicReady());
        assertEquals(PermitToneHold.Release.PLAY, micFirst.onGranted());
        assertFalse(micFirst.onMicReady());
    }

    /**
     * The hold lives apart from other tones: nothing but {@link PermitToneHold#cancel} (the end
     * of the press) can drop it, so another tone or a STOP during the GRANTED wait cannot.
     */
    @Test
    public void onlyTheEndOfThePressDropsTheTone() {
        PermitToneHold h = new PermitToneHold();
        h.arm(true);
        assertTrue(h.isPending());
        h.cancel();
        assertFalse(h.onMicReady());
        assertEquals(PermitToneHold.Release.GONE, h.onGranted());
    }

    @Test
    public void aNewPressReArmsAfterACancel() {
        PermitToneHold h = new PermitToneHold();
        h.arm(false);
        h.cancel();
        h.arm(false);
        assertEquals(PermitToneHold.Release.PLAY, h.onGranted());
    }
}
