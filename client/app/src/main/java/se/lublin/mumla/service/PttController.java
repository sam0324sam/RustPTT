/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.service;

import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

import java.util.concurrent.TimeUnit;

import se.lublin.humla.Constants;
import se.lublin.humla.HumlaService;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.mumla.R;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * The walkie-talkie PTT state machine, moved out of {@link MumlaService} unchanged: the
 * MumlaPtt thread, the press state (floor request, permit tone, TX gate, TOT, key pre-warm)
 * and the press/release/cleanup paths. It calls back into the service for the audio, LED,
 * floor and connection state; the service's PTT entry points delegate here.
 */
final class PttController {
    private static final String TAG = MumlaService.class.getName();

    /** Set once by the constructor; not final only because the field lambdas below read it. */
    private MumlaService s;

    /**
     * The PTT state machine runs here, not on the main looper: a screen wake or a busy UI can
     * block the main thread for ~100 ms right when a press is granted and its TX gate opens.
     * Owns mPendingPermitTx, the permit gate times, the floor press, the debouncer
     * decisions, the key pre-warm state and the PTT timers (TOT, gate fallback).
     */
    HandlerThread mPttThread;
    Handler mPttHandler;

    private boolean mPttWatchdogHeld = false;

    /** Speculative speaker pre-warm on the system's PTT key log line; main thread only. */
    private final PttKeyPrewarm mPttKeyPrewarm = new PttKeyPrewarm();
    private final Runnable mPttKeyPrewarmTimeout = () -> {
        if (mPttKeyPrewarm.onTimeout(SystemClock.elapsedRealtime())) {
            Log.i("MumlaPttDiag", "key pre-warm lapsed: no PTT press within "
                    + PttKeyPrewarm.PREWARM_TIMEOUT_MS + " ms");
        }
    };

    // Time-Out Timer (TOT 60s)
    private static final long TOT_TIMEOUT_MS = 60000;
    /** The LED starts to flash this long before the cut-off (no tone: the open mic would send it). */
    private static final long TOT_NOTICE_MS = 10_000;
    // Guard so the transmitter's own 50 ms 900->1200 Hz permit tone finishes cleanly before TX
    // starts (tone + the same 45 ms margin the old 100 ms tone had); used when the tone cannot
    // report its end (Java fallback tone, AAudio TX path).
    private static final long PERMIT_TONE_MIC_GUARD_MS = 95L;
    /**
     * With a gated mic the TX gate is the permit tone's acoustic end as the output reports it
     * (onPermitToneAcousticEnd). If no report has come this long after the tone was queued, the
     * gate is estimated from the queue time instead (see {@link #PERMIT_TONE_FALLBACK_LATENCY_MS}).
     */
    private static final long PERMIT_TONE_END_REPORT_MAX_WAIT_MS = 400L;
    /**
     * Output latency assumed by that estimate. Deliberately short: a gate that opens a few ms
     * early lets at most the tail of the beep into TX, while one that opens late would cut the
     * first word. Encoding starts at the gate's capture time whenever the decision arrives.
     * This early bias is a deliberate trade-off that applies only without output timestamps;
     * see PermitToneEndTracker.DEFAULT_OUTPUT_LATENCY_NANOS.
     */
    private static final long PERMIT_TONE_FALLBACK_LATENCY_MS = 10L;
    /**
     * Added to the tone's acoustic end before the gate opens. Zero on purpose: a person needs
     * at least ~150 ms after hearing a 50 ms beep before speech starts, so opening right at the
     * measured end (or a little early) loses nothing, while any margin here risks the first
     * syllable of a fast talker if the measurement runs late.
     */
    private static final long PERMIT_TONE_ACOUSTIC_TAIL_MS = 0L;
    /** PTT thread: {@link System#nanoTime()} of the gate, or 0 for "estimate when it fires". */
    private long mPermitGateNanos = 0L;
    private long mPermitGrantNanos = 0L;
    /** PTT thread: {@link System#nanoTime()} of the current press's key down. */
    private long mPressNanos = 0L;
    /** PTT thread: when this press's permit tone went into the mixer, or 0. */
    private long mPermitToneQueuedNanos = 0L;
    /** PTT thread: ordinal of this press's permit tone, or -1 (see PermitToneSequence). */
    private long mPermitToneOrdinal = -1L;

    /** Written on the PTT thread; read by the LED logic on the main thread too. */
    volatile boolean mPendingPermitTx = false;

    /** PTT thread: the current press (the server judges every press), or null before the first. */
    FloorPress mFloorPress;
    private int mFloorRequestSeq = 0;
    /** PTT thread: drops the second (TCP or UDP) copy of every floor message. */
    private final FloorDedupe mFloorDedupe = new FloorDedupe();
    /** Voice follows a TAKEN within the talker's mic start and beep; if none does, this runs out. */
    private static final long REMOTE_VOICE_PREWARM_MS = 1_000L;
    /** While a REQUEST waits for its answer, its UDP copy is sent again this often. */
    static final long REQUEST_UDP_REPEAT_MS = 300L;
    /** A RELEASE's UDP copy goes out twice: at once and this much later. */
    static final long RELEASE_UDP_REPEAT_MS = 100L;
    /** PTT thread: {@link HumlaService#armPttCapture} result of the current press. */
    private int mFloorArm = 0;
    /** PTT thread: the current press has its mic armed (see {@link #armMic}). */
    private boolean mMicArmed = false;

