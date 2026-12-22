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

package se.lublin.humla.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import se.lublin.humla.exception.AudioInitializationException;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.model.User;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.net.PacketBuffer;
import se.lublin.humla.protocol.AudioHandler;

/**
 * Created by andrew on 16/07/13.
 */
public class AudioOutput implements Runnable, AudioOutputSpeech.TalkStateListener {
    private static final String TAG = AudioOutput.class.getName();
    private static final long INACTIVE_WAIT_TIMEOUT_MS = 250L;
    private static final long STOP_JOIN_TIMEOUT_MS = 2000L;

    private final Map<Integer, AudioOutputSpeech> mAudioOutputs = new HashMap<>();
    private AudioTrack mAudioTrack;
    /** Stream passed to startPlaying (STREAM_VOICE_CALL on Bluetooth SCO); reused by the AAudio fallback. */
    private volatile int mAudioStream = AudioManager.STREAM_MUSIC;
    /** Mix chunk size in 16-bit PCM samples (20ms = 960 shorts at 48kHz). */
    private int mMixChunkSamples;
    private Thread mThread;
    private final Object mInactiveLock = new Object();
    private boolean mHasPendingAudio = false;
    private final Lock mPacketLock;
    private volatile boolean mRunning = false;
    private volatile long mLastVoicePacketTime = 0;
    private final Handler mMainHandler;
    private final AudioOutputListener mListener;
    private final IAudioMixer<float[], short[]> mMixer;
    private ExecutorService mDecodeExecutorService;

    // Reusable playback-thread scratch lists (accessed only on playback thread)
    private final List<AudioOutputSpeech> mSnapshotScratch = new ArrayList<>(4);
    private final List<IAudioMixerSource<float[]>> mSourcesScratch = new ArrayList<>(4);
    /** Diagnostic: level of the first seconds of each burst / remote spurt sent to the track. */
    private final SpurtLevelMeter mRxLevel =
            new SpurtLevelMeter("RX mix", AudioHandler.SAMPLE_RATE);
    private final List<AudioOutputSpeech> mDeadSpeechesScratch = new ArrayList<>(4);

    // Core metrics (zero-allocation atomic counters)
    private final AtomicLong mAudioTrackUnderrunCount = new AtomicLong(0);
    private final AtomicLong mAudioTrackWriteErrors = new AtomicLong(0);
    private final AtomicLong mJitterMissingFrames = new AtomicLong(0);
    private final AtomicLong mOpusDecodeAvgUs = new AtomicLong(0);
    private int mLastObservedTrackUnderruns = 0;
    private final long[] mHeaderMetaScratch = new long[3];
    private volatile long mNativeRxHandle = 0L;
    private volatile long mNativeAaudioHandle = 0L;
    private volatile int mNativeSpeakingCount = 0;
    private final int[] mTalkEventsScratch = new int[32];
    private final long[] mRxStatsScratch = new long[3];

    /**
     * How long a primed output (see {@link #primeForPermitTone()}) keeps its track playing
     * while it waits for the permit tone; the mic normally starts within ~10 ms.
     */
    private static final long PRIME_HOLD_NANOS = 150_000_000L;
    /** Silent frames written to a stopped track to make it re-create itself; see refreshIdleTrack. */
    private static final int TRACK_REFRESH_FRAMES = 48;
    private volatile long mPrimeUntilNanos = 0L;
    /** Run once on the playback thread when the primed track is playing; see primeForPermitTone. */
    private volatile Runnable mOnPrimed;
    private volatile boolean mTrackRefreshRequested = false;
    /**
     * After the last frame leaves the AudioTrack's buffer it still takes the HAL and the speaker
     * path ~35-45 ms (measured on the G393) to sound; this margin covers that.
     */
    private static final long DRAIN_OUTPUT_LATENCY_NANOS = 60_000_000L;
    /** Remote-talk and drain notifications for the conversation warm window; may be null. */
    private volatile RxActivityListener mRxActivityListener;
    /** Offset of the permit tone's end in the chunk just mixed, or -1; playback thread only. */
    private int mPermitToneEndOffset = -1;
    private final PermitToneEndTracker mPermitToneEnd = new PermitToneEndTracker();
    /** Numbers permit tones so each end report names the tone (and press) it belongs to. */
    private final PermitToneSequence mPermitToneSeq = new PermitToneSequence();
    /** Playback thread: ordinal of the tone whose end the last mixed chunk reported. */
    private long mEventToneOrdinal = -1L;
    /** Playback thread: ordinal of the tone {@link #mPermitToneEnd} is resolving. */
    private long mPendingToneOrdinal = -1L;
    private final AudioTimestamp mPlaybackTimestamp = new AudioTimestamp();

