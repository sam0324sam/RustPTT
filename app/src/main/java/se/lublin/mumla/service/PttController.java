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
import se.lublin.humla.protocol.AudioHandler;
import se.lublin.mumla.R;
import se.lublin.mumla.telemetry.TelemetryCodes;
import se.lublin.mumla.telemetry.TelemetryStore;

/**
 * The walkie-talkie PTT state machine, moved out of {@link MumlaService} unchanged: the
 * MumlaPtt thread, the press state (permit tone, TX gate, liveness probe, TOT, key pre-warm)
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
     * Owns mPendingPermitTx, the permit gate times, the liveness probe sequence, the debouncer
     * decisions, the key pre-warm state and the PTT timers (TOT, gate fallback).
     */
    HandlerThread mPttThread;
    Handler mPttHandler;

    private boolean mPttWatchdogHeld = false;

    /** Speculative speaker pre-warm on the system's PTT key log line; main thread only. */
    private final PttKeyPrewarm mPttKeyPrewarm = new PttKeyPrewarm();
    /** After a pre-warm's hold ends the stopped track still drains its buffer (up to ~80 ms). */
    private static final long PREWARM_ALSA_DRAIN_MS = 100L;
    private final Runnable mPttKeyPrewarmTimeout = () -> {
        if (mPttKeyPrewarm.onTimeout(SystemClock.elapsedRealtime())) {
            Log.i("MumlaPttDiag", "key pre-warm lapsed: no PTT press within "
                    + PttKeyPrewarm.PREWARM_TIMEOUT_MS + " ms");
        }
    };

    // Time-Out Timer (TOT 60s)
    private static final long TOT_TIMEOUT_MS = 60000;
    // Guard so the transmitter's own 50 ms 900->1200 Hz permit tone finishes cleanly before TX
    // starts (tone + the same 45 ms margin the old 100 ms tone had); used when the tone cannot
    // report its end (Java fallback tone, AAudio TX path).
    private static final long PERMIT_TONE_MIC_GUARD_MS = 95L;
    /** Local-sound guard for the native permit tone: 50 ms tone + 100 ms drain tail + margin. */
    private static final long PERMIT_TONE_LOCAL_SOUND_MS = 230L;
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
    /** PTT thread: when this press's permit tone went into the mixer, or 0. */
    private long mPermitToneQueuedNanos = 0L;
    /** PTT thread: ordinal of this press's permit tone, or -1 (see PermitToneSequence). */
    private long mPermitToneOrdinal = -1L;

    /** Written on the PTT thread; read by the LED and floor logic on the main thread too. */
    volatile boolean mPendingPermitTx = false;
    /**
     * UDP voice to a dead server fails silently, so every granted press also checks the server
     * answers; no answer within this time plays the server-down tone and reconnects.
     */
    private static final long PTT_LIVENESS_TIMEOUT_MS = 2_000L;
    /** Only the latest press's probe counts; PTT thread only. */
    private long mLivenessProbeSeq = 0L;

    /** Longest onDestroy waits for the PTT thread's final cleanup. */
    static final long PTT_CLEANUP_WAIT_MS = 1_000L;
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
        if (!mPttWatchdogHeld) {
            mPttWatchdogHeld = true;
            TelemetryStore.getInstance(s).startMainLooperWatchdog();
        }
        mPttHandler.removeCallbacks(mTotRunnable);
        mPttHandler.postDelayed(mTotRunnable, TOT_TIMEOUT_MS);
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

    /** Another user started talking in our channel: yield the floor if we hold it. */
    void onRemoteSpeakerStarted(final int remoteSession, final String remoteName) {
                runOnPtt(() -> {
                    if (s.isTalking() || mPendingPermitTx) {
                        Log.w(TAG, "Floor conflict detected! Yielding floor to remote user: " + remoteName);
                        TelemetryStore telemetry = TelemetryStore.getInstance(s);
                        telemetry.incrementCounter(TelemetryCodes.PTT_FLOOR_YIELD_TOTAL);
                        telemetry.recordEvent(TelemetryCodes.PTT_FLOOR_YIELD, remoteSession, 0);
                        stopTalkingAndCleanup();
                        if (s.mPttSoundManager != null) {
                            s.mPttSoundManager.playBusyTone();
                        }
                        s.triggerBusyLed();
                        s.showFloorBusyToast(R.string.ptt_toast_floor_lost);
                    } else {
                        s.updateHardwareLed(false);
                    }
                });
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
        boolean primed = s.prewarmPttKey(PttKeyPrewarm.PREWARM_TIMEOUT_MS);
        if (primed) {
            // Our own (silent) stream now runs the ALSA PCM: keep the floor check's ALSA probe
            // from taking it for someone else's audio and rejecting the press it is for.
            s.markLocalSoundPlaying(PttKeyPrewarm.PREWARM_TIMEOUT_MS + PREWARM_ALSA_DRAIN_MS);
        }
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

        // 2. Strict Exclusive Floor Control (搶MIC機制): prevent interrupting active incoming voice
        if (s.isFloorBusy()) {
            Log.w(TAG, "PTT rejected: Channel is busy with active speaker");
            telemetry.incrementCounter(TelemetryCodes.PTT_REJECT_TOTAL);
            telemetry.recordEvent(TelemetryCodes.PTT_REJECT_FLOOR_BUSY, 0, 0);
            if (s.mPttSoundManager != null) {
                s.mPttSoundManager.playBusyTone();
            }
            s.triggerBusyLed();
            s.showFloorBusyToast(R.string.ptt_toast_floor_busy);
            return;
        }

        // 3. Grant at once, then check the server answers (see PTT_LIVENESS_TIMEOUT_MS).
        if (s.isTalking() || mPendingPermitTx) {
            return;
        }
        grantTalkPermit(pttStartMs, pressNanos);
        startPttLivenessProbe();
    }

    private void startPttLivenessProbe() {
        final long seq = ++mLivenessProbeSeq;
        long sinceServerMs = s.getMsSinceServerData();
        Log.i(TAG, "PTT liveness probe: last server data "
                + (sinceServerMs == Long.MAX_VALUE ? "unknown" : sinceServerMs + " ms ago"));
        s.probeServerLiveness(PTT_LIVENESS_TIMEOUT_MS,
                (alive, elapsedMs) -> mPttHandler.post(
                        () -> onPttLivenessResult(seq, alive, elapsedMs)));
    }

    private void onPttLivenessResult(long seq, boolean alive, long elapsedMs) {
        if (seq != mLivenessProbeSeq) {
            return; // a newer press started its own probe
        }
        TelemetryStore telemetry = TelemetryStore.getInstance(s);
        if (alive) {
            telemetry.recordLatencyMs(TelemetryCodes.PTT_LIVENESS_PROBE_MS, elapsedMs);
            Log.i(TAG, "PTT liveness probe: server answered in " + elapsedMs + " ms");
            return;
        }
        // The connection is being torn down (probe timeout or disconnect), which ends any TX.
        telemetry.incrementCounter(TelemetryCodes.PTT_SERVER_DOWN_TOTAL);
        Log.w(TAG, "PTT liveness probe: no answer from the server after " + elapsedMs
                + " ms; playing the server-down tone and reconnecting now");
        // Voice held back for a dead server would only arrive stale.
        s.dropQueuedVoice();
        if (s.mPttSoundManager != null) {
            s.mPttSoundManager.stopAllActiveTones();
            s.mPttSoundManager.playServerDownTone();
        }
        s.showFloorBusyToast(R.string.ptt_toast_server_down);
        s.reconnectNow();
    }

    /** Plays the permit tone and opens the mic after its guard (step 3 of onTalkKeyDown). */
    private void grantTalkPermit(long pttStartMs, long pressNanos) {
        TelemetryStore telemetry = TelemetryStore.getInstance(s);
        if (s.mVoiceAnnouncementPlayer != null) {
            s.mVoiceAnnouncementPlayer.stop();
        }
        if (s.mPttSoundManager != null) {
            s.mPttSoundManager.stopAllActiveTones();
        }
        telemetry.incrementCounter(TelemetryCodes.PTT_GRANTED_TOTAL);
        telemetry.recordLatencyMs(TelemetryCodes.PTT_KEYDOWN_TO_TX_MS, SystemClock.elapsedRealtime() - pttStartMs);

        // Walkie-talkie PTT always plays the 900->1200Hz permit tone (Rust pipeline, PttSoundManager
        // fallback) and keeps it out of TX: the native tone reports when it leaves the speaker and
        // the pre-warmed mic drops everything captured before that; the Java tone keeps a guard.
        mPermitGrantNanos = System.nanoTime();
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        int arm = s.armPttCapture(pressNanos);
        boolean playedNative = (arm & AudioHandler.ARM_NATIVE_TONE) != 0;
        boolean gated = (arm & AudioHandler.ARM_GATED) != 0;
        if (playedNative) {
            s.markLocalSoundPlaying(PERMIT_TONE_LOCAL_SOUND_MS);
        } else if (s.mPttSoundManager != null) {
            s.mPttSoundManager.playPermitTone();
        }
        if (mPttHandler != null) {
            mPendingPermitTx = true;
            mPttHandler.removeCallbacks(mDelayedPermitTxRunnable);
            if (gated) {
                // The tone waits for the mic; its queue time arms the fallback
                // (onPermitToneQueued) and its measured end opens the gate.
                Log.i(TAG, "PTT granted: Rust DMR permit tone once the mic delivers;"
                        + " TX gate at the tone's measured end");
            } else {
                mPttHandler.postDelayed(mDelayedPermitTxRunnable, PERMIT_TONE_MIC_GUARD_MS);
                Log.i(TAG, "PTT granted: Playing " + (playedNative ? "Rust" : "Java")
                        + " DMR permit tone (" + PERMIT_TONE_MIC_GUARD_MS + "ms guard before TX)");
            }
        } else {
            s.setTalkingState(true);
            if (!mPttWatchdogHeld) {
                mPttWatchdogHeld = true;
                telemetry.startMainLooperWatchdog();
            }
            Log.i(TAG, "PTT granted: Transmitting immediately (no UI handler)");
        }
        s.updateHardwareLed(true);
        s.scheduleHardwareLedResync(HardwareLedController.LED_KEY_RESYNC_MS);
    }

    void onPermitToneQueued(long nanoTime, long toneOrdinal) {
        Handler h = mPttHandler;
        if (h == null) {
            return;
        }
        // Always posted: when the mic was already warm this runs inside grantTalkPermit.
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
        boolean wasActive = s.isTalking() || mPendingPermitTx;
        stopTalkingAndCleanup();
        if (wasActive) {
            boolean playedNative = s.playNativePttTone(se.lublin.humla.audio.RxEngineNative.RX_LOCAL_TONE_END);
            if (playedNative) {
                s.markLocalSoundPlaying(220L);
            } else if (s.mPttSoundManager != null) {
                s.mPttSoundManager.playReleaseTone();
            }
            Log.i(TAG, "PTT released: TX stopped immediately and played "
                    + (playedNative ? "Rust" : "Java") + " roger tone");
        }
    }

    /**
     * Unified cleanup whenever PTT transmission ends (normal release, TOT timeout, floor yield, or disconnect).
     */
    void stopTalkingAndCleanup() {
        mPendingPermitTx = false;
        mPermitGateNanos = 0L;
        mPermitToneQueuedNanos = 0L;
        mPermitToneOrdinal = -1L;
        s.disarmPttCapture();
        if (mPttHandler != null) {
            mPttHandler.removeCallbacks(mTotRunnable);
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
