package se.lublin.mumla.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Handler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.Constants;
import se.lublin.humla.IHumlaSession;
import se.lublin.humla.audio.RxEngineNative;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.R;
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
        assertFalse(service.speakerWarm);
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder()
                .setKind(Mumble.RustpttFloor.Kind.TAKEN).setSession(9).setSeq(2).build());
        assertTrue(service.remoteFloorTaken);
        assertTrue(service.speakerWarm);
    }

    @Test
    public void linkLossWhileTalkingStopsTxAndPlaysOneServerDownTone() {
        service.talking = true;
        service.synced = false;
        ptt.onConnectionEnding(false);
        assertFalse(service.talking);
        // The old mixer is about to be destroyed: a tone queued in it now would never be heard.
        assertEquals(List.of(), service.tones);
        ptt.onAudioReleased(false);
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
        ptt.onAudioReleased(false);
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    @Test
    public void pressStillWaitingForItsBeepCountsAsTalking() {
        ptt.mPendingPermitTx = true;
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased(false);
        assertFalse(ptt.mPendingPermitTx);
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    /** Even a press that will not be granted: the user wants to talk, not to listen. */
    @Test
    public void aPressStopsTheReplay() {
        service.synced = false;
        ptt.onTalkKeyDown();
        assertEquals(1, service.replayStops);
    }

    @Test
    public void linkLossWhileNotTalkingIsSilent() {
        loseLink(true);
        assertEquals(List.of(), service.tones);
    }

    /** Kicked, or the password was refused: it stays offline, and the locked screen is dark. */
    @Test
    public void aConnectionThatWillNotComeBackIsHeard() {
        loseLink(false);
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    @Test
    public void disconnectingByHandIsSilent() {
        ptt.onConnectionEnding(true);
        ptt.onAudioReleased(true);
        assertEquals(List.of(), service.tones);
    }

    @Test
    public void disconnectingByHandWhileTalkingIsSilent() {
        service.talking = true;
        service.synced = false;
        ptt.onConnectionEnding(true);
        ptt.onAudioReleased(true);
        assertFalse(service.talking);
        assertEquals(List.of(), service.tones);
        // Nor does the tone come with a later disconnect.
        loseLink(true);
        assertEquals(List.of(), service.tones);
    }

    @Test
    public void releaseWhileConnectedPlaysTheRogerTone() {
        service.talking = true;
        ptt.onTalkKeyUp();
        assertEquals(List.of(ROGER), service.tones);
    }

    @Test
    public void noAnswerWhileConnectedSaysTheLinkIsBeingChecked() {
        ptt.mFloorActions.serverDown(2_000L);
        assertEquals(List.of(SERVER_DOWN), service.tones);
        assertEquals(List.of(R.string.ptt_toast_checking_link), service.toasts);
        assertEquals(1, service.reconnectRequests);
    }

    @Test
    public void noAnswerBecauseTheConnectionIsGoneSaysReconnecting() {
        service.synced = false;
        ptt.mFloorActions.serverDown(2_000L);
        assertEquals(List.of(R.string.ptt_toast_server_down), service.toasts);
        assertEquals(1, service.reconnectRequests);
    }

    @Test
    public void failedCheckAnnouncesTheReconnectOnce() {
        ptt.mFloorActions.serverDown(2_000L);
        loseLink(true);
        assertEquals(List.of(SERVER_DOWN, SERVER_DOWN), service.tones);
        assertEquals(List.of(R.string.ptt_toast_checking_link, R.string.ptt_toast_server_down),
                service.toasts);
        loseLink(true);
        assertEquals(2, service.tones.size());
    }

    /** Kicked during the check: nothing reconnects. */
    @Test
    public void checkEndedWithoutAReconnectAnnouncesNone() {
        ptt.mFloorActions.serverDown(2_000L);
        loseLink(false);
        assertEquals(List.of(SERVER_DOWN, SERVER_DOWN), service.tones);
        assertEquals(List.of(R.string.ptt_toast_checking_link), service.toasts);
    }

    @Test
    public void connectionLostLongAfterACheckIsSilent() {
        ptt.mFloorActions.serverDown(2_000L);
        ptt.mLinkCheckMs = -60_000L; // the test clock stands at 0
        loseLink(true);
        assertEquals(List.of(SERVER_DOWN), service.tones);
    }

    /** Pressed again (a tap) during the check: its answer timeout comes after the link was given up. */
    @Test
    public void answerTimeoutAfterTheConnectionEndedIsSilent() {
        ptt.mFloorActions.serverDown(2_000L);
        FloorPress tap = tap();
        loseLink(true);
        assertEquals(List.of(SERVER_DOWN, SERVER_DOWN), service.tones);
        service.synced = false;
        ptt.onFloorAnswerTimeout(tap);
        assertEquals(List.of(SERVER_DOWN, SERVER_DOWN), service.tones);
        assertEquals(1, service.reconnectRequests);
    }

    /** A tap just before the link was given up is still told, once, that nobody heard it. */
    @Test
    public void unansweredTapWhenTheConnectionEndsPlaysOneTone() {
        FloorPress tap = tap();
        loseLink(true);
        ptt.onFloorAnswerTimeout(tap);
        assertEquals(List.of(SERVER_DOWN), service.tones);
        assertEquals(0, service.reconnectRequests);
    }

    @Test
    public void unansweredTapWhenDisconnectingByHandIsSilent() {
        FloorPress tap = tap();
        ptt.onConnectionEnding(true);
        ptt.onAudioReleased(true);
        ptt.onFloorAnswerTimeout(tap);
        assertEquals(List.of(), service.tones);
        assertEquals(0, service.reconnectRequests);
    }

    @Test
    public void unansweredTapWhileConnectedChecksTheLink() {
        ptt.onFloorAnswerTimeout(tap());
        assertEquals(List.of(SERVER_DOWN), service.tones);
        assertEquals(1, service.reconnectRequests);
    }

    /** Starting the mic cuts the speaker: while somebody is heard, it waits for the server's yes. */
    @Test
    public void aPressWhileSomebodyTalksArmsTheMicOnlyOnceGranted() {
        ptt.mPttHandler = new Handler(); // a stub: runs nothing, but lets a press start
        service.mActiveRemoteSpeakers.onTalkState(9, true, true);
        ptt.onTalkKeyDown();
        assertEquals(0, service.arms);
        answer(Mumble.RustpttFloor.Kind.DENIED, 1);
        assertEquals(0, service.arms);
        assertEquals(List.of(RxEngineNative.RX_LOCAL_TONE_BUSY), service.tones);
        ptt.onTalkKeyUp();

        ptt.onTalkKeyDown(); // the other one just finished: GRANTED
        answer(Mumble.RustpttFloor.Kind.GRANTED, 2);
        assertEquals(1, service.arms);
        assertTrue(ptt.mFloorPress.permitPlayed());
        ptt.onTalkKeyUp();

        ptt.onTalkKeyDown(); // released before the answer
        ptt.onTalkKeyUp();
        answer(Mumble.RustpttFloor.Kind.GRANTED, 3);
        assertEquals(1, service.arms);
    }

    @Test
    public void aPressInSilenceArmsTheMicAtOnce() {
        ptt.mPttHandler = new Handler();
        ptt.onTalkKeyDown();
        assertEquals(1, service.arms);
        answer(Mumble.RustpttFloor.Kind.GRANTED, 1);
        assertEquals(1, service.arms);
        assertTrue(ptt.mFloorPress.permitPlayed());
    }

    private void answer(Mumble.RustpttFloor.Kind kind, int requestId) {
        ptt.onFloorMessage(Mumble.RustpttFloor.newBuilder().setKind(kind).setRequestId(requestId).build());
    }

    /** Pressed and released, not answered yet. */
    private FloorPress tap() {
        FloorPress press = new FloorPress(1, 0L, ptt.mFloorActions);
        ptt.mFloorPress = press;
        ptt.onTalkKeyUp();
        return press;
    }

    private void loseLink(boolean reconnecting) {
        service.reconnecting = reconnecting;
        ptt.onConnectionEnding(false);
        ptt.onAudioReleased(false);
    }

    static final class FakeService extends MumlaService {
        final List<Integer> tones = new ArrayList<>();
        final List<Integer> toasts = new ArrayList<>();
        int reconnectRequests;
        int replayStops;
        boolean reconnecting;
        boolean synced = true;
        boolean talking;
        boolean remoteFloorTaken;
        boolean speakerWarm;
        int arms;

        FakeService() {
            mPttSoundManager = new PttSoundManager(this::playNativePttTone);
        }

        @Override public boolean playNativePttTone(int tone) {
            if (tone != RxEngineNative.RX_LOCAL_TONE_STOP) {
                tones.add(tone);
            }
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
        @Override public int armPttCapture(long pressNanos) { arms++; return 0; }
        @Override public void disarmPttCapture() { }
        @Override public void dropQueuedVoice() { }
        @Override public boolean sendRustpttFloor(Mumble.RustpttFloor msg) { return synced; }
        @Override public void reconnectNow() { reconnectRequests++; }
        @Override public boolean isReconnecting() { return reconnecting; }
        @Override void showFloorBusyToast(int message) { toasts.add(message); }
        @Override void showPttToast(int message) { toasts.add(message); }
        @Override public boolean isTalking() { return talking; }
        @Override void stopReplay() { replayStops++; }
        @Override public void setTalkingState(boolean on) { talking = on; }
        @Override public int getTransmitMode() { return Constants.TRANSMIT_PUSH_TO_TALK; }
        @Override public void onRemoteFloorTaken() { remoteFloorTaken = true; }
        @Override public boolean prewarmSpeaker(long holdMs) { return speakerWarm = true; }
    }
}
