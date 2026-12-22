package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;


public class LastChannelStoreTest {

    @Test
    public void savesAnyValidChannelWhenNoAutoJoinPending() {
        assertTrue(LastChannelStore.shouldSave(0, LastChannelStore.NONE));
        assertTrue(LastChannelStore.shouldSave(7, LastChannelStore.NONE));
        assertFalse(LastChannelStore.shouldSave(-1, LastChannelStore.NONE));
    }

    @Test
    public void whilePendingOnlyTheAutoJoinTargetIsSaved() {
        // Server put us in ROOT on connect; a mute/GPS echo must not overwrite channel 7.
        assertFalse(LastChannelStore.shouldSave(0, 7));
        assertFalse(LastChannelStore.shouldSave(3, 7));
        assertTrue(LastChannelStore.shouldSave(7, 7));
    }

    @Test
    public void pendingRootTargetStillAllowsRoot() {
        assertTrue(LastChannelStore.shouldSave(0, 0));
        assertFalse(LastChannelStore.shouldSave(2, 0));
    }

    @Test
    public void keyFormatIsTheOneHumlaUsed() {
        se.lublin.humla.model.Server s = new se.lublin.humla.model.Server(1, "n", "ski.example.com", 64740, "u", "");
        assertEquals("last_chan_ski.example.com_64740", LastChannelStore.key(s));
        assertEquals("last_chan_default", LastChannelStore.key(null));
        String[] seeds = LastChannelStore.seedKeys(s);
        assertEquals("last_chan_ski.example.com_64740", seeds[0]);
        assertEquals("last_chan_ski.example.com_" + se.lublin.humla.Constants.DEFAULT_PORT, seeds[1]);
        assertEquals("last_chan_ski.example.com_0", seeds[2]);
    }
}