    /** Longest onDestroy waits for the PTT thread's final cleanup. */
    static final long PTT_CLEANUP_WAIT_MS = 1_000L;
    /** PTT thread: the lost connection cut off a transmission; its tone has not played yet. */
    private boolean mCutOffToneDue = false;
    /** PTT thread: when a press last got no answer and had the link checked, or null. */
    Long mLinkCheckMs = null;
    /** PTT thread: the check found the link dead; the reconnect is not announced yet. */
    private boolean mReconnectNoticeDue = false;
    /** A connection lost this soon after a check was lost to it (3 s, and some slack). */
    private static final long LINK_CHECK_MS = 5_000L;
    /** Covers the audio shutdown (up to 3.5 s if both its threads hang) and the 460 ms tone. */
    private static final long CUT_OFF_TONE_WAKE_MS = 4_000L;
    /** This transmission is in its last {@link #TOT_NOTICE_MS}; read by the LED logic on any thread. */
    private volatile boolean mNearTimeLimit = false;
    private final Runnable mTotNoticeRunnable = () -> {
        mNearTimeLimit = true;
        s.updateHardwareLed(true);
    };
    private final Runnable mTotRunnable = new Runnable() {
        @Override
        public void run() {
            if (s.isTalking()) {
                Log.w(TAG, "TOT Limit (60s) reached! Force talk OFF to free channel");
                TelemetryStore telemetry = TelemetryStore.getInstance(s);
                telemetry.incrementCounter(TelemetryCodes.PTT_TOT_CUTOFF_TOTAL);
                telemetry.recordEvent(TelemetryCodes.PTT_TOT_CUTOFF, 60, 0);
                onTalkKeyUp();
                s.playTotWarningTone();
                s.triggerBusyLed();
                s.showFloorBusyToast(R.string.ptt_toast_tot_cutoff);
            }
        }
    };
    private final Runnable mDelayedPermitTxRunnable = () -> {
        if (!mPendingPermitTx) return;
        FloorPress floor = mFloorPress;
        if (floor == null || !floor.mayTransmit()) {
            // Never on the wire without the floor: the server drops (and DENIEs) such voice.
            Log.w(TAG, "TX gate kept shut: the floor is not granted ("
                    + (floor != null ? floor.diag() : "no press") + ")");
            return;
        }
        mPendingPermitTx = false;
        if (!s.isConnected()) {
            s.disarmPttCapture();
            return;
        }
        long nowNanos = System.nanoTime();
        long gateNanos;
        String source;
        if (mPermitGateNanos != 0L) {
            gateNanos = mPermitGateNanos;
            source = "tone end";
        } else if (mPermitToneQueuedNanos != 0L) {
            gateNanos = mPermitToneQueuedNanos + (se.lublin.humla.audio.RxEngineNative.PERMIT_TONE_DURATION_MS
                    + PERMIT_TONE_FALLBACK_LATENCY_MS) * 1_000_000L;
            source = "timer";
        } else {
            gateNanos = nowNanos;
            source = "guard";
        }
        Log.i("MumlaPttDiag", "TX gate opens " + (gateNanos - mPermitGrantNanos) / 1_000_000L
                + " ms after the grant (" + source
                + ", talk-on " + (nowNanos - mPermitGrantNanos) / 1_000_000L + " ms after the grant)");
        s.openTxGate(gateNanos, source);
        TelemetryStore telemetry = TelemetryStore.getInstance(s);
        telemetry.incrementCounter(TelemetryCodes.PTT_GRANTED_TOTAL);
        telemetry.recordLatencyMs(TelemetryCodes.PTT_KEYDOWN_TO_TX_MS, (gateNanos - mPressNanos) / 1_000_000L);
        s.updateHardwareLed(true);
        s.scheduleHardwareLedResync(HardwareLedController.LED_KEY_RESYNC_MS);
        if (!mPttWatchdogHeld) {
            mPttWatchdogHeld = true;
            telemetry.startMainLooperWatchdog();
        }
        mPttHandler.removeCallbacks(mTotRunnable);
        mPttHandler.postDelayed(mTotRunnable, TOT_TIMEOUT_MS);
        mPttHandler.removeCallbacks(mTotNoticeRunnable);
        mPttHandler.postDelayed(mTotNoticeRunnable, TOT_TIMEOUT_MS - TOT_NOTICE_MS);
    };

    PttController(MumlaService service) {
        s = service;
    }

