package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import se.lublin.humla.Constants;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.protobuf.Mumble;

/**
 * The PTT paths while the connection breaks, on a real PttController (its thread is not started,
 * so everything runs inline) and a service whose connection the test cuts.
 */
public class PttControllerDisconnectTest {
    private final FakeService service = new FakeService();
    private final PttController ptt = service.mPtt;

    /** The server's IDLE for a shutdown arrives just as the connection is cut. */
    @Test
    public void floorStateAfterTheConnectionEndedIsIgnored() {
        service.synced = false;
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder()
                .setKind(Mumble.RustpttFloor.Kind.TAKEN).setSession(9).setSeq(1).build());
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder()
                .setKind(Mumble.RustpttFloor.Kind.IDLE).setSession(9).setSeq(2).build());
        assertFalse(service.remoteFloorTaken);
    }

    @Test
    public void floorTakenByAnotherWhileConnectedReachesTheLink() {
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder()
                .setKind(Mumble.RustpttFloor.Kind.TAKEN).setSession(3).setSeq(1).build());
        assertFalse(service.remoteFloorTaken); // ourselves
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder()
                .setKind(Mumble.RustpttFloor.Kind.TAKEN).setSession(9).setSeq(2).build());
        assertTrue(service.remoteFloorTaken);
    }

    static final class FakeService extends MumlaService {
        boolean synced = true;
        boolean talking;
        boolean remoteFloorTaken;

        @Override public int getSessionId() {
            if (!synced) {
                throw new IllegalStateException("not synchronized");
            }
            return 3;
        }
        /** Lags behind {@link #synced}, as the real state does until the main thread catches up. */
        @Override public boolean isConnected() { return true; }
        @Override public IHumlaSession HumlaSession() { return this; }
        @Override public boolean isSynchronized() { return synced; }
        @Override public boolean isConnectionEstablished() { return synced; }
        @Override public boolean isTalking() { return talking; }
        @Override public void setTalkingState(boolean on) { talking = on; }
        @Override public int getTransmitMode() { return Constants.TRANSMIT_PUSH_TO_TALK; }
        @Override public void onRemoteFloorTaken() { remoteFloorTaken = true; }
    }
}
