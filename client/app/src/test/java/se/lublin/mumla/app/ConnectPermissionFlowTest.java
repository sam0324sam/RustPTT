package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import se.lublin.mumla.app.ConnectPermissionFlow.State;
import se.lublin.mumla.app.ConnectPermissionFlow.Step;

public class ConnectPermissionFlowTest {
    private static final int O = 27;   // Android 8.1 (G393)
    private static final int Q = 29;
    private static final int T = 33;

    @Test
    public void microphoneFirstAndAlways() {
        assertEquals(Step.RECORD_AUDIO, ConnectPermissionFlow.next(
                new State(T, false, true, true, true, true, true, true)));
    }

    @Test
    public void notificationsOnlyOnAndroid13AndOnce() {
        assertEquals(Step.POST_NOTIFICATIONS, ConnectPermissionFlow.next(
                new State(T, true, false, false, true, true, true, true)));
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(T, true, false, true, true, true, true, true)));
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(Q, true, false, false, true, true, true, true)));
    }

    @Test
    public void locationOncePerActivity() {
        assertEquals(Step.LOCATION, ConnectPermissionFlow.next(
                new State(O, true, false, false, false, false, false, false)));
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(O, true, false, false, false, true, false, false)));
    }

    @Test
    public void backgroundLocationAfterForegroundOnAndroid10() {
        assertEquals(Step.BACKGROUND_LOCATION, ConnectPermissionFlow.next(
                new State(Q, true, false, false, true, false, false, false)));
        // Not before foreground location is granted, and never twice.
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(Q, true, false, false, false, true, false, false)));
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(Q, true, false, false, true, true, false, true)));
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(Q, true, false, false, true, true, true, false)));
        // Android 8.1 has no background location permission.
        assertEquals(Step.READY, ConnectPermissionFlow.next(
                new State(O, true, false, false, true, true, false, false)));
    }
}
