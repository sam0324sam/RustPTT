package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.Constants;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.audio.RxEngineNative;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.audio.PttSoundManager;

/**
 * The PTT paths while the connection breaks, on a real PttController (its thread is not started,
 * so everything runs inline) and a service whose connection the test cuts.
 */
public class PttControllerDisconnectTest {
    private static final int SERVER_DOWN = RxEngineNative.RX_LOCAL_TONE_SERVER_DOWN;
    private static final int ROGER = RxEngineNative.RX_LOCAL_TONE_END;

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

    @Test
    public void linkLossWhileTalkingStopsTxAndPlaysOneServerDownTone() {
        service.talking = true;
        service.synced = false;
        ptt.onConnectionEnding(false);
        assertFalse(service.talking);
        // The old mixer is about to be destroyed: a tone queued in it now would never be heard.
        assertEquals(List.of(), service.tones);
        ptt.onAudioReleased();
        assertEquals(List.of(SERVER_DOWN), service.tones);
        ptt.onTalkKeyUp();
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    /** The link is dead, but the main thread has not handled it yet when the key goes up. */
    @Test
    public void releaseJustAfterTheLinkDiedPlaysNoRogerTone() {
        service.talking = true;
        service.synced = false;
        ptt.onTalkKeyUp();
        assertFalse(service.talking);
        assertEquals(List.of(), service.tones);
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased();
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    @Test
    public void pressStillWaitingForItsBeepCountsAsTalking() {
        ptt.mPendingPermitTx = true;
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased();
        assertFalse(ptt.mPendingPermitTx);
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    @Test
    public void linkLossWhileNotTalkingIsSilent() {
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased();
        assertEquals(List.of(), service.tones);
    }

    @Test
    public void disconnectingByHandWhileTalkingIsSilent() {
        service.talking = true;
        service.synced = false;
        ptt.onConnectionEnding(true);
        ptt.onAudioReleased();
        assertFalse(service.talking);
        assertEquals(List.of(), service.tones);
        // Nor does the tone come with a later disconnect.
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased();
        assertEquals(List.of(), service.tones);
    }

    @Test
    public void releaseWhileConnectedPlaysTheRogerTone() {
        service.talking = true;
        ptt.onTalkKeyUp();
        assertEquals(List.of(ROGER), service.tones);
    }

    static final class FakeService extends MumlaService {
        final List<Integer> tones = new ArrayList<>();
        boolean synced = true;
        boolean talking;
        boolean remoteFloorTaken;

        FakeService() {
            mPttSoundManager = new PttSoundManager(this::playNativePttTone);
        }

        @Override public boolean playNativePttTone(int tone) {
            tones.add(tone);
            return true;
        }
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
        @Override public void disarmPttCapture() { }
        @Override public boolean isTalking() { return talking; }
        @Override public void setTalkingState(boolean on) { talking = on; }
        @Override public int getTransmitMode() { return Constants.TRANSMIT_PUSH_TO_TALK; }
        @Override public void onRemoteFloorTaken() { remoteFloorTaken = true; }
    }
}
