package se.lublin.mumla.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.ConnectionState;
import se.lublin.mumla.servers.ServerConfigFileManager;

public class ServerConfigSyncTest {
    private String fingerprint;
    private int syncs;
    private boolean nextChanged;
    private long defaultServer;
    private long defaultServerAfterSync;
    private final List<ServerConfigSync.Change> events = new ArrayList<>();
    private ServerConfigSync sync;

    @Before
    public void setUp() {
        fingerprint = "f|1|10";
        syncs = 0;
        nextChanged = false;
        defaultServer = 1;
        defaultServerAfterSync = 1;
        events.clear();
        sync = new ServerConfigSync(() -> fingerprint, () -> {
            syncs++;
            defaultServer = defaultServerAfterSync;
            return new ServerConfigFileManager.SyncReport(ServerConfigFileManager.SyncReport.Status.OK,
                    0, 0, nextChanged);
        }, () -> defaultServer, Runnable::run);
        sync.addListener(events::add);
    }

    @Test
    public void unchangedFileIsSyncedOnce() {
        assertNotNull(sync.syncBlocking(false));
        assertNull(sync.syncBlocking(false));
        assertEquals(1, syncs);
    }

    @Test
    public void changedFingerprintSyncsAgain() {
        sync.syncBlocking(false);
        fingerprint = "f|2|10";
        assertNotNull(sync.syncBlocking(false));
        assertEquals(2, syncs);
    }

    @Test
    public void forceSyncsAnUnchangedFile() {
        sync.syncBlocking(false);
        assertNotNull(sync.syncBlocking(true));
        assertEquals(2, syncs);
    }

    @Test
    public void missingFileIsAlwaysSynced() {
        fingerprint = null;
        sync.syncBlocking(false);
        sync.syncBlocking(false);
        assertEquals(2, syncs);
    }

    @Test
    public void noEventWithoutChange() {
        sync.syncBlocking(true);
        assertTrue(events.isEmpty());
    }

    @Test
    public void oneEventPerChangeWithTheNewDefault() {
        nextChanged = true;
        defaultServerAfterSync = 7;
        sync.syncBlocking(true);
        assertEquals(1, events.size());
        assertTrue(events.get(0).defaultServerChanged());
        assertEquals(7, events.get(0).defaultServerId());
    }

    @Test
    public void changeWithSameDefaultIsStillReported() {
        nextChanged = true;
        sync.syncBlocking(true);
        assertEquals(1, events.size());
        assertFalse(events.get(0).defaultServerChanged());
    }

    @Test
    public void removedListenerGetsNothing() {
        ServerConfigSync.Listener l = c -> { throw new AssertionError("removed listener called"); };
        sync.addListener(l);
        sync.removeListener(l);
        nextChanged = true;
        sync.syncBlocking(true);
        assertEquals(1, events.size());
    }

    @Test
    public void reconnectDecision() {
        assertEquals(ServerConfigSync.Action.CONNECT, ServerConfigSync.reconnectAction(ConnectionState.DISCONNECTED, false));
        assertEquals(ServerConfigSync.Action.RECONNECT, ServerConfigSync.reconnectAction(ConnectionState.CONNECTED, false));
        assertEquals(ServerConfigSync.Action.NONE, ServerConfigSync.reconnectAction(null, false));
    }

    @Test
    public void anAttemptOrALostConnectionStartsOverWithTheNewConfig() {
        assertEquals("connecting to the old address", ServerConfigSync.Action.RESTART,
                ServerConfigSync.reconnectAction(ConnectionState.CONNECTING, false));
        assertEquals("waiting to retry, or stopped by a wrong password", ServerConfigSync.Action.RESTART,
                ServerConfigSync.reconnectAction(ConnectionState.CONNECTION_LOST, false));
    }

    @Test
    public void aConfigChangeNeverRevivesWhatTheUserStopped() {
        for (ConnectionState state : ConnectionState.values()) {
            assertEquals(state.name(), ServerConfigSync.Action.NONE, ServerConfigSync.reconnectAction(state, true));
        }
    }
}
