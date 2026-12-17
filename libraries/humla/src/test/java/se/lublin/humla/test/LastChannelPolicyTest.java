package se.lublin.humla.test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.util.LastChannelPolicy;

public class LastChannelPolicyTest {

    @Test
    public void savesAnyValidChannelWhenNoAutoJoinPending() {
        assertTrue(LastChannelPolicy.shouldSave(0, LastChannelPolicy.NONE));
        assertTrue(LastChannelPolicy.shouldSave(7, LastChannelPolicy.NONE));
        assertFalse(LastChannelPolicy.shouldSave(-1, LastChannelPolicy.NONE));
    }

    @Test
    public void whilePendingOnlyTheAutoJoinTargetIsSaved() {
        // Server put us in ROOT on connect; a mute/GPS echo must not overwrite channel 7.
        assertFalse(LastChannelPolicy.shouldSave(0, 7));
        assertFalse(LastChannelPolicy.shouldSave(3, 7));
        assertTrue(LastChannelPolicy.shouldSave(7, 7));
    }

    @Test
    public void pendingRootTargetStillAllowsRoot() {
        assertTrue(LastChannelPolicy.shouldSave(0, 0));
        assertFalse(LastChannelPolicy.shouldSave(2, 0));
    }
}
