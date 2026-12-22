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

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.exception.AudioInitializationException;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.protocol.AudioHandler;

/**
 * Created by andrew on 23/08/13.
 */
public class AudioInput implements Runnable {
    private static final String TAG = AudioInput.class.getName();
    private static final long STOP_JOIN_TIMEOUT_MS = 1500L;
    private static final int MAX_STALE_DRAIN_FRAMES = 64;

    public static final int[] SAMPLE_RATES = {48000, 44100, 16000, 8000};

    // AudioRecord state
    private final AudioInputListener mListener;
    private AudioRecord mAudioRecord;
    private final String mEchoCancellationMethod;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor mNoiseSuppressor;
    private AutomaticGainControl mAgc;
    private boolean mHardwareNsEnabled;
    private boolean mHardwareAgcEnabled;
    private final int mFrameSize;
    private final short[] mDrainScratch;

    private Thread mRecordThread;
    private volatile boolean mRecording;
    private final RecordReleaseGate mGate = new RecordReleaseGate();
    private final AtomicLong mReadErrorCount = new AtomicLong(0);
    // Capture diagnostics; touched only by the record thread.
    private final CaptureBurstStats mDiag = new CaptureBurstStats();
    // Frame capture times for the PTT gate; touched only by the record thread.
    private final CaptureClock mCaptureClock = new CaptureClock();
    private final AudioTimestamp mCaptureTimestamp = new AudioTimestamp();
    private long mFramesReadTotal;
    private volatile long mLastFrameStartNanos;

    public AudioInput(AudioInputListener listener, int audioSource, int targetSampleRate,
                      String echoCancellationMethod)
            throws NativeAudioException, AudioInitializationException {
        this(listener, audioSource, targetSampleRate, echoCancellationMethod, true);
    }

    public AudioInput(AudioInputListener listener, int audioSource, int targetSampleRate,
                      String echoCancellationMethod, boolean enableHardwarePreprocessor)
            throws NativeAudioException, AudioInitializationException {
        mListener = listener;
        this.mEchoCancellationMethod = echoCancellationMethod;

        // Attempt to construct an AudioRecord with the target sample rate first.
        for (int i = 0; i < SAMPLE_RATES.length + 1; i++) {
            int sampleRate = i == 0 ? targetSampleRate : SAMPLE_RATES[i - 1];
            try {
                mAudioRecord = setupAudioRecord(sampleRate, audioSource);
                if (enableEchoCancellation()) {
                    Log.w(TAG, "echo cancellation enabled: " + mEchoCancellationMethod);
                }
                if (enableHardwarePreprocessor) {
                    setupHardwareAudioEffects();
                } else {
                    Log.i(TAG, "Hardware NS/AGC bypassed in favor of software AI preprocessor.");
                }
                break;
            } catch (AudioInitializationException e) {
                // Continue iteration, probing for a supported sample rate.
            }
        }

        if (mAudioRecord == null) {
            throw new AudioInitializationException("Unable to initialize AudioInput.");
        }

        int sampleRate = mAudioRecord.getSampleRate();
        // FIXME: does not work properly if 10ms frames cannot be represented as integers
        mFrameSize = (sampleRate * AudioHandler.FRAME_SIZE) / AudioHandler.SAMPLE_RATE;
        mDrainScratch = new short[mFrameSize];
    }

    private static AudioRecord setupAudioRecord(int sampleRate, int audioSource) throws AudioInitializationException {
        int minBufferSize = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferSize <= 0) {
            throw new AudioInitializationException("Invalid buffer size returned (unsupported sample rate).");
        }

        int frameSize = (sampleRate * AudioHandler.FRAME_SIZE) / AudioHandler.SAMPLE_RATE;
        // 80ms ring buffer (2x minBufferSize floor) prevents AudioFlinger pipe overruns on
        // low-end ARM CPUs without adding latency (each read() still pulls 10ms frames).
        int bufferSize = Math.max(minBufferSize * 2, frameSize * 2 * 8);

        AudioRecord audioRecord;
        try {
            audioRecord = new AudioRecord(audioSource, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufferSize);
        } catch (IllegalArgumentException | SecurityException e) {
            throw new AudioInitializationException(e);
        }

        if (audioRecord.getState() == AudioRecord.STATE_UNINITIALIZED) {
            audioRecord.release();
            throw new AudioInitializationException("AudioRecord failed to initialize!");
        }

