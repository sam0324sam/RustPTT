package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link StartupAutoConnector#isDue}: which "user disconnected" flag each path honours. */
public class StartupAutoConnectorTest {

    @Test
    public void activityPathIgnoresThePersistedFlag() {
        // A manual disconnect, then the app closed and reopened from the launcher: a new activity
        // has no manual disconnect of its own, so it connects, as on master.
        assertTrue(StartupAutoConnector.isDue(true, true, false, true, true));
    }

    @Test
    public void activityPathHonoursItsOwnManualDisconnect() {
        assertFalse(StartupAutoConnector.isDue(true, false, true, true, true));
        assertFalse(StartupAutoConnector.isDue(true, true, true, true, true));
    }

    @Test
    public void servicePathHonoursThePersistedFlag() {
        assertFalse(StartupAutoConnector.isDue(true, true, null, true, true));
        assertTrue(StartupAutoConnector.isDue(true, false, null, true, true));
    }

    @Test
    public void bothPathsStillNeedTheSettingIdleAndMic() {
        assertFalse(StartupAutoConnector.isDue(false, false, false, true, true));
        assertFalse(StartupAutoConnector.isDue(true, false, false, false, true));
        assertFalse(StartupAutoConnector.isDue(true, false, false, true, false));
        assertFalse(StartupAutoConnector.isDue(false, false, null, true, true));
        assertFalse(StartupAutoConnector.isDue(true, false, null, false, true));
        assertFalse(StartupAutoConnector.isDue(true, false, null, true, false));
    }

    @Test
    public void aRestartIsNotForWhatTheUserStoppedMeanwhile() {
        assertTrue(StartupAutoConnector.isRestartDue(false, true));
        assertFalse(StartupAutoConnector.isRestartDue(true, true));
        assertFalse("no microphone permission", StartupAutoConnector.isRestartDue(false, false));
    }
}