    public AudioOutput(AudioOutputListener listener) {
        mListener = listener;
        mMainHandler = new Handler(Looper.getMainLooper());
        // Lazily initialized only when >= 2 concurrent speakers require parallel decoding.
        // Single-speaker walkie-talkie audio decodes directly on the urgent audio thread (zero context-switch).
        mDecodeExecutorService = null;
        mPacketLock = new ReentrantLock();
        mMixer = new BasicClippingShortMixer();
    }

    private ExecutorService getDecodeExecutor() {
        if (mDecodeExecutorService == null || mDecodeExecutorService.isShutdown()) {
            int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
            mDecodeExecutorService = Executors.newFixedThreadPool(threads);
        }
        return mDecodeExecutorService;
    }

    public Thread startPlaying(int audioStream) throws AudioInitializationException {
        if (mThread != null || mRunning) {
            return null;
        }

        int minBufferSize = AudioTrack.getMinBufferSize(AudioHandler.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferSize <= 0) {
            throw new AudioInitializationException("Invalid AudioTrack min buffer size: " + minBufferSize);
        }

        // Separate AudioTrack byte buffer (>= minBufferSize) from mix chunk sample count (20ms = 960 shorts)
        int trackBufferBytes = Math.max(minBufferSize, AudioHandler.FRAME_SIZE * 2 * 4);
        mMixChunkSamples = AudioHandler.FRAME_SIZE * 2;
        Log.v(TAG, "Using AudioTrack bufferBytes=" + trackBufferBytes
                + " (min=" + minBufferSize + "), mixChunkSamples=" + mMixChunkSamples);

        mAudioStream = audioStream;
        mAudioTrack = createLowLatencyAudioTrack(audioStream, trackBufferBytes);

        mLastObservedTrackUnderruns = 0;
        mNativeAaudioHandle = 0L;
        if (NativeAudio.isAvailable()) {
            try {
                mNativeRxHandle = NativeAudio.rxMixerCreate(mMixChunkSamples);
                Log.i(TAG, "Enabled unified Rust RxMixerEngine (handle=" + mNativeRxHandle + ")");
                int aaudioUsage = (audioStream == AudioManager.STREAM_VOICE_CALL)
                        ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                        : AudioAttributes.USAGE_MEDIA;
                // AAudio output only on Android 9+ (API 28). On API 27 (Anysecu G393, Android 8.1)
                // the legacy AAudio path runs on top of AudioTrack and was observed dying with
                // "dead IAudioTrack"; the low-latency AudioTrack + RxMixerEngine path is stable.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    mNativeAaudioHandle = NativeAudio.aaudioOutputCreate(mNativeRxHandle, aaudioUsage);
                } else {
                    Log.i(TAG, "AAudio output disabled below API 28; using low-latency AudioTrack");
                }
                if (mNativeAaudioHandle != 0L) {
                    Log.i(TAG, "Enabled low-latency Rust AAudio output (handle=" + mNativeAaudioHandle + ")");
                    mAudioTrack.release();
                    mAudioTrack = null;
                }
            } catch (NativeAudioException e) {
                Log.w(TAG, "Failed to create Rust RxMixerEngine, falling back to Java AudioOutputSpeech", e);
                mNativeRxHandle = 0L;
                mNativeAaudioHandle = 0L;
            }
        }
        synchronized (mInactiveLock) {
            mHasPendingAudio = false;
        }
        // Set mRunning before starting thread so immediate stopPlaying() cannot miss it
        mRunning = true;
        mThread = new Thread(this, "HumlaAudioOutput");
        mThread.start();
        return mThread;
    }

    public void stopPlaying() {
        if (!mRunning && mThread == null) {
            return;
        }

        mRunning = false;
        long rxHandle = mNativeRxHandle;
        if (rxHandle != 0L) {
            NativeAudio.rxMixerNotifyAudio(rxHandle);
        }
        synchronized (mInactiveLock) {
            mHasPendingAudio = true;
            mInactiveLock.notifyAll();
        }
        Thread thread = mThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(STOP_JOIN_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mThread = null;
        }

        mPacketLock.lock();
        try {
            for (AudioOutputSpeech speech : mAudioOutputs.values()) {
                speech.destroy();
            }
            mAudioOutputs.clear();
        } finally {
            mPacketLock.unlock();
        }

        if (mDecodeExecutorService != null) {
            mDecodeExecutorService.shutdownNow();
            mDecodeExecutorService = null;
        }
        if (mNativeAaudioHandle != 0L) {
            NativeAudio.aaudioOutputDestroy(mNativeAaudioHandle);
            mNativeAaudioHandle = 0L;
        }
        if (mNativeRxHandle != 0L) {
            NativeAudio.rxMixerDestroy(mNativeRxHandle);
            mNativeRxHandle = 0L;
            mNativeSpeakingCount = 0;
        }
        if (mAudioTrack != null) {
            pollUnderrunCount(mAudioTrack);
            try {
                mAudioTrack.release();
            } catch (Exception e) {
                Log.w(TAG, "Error releasing AudioTrack", e);
            }
            mAudioTrack = null;
        }
    }

    public boolean isPlaying() {
        return mRunning;
    }

    public long getAudioTrackUnderrunCount() {
        AudioTrack track = mAudioTrack;
        if (track != null && mRunning) {
            pollUnderrunCount(track);
        }
        return mAudioTrackUnderrunCount.get();
    }

    public long getAudioTrackWriteErrors() {
        return mAudioTrackWriteErrors.get();
    }

    public long getJitterMissingFrames() {
        return mJitterMissingFrames.get();
    }

    public long getOpusDecodeAvgUs() {
        return mOpusDecodeAvgUs.get();
    }

    private void pollUnderrunCount(AudioTrack track) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                int current = track.getUnderrunCount();
                int delta = current - mLastObservedTrackUnderruns;
                if (delta > 0) {
                    mAudioTrackUnderrunCount.addAndGet(delta);
                    mLastObservedTrackUnderruns = current;
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static AudioTrack createLowLatencyAudioTrack(int audioStream, int trackBufferBytes)
            throws AudioInitializationException {
        AudioTrack track;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int usage = (audioStream == AudioManager.STREAM_VOICE_CALL)
                        ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                        : AudioAttributes.USAGE_MEDIA;
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setLegacyStreamType(audioStream)
                        .build();
                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(AudioHandler.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build();
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(trackBufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            } else {
                track = new AudioTrack(audioStream,
                        AudioHandler.SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        trackBufferBytes,
                        AudioTrack.MODE_STREAM);
            }
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                throw new AudioInitializationException("AudioTrack failed to initialize");
            }
            return track;
        } catch (IllegalArgumentException e) {
            throw new AudioInitializationException(e);
        }
    }

    @Override
    public void run() {
        Log.v(TAG, "Started thread.");
        android.os.Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        if (mNativeRxHandle != 0L && mNativeAaudioHandle != 0L) {
            if (runNativeAaudioLoop(mNativeRxHandle, mNativeAaudioHandle)) {
                return;
            }
            // AAudio disconnected or errored; initialize AudioTrack fallback cleanly.
            Log.w(TAG, "AAudio output disconnected; falling back to low-latency AudioTrack.");
            if (mAudioTrack == null && mRunning) {
                try {
                    int minBuf = AudioTrack.getMinBufferSize(AudioHandler.SAMPLE_RATE,
                            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    int trackBufferBytes = Math.max(minBuf, AudioHandler.FRAME_SIZE * 2 * 4);
                    mAudioTrack = createLowLatencyAudioTrack(mAudioStream, trackBufferBytes);
                } catch (AudioInitializationException e) {
                    Log.e(TAG, "AudioTrack fallback failed", e);
                    mRunning = false;
                    return;
                }
            }
        }
        final AudioTrack track = mAudioTrack;
        if (track == null) {
            mRunning = false;
            return;
        }
        track.play();

        final short[] mix = new short[mMixChunkSamples];

        if (mNativeRxHandle != 0L) {
            runNativeRxLoop(track, mix);
        } else {
            while (mRunning) {
                if (fetchAudio(mix, 0, mMixChunkSamples)) {
                    int written = track.write(mix, 0, mMixChunkSamples);
                    if (written < 0) {
                        mAudioTrackWriteErrors.incrementAndGet();
                        Log.w(TAG, "AudioTrack.write error: " + written);
                    }
                    pollUnderrunCount(track);
                } else {
                    synchronized (mInactiveLock) {
                        if (!mRunning) {
                            break;
                        }
                        if (mHasPendingAudio) {
                            mHasPendingAudio = false;
                            continue;
                        }
                        Log.v(TAG, "Pausing thread.");
                        // Use stop() instead of flush()+pause() so MODE_STREAM drains the remaining
                        // ~80ms hardware buffer cleanly without truncating the final syllable.
                        track.stop();

                        while (mRunning && !mHasPendingAudio) {
                            try {
                                mInactiveLock.wait(INACTIVE_WAIT_TIMEOUT_MS);
                            } catch (InterruptedException e) {
                                break;
                            }
                        }
                        mHasPendingAudio = false;
                        if (!mRunning) {
                            break;
                        }
                        track.play();
                        Log.v(TAG, "Resuming thread.");
                    }
                }
            }
        }

        try {
            track.flush();
            track.stop();
        } catch (IllegalStateException e) {
            Log.w(TAG, "AudioTrack stop failed", e);
        }
    }

    private boolean runNativeAaudioLoop(long rxHandle, long aaudioHandle) {
        while (mRunning) {
            // Pure event-driven sleep: 0 wakeups/hour while channel is silent.
            NativeAudio.rxMixerWaitForAudio(rxHandle, 0L);
            if (!mRunning || mNativeRxHandle == 0L || mNativeAaudioHandle == 0L) {
                return true;
            }
            if (!NativeAudio.aaudioOutputStart(aaudioHandle)) {
                NativeAudio.aaudioOutputDestroy(aaudioHandle);
                mNativeAaudioHandle = 0L;
                return false;
            }
            while (mRunning) {
                int res = NativeAudio.aaudioOutputPollEvents(
                        aaudioHandle, 100L, mTalkEventsScratch, mRxStatsScratch);
                mJitterMissingFrames.lazySet(mRxStatsScratch[0]);
                mOpusDecodeAvgUs.lazySet(mRxStatsScratch[1]);
                mAudioTrackUnderrunCount.lazySet(mRxStatsScratch[2]);
                if (res == Integer.MIN_VALUE) {
                    NativeAudio.aaudioOutputDestroy(aaudioHandle);
                    mNativeAaudioHandle = 0L;
                    return false;
                } else if (res >= 0) {
                    if (res > 0) {
                        dispatchNativeTalkEvents(res);
                    }
                    if (mNativeSpeakingCount > 0) {
                        mLastVoicePacketTime = android.os.SystemClock.elapsedRealtime();
                    }
                } else {
                    int eventCount = (-res) - 1;
                    if (eventCount > 0) {
                        dispatchNativeTalkEvents(eventCount);
                    }
                    NativeAudio.aaudioOutputStop(aaudioHandle);
                    break;
                }
            }
        }
        NativeAudio.aaudioOutputStop(aaudioHandle);
        return true;
    }

    private void runNativeRxLoop(AudioTrack track, short[] mix) {
        boolean paused = false;
        // Frames written since the last play(); the playback head counts from the same 0.
        long framesWritten = 0L;
        // RX diagnostics (per burst): AudioTrack underruns and worst write() block time.
        long burstUnderrunBase = mAudioTrackUnderrunCount.get();
        long burstMaxWriteUs = 0L;
        long burstMaxMixGapUs = 0L;
        long lastMixEndNs = 0L;
        int burstChunks = 0;
        // Frames the head skipped (a re-created track drops what the old one still held).
        long burstSkippedFrames = 0L;
        long lastHead = 0L;
        long lastHeadNs = 0L;
        while (mRunning) {
            long handle = mNativeRxHandle;
            if (handle == 0L) {
                break;
            }
            mPermitToneEndOffset = -1;
            int res = NativeAudio.rxMixerMixFrame(
                    handle, mix, mMixChunkSamples, mTalkEventsScratch, mRxStatsScratch);
            mJitterMissingFrames.lazySet(mRxStatsScratch[0]);
            mOpusDecodeAvgUs.lazySet(mRxStatsScratch[1]);

            if (res >= 0) {
                dispatchNativeTalkEvents(res);
                if (mNativeSpeakingCount > 0) {
                    mLastVoicePacketTime = android.os.SystemClock.elapsedRealtime();
                }
                if (paused) {
                    track.play();
                    paused = false;
                    framesWritten = 0L;
                    Log.v(TAG, "Resuming thread.");
                    if (!mRxLevel.isActive()) {
                        mRxLevel.start();
                    }
                    burstUnderrunBase = mAudioTrackUnderrunCount.get();
                    burstMaxWriteUs = 0L;
                    burstMaxMixGapUs = 0L;
                    lastMixEndNs = 0L;
                    burstChunks = 0;
                    burstSkippedFrames = 0L;
                    lastHead = 0L;
                    lastHeadNs = System.nanoTime();
                }
                runOnPrimed();
                if (mPermitToneEndOffset >= 0) {
                    mPermitToneEnd.onToneEndWritten(framesWritten + mPermitToneEndOffset);
                    mPendingToneOrdinal = mEventToneOrdinal;
                }
                long writeStartNs = System.nanoTime();
                if (lastMixEndNs != 0L) {
                    burstMaxMixGapUs = Math.max(burstMaxMixGapUs, (writeStartNs - lastMixEndNs) / 1000L);
                }
                String level = mRxLevel.feed(mix, mMixChunkSamples);
                if (level != null) {
                    Log.i(SpurtLevelMeter.TAG, level);
                }
                int written = track.write(mix, 0, mMixChunkSamples);
                long writeEndNs = System.nanoTime();
                burstMaxWriteUs = Math.max(burstMaxWriteUs, (writeEndNs - writeStartNs) / 1000L);
                burstChunks++;
                if (written < 0) {
                    mAudioTrackWriteErrors.incrementAndGet();
                    Log.w(TAG, "AudioTrack.write error: " + written);
                } else {
                    framesWritten += written;
                }
                pollUnderrunCount(track);
                long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                long expected = (writeEndNs - lastHeadNs) * AudioHandler.SAMPLE_RATE / 1_000_000_000L;
                burstSkippedFrames += Math.max(0L, (head - lastHead) - expected - mMixChunkSamples);
                lastHead = head;
                lastHeadNs = writeEndNs;
                resolvePermitToneEnd(track, head, false);
                lastMixEndNs = System.nanoTime();
            } else {
                int eventCount = (-res) - 1;
                if (eventCount > 0) {
                    dispatchNativeTalkEvents(eventCount);
                }
                long primeLeftNs = mPrimeUntilNanos - System.nanoTime();
                if (primeLeftNs > 0L) {
                    // Primed for a permit tone: keep (or start) the track playing, empty.
                    if (paused) {
                        track.play();
                        paused = false;
                        framesWritten = 0L;
                        Log.i("MumlaPttDiag", "output primed for the permit tone");
                        burstUnderrunBase = mAudioTrackUnderrunCount.get();
                        burstMaxWriteUs = 0L;
                        burstMaxMixGapUs = 0L;
                        lastMixEndNs = 0L;
                        burstChunks = 0;
                        burstSkippedFrames = 0L;
                        lastHead = 0L;
                        lastHeadNs = System.nanoTime();
                    }
                    runOnPrimed();
                    NativeAudio.rxMixerWaitForAudio(handle, Math.max(1L, primeLeftNs / 1_000_000L));
                    continue;
                }
                if (!paused) {
                    if (mPermitToneEnd.isPending()) {
                        resolvePermitToneEnd(track,
                                track.getPlaybackHeadPosition() & 0xFFFFFFFFL, true);
                    }
                    String level = mRxLevel.end();
                    if (level != null) {
                        Log.i(SpurtLevelMeter.TAG, level + " (burst ended)");
                    }
                    Log.i("MumlaRxDiag", "AudioTrack burst: chunks=" + burstChunks
                            + " underruns=" + (mAudioTrackUnderrunCount.get() - burstUnderrunBase)
                            + " maxWrite=" + (burstMaxWriteUs / 1000L) + "ms"
                            + " maxMixGap=" + (burstMaxMixGapUs / 1000L) + "ms"
                            + " skipped=" + (burstSkippedFrames * 1000L / AudioHandler.SAMPLE_RATE) + "ms");
                    Log.v(TAG, "Pausing thread.");
                    long headNow = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    track.stop();
                    paused = true;
                    RxActivityListener rx = mRxActivityListener;
                    if (rx != null) {
                        // stop() still plays out what the track holds: report when it has sounded.
                        long pendingFrames = Math.max(0L, framesWritten - headNow);
                        rx.onOutputDrained(System.nanoTime()
                                + pendingFrames * 1_000_000_000L / AudioHandler.SAMPLE_RATE
                                + DRAIN_OUTPUT_LATENCY_NANOS);
                    }
                }
                if (mTrackRefreshRequested) {
                    mTrackRefreshRequested = false;
                    refreshStoppedTrack(track);
                }
                NativeAudio.rxMixerWaitForAudio(handle, 0L);
            }
        }
    }

    /**
     * Writes a few silent frames into the stopped track without starting it. If the track was
     * invalidated, the write re-creates it now (logged by AudioTrack as "dead IAudioTrack ...
     * from obtainBuffer()"), so the next play() starts at once. The frames (1 ms) play ahead of
     * the next sound.
     */
    private static void refreshStoppedTrack(AudioTrack track) {
        try {
            short[] silence = new short[TRACK_REFRESH_FRAMES];
            int written = track.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING);
            Log.i("MumlaPttDiag", "idle AudioTrack refreshed after a mic start/stop (wrote "
                    + written + " frames)");
        } catch (Exception e) {
            Log.w(TAG, "Idle AudioTrack refresh failed", e);
        }
    }

    private void runOnPrimed() {
        Runnable onPrimed = mOnPrimed;
        if (onPrimed != null) {
            mOnPrimed = null;
            onPrimed.run();
        }
    }

    private void resolvePermitToneEnd(AudioTrack track, long head, boolean mustSettle) {
        if (!mPermitToneEnd.isPending()) {
            return;
        }
        boolean valid = false;
        try {
            valid = track.getTimestamp(mPlaybackTimestamp);
        } catch (Exception ignored) {
        }
        long now = System.nanoTime();
        long at = mPermitToneEnd.resolve(valid, mPlaybackTimestamp.framePosition,
                mPlaybackTimestamp.nanoTime, head, now, AudioHandler.SAMPLE_RATE,
                systemOutputLatencyNanos(track), mustSettle);
        if (at >= 0L) {
            String level = mPermitToneEnd.lastLevel().name().toLowerCase(java.util.Locale.ROOT);
            Log.i("MumlaPttDiag", "permit tone leaves the speaker in " + (at - now) / 1_000_000L
                    + " ms (" + level + ")");
            RxActivityListener rx = mRxActivityListener;
            if (rx != null) {
                rx.onPermitTonePresented(at - NativeAudio.PERMIT_TONE_DURATION_MS * 1_000_000L,
                        at, level, mPendingToneOrdinal);
            }
            mListener.onPermitToneAcousticEnd(at, mPendingToneOrdinal);
        }
    }

    /** Cached hidden {@code AudioTrack.getLatency()}, or null when the platform has none. */
    private static java.lang.reflect.Method sGetLatency;
    private static boolean sGetLatencyLooked;

    /**
     * Output latency below the track's own buffer as the system reports it: the hidden
     * {@code AudioTrack.getLatency()} (ms, buffer included) minus the buffer. -1 if unknown.
     */
    private static long systemOutputLatencyNanos(AudioTrack track) {
        try {
            if (!sGetLatencyLooked) {
                sGetLatencyLooked = true;
                sGetLatency = AudioTrack.class.getMethod("getLatency");
            }
            if (sGetLatency == null) {
                return -1L;
            }
            int totalMs = (Integer) sGetLatency.invoke(track);
            int bufferFrames = track.getBufferSizeInFrames();
            long bufferNanos = bufferFrames * 1_000_000_000L / AudioHandler.SAMPLE_RATE;
            long below = totalMs * 1_000_000L - bufferNanos;
            return below >= 0L ? below : -1L;
        } catch (Throwable t) {
            return -1L;
        }
    }

    private void dispatchNativeTalkEvents(int count) {
        for (int i = 0; i < count; i++) {
            int session = mTalkEventsScratch[i * 2];
            int st = mTalkEventsScratch[i * 2 + 1];
            if (st == NativeAudio.TALK_EVENT_PERMIT_TONE_END) {
                // Not a talk state: "session" is the tone end's offset in the chunk just mixed.
                mPermitToneEndOffset = session;
                mEventToneOrdinal = mPermitToneSeq.onEnded();
                continue;
            }
            boolean wasSpeaking = mNativeSpeakingCount > 0;
            TalkState talkState;
            switch (st) {
                case 0:
                    talkState = TalkState.TALKING;
                    mNativeSpeakingCount++;
                    break;
                case 1:
                    talkState = TalkState.SHOUTING;
                    mNativeSpeakingCount++;
                    break;
                case 0xFF:
                    talkState = TalkState.PASSIVE;
                    if (mNativeSpeakingCount > 0) {
                        mNativeSpeakingCount--;
                    }
                    break;
                default:
                    talkState = TalkState.WHISPERING;
                    mNativeSpeakingCount++;
                    break;
            }
            onTalkStateUpdated(session, talkState);
            boolean speaking = mNativeSpeakingCount > 0;
            RxActivityListener rx = mRxActivityListener;
            if (speaking && !wasSpeaking) {
                // Measure the remote spurt from its first mixed chunk, even mid-burst.
                String level = mRxLevel.end();
                if (level != null) {
                    Log.i(SpurtLevelMeter.TAG, level + " (a remote spurt started)");
                }
                mRxLevel.start();
            }
            if (rx != null && speaking != wasSpeaking) {
                rx.onRemoteSpeech(speaking);
            }
        }
    }

    public long getNativeRxHandle() {
        return mNativeRxHandle;
    }

    public boolean playNativeLocalTone(int toneType) {
        long handle = mNativeRxHandle;
        if (handle == 0L) {
            return false;
        }
        if (toneType == NativeAudio.RX_LOCAL_TONE_START) {
            // Numbered before it is queued, so its end can never be counted ahead of it.
            mPermitToneSeq.onQueued();
        }
        boolean played = NativeAudio.rxMixerPlayLocalTone(handle, toneType);
        if (toneType == NativeAudio.RX_LOCAL_TONE_STOP) {
            mPermitToneSeq.onAllDropped();
        }
        return played;
    }

    /** Ordinal of the newest permit tone queued (see {@link PermitToneSequence}). */
    public long lastPermitToneOrdinal() {
        return mPermitToneSeq.lastQueued();
    }

    /**
     * True when the permit tone's acoustic end will be reported
     * ({@link AudioOutputListener#onPermitToneAcousticEnd}): only the native mixer's
     * AudioTrack loop maps the tone end to a presentation time. The AAudio output loop does
     * not, so a press there keeps the fixed guard instead of the gated path.
     */
    public boolean reportsPermitToneEnd() {
        return mNativeRxHandle != 0L && mNativeAaudioHandle == 0L && mAudioTrack != null
                && mRunning;
    }

    /**
     * Starts the idle AudioTrack (without audio) so the output HAL powers up now, ahead of the
     * mic, and keeps it playing for {@link #PRIME_HOLD_NANOS} while the permit tone is queued.
     * Only the native-mixer AudioTrack path supports this.
     *
     * @param onPrimed runs on the playback thread once the track is playing (not if this
     *                 returns false)
     * @return false if there is nothing to prime (AAudio output, no native mixer)
     */
    public boolean primeForPermitTone(Runnable onPrimed) {
        return prime(onPrimed, PRIME_HOLD_NANOS);
    }

    /**
     * Speculative pre-warm for a PTT key that may be on its way: starts the idle track, empty,
     * for {@code holdNanos} so the speaker HAL is already up when the press arrives. Silent; if
     * no press follows, the hold simply runs out and the track stops as usual.
     */
    public boolean prewarmOutput(long holdNanos) {
        return prime(null, holdNanos);
    }

    private boolean prime(Runnable onPrimed, long holdNanos) {
        long handle = mNativeRxHandle;
        if (handle == 0L || mNativeAaudioHandle != 0L || mAudioTrack == null || !mRunning) {
            return false;
        }
        if (onPrimed != null) {
            mOnPrimed = onPrimed;
        }
        mPrimeUntilNanos = Math.max(mPrimeUntilNanos, System.nanoTime() + holdNanos);
        NativeAudio.rxMixerNotifyAudio(handle);
        return true;
    }

    public void setRxActivityListener(RxActivityListener listener) {
        mRxActivityListener = listener;
    }

    /** Receive-side activity for the conversation warm window. Called on the playback thread. */
    public interface RxActivityListener {
        /** The first remote speaker started ({@code true}) or the last one stopped. */
        void onRemoteSpeech(boolean speaking);

        /**
         * The playback thread stopped its track: everything written (roger beep and tail
         * included) has left the speaker by {@code acousticEndNanos} ({@link System#nanoTime()}).
         */
        void onOutputDrained(long acousticEndNanos);

        /**
         * The native permit tone is presented from {@code startNanos} to {@code endNanos}
         * ({@link System#nanoTime()}), as found by the fallback {@code level};
         * {@code toneOrdinal} names the tone (see {@link PermitToneSequence}).
         */
        default void onPermitTonePresented(long startNanos, long endNanos, String level,
                                           long toneOrdinal) {
        }
    }

    /**
     * Asks the playback thread to re-create its stopped AudioTrack now. Call after starting or
     * stopping AudioRecord: on the G393 that invalidates every output stream, and the next
     * play() would otherwise spend ~10-20 ms re-creating the track first.
     */
    public void refreshIdleTrack() {
        long handle = mNativeRxHandle;
        if (handle == 0L || mNativeAaudioHandle != 0L || mAudioTrack == null) {
            return;
        }
        mTrackRefreshRequested = true;
        NativeAudio.rxMixerNotifyAudio(handle);
    }

    public int playNativeMop1(byte[] packedClips, float gain) {
        long handle = mNativeRxHandle;
        return handle != 0L ? NativeAudio.rxMixerPlayMop1(handle, packedClips, gain) : 0;
    }

    /**
     * Fetches audio data from registered audio output users and mixes them into the given buffer.
     * Releases mPacketLock before decoding so UDP receive packets are never blocked by Opus decode.
     */
    private boolean fetchAudio(short[] buffer, int bufferOffset, int bufferSize) {
        mSnapshotScratch.clear();
        mSourcesScratch.clear();
        mDeadSpeechesScratch.clear();

        mPacketLock.lock();
        try {
            if (mAudioOutputs.isEmpty()) {
                return false;
            }
            mSnapshotScratch.addAll(mAudioOutputs.values());
        } finally {
            mPacketLock.unlock();
        }

        try {
            int count = mSnapshotScratch.size();
            if (count == 1) {
                // Fast path for single speaker (99.9% of half-duplex PTT traffic):
                // Decode directly on the URGENT_AUDIO thread with zero Future/thread-pool overhead.
                AudioOutputSpeech speech = mSnapshotScratch.get(0);
                AudioOutputSpeech.Result result = speech.call();
                if (result.isAlive()) {
                    mSourcesScratch.add(result);
                } else {
                    mDeadSpeechesScratch.add(speech);
                }
            } else {
                // Parallelize decoding when multiple speakers talk simultaneously
                List<Future<AudioOutputSpeech.Result>> futureResults =
                        getDecodeExecutor().invokeAll(mSnapshotScratch);
                for (Future<AudioOutputSpeech.Result> future : futureResults) {
                    AudioOutputSpeech.Result result = future.get();
                    if (result.isAlive()) {
                        mSourcesScratch.add(result);
                    } else {
                        mDeadSpeechesScratch.add(result.getSpeechOutput());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            Log.w(TAG, "Error decoding audio speech", e);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "Unexpected error in fetchAudio", e);
            return false;
        }

        if (!mDeadSpeechesScratch.isEmpty()) {
            mPacketLock.lock();
            try {
                for (AudioOutputSpeech dead : mDeadSpeechesScratch) {
                    AudioOutputSpeech current = mAudioOutputs.get(dead.getSession());
                    if (current == dead) {
                        Log.v(TAG, "Deleted audio user " + dead.getUser().getName());
                        mAudioOutputs.remove(dead.getSession());
                    }
                }
            } finally {
                mPacketLock.unlock();
            }
            for (AudioOutputSpeech dead : mDeadSpeechesScratch) {
                dead.destroy();
            }
        }

        if (mSourcesScratch.isEmpty()) {
            return false;
        }

        Arrays.fill(buffer, bufferOffset, bufferOffset + bufferSize, (short) 0);
        mMixer.mix(mSourcesScratch, buffer, bufferOffset, bufferSize);
        return true;
    }

    public void queueVoiceData(byte[] data, HumlaUDPMessageType messageType) {
        queueVoiceData(data, data != null ? data.length : 0, messageType);
    }

    public void queueVoiceData(byte[] data, int length, HumlaUDPMessageType messageType) {
        if (!mRunning || data == null || length < 2 || length > data.length) {
            return;
        }

        mLastVoicePacketTime = android.os.SystemClock.elapsedRealtime();

        byte msgFlags = (byte) (data[0] & 0x1f);
        int session;
        int seq;
        PacketBuffer dataBuffer;
        if (NativeAudio.parseUdpVoiceHeader(data, length, mHeaderMetaScratch)) {
            session = (int) mHeaderMetaScratch[0];
            seq = (int) mHeaderMetaScratch[1];
            int payloadOffset = (int) mHeaderMetaScratch[2];
            User user = mListener.getUser(session);
            if (user == null || user.isLocalMuted()) {
                return;
            }
            long rxHandle = mNativeRxHandle;
            if (rxHandle != 0L && messageType == HumlaUDPMessageType.UDPVoiceOpus) {
                NativeAudio.rxMixerPushPacket(
                        rxHandle, session, msgFlags, seq, data, payloadOffset, length - payloadOffset);
                return;
            }
            dataBuffer = new PacketBuffer(data, payloadOffset, length - payloadOffset);
        } else {
            PacketBuffer pds = new PacketBuffer(data, length);
            pds.skip(1);
            session = (int) pds.readLong();
            User user = mListener.getUser(session);
            if (user == null || user.isLocalMuted()) {
                return;
            }
            seq = (int) pds.readLong();
            dataBuffer = new PacketBuffer(pds.bufferBlock(pds.left()));
        }

        {
            AudioOutputSpeech aop;
            AudioOutputSpeech replaced = null;
            mPacketLock.lock();
            try {
                if (!mRunning) {
                    return;
                }
                aop = mAudioOutputs.get(session);
                if (aop != null && aop.getCodec() != messageType) {
                    replaced = aop;
                    mAudioOutputs.remove(session);
                    aop = null;
                }
                if (aop == null) {
                    try {
                        User user = mListener.getUser(session);
                        if (user == null) {
                            return;
                        }
                        aop = new AudioOutputSpeech(user, messageType, mMixChunkSamples, this,
                                mJitterMissingFrames, mOpusDecodeAvgUs);
                    } catch (NativeAudioException e) {
                        Log.w(TAG, "Failed to create audio user " + session, e);
                        return;
                    }
                    Log.v(TAG, "Created audio user " + aop.getUser().getName());
                    mAudioOutputs.put(session, aop);
                }
            } finally {
                mPacketLock.unlock();
            }

            if (replaced != null) {
                replaced.destroy();
            }

            aop.addFrameToBuffer(dataBuffer, msgFlags, seq);

            synchronized (mInactiveLock) {
                mHasPendingAudio = true;
                mInactiveLock.notifyAll();
            }
        }
    }

    public boolean hasActiveSpeech() {
        if (mNativeRxHandle != 0L) {
            long now = android.os.SystemClock.elapsedRealtime();
            return mNativeSpeakingCount > 0 || (mLastVoicePacketTime > 0 && (now - mLastVoicePacketTime < 400));
        }
        mPacketLock.lock();
        try {
            if (mAudioOutputs.isEmpty()) {
                return false;
            }
            long now = android.os.SystemClock.elapsedRealtime();
            return (mLastVoicePacketTime > 0 && (now - mLastVoicePacketTime < 400));
        } finally {
            mPacketLock.unlock();
        }
    }

    public long getLastVoicePacketTime() {
        return mLastVoicePacketTime;
    }

    @Override
    public void onTalkStateUpdated(final int session, final TalkState state) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                final User user = mListener.getUser(session);
                if (user != null && user.getTalkState() != state) {
                    user.setTalkState(state);
                    mListener.onUserTalkStateUpdated(user);
                }
            }
        });
    }

    public interface AudioOutputListener {
        /**
         * Called when a user's talking state is changed.
         * @param user The user whose talking state has been modified.
         */
        void onUserTalkStateUpdated(User user);

        /**
         * Used to set audio-related user data.
         * @return The user for the associated session.
         */
        User getUser(int session);

        /**
         * The local PTT permit tone's last sample leaves the speaker at {@code nanoTime}
         * ({@link System#nanoTime()}). {@code toneOrdinal} names the tone that ended (see
         * {@link PermitToneSequence}); -1 if unknown. Called on the playback thread.
         */
        default void onPermitToneAcousticEnd(long nanoTime, long toneOrdinal) {
        }
    }
}