        return audioRecord;
    }

    private boolean enableEchoCancellation() {
        if ("system".equals(mEchoCancellationMethod)) {
            if (!AcousticEchoCanceler.isAvailable()) {
                Log.e(TAG, "could not enable system AEC: not available");
                return false;
            }
            if (aec != null) {
                aec.release();
            }
            aec = AcousticEchoCanceler.create(mAudioRecord.getAudioSessionId());
            if (aec == null) {
                Log.e(TAG, "could not enable system AEC: create failed");
                return false;
            }
            aec.setEnabled(true);
            return true;
        } else if (mEchoCancellationMethod == null || "none".equals(mEchoCancellationMethod)) {
            Log.w(TAG, "echocancellation not enabled by user");
        } else {
            Log.w(TAG, "ignoring unknown echocancellation method: " + mEchoCancellationMethod);
        }
        return false;
    }

    /**
     * Initializes hardware-level audio post-processing (Noise Suppression and AGC).
     */
    private void setupHardwareAudioEffects() {
        mHardwareNsEnabled = false;
        mHardwareAgcEnabled = false;
        if (mAudioRecord == null) return;
        int sessionId = mAudioRecord.getAudioSessionId();

        // 1. Hardware Noise Suppressor
        try {
            if (NoiseSuppressor.isAvailable()) {
                if (mNoiseSuppressor != null) {
                    mNoiseSuppressor.release();
                }
                mNoiseSuppressor = NoiseSuppressor.create(sessionId);
                if (mNoiseSuppressor != null) {
                    mNoiseSuppressor.setEnabled(true);
                    mHardwareNsEnabled = mNoiseSuppressor.getEnabled();
                    Log.i(TAG, "Hardware NoiseSuppressor enabled=" + mHardwareNsEnabled + " on session: " + sessionId);
                }
            } else {
                Log.w(TAG, "Hardware NoiseSuppressor not available");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to enable NoiseSuppressor", e);
        }

        // 2. Hardware Automatic Gain Control
        try {
            if (AutomaticGainControl.isAvailable()) {
                if (mAgc != null) {
                    mAgc.release();
                }
                mAgc = AutomaticGainControl.create(sessionId);
                if (mAgc != null) {
                    mAgc.setEnabled(true);
                    mHardwareAgcEnabled = mAgc.getEnabled();
                    Log.i(TAG, "Hardware AutomaticGainControl enabled=" + mHardwareAgcEnabled + " on session: " + sessionId);
                }
            } else {
                Log.w(TAG, "Hardware AutomaticGainControl not available");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to enable AutomaticGainControl", e);
        }
    }

    public boolean isHardwareNsEnabled() {
        return mHardwareNsEnabled;
    }

    public boolean isHardwareAgcEnabled() {
        return mHardwareAgcEnabled;
    }

    /**
     * @return true when both hardware NoiseSuppressor and AutomaticGainControl are active.
     */
    public boolean isHardwarePreprocessingActive() {
        return mHardwareNsEnabled && mHardwareAgcEnabled;
    }

    public long getReadErrorCount() {
        return mReadErrorCount.get();
    }

    /**
     * Starts the recording thread.
     * Not thread-safe.
     */
    public void startRecording() {
        mRecording = true;
        mRecordThread = new Thread(this, "HumlaAudioInput");
        mGate.threadStarted();
        mRecordThread.start();
    }

    /**
     * Stops the record loop after the current iteration, joining it with a bounded timeout.
     * Not thread-safe.
     */
    public void stopRecording() {
        if (!mRecording && mRecordThread == null) return;
        mRecording = false;
        Thread thread = mRecordThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(STOP_JOIN_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mRecordThread = null;
        }
    }

    /**
     * Stops the record loop and waits on it to finish (bounded).
     * Releases native audio resources, or leaves that to the record thread if it is still
     * running after the join timeout.
     * NOTE: It is not safe to call startRecording after.
     */
    public void shutdown() {
        stopRecording();
        if (mGate.shutdownMayRelease()) {
            releaseNativeResources();
        } else {
            Log.w(TAG, "record thread still running after join timeout; it releases AudioRecord on exit");
        }
    }

    /**
     * Releases the audio effects and the AudioRecord. Only called by whoever
     * {@link RecordReleaseGate} picks; holding the gate's monitor serialises a late record thread
     * with a repeated shutdown() and publishes the nulled fields.
     */
    private void releaseNativeResources() {
        synchronized (mGate) {
            if (mAudioRecord != null) {
                if (aec != null) {
                    aec.release();
                    aec = null;
                }
                if (mNoiseSuppressor != null) {
                    mNoiseSuppressor.release();
                    mNoiseSuppressor = null;
                }
                if (mAgc != null) {
                    mAgc.release();
                    mAgc = null;
                }
                mAudioRecord.release();
                mAudioRecord = null;
            }
        }
    }

    public boolean isRecording() {
        return mRecording;
    }

    /**
     * Lock-free hardware mic suspend — MUST be called only from the record thread itself
     * to guarantee zero AB-BA deadlock with shutdown(). Releases AudioIn WakeLock & mic ADC power.
     */
    public void suspendHardwareCapture() {
        AudioRecord record = mAudioRecord;
        if (record != null
                && record.getState() == AudioRecord.STATE_INITIALIZED
                && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            Log.i("MumlaTxDiag", "capture burst: " + mDiag.endBurst()
                    + " " + mCaptureClock.takeSummary());
            try {
                record.stop();
                Log.i(TAG, "Hardware mic suspended (AudioIn WakeLock released)");
            } catch (Exception e) {
                Log.w(TAG, "Failed to suspend hardware mic", e);
            }
        }
    }

    /**
     * Lock-free hardware mic resume — MUST be called only from the record thread itself.
     */
    public void resumeHardwareCapture() {
        AudioRecord record = mAudioRecord;
        if (record != null && mRecording
                && record.getState() == AudioRecord.STATE_INITIALIZED
                && record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            try {
                record.startRecording();
                Log.i(TAG, "Hardware mic resumed for PTT transmission");
            } catch (Exception e) {
                Log.w(TAG, "Failed to resume hardware mic", e);
            }
        }
    }

    /** True while AudioRecord is capturing (not suspended). Reads state only; any thread. */
    public boolean isCaptureLive() {
        AudioRecord record = mAudioRecord;
        return record != null && mRecording
                && record.getState() == AudioRecord.STATE_INITIALIZED
                && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING;
    }

    /**
     * {@link System#nanoTime()} at which the first sample of the frame being delivered to
     * {@link AudioInputListener#onAudioInputReceived} was captured.
     */
    public long getLastFrameStartNanos() {
        return mLastFrameStartNanos;
    }

    private long estimateFrameStartNanos(AudioRecord record, int frames, long readEndNs) {
        mFramesReadTotal += frames;
        boolean valid = false;
        try {
            valid = record.getTimestamp(mCaptureTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                    == AudioRecord.SUCCESS;
        } catch (Exception ignored) {
        }
        return mCaptureClock.frameStartNanos(valid, mCaptureTimestamp.framePosition,
                mCaptureTimestamp.nanoTime, mFramesReadTotal, frames, record.getSampleRate(),
                readEndNs);
    }

    /**
     * Discards stale PCM buffered in AudioRecord while the record thread was parked in warm-standby.
     * MUST be called only from the record thread itself.
     */
    public void flushStaleCaptureBuffer() {
        AudioRecord record = mAudioRecord;
        if (record == null || !mRecording
                || record.getState() != AudioRecord.STATE_INITIALIZED
                || record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int drained = 0;
                while (drained < MAX_STALE_DRAIN_FRAMES && mRecording) {
                    int n = record.read(mDrainScratch, 0, mDrainScratch.length, AudioRecord.READ_NON_BLOCKING);
                    if (n <= 0) {
                        break;
                    }
                    drained++;
                }
            } else {
                record.stop();
                record.startRecording();
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to flush stale AudioRecord buffer", e);
        }
    }

    /**
     * @return the sample rate used by the AudioRecord instance.
     */
    public int getSampleRate() {
        return mAudioRecord.getSampleRate();
    }

    /**
     * @return the frame size used, varying depending on the sample rate selected.
     */
    public int getFrameSize() {
        return mFrameSize;
    }

    @Override
    public void run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);

        Log.i(TAG, "started");

        // shutdown() never releases or nulls mAudioRecord while this thread runs (see
        // RecordReleaseGate); the local keeps every use below on the same instance.
        final AudioRecord record = mAudioRecord;
        try {
            record.startRecording();

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                return;
            }

            final short[] mAudioBuffer = new short[mFrameSize];
            // Loop while mRecording is true so we always cleanly shut down.
            while (mRecording) {
                long readStartNs = System.nanoTime();
                int shortsRead = record.read(mAudioBuffer, 0, mFrameSize);
                long readEndNs = System.nanoTime();
                if (shortsRead > 0) {
                    mDiag.onFrameRead(readStartNs, readEndNs, shortsRead, mFrameSize);
                    mLastFrameStartNanos = estimateFrameStartNanos(record, shortsRead, readEndNs);
                    mListener.onAudioInputReceived(mAudioBuffer, shortsRead);
                    mDiag.onFrameProcessed(readEndNs, System.nanoTime());
                } else if (mRecording) {
                    mReadErrorCount.incrementAndGet();
                    Log.e(TAG, "Error fetching audio! AudioRecord error " + shortsRead);
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        } finally {
            try {
                if (record != null && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (IllegalStateException e) {
                Log.w(TAG, "AudioRecord stop failed", e);
            }
            if (mGate.threadExitingMustRelease()) {
                releaseNativeResources();
                Log.i(TAG, "released AudioRecord after late exit");
            }
            Log.i(TAG, "stopped");
        }
    }

    public interface AudioInputListener {
        void onAudioInputReceived(short[] frame, int frameSize);
    }
}
