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
import se.lublin.humla.audio.TxFrameGate;
import se.lublin.humla.audio.encoder.IEncoder;
import se.lublin.humla.audio.encoder.OpusEncoder;
import se.lublin.humla.audio.encoder.PreprocessingEncoder;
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

    private int mSession;
    private HumlaUDPMessageType mCodec;
    private IEncoder mEncoder;
    private int mFrameCounter;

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
    private volatile byte mTargetId;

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
    /** Record thread only: the last frame was captured for a press (talk-on or armed). */
    private boolean mPressActive;
    /** Main thread: starts the mic for the window once the speaker has drained. */
    private final Runnable mStartWarmMic = this::startWarmMicAfterDrain;
    /** Record thread only: drops PTT frames captured before the permit tone ended. */
    private final TxFrameGate mTxGate = new TxFrameGate();
    /**
     * While an armed press's mic start is in flight, local tones wait for it (see
     * {@link #armTransmit}): {@link #TONE_DEFER_OFF} when tones play at once,
     * {@link #TONE_DEFER_NOTHING} while waiting with nothing to play, else the tone to play
     * once the mic has started. Guarded by {@link #mToneDeferLock}.
     */
    private int mDeferredTone = TONE_DEFER_OFF;
    private static final int TONE_DEFER_OFF = -1;
    private static final int TONE_DEFER_NOTHING = 0;
    private final Object mToneDeferLock = new Object();
    /**
     * The mic is armed only once the primed output is playing, so the speaker path takes the
     * HAL lock first: when the mic won that race the beep came 60-80 ms later. Past this, the
     * mic is armed anyway.
     */
    private static final long ARM_AFTER_PRIME_MAX_MS = 30L;
    /** Bumped by every arm and disarm, so a late arm callback cannot re-arm a released press. */
    private final AtomicLong mArmSeq = new AtomicLong();
    /**
     * Safety net only: longest the permit tone waits for the record thread to start the mic.
     * On the G393 the policy's output invalidation waits for the HAL lock, which the speaker
     * path holds while it powers up (~55-75 ms), and AudioRecord.startRecording() returns 3-5 ms
     * after it. A 60 ms timer raced that and lost the tone's first 20-45 ms on 3 of 5 presses.
     */
    private static final long PERMIT_TONE_MAX_DEFER_MS = 150L;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Diagnostics: log the first captured frame of an armed press and the first packet sent. */
    private volatile boolean mLogFirstArmedFrame;
    private boolean mLogFirstPacket;
    private final Runnable mPermitToneFallback = () -> {
        if (releaseDeferredTone()) {
            Log.w("MumlaPttDiag", "mic did not start within " + PERMIT_TONE_MAX_DEFER_MS
                    + " ms; playing the waiting tone anyway");
        }
    };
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
        mTalking = false;
        mTargetId = targetId;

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
            mWarmWindow.onRemoteSpurtStart();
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
        mSession = self.getSession();

        setMaxBandwidth(maxBandwidth);
        setCodec(codec);
        mServerMuted = self.isMuted();
        mSelfMuted = self.isSelfMuted();
        mSuppressed = self.isSuppressed();
        updateEffectiveMuted();
        if (!tryStartNativeAaudioInput(codec)) {
            startRecording();
        }
        // Ensure that if a bluetooth SCO connection is active, we use the VOICE_CALL stream.
        // This is required by Android for compatibility with SCO.
        mOutput.startPlaying(mBluetoothOn ? AudioManager.STREAM_VOICE_CALL : mAudioStream);

        mInitialized = true;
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
        long handle = NativeAudio.aaudioInputCreate(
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

    /** Sends every queued TCP-fallback voice packet (incl. the Opus terminator) right now. */
    private void drainAaudioFallbackPackets(long handle, byte[] fallbackBuf) {
        int pktLen;
        while ((pktLen = NativeAudio.aaudioInputPollFallbackPacket(handle, fallbackBuf)) > 0) {
            mEncodeListener.onAudioEncoded(fallbackBuf, pktLen);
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
            NativeAudio.aaudioInputSetConfig(
                    handle, true, mMuted, mTargetId, mAmplitudeBoost, udpHandle);
            if (!NativeAudio.aaudioInputStart(handle)) {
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
                NativeAudio.aaudioInputSetConfig(
                        handle, true, mMuted, mTargetId, mAmplitudeBoost, curUdp);
                if (curUdp == 0L) {
                    drainAaudioFallbackPackets(handle, fallbackBuf);
                }
                long stat = NativeAudio.aaudioInputGetStats(handle);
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
            NativeAudio.aaudioInputSetConfig(
                    handle, false, mMuted, mTargetId, mAmplitudeBoost,
                    mEncodeListener.getActiveNativeUdpHandle());
            drainAaudioFallbackPackets(handle, fallbackBuf);
            mEncodeListener.onTalkingStateChanged(false);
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
            NativeAudio.aaudioInputStop(handle);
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
                mDeferredTone = toneType == NativeAudio.RX_LOCAL_TONE_STOP
                        ? TONE_DEFER_NOTHING : toneType;
                if (toneType != NativeAudio.RX_LOCAL_TONE_STOP) {
                    return true;
                }
            }
        }
        return mOutput.playNativeLocalTone(toneType);
    }

    /** Ends the tone deferral and plays the waiting tone, if any. @return true if one was waiting */
    private boolean releaseDeferredTone() {
        int tone;
        synchronized (mToneDeferLock) {
            tone = mDeferredTone;
            mDeferredTone = TONE_DEFER_OFF;
        }
        mMainHandler.removeCallbacks(mPermitToneFallback);
        if (tone > TONE_DEFER_NOTHING) {
            mOutput.playNativeLocalTone(tone);
        }
        return tone != TONE_DEFER_OFF;
    }

    private boolean isToneDeferred() {
        synchronized (mToneDeferLock) {
            return mDeferredTone != TONE_DEFER_OFF;
        }
    }

    /** {@link #armTransmit} result: the mic pre-warms and frames wait for the TX gate. */
    public static final int ARM_GATED = 1;
    /** {@link #armTransmit} result: the permit tone plays through the native mixer. */
    public static final int ARM_NATIVE_TONE = 2;

    /**
     * Starts a granted PTT press: plays the native permit tone and, on the AudioRecord TX path,
     * starts the mic at once with every frame dropped until talk-on opens the gate (see
     * {@link ToggleInputMode#setTalkingOn(boolean, long)}).
     *
     * <p>On the G393 (msm8909, Android 8.1) the CAF audio policy has record/playback
     * concurrency on ({@code vendor.audio.rec.playback.conc.disabled=true}): every AudioRecord
     * start and stop invalidates all output streams, which kills our AudioTrack and drops
     * whatever it had buffered. So when the mic must start, the output is started first
     * (empty, to claim the HAL ahead of the mic) and the tone is queued only once AudioRecord
     * has started. The invalidation itself happens only once the speaker path has powered up
     * (it waits for the HAL lock), so startRecording() returning is the earliest safe moment and
     * costs the beep nothing: the speaker could not play it any sooner. The tone then goes into
     * the re-created track and plays whole.
     *
     * <p>Without the native mixer nothing is armed, so the caller's Java tone keeps the old
     * fixed guard.
     *
     * @return {@link #ARM_GATED} and/or {@link #ARM_NATIVE_TONE}
     */
    public int armTransmit() {
        if (mOutput.getNativeRxHandle() == 0L) {
            return 0;
        }
        boolean gated = mInitialized
                && mNativeAaudioInputHandle == 0L
                && mInputMode instanceof ToggleInputMode
                && mInput.isRecording();
        if (!gated) {
            playNativeLocalTone(NativeAudio.RX_LOCAL_TONE_START);
            return ARM_NATIVE_TONE;
        }
        releaseDeferredTone();
        mWarmWindow.onLocalPress();
        mMainHandler.removeCallbacks(mStartWarmMic);
        // A mic that is still capturing (conversation warm window, or the 400 ms after a
        // release) needs no start and causes no invalidation, so the tone can play at once.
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
        boolean defer = !mInput.isCaptureLive() && mOutput.primeForPermitTone(armMic);
        if (defer) {
            synchronized (mToneDeferLock) {
                mDeferredTone = NativeAudio.RX_LOCAL_TONE_START;
            }
            mMainHandler.postDelayed(mPermitToneFallback, PERMIT_TONE_MAX_DEFER_MS);
        } else {
            playNativeLocalTone(NativeAudio.RX_LOCAL_TONE_START);
        }
        Log.i("MumlaPttDiag", "armed: " + (defer ? "mic pre-warm, permit tone waits for the mic"
                : "mic already warm, permit tone now"));
        mLogFirstArmedFrame = true;
        if (defer) {
            mMainHandler.postDelayed(armMic, ARM_AFTER_PRIME_MAX_MS);
        } else {
            armMic.run();
        }
        return ARM_GATED | ARM_NATIVE_TONE;
    }

    /**
     * Ends {@link #armTransmit}: the mic may suspend again and a permit tone still waiting for
     * the mic is dropped. A mic start already in flight still invalidates the output, so tones
     * played from now on (the release tone of a quick tap) keep waiting for it.
     */
    public void disarmTransmit() {
        synchronized (mToneDeferLock) {
            mArmSeq.incrementAndGet();
            if (mDeferredTone == NativeAudio.RX_LOCAL_TONE_START) {
                mDeferredTone = TONE_DEFER_NOTHING;
            }
            if (mInputMode instanceof ToggleInputMode) {
                ((ToggleInputMode) mInputMode).setArmed(false);
            }
        }
    }

    /**
     * Record thread: the mic is capturing (or will not start after all), so a waiting tone can
     * no longer be cut by its invalidation.
     */
    private void onCaptureLive() {
        if (releaseDeferredTone()) {
            Log.i("MumlaPttDiag", "mic live; waiting tone queued");
        }
    }

    public int playNativeMop1(byte[] packedClips, float gain) {
        return mOutput.playNativeMop1(packedClips, gain);
    }

    public HumlaUDPMessageType getCodec() {
        return mCodec;
    }

    public void recreateEncoder() throws NativeAudioException {
        setCodec(mCodec);
    }

    public void setCodec(HumlaUDPMessageType codec) throws NativeAudioException {
        mCodec = codec;

        if (mEncoder != null) {
            mEncoder.destroy();
            mEncoder = null;
        }

        if (codec == null) {
            Log.w(TAG, "setCodec(null) Input disabled.");
            return;
        }

        boolean useFusedTxPipeline = NativeAudio.isAvailable() && !mInput.isHardwarePreprocessingActive();
        IEncoder encoder;
        switch (codec) {
            case UDPVoiceOpus:
                encoder = new OpusEncoder(SAMPLE_RATE, 1, FRAME_SIZE, mFramesPerPacket, mBitrate,
                        MAX_BUFFER_SIZE, useFusedTxPipeline);
                if (useFusedTxPipeline) {
                    Log.i(TAG, "Enabled fused native TX pipeline (HPF + wind guard + peak limiter + Opus).");
                }
                break;
            default:
                Log.w(TAG, "Unsupported codec (" + codec + "), Opus-only client.");
                return;
        }

        if (mPreprocessorEnabled && !useFusedTxPipeline) {
            if (mInput.isHardwarePreprocessingActive()) {
                Log.i(TAG, "Skipping software PreprocessingEncoder (hardware NS + AGC active).");
            } else {
                Log.i(TAG, "Enabling software PreprocessingEncoder (RNNoise AI denoiser).");
                encoder = new PreprocessingEncoder(encoder, FRAME_SIZE, SAMPLE_RATE);
            }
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
            NativeAudio.aaudioInputDestroy(mNativeAaudioInputHandle);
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

        if (codec != mCodec) {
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
        if (msg.hasSession() && msg.getSession() == mSession &&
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
        boolean talkOn = mInputMode.shouldTransmit(frame, frameSize) && !mMuted;
        boolean talking = talkOn;
        if (toggle != null) {
            if (isToneDeferred()) {
                onCaptureLive();
            }
            if (mLogFirstArmedFrame && toggle.isArmed()) {
                mLogFirstArmedFrame = false;
                Log.i("MumlaPttDiag", "armed mic delivers its first frame");
            }
            // Frames from before the gate (permit tone still sounding) are dropped unencoded.
            int droppedBefore = mTxGate.droppedBeforeGate();
            talking = mTxGate.admit(talkOn, toggle.getGateOpenNanos(), mInput.getLastFrameStartNanos());
            if (talking && !mTalking) {
                mLogFirstPacket = true;
                Log.i("MumlaPttDiag", "TX gate open: first frame starts "
                        + (mInput.getLastFrameStartNanos() - toggle.getGateOpenNanos()) / 1_000_000L
                        + " ms after the gate; dropped " + droppedBefore + " pre-gate frames");
            }
        }

        if (mTalking ^ talking) {
            mEncodeListener.onTalkingStateChanged(talking);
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
                        int paddedFrames = mEncoder.getBufferedFrames() - beforeFrames;
                        if (paddedFrames > 0) {
                            mFrameCounter += paddedFrames;
                        }
                    } catch (NativeAudioException e) {
                        Log.w(TAG, "Encoder terminate failed", e);
                    }
                }
            }
        }

        if (talking) {
            mIdleSinceMs = 0L;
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
                        mFrameCounter++;
                    } catch (NativeAudioException e) {
                        Log.w(TAG, "Encoder encode failed", e);
                    }
                }
            }
        }

        synchronized (mEncoderLock) {
            if (mEncoder != null && mEncoder.isReady()) {
                sendEncodedAudio();
            }
        }

        mTalking = talking;
        if (toggle != null) {
            boolean pressActive = talkOn || toggle.isArmed();
            if (mPressActive && !pressActive && usesWarmWindow()) {
                mWarmWindow.onLocalRelease(SystemClock.uptimeMillis());
                Log.i("MumlaPttDiag", "warm window: own release; mic stays warm for "
                        + MicWarmWindow.WINDOW_MS / 1000L + " s");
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
                } else if (now - mIdleSinceMs >= MIC_SUSPEND_DELAY_MS && mayCoolMic(toggle, now)) {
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
                        // Mic started, or disarmed before it could start: either way no
                        // invalidation is coming, so a waiting tone can play.
                        onCaptureLive();
                    }
                }
            } else {
                mInputMode.waitForInput();
            }
        }
    }

    /** Record thread: true once the warm window (if any) is over and the mic may suspend. */
    private boolean mayCoolMic(ToggleInputMode toggle, long nowMs) {
        synchronized (mWarmWindow) {
            if (!mWarmWindow.mayCool(nowMs)) {
                return false;
            }
            toggle.setWarm(false);
            return true;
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
        mTargetId = id;
    }

    public void clearVoiceTarget() {
        // A target ID of 0 indicates normal talking.
        mTargetId = 0;
    }

    /**
     * Fetches the buffered audio from the current encoder and sends it to the server.
     * Reuses mSendPacketBuffer and mSendPacket for zero-GC operation on the UDP fast path.
     */
    private void sendEncodedAudio() {
        int frames = mEncoder.getBufferedFrames();

        int flags = 0;
        flags |= mCodec.ordinal() << 5;
        flags |= mTargetId & 0x1F;

        final byte[] packetBuffer = mSendPacketBuffer;
        packetBuffer[0] = (byte) (flags & 0xFF);

        mSendPacket.clear();
        mSendPacket.skip(1);
        mSendPacket.writeLong(mFrameCounter - frames);
        mEncoder.getEncodedData(mSendPacket);
        int length = mSendPacket.size();

        mEncodeListener.onAudioEncoded(packetBuffer, length);
        if (mLogFirstPacket) {
            mLogFirstPacket = false;
            Log.i("MumlaPttDiag", "first voice packet sent");
        }
    }

    public interface AudioEncodeListener {
        void onAudioEncoded(byte[] data, int length);
        void onTalkingStateChanged(boolean talking);
        default long getActiveNativeUdpHandle() {
            return 0L;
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