    /** Starts the MumlaPtt thread (service onCreate). */
    void start() {
        mPttThread = new HandlerThread("MumlaPtt", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        mPttThread.start();
        mPttHandler = new Handler(mPttThread.getLooper());
    }

    /** Final cleanup on the PTT thread, then stops it (service onDestroy). */
    void shutdown() {
        runOnPttAndWait(this::stopTalkingAndCleanup, PTT_CLEANUP_WAIT_MS);
        if (mPttThread != null) {
            mPttThread.quitSafely(); // pending PTT timers are dropped
        }
    }

    Handler handler() {
        return mPttHandler;
    }

    boolean isPendingPermitTx() {
        return mPendingPermitTx;
    }

    boolean isNearTimeLimit() {
        return mNearTimeLimit;
    }

    /**
     * Source-aware entry point for hardware PTT DOWN events (BroadcastReceiver & Logcat bridge).
     * Deduplicates dual-path triggers within 80ms to eliminate double busy tones and state races.
     */
    void onPttDownFromSource(@NonNull PttEventDebouncer.Source source) {
        runOnPtt(() -> pttDownFromSource(source));
    }

    private void pttDownFromSource(@NonNull PttEventDebouncer.Source source) {
        if (s.mPttDebouncer != null && !s.mPttDebouncer.shouldAcceptDown(source)) {
            TelemetryStore telemetry = TelemetryStore.getInstance(s);
            telemetry.incrementCounter(TelemetryCodes.PTT_DUPLICATE_DEDUPED_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_DUPLICATE, source.ordinal(), 1);
            Log.d(TAG, "Suppressed duplicate PTT DOWN from " + source);
            return;
        }
        onTalkKeyDown();
    }

    /**
     * Source-aware entry point for hardware PTT UP events (BroadcastReceiver & Logcat bridge).
     */
    void onPttUpFromSource(@NonNull PttEventDebouncer.Source source) {
        runOnPtt(() -> pttUpFromSource(source));
    }

    private void pttUpFromSource(@NonNull PttEventDebouncer.Source source) {
        if (s.mPttDebouncer != null && !s.mPttDebouncer.shouldAcceptUp(source)) {
            TelemetryStore telemetry = TelemetryStore.getInstance(s);
            telemetry.incrementCounter(TelemetryCodes.PTT_DUPLICATE_DEDUPED_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_DUPLICATE, source.ordinal(), 0);
            Log.d(TAG, "Suppressed duplicate PTT UP from " + source);
            return;
        }
        onTalkKeyUp();
    }

    /**
     * The system logged the PTT key before the vendor's broadcast (screen off: ~47 ms before).
     * Powers the speaker path up silently so the permit tone is not held up by it; grants and
     * sends nothing. See {@link PttKeyPrewarm}.
     */
    void onPttKeyLineSeen() {
        boolean pressed = s.mPttDebouncer != null && s.mPttDebouncer.isPressed();
        if (!mPttKeyPrewarm.onKeyLine(pressed, SystemClock.elapsedRealtime())) {
            return;
        }
        if (!s.isConnectionEstablished() || !s.isSynchronized()) {
            return;
        }
        boolean primed = s.prewarmSpeaker(PttKeyPrewarm.PREWARM_TIMEOUT_MS);
        Log.i("MumlaPttDiag", "key pre-warm: PTT key line seen; speaker "
                + (primed ? "primed" : "not primed (no native output)"));
        mPttHandler.removeCallbacks(mPttKeyPrewarmTimeout);
        mPttHandler.postDelayed(mPttKeyPrewarmTimeout, PttKeyPrewarm.PREWARM_TIMEOUT_MS);
    }

    /** Runs {@code r} on the PTT thread and waits for it, at most {@code timeoutMs}. */
    void runOnPttAndWait(Runnable r, long timeoutMs) {
        Handler h = mPttHandler;
        if (h == null || Looper.myLooper() == h.getLooper()) {
            r.run();
            return;
        }
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        if (!h.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        })) {
            r.run(); // the thread has quit
            return;
        }
        try {
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "PTT cleanup did not finish within " + timeoutMs + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs {@code r} on the PTT thread (inline if already there). */
    void runOnPtt(Runnable r) {
        Handler h = mPttHandler;
        if (h == null || Looper.myLooper() == h.getLooper()) {
            r.run();
        } else {
            h.post(r);
        }
    }

    void onTalkKeyDown() {
        final long pressNanos = System.nanoTime();
        runOnPtt(() -> talkKeyDown(pressNanos));
    }

    private void talkKeyDown(long pressNanos) {
        s.stopReplay();
        if (s.mUiHandler != null) {
            s.mUiHandler.post(s::notifyUserActivity);
        }
        long pttStartMs = SystemClock.elapsedRealtime();
        Log.d(TAG, "onTalkKeyDown triggered");
        long prewarmLead = mPttKeyPrewarm.onPress(pttStartMs);
        if (prewarmLead >= 0L) {
            Log.i("MumlaPttDiag", "key pre-warm led the press by " + prewarmLead + " ms");
        }

        // 0. Auto-switch to PTT mode defensively if not already in PTT
        if (s.getTransmitMode() != Constants.TRANSMIT_PUSH_TO_TALK) {
            Log.i(TAG, "onTalkKeyDown: Auto-correcting transmit mode to PUSH_TO_TALK");
            try {
                Bundle extras = new Bundle();
                extras.putInt(HumlaService.EXTRAS_TRANSMIT_MODE, Constants.TRANSMIT_PUSH_TO_TALK);
                s.configureExtras(extras);
            } catch (Exception e) {
                Log.w(TAG, "Error switching to PTT mode", e);
            }
        }

        TelemetryStore telemetry = TelemetryStore.getInstance(s);

        // 1. Connection check: if not established or synchronized, reject with busy/reject tone
        if (!s.isConnectionEstablished() || !s.isSynchronized()) {
            Log.w(TAG, "PTT rejected: Client not connected or not synchronized yet; reconnecting now");
            telemetry.incrementCounter(TelemetryCodes.PTT_REJECT_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_REJECT_NOT_CONNECTED, 0, 0);
            if (s.mPttSoundManager != null) {
                s.mPttSoundManager.playServerDownTone();
            }
            s.showFloorBusyToast(R.string.ptt_toast_not_connected);
            s.reconnectNow();
            return;
        }

        // 2. The server judges the press: REQUEST in parallel with the mic warm-up.
        if (s.isTalking() || mPendingPermitTx) {
            return;
        }
        startFloorPress(pressNanos);
    }

    /**
     * The server did not answer a press: server-down tone, then a check of the link that
     * reconnects only if it is dead. If it is already known to be gone, reconnect.
     */
    private void serverDownAndReconnect() {
        // Voice held back for a dead server would only arrive stale.
        s.dropQueuedVoice();
        if (s.mPttSoundManager != null) {
            s.mPttSoundManager.stopAllActiveTones();
            s.mPttSoundManager.playServerDownTone();
        }
        if (s.isConnectionEstablished() && s.isSynchronized()) {
            mLinkCheckMs = SystemClock.elapsedRealtime();
            // The CPU must stay up for the verdict (after the tone: that one sets a shorter time).
            s.acquireToneWakeLock(LINK_CHECK_MS);
            Log.i(TAG, "PTT: checking the link");
            s.showPttToast(R.string.ptt_toast_checking_link);
        } else {
            s.showPttToast(R.string.ptt_toast_server_down);
        }
        s.reconnectNow();
    }

    /**
     * A press: REQUEST goes out first, then the mic arms at once with the permit tone held (while
     * somebody else is heard: once GRANTED, see {@link #grantTalkPermit}); {@link FloorPress} lets
     * the tone play once the mic is ready and the floor GRANTED. GRANTED or DENIED is also the
     * liveness answer (no separate probe).
     */
    private void startFloorPress(long pressNanos) {
        if (mPttHandler == null) {
            Log.w(TAG, "PTT rejected: the PTT thread is not running");
            return;
        }
        FloorPress previous = mFloorPress;
        if (previous != null) {
            // Its RELEASE must not trail this press's REQUEST: it would free the new floor.
            previous.onReleaseDeadline();
        }
        // Voice of the previous spurt still waiting for the transport (the network was down)
        // must not go out after this REQUEST: its terminator would free the new floor.
        s.dropQueuedVoice();
        final FloorPress press = new FloorPress(++mFloorRequestSeq, SystemClock.elapsedRealtime(),
                mFloorActions);
        mFloorPress = press;
        mPressNanos = pressNanos;
        Log.i(TAG, "PTT floor request " + press.requestId()
                + " sent; permit tone waits for the mic and GRANTED");
        grantTalkPermit(press);
        mPttHandler.postDelayed(() -> onFloorAnswerTimeout(press), FloorPress.ANSWER_TIMEOUT_MS);
    }

    /** {@link FloorPress#ANSWER_TIMEOUT_MS} after {@code press} (PTT thread). */
    void onFloorAnswerTimeout(@NonNull FloorPress press) {
        if (press == mFloorPress) {
            press.onAnswerTimeout(SystemClock.elapsedRealtime());
        }
    }

    /**
     * Whether the mic is ready as soon as the press is armed: not gated (no warm-up to wait for;
     * a fixed guard follows the tone instead), or gated on a mic that was already capturing
     * (warm window, key pre-warm). In the latter case the mic-ready callback ran inside the arm,
     * before this press existed, so the arm result is the only report the press gets.
     */
    static boolean micReadyAtArm(int arm) {
        return (arm & AudioHandler.ARM_GATED) == 0 || (arm & AudioHandler.ARM_MIC_READY) != 0;
    }

    final FloorPress.Actions mFloorActions = new FloorPress.Actions() {
        @Override
        public void sendRequest(int requestId) {
            sendFloor(Mumble.RustpttFloor.Kind.REQUEST, requestId);
        }

        @Override
        public void playPermit() {
            FloorPress press = mFloorPress;
            Log.i("MumlaPttDiag", "floor=" + (press != null ? press.diag() : "?")
                    + "; permit tone released");
            boolean playedNative = (mFloorArm & AudioHandler.ARM_NATIVE_TONE) != 0;
            boolean gated = (mFloorArm & AudioHandler.ARM_GATED) != 0;
            if (!s.releasePttPermitHold() && playedNative) {
                // The held tone is gone, so no beep and no gate will ever follow: end the
                // press with the error feedback instead of leaving it hanging until key up.
                Log.w(TAG, "PTT failed: the held permit tone was dropped before GRANTED");
                stopTalkingAndCleanup();
                if (s.mPttSoundManager != null) {
                    s.mPttSoundManager.playServerDownTone();
                }
                s.triggerBusyLed();
                return;
            }
            if (!playedNative && s.mPttSoundManager != null) {
                s.mPttSoundManager.playPermitTone();
            }
            if (mPendingPermitTx && mPttHandler != null) {
                mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
                // Gated: the tone-end report opens the gate; this is the fallback should neither
                // that report nor the tone-queued one (which re-arms it) ever come.
                mPttHandler.postDelayed(mDelayedPermitTxRunnable, gated
                        ? se.lublin.humla.audio.RxEngineNative.PERMIT_TONE_DURATION_MS
                                + PERMIT_TONE_END_REPORT_MAX_WAIT_MS
                        : PERMIT_TONE_MIC_GUARD_MS);
            }
        }

        @Override
        public void deny(int holderSession, @NonNull String reason) {
            Log.w(TAG, "PTT rejected: the server says the floor is held by session " + holderSession
                    + " (" + reason + ")");
            Log.i("MumlaPttDiag", "floor=denied");
            TelemetryStore telemetry = TelemetryStore.getInstance(s);
            telemetry.incrementCounter(TelemetryCodes.PTT_REJECT_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_REJECT_FLOOR_BUSY, 0, 0);
            stopTalkingAndCleanup();
            if (s.mPttSoundManager != null) {
                s.mPttSoundManager.stopAllActiveTones();
                s.mPttSoundManager.playBusyTone();
            }
            s.triggerBusyLed();
            s.showFloorBusyToast(R.string.ptt_toast_floor_busy);
        }

        @Override
        public void serverDown(long elapsedMs) {
            Log.w(TAG, "PTT floor request: no answer from the server after " + elapsedMs
                    + " ms; playing the server-down tone");
            Log.i("MumlaPttDiag", "floor=no-answer");
            TelemetryStore.getInstance(s).incrementCounter(TelemetryCodes.PTT_SERVER_DOWN_TOTAL);
            stopTalkingAndCleanup();
            serverDownAndReconnect();
        }

        @Override
        public void revoke(@NonNull String reason) {
            Log.w(TAG, "PTT floor revoked by the server (" + reason + "); TX stopped");
            Log.i("MumlaPttDiag", "floor=revoked:" + reason);
            talkKeyUp();
            if ("tot".equals(reason)) {
                s.playTotWarningTone();
                s.triggerBusyLed();
                s.showFloorBusyToast(R.string.ptt_toast_tot_cutoff);
            } else {
                if (s.mPttSoundManager != null) {
                    s.mPttSoundManager.playBusyTone();
                }
                s.triggerBusyLed();
                s.showFloorBusyToast(R.string.ptt_toast_floor_lost);
            }
        }

        @Override
        public void sendRelease(int requestId) {
            sendFloor(Mumble.RustpttFloor.Kind.RELEASE, requestId);
        }
    };

    /**
     * Sends a REQUEST or RELEASE on TCP and, whenever the UDP engine exists, on UDP too (one lost
     * TCP segment costs an RTO and blocks every floor message behind it; a blocked UDP just loses
     * its copy). A REQUEST's UDP copy is repeated every {@link #REQUEST_UDP_REPEAT_MS} until it is
     * answered, the key goes up or the answer timeout; a RELEASE's goes out twice. The server
     * answers a repeated request_id with the same answer and never re-arbitrates it.
     */
    private void sendFloor(Mumble.RustpttFloor.Kind kind, int requestId) {
        Mumble.RustpttFloor msg = Mumble.RustpttFloor.newBuilder()
                .setKind(kind).setRequestId(requestId).build();
        boolean sent = s.sendRustpttFloor(msg);
        if (!sent) {
            Log.w(TAG, "PTT floor " + kind + " " + requestId + " not sent: not synchronized");
            return;
        }
        s.sendRustpttFloorDatagram(msg);
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        if (kind == Mumble.RustpttFloor.Kind.RELEASE) {
            h.postDelayed(() -> s.sendRustpttFloorDatagram(msg), RELEASE_UDP_REPEAT_MS);
        } else if (kind == Mumble.RustpttFloor.Kind.REQUEST) {
            h.postDelayed(new RequestRepeat(msg, SystemClock.elapsedRealtime()), REQUEST_UDP_REPEAT_MS);
        }
    }

    /** The UDP copy of a REQUEST, again, while that press still waits for its answer. */
    private final class RequestRepeat implements Runnable {
        private final Mumble.RustpttFloor mMsg;
        private final long mSentMs;

        RequestRepeat(Mumble.RustpttFloor msg, long sentMs) {
            mMsg = msg;
            mSentMs = sentMs;
        }

        @Override
        public void run() {
            FloorPress press = mFloorPress;
            long now = SystemClock.elapsedRealtime();
            if (press == null || press.requestId() != mMsg.getRequestId()
                    || press.state() != FloorPress.State.REQUESTED || press.isKeyUp()
                    || now - mSentMs >= FloorPress.ANSWER_TIMEOUT_MS) {
                return;
            }
            s.sendRustpttFloorDatagram(mMsg);
            Handler h = mPttHandler;
            if (h != null) {
                h.postDelayed(this, REQUEST_UDP_REPEAT_MS);
            }
        }
    }

    /**
     * The connection ended; its audio handler is shut down next (main thread). TX stops now. If it
     * cut someone off, the server-down tone follows in {@link #onAudioReleased}: queued in the old
     * mixer now, it would be destroyed with it.
     */
    void onConnectionEnding(boolean byUser) {
        runOnPtt(() -> {
            mReconnectNoticeDue = !byUser && mLinkCheckMs != null
                    && SystemClock.elapsedRealtime() - mLinkCheckMs <= LINK_CHECK_MS;
            mLinkCheckMs = null;
            if (byUser) {
                mCutOffToneDue = false;
            } else if (s.isTalking() || mPendingPermitTx
                    || (mFloorPress != null && mFloorPress.state() == FloorPress.State.REQUESTED)) {
                noteCutOff();
            } else if (mReconnectNoticeDue) {
                s.acquireToneWakeLock(CUT_OFF_TONE_WAKE_MS);
            }
            stopTalkingAndCleanup();
            // The press ended with its connection, and the tone above is its answer: the answer
            // timeout must not play another one or ask for a reconnect that is already running.
            mFloorPress = null;
        });
    }

    /** The ended connection's audio handler is gone, and its mic and audio mode with it. */
    void onAudioReleased(boolean byUser) {
        boolean reconnecting = s.isReconnecting(); // a kick or a refusal does not reconnect
        runOnPtt(() -> {
            // Nothing brings it back but the user, who sees no notification on a dark screen.
            boolean stopped = !byUser && !reconnecting;
            boolean checkFailed = mReconnectNoticeDue && reconnecting;
            mReconnectNoticeDue = false;
            if (checkFailed) {
                Log.w(TAG, "PTT link check failed: reconnecting now");
                s.showPttToast(R.string.ptt_toast_server_down);
            }
            if (mCutOffToneDue) {
                Log.w(TAG, "PTT cut off: the connection was lost while transmitting");
            }
            if (mCutOffToneDue || checkFailed || stopped) {
                mCutOffToneDue = false;
                s.acquireToneWakeLock(CUT_OFF_TONE_WAKE_MS);
                if (s.mPttSoundManager != null) {
                    s.mPttSoundManager.playServerDownTone();
                }
            }
        });
    }

    private void noteCutOff() {
        mCutOffToneDue = true;
        // The voice wake lock goes with the connection; the CPU must stay up for the tone.
        s.acquireToneWakeLock(CUT_OFF_TONE_WAKE_MS);
    }

    /** A new connection: the server may have restarted, and its floor seq with it (PTT thread). */
    void onConnectionReset() {
        mFloorDedupe.onConnectionReset();
    }

    /** A RustpttFloor from the server (main thread). */
    void onFloorMessage(@NonNull Mumble.RustpttFloor msg) {
        runOnPtt(() -> {
            FloorPress press = mFloorPress;
            switch (msg.getKind()) {
                case GRANTED:
                case DENIED:
                    if (!mFloorDedupe.firstAnswer(msg.getRequestId())) {
                        // The other path's copy of an answer already handled: never a second
                        // beep, busy tone or RELEASE.
                        Log.d(TAG, "PTT floor: repeated " + msg.getKind() + " for request "
                                + msg.getRequestId() + " ignored");
                        return;
                    }
                    break;
                case TAKEN:
                case IDLE:
                case REVOKED:
                    if (!mFloorDedupe.newerState(msg.getChannelId(), msg.hasSeq(), msg.getSeq())) {
                        Log.d(TAG, "PTT floor: " + msg.getKind() + " seq " + msg.getSeq()
                                + " is not newer; ignored");
                        return;
                    }
                    break;
                default:
                    break;
            }
            switch (msg.getKind()) {
                case GRANTED:
                    mFloorDedupe.noteGranted(msg.getChannelId(), msg.hasSeq(), msg.getSeq());
                    if (press != null
                            && press.onGranted(msg.getRequestId(), SystemClock.elapsedRealtime())) {
                        if (!mMicArmed && !press.isKeyUp()) {
                            armMic(press);
                        }
                        break;
                    }
                    if (press == null || !press.wantsFloor()) {
                        // A first GRANTED nobody wants (its press ended at no-answer, or TCP
                        // delivered a stalled REQUEST after the network came back; repeated copies
                        // never get here). The RELEASE names this request_id, so the server frees
                        // only this grant, never a newer one.
                        Log.w(TAG, "PTT floor: GRANTED for request " + msg.getRequestId()
                                + " that no press wants; releasing it");
                        sendFloor(Mumble.RustpttFloor.Kind.RELEASE, msg.getRequestId());
                    }
                    break;
                case DENIED:
                    if (press != null) {
                        press.onDenied(msg.getRequestId(), msg.getSession(), msg.getReason());
                    }
                    break;
                case REVOKED:
                    if (press != null) {
                        press.onRevoked(msg.getReason());
                    }
                    break;
                case TAKEN: {
                    int self = s.getSessionGateway().selfSessionId();
                    if (!msg.hasSession() || self < 0) {
                        break; // the connection just ended, and every floor with it
                    }
                    if (press != null) {
                        press.onFloorChanged(false, msg.getSession(), self);
                    }
                    if (msg.getSession() != self) {
                        // UDP proof for this receiver before the talker's first voice packet.
                        s.onRemoteFloorTaken();
                        // The speaker needs 70-100 ms to power up: use the time of the talker's beep.
                        s.prewarmSpeaker(REMOTE_VOICE_PREWARM_MS);
                    }
                    break;
                }
                case IDLE:
                    if (press != null && msg.hasSession()) {
                        int self = s.getSessionGateway().selfSessionId();
                        if (self >= 0) { // else the connection just ended
                            press.onFloorChanged(true, msg.getSession(), self);
                        }
                    }
                    if (msg.hasSession() && s.endRxSpurtOnFloorIdle(msg.getSession())) {
                        Log.i("MumlaPttDiag", "floor idle: RX spurt of session " + msg.getSession()
                                + " ends once drained");
                    }
                    break;
                default:
                    break;
            }
        });
    }

    /** A granted press's mic delivered its first frame (any thread). */
    void onPttMicReady() {
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        // Always posted: with a warm mic this runs inside armMic, before it has the arm result.
        h.post(() -> {
            FloorPress press = mFloorPress;
            if (press != null && mPendingPermitTx) {
                press.onMicReady();
            }
        });
    }

    /** A spurt's voice terminator went out (an audio thread): RELEASE may follow. */
    void onVoiceTerminatorSent() {
        runOnPtt(() -> {
            FloorPress press = mFloorPress;
            if (press != null) {
                press.onTerminatorSent();
            }
        });
    }

    /** Ends the floor side of the current press (PTT thread), before its audio is disarmed. */
    private void endFloorPress() {
        final FloorPress press = mFloorPress;
        if (press == null || press.isKeyUp()) {
            return;
        }
        // The TX gate is still pending: no voice of this press went out (the gate opens on the PTT
        // thread, which is here), so nothing will be terminated.
        press.onKeyUp(!mPendingPermitTx);
        s.setPttPressFloor(press.diag());
        if (press.awaitsTerminator() && mPttHandler != null) {
            mPttHandler.postDelayed(press::onReleaseDeadline, FloorPress.RELEASE_DEADLINE_MS);
        }
    }

    /**
     * Arms the mic for a press with the permit tone held: the tone (native or Java), and so the
     * TX gate after it, wait for {@link FloorPress.Actions#playPermit}.
     */
    private void grantTalkPermit(FloorPress press) {
        s.stopReplay(); // one that began just as the key went down
        if (s.mVoiceAnnouncementPlayer != null) {
            s.mVoiceAnnouncementPlayer.stop();
        }
        if (s.mPttSoundManager != null) {
            s.mPttSoundManager.stopAllActiveTones();
        }

        // Walkie-talkie PTT always plays the 900->1200Hz permit tone (Rust pipeline, PttSoundManager
        // fallback) and keeps it out of TX: the native tone reports when it leaves the speaker and
        // the pre-warmed mic drops everything captured before that; the Java tone keeps a guard.
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        // The tone, and an ungated press's guard, wait for the floor (FloorPress.playPermit).
        mPendingPermitTx = true;
        mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
        mMicArmed = false;
        if (s.mActiveRemoteSpeakers.isEmpty()) {
            armMic(press);
        } // else on GRANTED: a mic start cuts the voice being heard, and the answer is likely no
        s.updateHardwareLed(true);
        s.scheduleHardwareLedResync(HardwareLedController.LED_KEY_RESYNC_MS);
    }

    private void armMic(FloorPress press) {
        mMicArmed = true;
        mPermitGrantNanos = System.nanoTime();
        mFloorArm = s.armPttCapture(mPressNanos);
        Log.i(TAG, "PTT armed: permit tone waits for the mic and the floor");
        if (micReadyAtArm(mFloorArm)) {
            press.onMicReady();
        }
    }

    void onPermitToneQueued(long nanoTime, long toneOrdinal) {
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        // Always posted: when the mic was already warm this runs inside armMic.
        h.post(() -> {
            if (!mPendingPermitTx || nanoTime < mPermitGrantNanos || mPermitGateNanos != 0L) {
                return;
            }
            mPermitToneQueuedNanos = nanoTime;
            mPermitToneOrdinal = toneOrdinal;
            h.removeCallbacks(mDelayedPermitTxRunnable);
            h.postDelayed(mDelayedPermitTxRunnable, PERMIT_TONE_END_REPORT_MAX_WAIT_MS);
        });
    }

    void onAudioHandlerRebuilt() {
        runOnPtt(() -> {
            if (!mPendingPermitTx && !s.isTalking()) {
                return;
            }
            // The press's arm, tone and gate went with the old handler: end it cleanly
            // instead of leaving it pending (no TX, LED on TX) until the key is released.
            Log.w(TAG, "PTT cancelled: the audio handler was rebuilt during the press");
            stopTalkingAndCleanup();
        });
    }

    void onPttMicFailed() {
        runOnPtt(() -> {
            if (!mPendingPermitTx) {
                return;
            }
            Log.w(TAG, "PTT failed: the mic did not start; playing the error tone");
            TelemetryStore.getInstance(s).incrementCounter(TelemetryCodes.PTT_MIC_FAILED_TOTAL);
            stopTalkingAndCleanup();
            if (s.mPttSoundManager != null) {
                s.mPttSoundManager.playServerDownTone();
            }
            s.showFloorBusyToast(R.string.ptt_toast_mic_failed);
        });
    }

    void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
        final long gateNanos = nanoTime + PERMIT_TONE_ACOUSTIC_TAIL_MS * 1_000_000L;
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            // Only the current press's tone counts: a late report of an earlier press's beep
            // names another tone and would open this gate before this press's beep.
            if (!mPendingPermitTx || gateNanos < mPermitGrantNanos
                    || toneOrdinal < 0L || toneOrdinal != mPermitToneOrdinal) {
                if (mPendingPermitTx && toneOrdinal != mPermitToneOrdinal) {
                    Log.i("MumlaPttDiag", "ignored the end of permit tone " + toneOrdinal
                            + " (this press's tone is " + mPermitToneOrdinal + ")");
                }
                return;
            }
            mPermitGateNanos = gateNanos;
            h.removeCallbacks(mDelayedPermitTxRunnable);
            // Talk-on now with the gate time (past or future): the record thread starts encoding
            // at the first frame captured at the gate, out of the frames it kept, so a late
            // decision never costs speech.
            mDelayedPermitTxRunnable.run();
        });
    }

    void onTalkKeyUp() {
        runOnPtt(this::talkKeyUp);
    }

    private void talkKeyUp() {
        if (s.mUiHandler != null) {
            s.mUiHandler.post(s::notifyUserActivity);
        }
        Log.d(TAG, "onTalkKeyUp triggered");
        mPttKeyPrewarm.onRelease(SystemClock.elapsedRealtime());
        // A press whose beep never played (no floor yet) gets no roger tone either.
        FloorPress floorPress = mFloorPress;
        boolean floorTransmitted = floorPress == null || floorPress.isKeyUp()
                || floorPress.permitPlayed();
        boolean transmitting = s.isTalking() || mPendingPermitTx;
        boolean connected = s.isSynchronized();
        if (transmitting && !connected) {
            // The link died under this press and the main thread has not handled it yet: the end
            // of the press must not sound as if the words had gone out.
            noteCutOff();
        }
        boolean wasActive = transmitting && connected && floorTransmitted;
        stopTalkingAndCleanup();
        if (wasActive) {
            boolean playedNative = s.playNativePttTone(se.lublin.humla.audio.RxEngineNative.RX_LOCAL_TONE_END);
            if (!playedNative && s.mPttSoundManager != null) {
                s.mPttSoundManager.playReleaseTone();
            }
            Log.i(TAG, "PTT released: TX stopped immediately and played "
                    + (playedNative ? "Rust" : "Java") + " roger tone");
        }
    }

    /**
     * Unified cleanup whenever PTT transmission ends (normal release, TOT timeout, denial, revocation, or disconnect).
     */
    void stopTalkingAndCleanup() {
        endFloorPress();
        mPendingPermitTx = false;
        mNearTimeLimit = false;
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        s.disarmPttCapture();
        if (mPttHandler != null) {
            mPttHandler.removeCallbacks(mTotRunnable);
            mPttHandler.removeCallbacks(mTotNoticeRunnable);
            mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
        }
        if (s.mPttDebouncer != null) {
            s.mPttDebouncer.clearPressedState();
        }
        if (mPttWatchdogHeld) {
            mPttWatchdogHeld = false;
            TelemetryStore.getInstance(s).stopMainLooperWatchdog();
        }
        boolean wasTalking = false;
        try {
            wasTalking = s.isTalking();
            if (wasTalking) {
                s.setTalkingState(false);
            }
        } catch (Exception ignored) {
        }
        if (wasTalking) {
            if (s.mBatteryMonitor != null) {
                s.mBatteryMonitor.onTalkEnded();
            }
            GpsBeaconManager.getInstance(s).onPttActivity();
        }
        s.updateHardwareLed(true);
        s.scheduleHardwareLedResync(HardwareLedController.LED_KEY_RESYNC_MS);
    }
}
