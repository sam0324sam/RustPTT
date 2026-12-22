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

package se.lublin.humla.protocol;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.R;
import se.lublin.humla.audio.AudioInput;
import se.lublin.humla.audio.AudioOutput;
import se.lublin.humla.audio.MicWarmWindow;
import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.RxEngineNative;
import se.lublin.humla.audio.TxEngineNative;
import se.lublin.humla.audio.PreGateRing;
import se.lublin.humla.audio.SpurtLevelMeter;
import se.lublin.humla.audio.PttTxPress;
import se.lublin.humla.audio.VoiceSendQueue;
import se.lublin.humla.audio.encoder.IEncoder;
import se.lublin.humla.audio.encoder.OpusEncoder;
import se.lublin.humla.audio.encoder.ResamplingEncoder;
import se.lublin.humla.audio.inputmode.IInputMode;
import se.lublin.humla.audio.inputmode.ToggleInputMode;
import se.lublin.humla.exception.AudioException;
import se.lublin.humla.exception.AudioInitializationException;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.model.User;
import se.lublin.humla.net.HumlaConnection;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.net.PacketBuffer;
import se.lublin.humla.protobuf.Mumble;
import se.lublin.humla.util.HumlaLogger;
import se.lublin.humla.util.HumlaNetworkListener;

/**
 * Bridges the protocol's audio messages to our input and output threads.
 * A useful intermediate for reducing code coupling.
 * Audio playback and recording is exclusively controlled by the protocol.
 * Changes to input/output instance vars after the audio threads have been initialized will recreate
 * them in most cases (they're immutable for the purpose of avoiding threading issues).
 * Calling shutdown() will cleanup both input and output threads. It is safe to restart after.
 * Created by andrew on 23/04/14.
 */
public class AudioHandler extends HumlaNetworkListener implements AudioInput.AudioInputListener {
    private static final String TAG = AudioHandler.class.getName();

    public static final int SAMPLE_RATE = 48000;
    public static final int FRAME_SIZE = SAMPLE_RATE / 100;
    public static final int MAX_BUFFER_SIZE = 960;

    private final Context mContext;
    private final HumlaLogger mLogger;
    private final AudioManager mAudioManager;
    private final AudioInput mInput;
    private final AudioOutput mOutput;
    private final AudioOutput.AudioOutputListener mOutputListener;
    private final AudioEncodeListener mEncodeListener;

    /** Session id, codec, voice target and TX frame sequence (see {@link VoiceSession}). */
    private final VoiceSession mVoice = new VoiceSession();
    private IEncoder mEncoder;

    private final int mAudioStream;
    private final int mAudioSource;
    private final int mSampleRate;
    private int mBitrate;
    private int mFramesPerPacket;
    private final IInputMode mInputMode;
    private final float mAmplitudeBoost;

    private volatile boolean mInitialized;
    /** Effective muted flag: true if server-muted, self-muted, or suppressed. */
    private volatile boolean mMuted;
    private boolean mServerMuted;
    private boolean mSelfMuted;
    private boolean mSuppressed;
    private boolean mBluetoothOn;
    private volatile boolean mHalfDuplex;
    private volatile boolean mHalfDuplexStreamMuted;
    private final boolean mPreprocessorEnabled;
    private final String mEchoCancellationMethod;
    /** The last observed talking state. False if muted, or the input mode is not active. */
    private boolean mTalking;

    private final Object mEncoderLock;
    private final byte[] mSendPacketBuffer = new byte[1024];
    private final PacketBuffer mSendPacket = new PacketBuffer(mSendPacketBuffer, mSendPacketBuffer.length);

    private final AtomicLong mOpusEncodeAvgUs = new AtomicLong(0);
    // Drain AudioRecord for 400ms after PTT release (covers release tone without HAL invalidation
    // or RecordThread ring-buffer overflow) before suspending hardware mic capture.
    private static final long MIC_SUSPEND_DELAY_MS = 400L;
    private long mIdleSinceMs = 0L;
    /**
     * Conversation warm window: the mic keeps capturing (frames dropped) for a while after our
     * release or a remote spurt, so a reply press needs no mic start and no output
     * invalidation. Lock order: this, then the ToggleInputMode lock.
     */
    private final MicWarmWindow mWarmWindow = new MicWarmWindow();
    /** The record thread is stopping or has stopped the mic; guarded by {@link #mToneDeferLock}. */
    private boolean mCooling;
    /** Record thread: a held-back cooling was logged. */
    private boolean mCoolHeldLogged;
    /** Record thread only: the last frame was captured for a press (talk-on or armed). */
    private boolean mPressActive;
    /** Main thread: starts the mic for the window once the speaker has drained. */
    private final Runnable mStartWarmMic = this::startWarmMicAfterDrain;
    /**
     * How much captured audio a press keeps from the moment its mic is ready until the TX gate
     * is known. The gate (the permit tone's measured acoustic end) is decided after the fact
     * and reaches the record thread late; encoding then starts from the first sample captured
     * at the gate, out of this ring, so no word spoken right after the beep is lost however
     * late the decision arrives. Must cover mic ready -> beep end -> gate delivered (about
     * 150-250 ms) with a wide margin.
     */
    private static final long PRE_GATE_RING_MS = 600L;
    /** Record thread only. */
    private PreGateRing mPreGateRing;
    private short[] mBacklogFrame;
    /** Record thread, diagnostic: level of the first seconds of each spurt fed to the encoder. */
    private SpurtLevelMeter mTxLevel;
    /**
     * A mic whose newest frame was captured at most this long ago is already delivering: a
     * press arriving then is ready at once (warm window, or the drain after a release).
     */
    private static final long MIC_LIVE_MAX_FRAME_AGE_NANOS = 150_000_000L;
    /** The press being armed or transmitting (per-press diagnostics and mic readiness). */
    private volatile PttTxPress mPress;
    /** Encoded voice waits here while the transport cannot take it; see {@link VoiceSendQueue}. */
    private static final long SEND_QUEUE_MS = 3000L;
    /** Smallest packet (one 10 ms frame), so the queue holds at least {@link #SEND_QUEUE_MS}. */
    private static final long MIN_PACKET_MS = 10L;
    private final VoiceSendQueue mSendQueue;
    /** How long a released press's diagnostic line waits for its queue to drain. */
    private static final long PRESS_SUMMARY_MAX_WAIT_MS = 3500L;
    private static final long PRESS_SUMMARY_POLL_MS = 50L;
    private static Handler sTxHandler;

