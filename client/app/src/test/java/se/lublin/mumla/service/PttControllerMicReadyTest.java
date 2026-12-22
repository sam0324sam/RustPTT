package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.protocol.AudioHandler;

/**
 * {@link PttController#micReadyAtArm}: a press whose mic is already warm when it starts must
 * count the mic as ready, because the arm's own mic-ready callback ran before the press existed.
 */
public class PttControllerMicReadyTest {

    @Test
    public void warmMicArmIsReadyAtOnce() {
        int warm = AudioHandler.ARM_GATED | AudioHandler.ARM_NATIVE_TONE | AudioHandler.ARM_MIC_READY;
        assertTrue(PttController.micReadyAtArm(warm));
    }

    @Test
    public void coldGatedArmWaitsForTheFirstFrame() {
        assertFalse(PttController.micReadyAtArm(AudioHandler.ARM_GATED | AudioHandler.ARM_NATIVE_TONE));
    }

    @Test
    public void ungatedArmNeedsNoWarmUp() {
        assertTrue(PttController.micReadyAtArm(AudioHandler.ARM_NATIVE_TONE));
        assertTrue(PttController.micReadyAtArm(0));
    }
}