    /**
     * Shared high-priority thread for the TX path's timers and send retries, so none of them
     * waits on a busy main looper.
     */
    private static synchronized Handler txHandler() {
        if (sTxHandler == null) {
            HandlerThread t = new HandlerThread("MumlaTx",
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            t.start();
            sTxHandler = new Handler(t.getLooper());
        }
        return sTxHandler;
    }
    /**
     * While an armed press's mic start is in flight, local tones wait for it (see
     * {@link #armTransmit}): {@link #TONE_DEFER_OFF} when tones play at once,
     * {@link #TONE_DEFER_NOTHING} while waiting with nothing to play, else the tone to play
     * once the mic has started. Guarded by {@link #mToneDeferLock}.
     */
    private int mDeferredTone = TONE_DEFER_OFF;
    /**
     * Floor control: the permit tone of the current press also waits for the server's GRANTED
     * ({@link #releasePermitHold}). Guarded by {@link #mToneDeferLock}.
     */
    private boolean mPermitHeld;
    /** The held permit tone also needs the press's first captured frame (the mic was starting). */
    private boolean mPermitNeedsMic;
    private static final int TONE_DEFER_OFF = -1;
    private static final int TONE_DEFER_NOTHING = 0;
    private final Object mToneDeferLock = new Object();
    /**
     * The mic is armed only once the primed output is playing, so the speaker path takes the
     * HAL lock first: when the mic won that race the beep came 60-80 ms later. Past this, the
     * mic is armed anyway.
     */
    private static final long ARM_AFTER_PRIME_MAX_MS = 30L;
    /**
     * A press released before its mic delivered keeps later tones waiting at most this long
     * for a mic start that may still be in flight (its output invalidation would cut them).
     */
    private static final long TONE_DEFER_AFTER_RELEASE_MAX_MS = 150L;
    /** Bumped by every arm and disarm, so a late arm callback cannot re-arm a released press. */
    private final AtomicLong mArmSeq = new AtomicLong();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private volatile long mNativeAaudioInputHandle = 0L;
    private volatile boolean mAaudioTxRunning = false;
    private Thread mAaudioTxThread;

    public AudioHandler(Context context, HumlaLogger logger, int audioStream, int audioSource,
                        int sampleRate, int targetBitrate, int targetFramesPerPacket,
                        IInputMode inputMode, byte targetId, float amplitudeBoost,
                        boolean bluetoothEnabled, boolean halfDuplexEnabled,
                        boolean preprocessorEnabled, String echoCancellationMethod,
                        AudioEncodeListener encodeListener,
                        AudioOutput.AudioOutputListener outputListener) throws AudioInitializationException, NativeAudioException {
        mContext = context;
        mLogger = logger;
        mAudioStream = audioStream;
        mSampleRate = sampleRate;
        mBitrate = targetBitrate;
        mFramesPerPacket = targetFramesPerPacket;
        mInputMode = inputMode;
        mAmplitudeBoost = amplitudeBoost;
        mBluetoothOn = bluetoothEnabled;
        mHalfDuplex = halfDuplexEnabled;
        mPreprocessorEnabled = preprocessorEnabled;
        mEchoCancellationMethod = echoCancellationMethod;
        mEncodeListener = encodeListener;
        mOutputListener = outputListener;
        mSendQueue = new VoiceSendQueue(new VoiceSendQueue.Transport() {
            @Override
            public boolean isReady() {
                return encodeListener.isTransportReady();
            }

            @Override
            public void send(byte[] data, int length) {
                encodeListener.onAudioEncoded(data, length);
            }
        }, (flush, delayMs) -> txHandler().postDelayed(flush, delayMs),
                VoiceSendQueue.packetsFor(SEND_QUEUE_MS, MIN_PACKET_MS));
        mSendQueue.setListener((nanoTime, queuedBehind) -> {
            PttTxPress press = mPress;
            if (press != null) {
                press.onPacketSent(nanoTime);
            }
        });
        mTalking = false;
        mVoice.setTargetId(targetId);

        mAudioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        mEncoderLock = new Object();

        int actualSource = audioSource;
        if ("system".equals(echoCancellationMethod)) {
            // Enforce MODE_IN_COMMUNICATION for AudioManager, some AECs won't function without this.
            if (mAudioManager != null) {
                mAudioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (!mBluetoothOn) {
                    mAudioManager.setSpeakerphoneOn(true);
                }
            }
            actualSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        } else if (!mBluetoothOn) {
            // Use VOICE_RECOGNITION for a flat, unprocessed capture path so vendor hardware NS/AGC
            // does not fight the server-side DeepFilterNet3 denoiser.
            actualSource = MediaRecorder.AudioSource.VOICE_RECOGNITION;
            if (mAudioManager != null) {
                // Proactively heal any lingering MODE_IN_COMMUNICATION / earpiece routing lock.
                try {
                    mAudioManager.setSpeakerphoneOn(false);
                    if (mAudioManager.getMode() != AudioManager.MODE_NORMAL) {
                        mAudioManager.setMode(AudioManager.MODE_NORMAL);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to restore MODE_NORMAL", e);
                }
            }
        }
        mAudioSource = actualSource;

        // Always bypass Android hardware NS/AGC effects so server-side DeepFilterNet3 is the sole denoiser.
        mInput = new AudioInput(this, mAudioSource, mSampleRate, mEchoCancellationMethod, false);
        mOutput = new AudioOutput(mOutputListener);
        if (mInputMode instanceof ToggleInputMode) {
            mOutput.setRxActivityListener(new AudioOutput.RxActivityListener() {
                @Override
                public void onRemoteSpeech(boolean speaking) {
                    onRemoteSpeechChanged(speaking);
                }

                @Override
                public void onOutputDrained(long acousticEndNanos) {
                    onSpeakerDrained(acousticEndNanos);
                }

                @Override
                public void onPermitTonePresented(long startNanos, long endNanos, String level,
                                                  long toneOrdinal) {
                    PttTxPress press = mPress;
                    if (press != null && press.isOwnTone(toneOrdinal)) {
                        press.onBeepPresented(startNanos, endNanos, level);
                    }
                }
            });
        }
    }

    /** Playback thread. */
    private void onRemoteSpeechChanged(boolean speaking) {
        if (!usesWarmWindow()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (speaking) {
            mWarmWindow.onRemoteSpurtStart(now);
            mMainHandler.removeCallbacks(mStartWarmMic);
        } else if (mWarmWindow.onRemoteSpurtEnd(now)) {
            Log.i("MumlaPttDiag", "warm window: remote spurt ended, mic already warm; window restarted");
        } else {
            Log.i("MumlaPttDiag", "warm window: remote spurt ended; mic starts once the speaker is quiet");
        }
    }

    /** Playback thread: the track stopped and has sounded everything by acousticEndNanos. */
    private void onSpeakerDrained(long acousticEndNanos) {
        if (!usesWarmWindow() || !mWarmWindow.isAwaitingDrain()) {
            return;
        }
        long delayMs = Math.max(0L, (acousticEndNanos - System.nanoTime() + 999_999L) / 1_000_000L);
        mMainHandler.removeCallbacks(mStartWarmMic);
        mMainHandler.postDelayed(mStartWarmMic, delayMs);
    }

    /** Main thread, once the roger beep and tail have left the speaker. */
    private void startWarmMicAfterDrain() {
        ToggleInputMode toggle = (ToggleInputMode) mInputMode;
        boolean start;
        synchronized (mWarmWindow) {
            start = mWarmWindow.onOutputDrained(SystemClock.uptimeMillis());
            if (start) {
                toggle.setWarm(true);
            }
        }
        if (start) {
            Log.i("MumlaPttDiag", "warm window: speaker quiet after the remote spurt; starting the mic for "
                    + MicWarmWindow.WINDOW_MS / 1000L + " s");
        }
    }

    /** The window applies to the AudioRecord PTT path only (the AAudio TX path never suspends this way). */
    private boolean usesWarmWindow() {
        return mInputMode instanceof ToggleInputMode && mNativeAaudioInputHandle == 0L;
    }

    /**
     * Speculative pre-warm for a PTT key press that may follow (the key was seen in the system
     * log before the vendor's broadcast): powers the speaker path up, silently, for
     * {@code holdMs}. Does nothing audible, starts no mic and grants nothing; if no press
     * follows the hold runs out by itself.
     *
     * @return true if the output was primed
     */
    public boolean prewarmForPttKey(long holdMs) {
        // Also with a warm mic: the speaker path's power-up (~60-70 ms) is then all that
        // stands between the press and the beep.
        if (mOutput.getNativeRxHandle() == 0L) {
            return false;
        }
        return mOutput.prewarmOutput(holdMs * 1_000_000L);
    }

    /**
     * Starts the audio output and input threads.
     * Will create both the input and output modules if they haven't been created yet.
     */
    public synchronized void initialize(User self, int maxBandwidth, HumlaUDPMessageType codec) throws AudioException {
        if (mInitialized) return;
        mVoice.setSession(self.getSession());

        setMaxBandwidth(maxBandwidth);
        setCodec(codec);
        mServerMuted = self.isMuted();
        mSelfMuted = self.isSelfMuted();
        mSuppressed = self.isSuppressed();
        updateEffectiveMuted();
        startAudio(
                () -> {
                    if (!tryStartNativeAaudioInput(codec)) {
                        startRecording();
                    }
                },
                // Ensure that if a bluetooth SCO connection is active, we use the VOICE_CALL stream.
                // This is required by Android for compatibility with SCO.
                () -> mOutput.startPlaying(mBluetoothOn ? AudioManager.STREAM_VOICE_CALL : mAudioStream),
                this::stopCaptureAndPlayback);

        mInitialized = true;
    }

    /** One start-up step of {@link #initialize}. */
    interface AudioStartStep {
        void run() throws AudioException;
    }

    /**
     * Starts input, then output. If either step fails, {@code releaseStarted} stops whatever was
     * already started (the record thread, the AAudio TX loop) before the failure is rethrown, so a
     * handler that failed to initialize leaves nothing running.
     */
    static void startAudio(AudioStartStep input, AudioStartStep output, Runnable releaseStarted)
            throws AudioException {
        try {
            input.run();
            output.run();
        } catch (AudioException | RuntimeException e) {
            try {
                releaseStarted.run();
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private boolean tryStartNativeAaudioInput(HumlaUDPMessageType codec) {
        // Match AudioOutput: AAudio input only on Android 9+ (API 28). On API 27 (Anysecu G393,
        // Android 8.1) the legacy AAudio capture path runs over AudioRecord pipe and triggers
        // "AudioFlinger: overrun on read from pipe"; AudioRecord + Rust VoiceTxPipeline is stable.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Log.i(TAG, "AAudio input disabled below API 28; using AudioRecord + fused Rust TX pipeline");
            return false;
        }
        if (mBluetoothOn
                || "system".equals(mEchoCancellationMethod)
                || codec != HumlaUDPMessageType.UDPVoiceOpus
                || !(mInputMode instanceof ToggleInputMode)
                || mInput.getSampleRate() != SAMPLE_RATE
                || !NativeAudio.isAvailable()) {
            return false;
        }
        long handle = TxEngineNative.aaudioInputCreate(
                SAMPLE_RATE,
                mFramesPerPacket,
                mBitrate,
                mPreprocessorEnabled,
                mEncodeListener.getActiveNativeUdpHandle());
        if (handle == 0L) {
            return false;
        }
        mNativeAaudioInputHandle = handle;
        synchronized (mEncoderLock) {
            if (mEncoder != null) {
                mEncoder.destroy();
                mEncoder = null;
            }
        }
        synchronized (mInput) {
            mInput.shutdown();
        }
        mAaudioTxRunning = true;
        mAaudioTxThread = new Thread(this::runAaudioTxControlLoop, "HumlaAaudioTxCtrl");
        mAaudioTxThread.start();
        Log.i(TAG, "Enabled low-latency Rust AAudio input (handle=" + handle + ")");
        return true;
    }

    /**
     * Control-loop poll interval while talking. On 4G TCP ({@code UDPTunnel}) every encoded
     * 20 ms packet waits in the native fallback queue until this loop drains it, so poll fast to
     * keep TCP send jitter low; on native UDP packets are sent directly from the AAudio callback
     * and the loop only refreshes config/stats.
     */
    private static final long AAUDIO_TX_POLL_TCP_MS = 5L;
    private static final long AAUDIO_TX_POLL_UDP_MS = 20L;

    /**
     * Sends every queued TCP-fallback voice packet (incl. the Opus terminator) right now. They go
     * through the {@link VoiceSendQueue} like the record path's packets, so they wait (3 s) while
     * the transport is unavailable instead of being dropped.
     */
    private void drainAaudioFallbackPackets(long handle, byte[] fallbackBuf) {
        int pktLen;
        while ((pktLen = TxEngineNative.aaudioInputPollFallbackPacket(handle, fallbackBuf)) > 0) {
            mSendQueue.offer(fallbackBuf, pktLen);
        }
    }

    private void runAaudioTxControlLoop() {
        ToggleInputMode toggle = (ToggleInputMode) mInputMode;
        byte[] fallbackBuf = new byte[1024];
        while (mAaudioTxRunning) {
            toggle.waitForInput();
            if (!mAaudioTxRunning) {
                break;
            }
            long handle = mNativeAaudioInputHandle;
            if (handle == 0L) {
                break;
            }
            if (mMuted) {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            long udpHandle = mEncodeListener.getActiveNativeUdpHandle();
            TxEngineNative.aaudioInputSetConfig(
                    handle, true, mMuted, mVoice.targetId(), mAmplitudeBoost, udpHandle);
            if (!TxEngineNative.aaudioInputStart(handle)) {
                Log.w(TAG, "AAudio input start failed");
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            mTalking = true;
            mEncodeListener.onTalkingStateChanged(true);
            if (mHalfDuplex && mAudioManager != null) {
                mAudioManager.setStreamMute(getAudioStream(), true);
                mHalfDuplexStreamMuted = true;
            }
            while (mAaudioTxRunning && toggle.isTalkingOn() && !mMuted) {
                long curUdp = mEncodeListener.getActiveNativeUdpHandle();
                TxEngineNative.aaudioInputSetConfig(
                        handle, true, mMuted, mVoice.targetId(), mAmplitudeBoost, curUdp);
                if (curUdp == 0L) {
                    drainAaudioFallbackPackets(handle, fallbackBuf);
                }
                long stat = TxEngineNative.aaudioInputGetStats(handle);
                if (stat >= 0L) {
                    mOpusEncodeAvgUs.lazySet(stat);
                }
                try {
                    Thread.sleep(curUdp == 0L ? AAUDIO_TX_POLL_TCP_MS : AAUDIO_TX_POLL_UDP_MS);
                } catch (InterruptedException e) {
                    break;
                }
            }
            mTalking = false;
            // Immediately stop encoding and flush the Opus terminator. On 4G TCP the residual
            // audio + terminator land in the fallback queue: send them NOW (0 ms), never after the
            // mic-suspend sleep, or the receiver conceals for 400 ms and then replays the late tail.
            TxEngineNative.aaudioInputSetConfig(
                    handle, false, mMuted, mVoice.targetId(), mAmplitudeBoost,
                    mEncodeListener.getActiveNativeUdpHandle());
            drainAaudioFallbackPackets(handle, fallbackBuf);
            mEncodeListener.onTalkingStateChanged(false);
            mEncodeListener.onVoiceTerminatorSent();
            if (mHalfDuplex && mAudioManager != null && mHalfDuplexStreamMuted) {
                mAudioManager.setStreamMute(getAudioStream(), false);
                mHalfDuplexStreamMuted = false;
            }
            if (mAaudioTxRunning) {
                try {
                    Thread.sleep(MIC_SUSPEND_DELAY_MS);
                } catch (InterruptedException ignored) {
                }
            }
            TxEngineNative.aaudioInputStop(handle);
            // Defensive second drain for any packet that raced the stop.
            drainAaudioFallbackPackets(handle, fallbackBuf);
        }
    }

    private void startRecording() throws AudioException {
        synchronized (mInput) {
            if (!mInput.isRecording()) {
                mInput.startRecording();
            } else {
                throw new AudioException("Attempted to start recording while recording!");
            }
        }
    }

    private void updateEffectiveMuted() {
        mMuted = mServerMuted || mSelfMuted || mSuppressed;
    }

    /**
     * Returns whether or not the handler has been initialized.
     * @return true if the handler is ready to play and record audio.
     */
    public boolean isInitialized() {
        return mInitialized;
    }

    public boolean isPlaying() {
        synchronized (mOutput) {
            return mOutput.isPlaying();
        }
    }

    /**
     * Checks if AudioOutput is actively playing or receiving speech stream packets.
     */
    public boolean isAudioOutputActive() {
        synchronized (mOutput) {
            return mOutput.hasActiveSpeech() ||
                    (android.os.SystemClock.elapsedRealtime() - mOutput.getLastVoicePacketTime() < 400);
        }
    }

    public long getOutputNativeRxHandle() {
        return mOutput.getNativeRxHandle();
    }

    /**
     * Plays a native local tone, or, while an armed press's mic start is in flight, keeps it
     * until the mic has started (a newer tone replaces a waiting one; STOP drops it).
     */
    public boolean playNativeLocalTone(int toneType) {
        synchronized (mToneDeferLock) {
            if (mDeferredTone != TONE_DEFER_OFF && mOutput.getNativeRxHandle() != 0L) {
                mDeferredTone = toneType == RxEngineNative.RX_LOCAL_TONE_STOP
                        ? TONE_DEFER_NOTHING : toneType;
                if (toneType != RxEngineNative.RX_LOCAL_TONE_STOP) {
                    return true;
                }
            }
        }
        return mOutput.playNativeLocalTone(toneType);
    }

    /**
     * Ends the tone deferral and plays the waiting tone, if any.
     *
     * @param holdStart keep deferring if the waiting tone is the permit tone (its mic is not
     *                  ready yet); any other waiting tone is released
     * @return true if a tone was waiting and the deferral ended
     */
    private boolean releaseDeferredTone(boolean holdStart) {
        int tone;
        synchronized (mToneDeferLock) {
            tone = mDeferredTone;
            if ((holdStart || mPermitHeld) && tone == RxEngineNative.RX_LOCAL_TONE_START) {
                return false;
            }
            mDeferredTone = TONE_DEFER_OFF;
        }
        if (tone > TONE_DEFER_NOTHING) {
            mOutput.playNativeLocalTone(tone);
            if (tone == RxEngineNative.RX_LOCAL_TONE_START) {
                onPermitToneQueued();
            }
        }
        return tone != TONE_DEFER_OFF;
    }

    private boolean isToneDeferred() {
        synchronized (mToneDeferLock) {
            return mDeferredTone != TONE_DEFER_OFF;
        }
    }

    /** The permit tone went into the mixer: the beep is on its way to the speaker. */
    private void onPermitToneQueued() {
        long now = System.nanoTime();
        long ordinal = mOutput.lastPermitToneOrdinal();
        PttTxPress press = mPress;
        if (press != null) {
            press.onToneQueued(now, ordinal);
        }
        mEncodeListener.onPermitToneQueued(now, ordinal);
    }

    /** {@link #armTransmit} result: the mic captures and frames wait for the TX gate. */
    public static final int ARM_GATED = 1;
    /** {@link #armTransmit} result: the permit tone plays through the native mixer. */
    public static final int ARM_NATIVE_TONE = 2;

    /**
     * Starts a granted PTT press on the AudioRecord TX path. The order is event driven, so it
     * holds on any device whatever its start-up times:
     * <ol>
     * <li>the mic starts (or is already capturing, e.g. in the conversation warm window);</li>
     * <li>the permit tone is queued only once the first captured frame of this press has
     * arrived ({@link AudioEncodeListener#onPttMicReady}), so the mic is always capturing
     * before the beep can be heard. A mic that delivers nothing within
     * {@link PttTxPress#MIC_READY_TIMEOUT_NANOS} fails the press
     * ({@link AudioEncodeListener#onPttMicFailed}) and the beep never plays;</li>
     * <li>from mic-ready on every frame is kept with its capture time (see
     * {@link #PRE_GATE_RING_MS}) until talk-on brings the gate, the beep's measured acoustic
     * end; encoding then starts at the first sample captured at the gate.</li>
     * </ol>
     *
     * <p>On the G393 (msm8909, Android 8.1) every AudioRecord start and stop invalidates all
     * output streams (record/playback concurrency, {@code vendor.audio.rec.playback.conc.disabled}),
     * which drops whatever the AudioTrack had buffered. Queuing the tone only after the first
     * frame also keeps it out of that invalidation. The output is primed (started empty) ahead
     * of the mic so the speaker path takes the HAL lock first.
     *
     * <p>Without the native mixer nothing is armed, so the caller's Java tone keeps the old
     * fixed guard. The AAudio input path (API 28+) is not gated either.
     *
     * @param pressNanos {@link System#nanoTime()} of the key press, for diagnostics
     * @return {@link #ARM_GATED} and/or {@link #ARM_NATIVE_TONE}
     */
    public int armTransmit(long pressNanos) {
        return armTransmit(pressNanos, false);
    }

    /**
     * {@link #armTransmit(long)}, and with {@code holdPermit} the permit tone also waits for
     * {@link #releasePermitHold} (floor control: the server's GRANTED). The mic starts at once
     * either way; without the native mixer (result 0) the caller holds its own tone.
     */
    public int armTransmit(long pressNanos, boolean holdPermit) {
        synchronized (mToneDeferLock) {
            mPermitHeld = false; // a hold never outlives its press
        }
        if (mOutput.getNativeRxHandle() == 0L) {
            return 0;
        }
        // Gated only where the output reports the tone's acoustic end (the AudioTrack loop);
        // the AAudio output loop does not, so it keeps the old fixed guard.
        boolean gated = mInitialized
                && mNativeAaudioInputHandle == 0L
                && mInputMode instanceof ToggleInputMode
                && mInput.isRecording()
                && mOutput.reportsPermitToneEnd();
        if (!gated) {
            if (holdPermit) {
                synchronized (mToneDeferLock) {
                    mDeferredTone = RxEngineNative.RX_LOCAL_TONE_START;
                    mPermitHeld = true;
                    mPermitNeedsMic = false;
                }
                return ARM_NATIVE_TONE;
            }
            playNativeLocalTone(RxEngineNative.RX_LOCAL_TONE_START);
            return ARM_NATIVE_TONE;
        }
        releaseDeferredTone(false);
        mWarmWindow.onLocalPress();
        mMainHandler.removeCallbacks(mStartWarmMic);
        final long now = System.nanoTime();
        final PttTxPress press = new PttTxPress(pressNanos, now);
        mPress = press;
        mSendQueue.takeHighWater(); // per-press high-water mark
        final ToggleInputMode toggle = (ToggleInputMode) mInputMode;
        final long seq = mArmSeq.incrementAndGet();
        final Runnable armMic = () -> {
            // Under the lock disarmTransmit() takes, so a late callback can never leave the mic
            // armed (that would keep it on) after the press was released.
            synchronized (mToneDeferLock) {
                if (mArmSeq.get() == seq && !toggle.isArmed()) {
                    toggle.setArmed(true);
                }
            }
        };
        // A mic that is still delivering frames (warm window, or the drain after a release)
        // needs no start and causes no invalidation: it is ready now. Decided, and armed, under
        // the lock the record thread marks a cooling under (see beginCooling), so a mic whose
        // stop is already under way is never taken for live.
        boolean live;
        synchronized (mToneDeferLock) {
            live = !mCooling && mInput.isCaptureLive()
                    && now - mInput.getLastFrameStartNanos() <= MIC_LIVE_MAX_FRAME_AGE_NANOS;
            if (live) {
                armMic.run();
            }
        }
        if (press.onArm(live)) {
            if (holdPermit) {
                Log.i("MumlaPttDiag", "armed: mic already capturing, permit tone waits for the floor");
                synchronized (mToneDeferLock) {
                    mDeferredTone = RxEngineNative.RX_LOCAL_TONE_START;
                    mPermitHeld = true;
                    mPermitNeedsMic = false;
                }
                mEncodeListener.onPttMicReady(now);
                return ARM_GATED | ARM_NATIVE_TONE;
            }
            Log.i("MumlaPttDiag", "armed: mic already capturing, permit tone now");
            mEncodeListener.onPttMicReady(now);
            playNativeLocalTone(RxEngineNative.RX_LOCAL_TONE_START);
            onPermitToneQueued();
            return ARM_GATED | ARM_NATIVE_TONE;
        }
        synchronized (mToneDeferLock) {
            mDeferredTone = RxEngineNative.RX_LOCAL_TONE_START;
            mPermitHeld = holdPermit;
            mPermitNeedsMic = true;
        }
        boolean primed = mOutput.primeForPermitTone(armMic);
        Log.i("MumlaPttDiag", "armed: mic starting, permit tone waits for its first frame");
        if (primed) {
            txHandler().postDelayed(armMic, ARM_AFTER_PRIME_MAX_MS);
        } else {
            armMic.run();
        }
        txHandler().postDelayed(() -> checkMicReady(press, seq),
                PttTxPress.MIC_READY_TIMEOUT_NANOS / 1_000_000L);
        return ARM_GATED | ARM_NATIVE_TONE;
    }

    /**
     * Floor control: the server granted the floor, so the held permit tone may play. It plays
     * now if the mic is ready (or needs no warm-up), else on the press's first captured frame.
     * A tone already dropped (release, mic failure) stays dropped.
     */
    public void releasePermitHold() {
        synchronized (mToneDeferLock) {
            if (!mPermitHeld) {
                return;
            }
            mPermitHeld = false;
            if (mDeferredTone != RxEngineNative.RX_LOCAL_TONE_START) {
                return;
            }
            if (mPermitNeedsMic) {
                PttTxPress press = mPress;
                if (press == null || !press.isMicReady()) {
                    return; // onPressMicReady plays it
                }
            }
        }
        releaseDeferredTone(false);
    }

    /** Floor control: the MumlaPttDiag floor field of the current press. */
    public void setPressFloor(String floor) {
        PttTxPress press = mPress;
        if (press != null) {
            press.setFloor(floor);
        }
    }

    /** TX thread: fails a press whose mic delivered nothing in time. */
    private void checkMicReady(PttTxPress press, long seq) {
        synchronized (mToneDeferLock) {
            if (mPress != press || mArmSeq.get() != seq
                    || !press.isMicReadyOverdue(System.nanoTime())) {
                return;
            }
            if (mDeferredTone == RxEngineNative.RX_LOCAL_TONE_START) {
                mDeferredTone = TONE_DEFER_NOTHING;
            }
        }
        // The beep never played; end the deferral so the caller's error tone can.
        releaseDeferredTone(false);
        Log.w("MumlaPttDiag", "mic delivered no frame within "
                + PttTxPress.MIC_READY_TIMEOUT_NANOS / 1_000_000L + " ms; press fails");
        mEncodeListener.onPttMicFailed();
    }

    /**
     * Ends {@link #armTransmit}: the mic may suspend again and a permit tone still waiting for
     * the mic is dropped. A mic start already in flight still invalidates the output, so tones
     * played from now on (the release tone of a quick tap) keep waiting for it.
     */
    public void disarmTransmit() {
        final long seq;
        synchronized (mToneDeferLock) {
            seq = mArmSeq.incrementAndGet();
            if (mPermitHeld && !mPermitNeedsMic
                    && mDeferredTone == RxEngineNative.RX_LOCAL_TONE_START) {
                // Held for the floor with no mic start in flight: nothing can cut a later tone.
                mDeferredTone = TONE_DEFER_OFF;
            }
            mPermitHeld = false;
            if (mDeferredTone == RxEngineNative.RX_LOCAL_TONE_START) {
                mDeferredTone = TONE_DEFER_NOTHING;
            }
            if (mInputMode instanceof ToggleInputMode) {
                ((ToggleInputMode) mInputMode).setArmed(false);
            }
        }
        PttTxPress press = mPress;
        if (press != null) {
            press.onRelease(System.nanoTime());
            if (!press.isMicReady()) {
                // No frame was captured for it, so the record thread never saw this press:
                // its diagnostic line is complete now (nothing can have been sent).
                Log.i("MumlaPttDiag", "press: " + press.summary());
                // Released before its mic delivered: the mic may never start now, so a tone
                // played meanwhile (the roger tone) must not wait for it for long.
                txHandler().postDelayed(() -> {
                    if (mArmSeq.get() == seq && releaseDeferredTone(false)) {
                        Log.i("MumlaPttDiag", "released before the mic started; waiting tone played");
                    }
                }, TONE_DEFER_AFTER_RELEASE_MAX_MS);
            }
        }
    }

    /**
     * Record thread: the mic is capturing (or will not start after all), so a waiting tone can
     * no longer be cut by its invalidation. The permit tone keeps waiting for the press's
     * first frame.
     */
    private void onCaptureLive() {
        PttTxPress press = mPress;
        boolean holdStart = press != null && !press.isMicReady();
        if (releaseDeferredTone(holdStart)) {
            Log.i("MumlaPttDiag", "mic live; waiting tone queued");
        }
    }

    /** Record thread: this armed press's first captured frame arrived. */
    private void onPressMicReady(PttTxPress press, long nanos) {
        Log.i("MumlaPttDiag", "armed mic delivers its first frame; permit tone queued");
        mEncodeListener.onPttMicReady(nanos);
        releaseDeferredTone(false);
    }

    /**
     * Sends what waits in the voice send queue, if the transport can take it now. Any thread:
     * the flush itself runs on the TX thread, never on the caller's (a system callback thread
     * must not do a possibly blocking TCP tunnel write).
     */
    public void flushQueuedVoice() {
        txHandler().post(mSendQueue::flush);
    }

    /**
     * Drops every voice packet still waiting for the transport (the server is dead; they
     * would only arrive stale).
     */
    public void dropQueuedVoice() {
        int n = mSendQueue.dropAll();
        if (n > 0) {
            Log.w("MumlaPttDiag", "dropped " + n + " queued voice packets (server dead)");
        }
    }

    public int playNativeMop1(byte[] packedClips, float gain) {
        return mOutput.playNativeMop1(packedClips, gain);
    }

    public HumlaUDPMessageType getCodec() {
        return mVoice.codec();
    }

    public void recreateEncoder() throws NativeAudioException {
        setCodec(mVoice.codec());
    }

    public void setCodec(HumlaUDPMessageType codec) throws NativeAudioException {
        mVoice.setCodec(codec);

        if (mEncoder != null) {
            mEncoder.destroy();
            mEncoder = null;
        }

        if (codec == null) {
            Log.w(TAG, "setCodec(null) Input disabled.");
            return;
        }

        IEncoder encoder;
        switch (codec) {
            case UDPVoiceOpus:
                // The fused Rust TX pipeline is the only TX encoder: without the native library
                // there is no Opus, so fail instead of transmitting nothing.
                if (!NativeAudio.isAvailable()) {
                    Log.e(TAG, "Native audio library not loaded; cannot create the TX encoder");
                    throw new NativeAudioException("Native audio library not loaded");
                }
                encoder = new OpusEncoder(SAMPLE_RATE, 1, FRAME_SIZE, mFramesPerPacket, mBitrate,
                        MAX_BUFFER_SIZE);
                Log.i(TAG, "Enabled fused native TX pipeline (HPF + wind guard + peak limiter + Opus).");
                break;
            default:
                Log.w(TAG, "Unsupported codec (" + codec + "), Opus-only client.");
                return;
        }

        if (mInput.getSampleRate() != SAMPLE_RATE) {
            encoder = new ResamplingEncoder(encoder, 1, mInput.getSampleRate(), FRAME_SIZE, SAMPLE_RATE);
        }

        mEncoder = encoder;
    }

    public int getAudioStream() {
        return mAudioStream;
    }

    public int getAudioSource() {
        return mAudioSource;
    }

    public int getSampleRate() {
        return mSampleRate;
    }

    public int getBitrate() {
        return mBitrate;
    }

    public long getAudioInputReadErrors() {
        return mInput.getReadErrorCount();
    }

    public long getAudioTrackUnderrunCount() {
        return mOutput.getAudioTrackUnderrunCount();
    }

    public long getAudioTrackWriteErrors() {
        return mOutput.getAudioTrackWriteErrors();
    }

    public long getOpusEncodeAvgUs() {
        return mOpusEncodeAvgUs.get();
    }

    public long getOpusDecodeAvgUs() {
        return mOutput.getOpusDecodeAvgUs();
    }

    public long getJitterMissingFrames() {
        return mOutput.getJitterMissingFrames();
    }

    /**
     * Sets the maximum bandwidth available for audio input as obtained from the server.
     * Adjusts the bitrate and frames per packet accordingly to meet the server's requirement.
     * @param maxBandwidth The server-reported maximum bandwidth, in bps.
     */
    private void setMaxBandwidth(int maxBandwidth) throws AudioException {
        if (maxBandwidth == -1) {
            return;
        }
        int bitrate = mBitrate;
        int framesPerPacket = mFramesPerPacket;
        // Logic as per desktop Mumble's AudioInput::adjustBandwidth for consistency.
        if (HumlaConnection.calculateAudioBandwidth(bitrate, framesPerPacket) > maxBandwidth) {
            if (framesPerPacket <= 4 && maxBandwidth <= 32000) {
                framesPerPacket = 4;
            } else if (framesPerPacket == 1 && maxBandwidth <= 64000) {
                framesPerPacket = 2;
            } else if (framesPerPacket == 2 && maxBandwidth <= 48000) {
                framesPerPacket = 4;
            }
            while (HumlaConnection.calculateAudioBandwidth(bitrate, framesPerPacket)
                    > maxBandwidth && bitrate > 8000) {
                bitrate -= 1000;
            }
        }
        bitrate = Math.max(8000, bitrate);

        if (bitrate != mBitrate || framesPerPacket != mFramesPerPacket) {
            mBitrate = bitrate;
            mFramesPerPacket = framesPerPacket;

            mLogger.logInfo(mContext.getString(R.string.audio_max_bandwidth,
                    maxBandwidth / 1000, bitrate / 1000, framesPerPacket * 10));
        }
    }

    public int getFramesPerPacket() {
        return mFramesPerPacket;
    }

    public float getAmplitudeBoost() {
        return mAmplitudeBoost;
    }

    /**
     * Returns whether or not the audio handler is operating in half duplex mode, muting outgoing
     * audio when incoming audio is received.
     * @return true if the handler is in half duplex mode.
     */
    public boolean isHalfDuplex() {
        return mHalfDuplex;
    }

    public int getCurrentBandwidth() {
        return HumlaConnection.calculateAudioBandwidth(mBitrate, mFramesPerPacket);
    }

    /**
     * Shuts down the audio handler, halting input and output and restoring system audio mode.
     */
    public synchronized void shutdown() {
        mSendQueue.dropAll(); // ends its retries too
        if (mInputMode instanceof ToggleInputMode) {
            // The input mode outlives this handler: do not leave the next one armed or warm.
            ToggleInputMode toggle = (ToggleInputMode) mInputMode;
            synchronized (mToneDeferLock) {
                mArmSeq.incrementAndGet();
                toggle.setArmed(false);
            }
            toggle.setWarm(false);
        }
        mPress = null;
        mMainHandler.removeCallbacks(mStartWarmMic);
        mOutput.setRxActivityListener(null);
        stopCaptureAndPlayback();
        if (mAudioManager != null) {
            if (mHalfDuplexStreamMuted) {
                try {
                    mAudioManager.setStreamMute(getAudioStream(), false);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to restore half-duplex stream mute", e);
                }
                mHalfDuplexStreamMuted = false;
            }
            try {
                mAudioManager.setSpeakerphoneOn(false);
                mAudioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception e) {
                Log.w(TAG, "Failed to restore AudioManager.MODE_NORMAL", e);
            }
        }
        mInitialized = false;
        mBluetoothOn = false;

        mEncodeListener.onTalkingStateChanged(false);
    }

    /** Stops the AAudio TX loop, audio input and output, and the encoder, in shutdown's order. */
    private void stopCaptureAndPlayback() {
        mAaudioTxRunning = false;
        if (mAaudioTxThread != null) {
            mAaudioTxThread.interrupt();
            try {
                mAaudioTxThread.join(1500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mAaudioTxThread = null;
        }
        if (mNativeAaudioInputHandle != 0L) {
            TxEngineNative.aaudioInputDestroy(mNativeAaudioInputHandle);
            mNativeAaudioInputHandle = 0L;
        }
        synchronized (mInput) {
            mInput.shutdown();
        }
        synchronized (mOutput) {
            mOutput.stopPlaying();
        }
        synchronized (mEncoderLock) {
            if (mEncoder != null) {
                mEncoder.destroy();
                mEncoder = null;
            }
        }
    }

    @Override
    public void messageCodecVersion(Mumble.CodecVersion msg) {
        if (!mInitialized) {
            return; // Only listen to change events in this handler.
        }

        HumlaUDPMessageType codec;
        if (msg.hasOpus() && msg.getOpus()) {
            codec = HumlaUDPMessageType.UDPVoiceOpus;
        } else if (msg.hasBeta() && !msg.getPreferAlpha()) {
            codec = HumlaUDPMessageType.UDPVoiceCELTBeta;
        } else {
            codec = HumlaUDPMessageType.UDPVoiceCELTAlpha;
        }

        if (codec != mVoice.codec()) {
            try {
                synchronized (mEncoderLock) {
                    setCodec(codec);
                }
            } catch (NativeAudioException e) {
                Log.w(TAG, "Failed switching codec to " + codec, e);
            }
        }
    }

    @Override
    public void messageServerSync(Mumble.ServerSync msg) {
        try {
            setMaxBandwidth(msg.hasMaxBandwidth() ? msg.getMaxBandwidth() : -1);
        } catch (AudioException e) {
            Log.w(TAG, "Failed setting max bandwidth", e);
        }
    }

    @Override
    public void messageUserState(Mumble.UserState msg) {
        if (!mInitialized) {
            return; // We shouldn't initialize on UserState- wait for ServerSync.
        }

        // Update individual mute flags so partial delta updates do not clobber other mute states.
        if (msg.hasSession() && msg.getSession() == mVoice.session() &&
                (msg.hasMute() || msg.hasSelfMute() || msg.hasSuppress())) {
            if (msg.hasMute()) {
                mServerMuted = msg.getMute();
            }
            if (msg.hasSelfMute()) {
                mSelfMuted = msg.getSelfMute();
            }
            if (msg.hasSuppress()) {
                mSuppressed = msg.getSuppress();
            }
            updateEffectiveMuted();
        }
    }

    @Override
    public void messageVoiceData(byte[] data, HumlaUDPMessageType messageType) {
        mOutput.queueVoiceData(data, data != null ? data.length : 0, messageType);
    }

    @Override
    public void messageVoiceData(byte[] data, int length, HumlaUDPMessageType messageType) {
        mOutput.queueVoiceData(data, length, messageType);
    }

    @Override
    public void onAudioInputReceived(short[] frame, int frameSize) {
        ToggleInputMode toggle = mInputMode instanceof ToggleInputMode
                ? (ToggleInputMode) mInputMode : null;
        boolean muted = mMuted; // read once: the mute may change mid-frame
        boolean talkOn = mInputMode.shouldTransmit(frame, frameSize) && !muted;
        boolean talking = talkOn;
        PreGateRing.Selection fromRing = null;
        if (toggle != null) {
            boolean armed = toggle.isArmed();
            PttTxPress press = mPress;
            if (press != null && armed && press.onFrame(System.nanoTime())) {
                onPressMicReady(press, press.micReadyNanos());
            } else if (isToneDeferred()) {
                onCaptureLive();
            }
            if (muted) {
                // Muted (server mute, suppress or self mute): nothing captured now may ever be
                // sent, so none of it is kept, and frames kept before the mute go too (the
                // gap would break the ring's contiguous timeline). After the unmute the old
                // gate predates everything kept, so encoding starts at the first new frame.
                if (mPreGateRing != null && mPreGateRing.size() > 0) {
                    mPreGateRing.clear();
                }
            } else if (!mTalking && (armed || talkOn)) {
                // Before the gate: keep every frame with its capture time. Once talk-on brings
                // the gate, encoding starts at the first sample captured at it, however late
                // the decision reached this thread.
                PreGateRing ring = preGateRing();
                ring.push(frame, frameSize, mInput.getLastFrameStartNanos());
                talking = false;
                if (talkOn) {
                    fromRing = ring.select(toggle.getGateOpenNanos(), mInput.getSampleRate());
                    talking = fromRing != null;
                }
            } else if (!armed && !talkOn && mPreGateRing != null && mPreGateRing.size() > 0) {
                Log.i("MumlaPttDiag", "released before the TX gate: " + mPreGateRing.size()
                        + " captured frames discarded, nothing sent");
                mPreGateRing.clear();
            }
        }

        boolean terminated = false;
        if (mTalking ^ talking) {
            mEncodeListener.onTalkingStateChanged(talking);
            if (talking) {
                int rate = mInput.getSampleRate();
                if (mTxLevel == null || mTxLevel.sampleRate() != rate) {
                    mTxLevel = new SpurtLevelMeter("TX pre-encoder", rate);
                }
                mTxLevel.start();
            } else if (mTxLevel != null) {
                String level = mTxLevel.end();
                if (level != null) {
                    Log.i(SpurtLevelMeter.TAG, level + " (released)");
                }
            }
            if (mHalfDuplex && mAudioManager != null) {
                mAudioManager.setStreamMute(getAudioStream(), talking);
                mHalfDuplexStreamMuted = talking;
            }

            synchronized (mEncoderLock) {
                // Terminate encoding when talking stops.
                if (!talking && mEncoder != null) {
                    try {
                        int beforeFrames = mEncoder.getBufferedFrames();
                        mEncoder.terminate();
                        terminated = true;
                        int paddedFrames = mEncoder.getBufferedFrames() - beforeFrames;
                        if (paddedFrames > 0) {
                            mVoice.addFrames(paddedFrames);
                        }
                    } catch (NativeAudioException e) {
                        Log.w(TAG, "Encoder terminate failed", e);
                    }
                }
            }
        }

        if (talking) {
            mIdleSinceMs = 0L;
            if (fromRing != null) {
                encodeFromRing(fromRing, toggle.getGateOpenNanos());
            } else {
                encodeFrame(frame, frameSize);
            }
        }

        synchronized (mEncoderLock) {
            if (mEncoder != null && mEncoder.isReady()) {
                sendEncodedAudio();
            }
        }
        if (terminated) {
            mEncodeListener.onVoiceTerminatorSent();
        }

        mTalking = talking;
        if (toggle != null) {
            boolean pressActive = talkOn || toggle.isArmed();
            if (mPressActive && !pressActive) {
                if (usesWarmWindow()) {
                    mWarmWindow.onLocalRelease(SystemClock.uptimeMillis());
                    Log.i("MumlaPttDiag", "warm window: own release; mic stays warm for "
                            + MicWarmWindow.WINDOW_MS / 1000L + " s");
                }
                logPressSummary(mPress, SystemClock.uptimeMillis());
            }
            mPressActive = pressActive;
        }
        if (!talking) {
            if (toggle != null) {
                long now = SystemClock.uptimeMillis();
                if (talkOn || toggle.isArmed()) {
                    // Armed or waiting for the gate: keep the mic warm.
                    mIdleSinceMs = 0L;
                } else if (mIdleSinceMs == 0L) {
                    mIdleSinceMs = now;
                } else if (now - mIdleSinceMs >= MIC_SUSPEND_DELAY_MS && mayCoolMic(toggle, now)
                        && beginCooling(toggle)) {
                    // Past the release drain and the conversation warm window: frames were
                    // dropped all along; now the mic itself stops.
                    mIdleSinceMs = 0L;
                    if (mInput.isRecording()) {
                        // Stop AudioRecord on the record thread itself (lock-free, zero deadlock)
                        // after draining past the PTT release tone window.
                        mInput.suspendHardwareCapture();
                        // That stop invalidated our idle AudioTrack (see armTransmit); re-create
                        // it now so the next press does not pay for it.
                        mOutput.refreshIdleTrack();
                        waitToResumeCapture(toggle);
                        endCooling();
                        // Mic started, or disarmed before it could start: either way no
                        // invalidation is coming, so a waiting tone can play.
                        onCaptureLive();
                    } else {
                        endCooling();
                    }
                }
            } else {
                mInputMode.waitForInput();
            }
        }
    }

    /** Record thread: the pre-gate ring, sized for the current capture format. */
    private PreGateRing preGateRing() {
        int frameSize = mInput.getFrameSize();
        if (mPreGateRing == null || mBacklogFrame == null || mBacklogFrame.length != frameSize) {
            mPreGateRing = new PreGateRing(PreGateRing.framesFor(PRE_GATE_RING_MS, frameSize,
                    mInput.getSampleRate()), frameSize);
            mBacklogFrame = new short[frameSize];
        }
        return mPreGateRing;
    }

    /**
     * Record thread: talk-on with its gate. Encodes, in capture order, every kept frame from
     * the one containing the gate (its samples before the gate silenced) to the newest, then
     * empties the ring.
     */
    private void encodeFromRing(PreGateRing.Selection from, long gateNanos) {
        PreGateRing ring = mPreGateRing;
        long firstCapture = from.captureNanos;
        int backlog = ring.size() - from.index;
        long now = System.nanoTime();
        PttTxPress press = mPress;
        if (press != null) {
            press.onFirstEncoded(firstCapture, now, backlog, from.gateBeforeRing);
        }
        Log.i("MumlaPttDiag", "TX gate: encoding from " + (now - firstCapture) / 1_000_000L
                + " ms ago (gate " + (now - gateNanos) / 1_000_000L + " ms ago), " + backlog
                + " kept frames" + (from.gateBeforeRing
                ? "; the gate predates the oldest kept frame (" + ring.droppedFrames()
                + " overwritten)" : ""));
        for (int i = from.index; i < ring.size(); i++) {
            int n = ring.copy(i, mBacklogFrame);
            if (i == from.index && from.silenceSamples > 0) {
                Arrays.fill(mBacklogFrame, 0, Math.min(from.silenceSamples, n), (short) 0);
            }
            encodeFrame(mBacklogFrame, n);
        }
        ring.clear();
    }

    /** Record thread: encodes one captured frame and sends any packet it completes. */
    private void encodeFrame(short[] frame, int frameSize) {
        int expectedFrameSize = mInput.getFrameSize();
        if (frameSize < expectedFrameSize) {
            Arrays.fill(frame, frameSize, expectedFrameSize, (short) 0);
        }
        // Boost/reduce amplitude based on user preference
        if (mAmplitudeBoost != 1.0f) {
            for (int i = 0; i < frameSize; i++) {
                float val = frame[i] * mAmplitudeBoost;
                if (val > Short.MAX_VALUE) {
                    val = Short.MAX_VALUE;
                } else if (val < Short.MIN_VALUE) {
                    val = Short.MIN_VALUE;
                }
                frame[i] = (short) val;
            }
        }

        SpurtLevelMeter meter = mTxLevel;
        if (meter != null) {
            String level = meter.feed(frame, expectedFrameSize);
            if (level != null) {
                Log.i(SpurtLevelMeter.TAG, level);
            }
        }
        synchronized (mEncoderLock) {
            if (mEncoder != null) {
                try {
                    long startNs = System.nanoTime();
                    int encoded = mEncoder.encode(frame, expectedFrameSize);
                    if (encoded > 0) {
                        long elapsedUs = (System.nanoTime() - startNs) / 1000L;
                        long prev = mOpusEncodeAvgUs.get();
                        mOpusEncodeAvgUs.lazySet(prev == 0L ? elapsedUs : ((prev * 7L + elapsedUs) / 8L));
                    }
                    mVoice.addFrames(1);
                } catch (NativeAudioException e) {
                    Log.w(TAG, "Encoder encode failed", e);
                }
                if (mEncoder.isReady()) {
                    sendEncodedAudio();
                }
            }
        }
    }

    /**
     * Talk-on is about to open the gate at {@code gateNanos}; {@code source} says how its time
     * was found (diagnostics only).
     */
    public void noteTxGate(long gateNanos, String source) {
        PttTxPress press = mPress;
        if (press != null) {
            press.onGate(gateNanos, source);
        }
    }

    /**
     * Logs a released press's diagnostic line once its voice has left (or after
     * {@link #PRESS_SUMMARY_MAX_WAIT_MS}), so the first packet and the queue's high-water mark
     * are in it.
     */
    private void logPressSummary(PttTxPress press, long releasedAtMs) {
        if (press == null) {
            return;
        }
        txHandler().postDelayed(() -> {
            if (mSendQueue.size() > 0
                    && SystemClock.uptimeMillis() - releasedAtMs < PRESS_SUMMARY_MAX_WAIT_MS) {
                logPressSummary(press, releasedAtMs);
                return;
            }
            press.onQueueHighWater(mSendQueue.takeHighWater());
            Log.i("MumlaPttDiag", "press: " + press.summary());
        }, PRESS_SUMMARY_POLL_MS);
    }

    /** Record thread: true once the warm window (if any) is over and the mic may suspend. */
    private boolean mayCoolMic(ToggleInputMode toggle, long nowMs) {
        synchronized (mWarmWindow) {
            if (!mWarmWindow.mayCool(nowMs)) {
                if (!mCoolHeldLogged && !mWarmWindow.isWarm(nowMs)) {
                    mCoolHeldLogged = true;
                    Log.i("MumlaPttDiag", "warm window over; the mic stays on until the remote"
                            + " speech ends and the speaker drains");
                }
                return false;
            }
            mCoolHeldLogged = false;
            toggle.setWarm(false);
            return true;
        }
    }

    /**
     * Record thread: the mic is about to stop. Marks it cooling under the lock
     * {@link #armTransmit} decides "mic live" under, so a press either arms first (and the
     * mic stays on) or sees the cooling and takes the cold path: its permit tone then waits
     * for the first real frame after the restart, never for a stop already under way.
     *
     * @return false if a press is active and the mic must stay on
     */
    private boolean beginCooling(ToggleInputMode toggle) {
        synchronized (mToneDeferLock) {
            if (toggle.isArmed() || toggle.isTalkingOn()) {
                return false;
            }
            mCooling = true;
            return true;
        }
    }

    /** Record thread: the mic is capturing again (or will not stop after all). */
    private void endCooling() {
        synchronized (mToneDeferLock) {
            mCooling = false;
        }
    }

    /**
     * Record thread, mic suspended: waits for a press (talk-on or armed) or the warm window,
     * and restarts capture for it. A warm wake is dropped if a remote spurt began meanwhile:
     * the mic start would invalidate the track playing it.
     */
    private void waitToResumeCapture(ToggleInputMode toggle) {
        while (mInput.isRecording()) {
            toggle.waitForInputOrArmed();
            if (Thread.currentThread().isInterrupted() || !mInput.isRecording()) {
                return;
            }
            if (toggle.isTalkingOn() || toggle.isArmed()) {
                mInput.resumeHardwareCapture();
                return;
            }
            if (!toggle.isWarm()) {
                continue; // disarmed before the mic could start: keep waiting
            }
            boolean start;
            synchronized (mWarmWindow) {
                start = mWarmWindow.mayStartForWindow(SystemClock.uptimeMillis());
                if (!start) {
                    toggle.setWarm(false);
                }
            }
            if (start) {
                mInput.resumeHardwareCapture();
                // The start invalidated the idle track (stopped, silent); re-create it now.
                mOutput.refreshIdleTrack();
                Log.i("MumlaPttDiag", "warm window: mic started, frames dropped until a press");
                return;
            }
            Log.i("MumlaPttDiag", "warm window: remote speech began before the mic started; mic stays off");
        }
    }

    public void setVoiceTargetId(byte id) {
        mVoice.setTargetId(id);
    }

    public void clearVoiceTarget() {
        // A target ID of 0 indicates normal talking.
        mVoice.setTargetId((byte) 0);
    }

    /**
     * Fetches the buffered audio from the current encoder and sends it to the server.
     * Reuses mSendPacketBuffer and mSendPacket for zero-GC operation on the UDP fast path.
     */
    private void sendEncodedAudio() {
        int frames = mEncoder.getBufferedFrames();

        int flags = mVoice.headerFlags();

        final byte[] packetBuffer = mSendPacketBuffer;
        packetBuffer[0] = (byte) (flags & 0xFF);

        mSendPacket.clear();
        mSendPacket.skip(1);
        mSendPacket.writeLong(mVoice.sequenceFor(frames));
        mEncoder.getEncodedData(mSendPacket);
        int length = mSendPacket.size();

        // Through the send queue: out at once while the transport can take it, held in order
        // (sequence numbers already set) while it cannot.
        mSendQueue.offer(packetBuffer, length);
    }

    public interface AudioEncodeListener {
        void onAudioEncoded(byte[] data, int length);
        void onTalkingStateChanged(boolean talking);
        default long getActiveNativeUdpHandle() {
            return 0L;
        }

        /** The connection can take a voice packet now (else packets wait in order). */
        default boolean isTransportReady() {
            return true;
        }

        /** A granted press's mic delivered its first frame (record or calling thread). */
        default void onPttMicReady(long nanoTime) {
        }

        /** A granted press's mic delivered nothing in time; the beep was not played. */
        default void onPttMicFailed() {
        }

        /** A spurt's voice terminator was handed to the transport (record or AAudio TX thread). */
        default void onVoiceTerminatorSent() {
        }

        /** The permit tone {@code toneOrdinal} went into the mixer at {@code nanoTime}. */
        default void onPermitToneQueued(long nanoTime, long toneOrdinal) {
        }
    }

    /**
     * A builder to configure and instantiate the audio protocol handler.
     */
    public static class Builder {
        private Context mContext;
        private HumlaLogger mLogger;
        private int mAudioStream;
        private int mAudioSource;
        private int mTargetBitrate;
        private int mTargetFramesPerPacket;
        private int mInputSampleRate;
        private float mAmplitudeBoost;
        private boolean mBluetoothEnabled;
        private boolean mHalfDuplexEnabled;
        private boolean mPreprocessorEnabled;
        private String mEchoCancellationMethod;
        private IInputMode mInputMode;
        private AudioEncodeListener mEncodeListener;
        private AudioOutput.AudioOutputListener mTalkingListener;

        public Builder setContext(Context context) {
            mContext = context;
            return this;
        }

        public Builder setLogger(HumlaLogger logger) {
            mLogger = logger;
            return this;
        }

        public Builder setAudioStream(int audioStream) {
            mAudioStream = audioStream;
            return this;
        }

        public Builder setAudioSource(int audioSource) {
            mAudioSource = audioSource;
            return this;
        }

        public Builder setTargetBitrate(int targetBitrate) {
            mTargetBitrate = targetBitrate;
            return this;
        }

        public Builder setTargetFramesPerPacket(int targetFramesPerPacket) {
            mTargetFramesPerPacket = targetFramesPerPacket;
            return this;
        }

        public Builder setInputSampleRate(int inputSampleRate) {
            mInputSampleRate = inputSampleRate;
            return this;
        }

        public Builder setAmplitudeBoost(float amplitudeBoost) {
            mAmplitudeBoost = amplitudeBoost;
            return this;
        }

        public Builder setBluetoothEnabled(boolean bluetoothEnabled) {
            mBluetoothEnabled = bluetoothEnabled;
            return this;
        }

        public Builder setHalfDuplexEnabled(boolean halfDuplexEnabled) {
            mHalfDuplexEnabled = halfDuplexEnabled;
            return this;
        }

        public Builder setPreprocessorEnabled(boolean preprocessorEnabled) {
            mPreprocessorEnabled = preprocessorEnabled;
            return this;
        }

        public Builder setEchoCancellationMethod(String echoCancellationMethod) {
            mEchoCancellationMethod = echoCancellationMethod;
            return this;
        }

        public Builder setEncodeListener(AudioEncodeListener encodeListener) {
            mEncodeListener = encodeListener;
            return this;
        }

        public Builder setTalkingListener(AudioOutput.AudioOutputListener talkingListener) {
            mTalkingListener = talkingListener;
            return this;
        }

        public Builder setInputMode(IInputMode inputMode) {
            mInputMode = inputMode;
            return this;
        }

        /**
         * Creates a new AudioHandler for the given session and begins managing input/output.
         * @return An initialized audio handler.
         */
        public AudioHandler initialize(User self, int maxBandwidth, HumlaUDPMessageType codec, byte targetId) throws AudioException {
            AudioHandler handler = new AudioHandler(mContext, mLogger, mAudioStream, mAudioSource,
                    mInputSampleRate, mTargetBitrate, mTargetFramesPerPacket, mInputMode, targetId,
                    mAmplitudeBoost, mBluetoothEnabled, mHalfDuplexEnabled,
                    mPreprocessorEnabled, mEchoCancellationMethod, mEncodeListener, mTalkingListener);
            handler.initialize(self, maxBandwidth, codec);
            return handler;
        }
    }
}
