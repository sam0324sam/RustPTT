package se.lublin.mumla.util;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.Nullable;

/**
 * High-performance, zero-latency PCM sound synthesizer for PTT operations.
 * Synthesizes PCM buffers and initializes hot-path AudioTracks asynchronously off the main thread,
 * verifies {@link AudioTrack#STATE_INITIALIZED} before writing/playing, and transitions all
 * MODE_STATIC tracks back to STOPPED after completion to prevent Qualcomm HAL stream-invalidation replays.
 */
public class PttSoundManager {
    private static final String TAG = "PttSoundManager";
    // Match msm8909/msm8916 native 48kHz hardware backend to avoid 16kHz HAL direct-output fallback (-61)
    private static final int SAMPLE_RATE = 48000;

    private static final long TRACK_STOP_MARGIN_MS = 220L;
    private static final long LOCAL_SOUND_GUARD_MARGIN_MS = 100L;

    public interface LocalSoundListener {
        void onLocalSoundStarted(long guardDurationMs);
    }

    private enum ResidentSlot {
        PERMIT, BUSY, RELEASE, INCOMING
    }

    private final Handler mCleanupHandler;
    private final LocalSoundListener mLocalSoundListener;

    // Hot-path resident tracks (zero-latency) and backing PCM buffers for auto-recovery after HAL invalidation
    private short[] mPermitSamples;
    private short[] mBusySamples;
    private short[] mReleaseSamples;
    private short[] mIncomingSamples;
    private AudioTrack mPermitTrack;
    private AudioTrack mBusyTrack;
    private AudioTrack mReleaseTrack;
    private AudioTrack mIncomingTrack;

    // Infrequent tones stored as lightweight PCM arrays and played via a single shared track
    private short[] mLockSamples;
    private short[] mUnlockAckSamples;
    private short[] mTotWarningSamples;
    private AudioTrack mAuxTrack;

    // Monotonic per-slot tokens prevent stale cleanup callbacks from stopping a newer playback
    private long mPermitGen = 0;
    private long mBusyGen = 0;
    private long mReleaseGen = 0;
    private long mIncomingGen = 0;
    private long mAuxGen = 0;
    private boolean mReleased = false;

    private static final int PERMIT_TONE_AMPLITUDE = 2700;
    private static final int BUSY_TONE_AMPLITUDE = 2700;
    private static final int RELEASE_TONE_AMPLITUDE = 2700;
    private static final int LOCK_TONE_AMPLITUDE = 2700;
    private static final int UNLOCK_ACK_AMPLITUDE = 2700;
    private static final int TOT_WARNING_AMPLITUDE = 2700;

    public PttSoundManager() {
        this(null);
    }

    public PttSoundManager(LocalSoundListener listener) {
        mLocalSoundListener = listener;
        mCleanupHandler = AppExecutors.mainHandler();
        AppExecutors.io().execute(this::initTracksAsync);
    }

    private void initTracksAsync() {
        try {
            // Synthesize PCM buffers completely off the main thread and without holding the monitor
            short[] permitSamples = generateDualTone(900, 50, 1200, 50, PERMIT_TONE_AMPLITUDE);
            short[] busySamples = generateChirp(320, 90, 30, 260, 120, BUSY_TONE_AMPLITUDE);
            short[] releaseSamples = generateTone(650, 40, RELEASE_TONE_AMPLITUDE);
            short[] incomingSamples = generateTone(1050, 35, 1900);
            short[] lockSamples = generateChirp(1200, 70, 25, 800, 100, LOCK_TONE_AMPLITUDE);
            short[] unlockAckSamples = generateChirp(800, 60, 25, 1200, 90, UNLOCK_ACK_AMPLITUDE);
            short[] totWarningSamples = generateTripleBeep(1000, 80, 40, TOT_WARNING_AMPLITUDE);

            synchronized (this) {
                if (mReleased) {
                    return;
                }
                if (mPermitSamples == null) mPermitSamples = permitSamples;
                if (mBusySamples == null) mBusySamples = busySamples;
                if (mReleaseSamples == null) mReleaseSamples = releaseSamples;
                if (mIncomingSamples == null) mIncomingSamples = incomingSamples;
                if (mLockSamples == null) mLockSamples = lockSamples;
                if (mUnlockAckSamples == null) mUnlockAckSamples = unlockAckSamples;
                if (mTotWarningSamples == null) mTotWarningSamples = totWarningSamples;

                if (mPermitTrack == null) mPermitTrack = createTrack(mPermitSamples);
                if (mBusyTrack == null) mBusyTrack = createTrack(mBusySamples);
                if (mReleaseTrack == null) mReleaseTrack = createTrack(mReleaseSamples);
                if (mIncomingTrack == null) mIncomingTrack = createTrack(mIncomingSamples);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize PttSoundManager AudioTracks asynchronously", e);
        }
    }

    @Nullable
    private AudioTrack createTrack(short[] samples) {
        if (samples == null || samples.length == 0) {
            return null;
        }
        int bufferSize = samples.length * 2;
        AudioTrack track = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                track = new AudioTrack(
                        new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build(),
                        new AudioFormat.Builder()
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        bufferSize,
                        AudioTrack.MODE_STATIC,
                        AudioManager.AUDIO_SESSION_ID_GENERATE
                );
            } else {
                track = new AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize,
                        AudioTrack.MODE_STATIC
                );
            }
            // MODE_STATIC tracks start in STATE_NO_STATIC_DATA until write() loads the PCM buffer;
            // only STATE_UNINITIALIZED indicates creation failure.
            if (track.getState() == AudioTrack.STATE_UNINITIALIZED) {
                Log.w(TAG, "AudioTrack failed to initialize (STATE_UNINITIALIZED)");
                releaseTrack(track);
                return null;
            }
            int written = track.write(samples, 0, samples.length);
            if (written < 0 || track.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "AudioTrack static write failed: written=" + written + ", state=" + track.getState());
                releaseTrack(track);
                return null;
            }
            return track;
        } catch (Exception e) {
            Log.w(TAG, "Exception creating AudioTrack", e);
            releaseTrack(track);
            return null;
        }
    }

    private static long durationMs(short[] samples) {
        if (samples == null || samples.length == 0) return 0L;
        return (samples.length * 1000L) / SAMPLE_RATE;
    }

    private static short[] generateDualTone(int freq1, int ms1, int freq2, int ms2, int amplitude) {
        int count1 = (SAMPLE_RATE * ms1) / 1000;
        int count2 = (SAMPLE_RATE * ms2) / 1000;
        short[] buffer = new short[count1 + count2];
        for (int i = 0; i < count1; i++) {
            double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq1);
            buffer[i] = (short) (Math.sin(angle) * amplitude);
        }
        for (int i = 0; i < count2; i++) {
            double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq2);
            buffer[count1 + i] = (short) (Math.sin(angle) * amplitude);
        }
        return buffer;
    }

    private static short[] generateTone(int freq, int ms, int amplitude) {
        int count = (SAMPLE_RATE * ms) / 1000;
        short[] buffer = new short[count];
        for (int i = 0; i < count; i++) {
            double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq);
            buffer[i] = (short) (Math.sin(angle) * amplitude);
        }
        return buffer;
    }

    private static short[] generateChirp(int freq1, int ms1, int gapMs, int freq2, int ms2, int amplitude) {
        int count1 = (SAMPLE_RATE * ms1) / 1000;
        int gapCount = (SAMPLE_RATE * gapMs) / 1000;
        int count2 = (SAMPLE_RATE * ms2) / 1000;
        short[] buffer = new short[count1 + gapCount + count2];
        for (int i = 0; i < count1; i++) {
            double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq1);
            buffer[i] = (short) (Math.sin(angle) * amplitude);
        }
        for (int i = 0; i < count2; i++) {
            double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq2);
            buffer[count1 + gapCount + i] = (short) (Math.sin(angle) * amplitude);
        }
        return buffer;
    }

    private static short[] generateTripleBeep(int freq, int beepMs, int gapMs, int amplitude) {
        int beepCount = (SAMPLE_RATE * beepMs) / 1000;
        int gapCount = (SAMPLE_RATE * gapMs) / 1000;
        short[] buffer = new short[beepCount * 3 + gapCount * 2];
        for (int b = 0; b < 3; b++) {
            int offset = b * (beepCount + gapCount);
            for (int i = 0; i < beepCount; i++) {
                double angle = 2.0 * Math.PI * i / (SAMPLE_RATE / (double) freq);
                buffer[offset + i] = (short) (Math.sin(angle) * amplitude);
            }
        }
        return buffer;
    }

    public synchronized void playPermitTone() {
        if (mReleased) return;
        if (mPermitSamples == null) {
            mPermitSamples = generateDualTone(900, 50, 1200, 50, PERMIT_TONE_AMPLITUDE);
        }
        long gen = ++mPermitGen;
        notifyLocalSound(durationMs(mPermitSamples) + LOCAL_SOUND_GUARD_MARGIN_MS);
        mPermitTrack = playTrackWithRecovery(mPermitTrack, mPermitSamples);
        scheduleResidentStop(ResidentSlot.PERMIT, gen, durationMs(mPermitSamples) + TRACK_STOP_MARGIN_MS);
    }

    public synchronized void playBusyTone() {
        if (mReleased) return;
        if (mBusySamples == null) {
            mBusySamples = generateChirp(320, 90, 30, 260, 120, BUSY_TONE_AMPLITUDE);
        }
        long gen = ++mBusyGen;
        notifyLocalSound(durationMs(mBusySamples) + LOCAL_SOUND_GUARD_MARGIN_MS);
        mBusyTrack = playTrackWithRecovery(mBusyTrack, mBusySamples);
        scheduleResidentStop(ResidentSlot.BUSY, gen, durationMs(mBusySamples) + TRACK_STOP_MARGIN_MS);
    }

    public synchronized void playReleaseTone() {
        if (mReleased) return;
        if (mReleaseSamples == null) {
            mReleaseSamples = generateTone(650, 40, RELEASE_TONE_AMPLITUDE);
        }
        long gen = ++mReleaseGen;
        notifyLocalSound(durationMs(mReleaseSamples) + LOCAL_SOUND_GUARD_MARGIN_MS);
        mReleaseTrack = playTrackWithRecovery(mReleaseTrack, mReleaseSamples);
        scheduleResidentStop(ResidentSlot.RELEASE, gen, durationMs(mReleaseSamples) + TRACK_STOP_MARGIN_MS);
    }

    public synchronized void playIncomingStartTone() {
        if (mReleased) return;
        if (mIncomingSamples == null) {
            mIncomingSamples = generateTone(1050, 35, 1900);
        }
        long gen = ++mIncomingGen;
        notifyLocalSound(durationMs(mIncomingSamples) + LOCAL_SOUND_GUARD_MARGIN_MS);
        mIncomingTrack = playTrackWithRecovery(mIncomingTrack, mIncomingSamples);
        scheduleResidentStop(ResidentSlot.INCOMING, gen, durationMs(mIncomingSamples) + TRACK_STOP_MARGIN_MS);
    }

    public synchronized void playLockTone() {
        if (mReleased) return;
        if (mLockSamples == null) {
            mLockSamples = generateChirp(1200, 70, 25, 800, 100, LOCK_TONE_AMPLITUDE);
        }
        playAuxSamples(mLockSamples);
    }

    public synchronized void playUnlockAckTone() {
        if (mReleased) return;
        if (mUnlockAckSamples == null) {
            mUnlockAckSamples = generateChirp(800, 60, 25, 1200, 90, UNLOCK_ACK_AMPLITUDE);
        }
        playAuxSamples(mUnlockAckSamples);
    }

    public synchronized void playTotWarningTone() {
        if (mReleased) return;
        if (mTotWarningSamples == null) {
            mTotWarningSamples = generateTripleBeep(1000, 80, 40, TOT_WARNING_AMPLITUDE);
        }
        playAuxSamples(mTotWarningSamples);
    }

    public synchronized void stopAllActiveTones() {
        mPermitGen++;
        mBusyGen++;
        mReleaseGen++;
        mIncomingGen++;
        mAuxGen++;
        stopTrackQuietly(mPermitTrack);
        stopTrackQuietly(mBusyTrack);
        stopTrackQuietly(mReleaseTrack);
        stopTrackQuietly(mIncomingTrack);
        releaseTrack(mAuxTrack);
        mAuxTrack = null;
    }

    private void playAuxSamples(short[] samples) {
        if (mReleased || samples == null) return;
        long gen = ++mAuxGen;
        long durMs = durationMs(samples);
        notifyLocalSound(durMs + LOCAL_SOUND_GUARD_MARGIN_MS + 100L);
        try {
            releaseTrack(mAuxTrack);
            mAuxTrack = createTrack(samples);
            if (mAuxTrack == null) {
                return;
            }
            mAuxTrack.play();
            mCleanupHandler.postDelayed(() -> releaseAuxTrackIfCurrent(gen), durMs + TRACK_STOP_MARGIN_MS);
        } catch (Exception e) {
            Log.e(TAG, "Error playing auxiliary audio track", e);
            releaseTrack(mAuxTrack);
            mAuxTrack = null;
        }
    }

    private void scheduleResidentStop(final ResidentSlot slot, final long gen, long delayMs) {
        mCleanupHandler.postDelayed(() -> stopResidentTrackIfCurrent(slot, gen), delayMs);
    }

    private synchronized void stopResidentTrackIfCurrent(ResidentSlot slot, long gen) {
        if (mReleased) return;
        switch (slot) {
            case PERMIT:
                if (mPermitGen == gen) stopTrackQuietly(mPermitTrack);
                break;
            case BUSY:
                if (mBusyGen == gen) stopTrackQuietly(mBusyTrack);
                break;
            case RELEASE:
                if (mReleaseGen == gen) stopTrackQuietly(mReleaseTrack);
                break;
            case INCOMING:
                if (mIncomingGen == gen) stopTrackQuietly(mIncomingTrack);
                break;
        }
    }

    private synchronized void releaseAuxTrackIfCurrent(long gen) {
        if (mReleased || mAuxGen != gen) return;
        releaseTrack(mAuxTrack);
        mAuxTrack = null;
    }

    private void notifyLocalSound(long guardDurationMs) {
        if (mLocalSoundListener != null) {
            mLocalSoundListener.onLocalSoundStarted(guardDurationMs);
        }
    }

    @Nullable
    private AudioTrack playTrackWithRecovery(AudioTrack track, short[] samples) {
        if (samples == null) return track;
        try {
            if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
                releaseTrack(track);
                track = createTrack(samples);
            } else {
                track.stop();
                int reloadResult = track.reloadStaticData();
                if (reloadResult != AudioTrack.SUCCESS) {
                    releaseTrack(track);
                    track = createTrack(samples);
                }
            }
            if (track == null) {
                return null;
            }
            track.play();
            return track;
        } catch (Exception e) {
            Log.w(TAG, "AudioTrack playback failed (likely HAL invalidation), recreating track", e);
            releaseTrack(track);
            try {
                AudioTrack recreated = createTrack(samples);
                if (recreated != null) {
                    recreated.play();
                }
                return recreated;
            } catch (Exception retryEx) {
                Log.e(TAG, "Failed to recreate and play audio track", retryEx);
                return null;
            }
        }
    }

    public synchronized void release() {
        mReleased = true;
        mPermitGen++;
        mBusyGen++;
        mReleaseGen++;
        mIncomingGen++;
        mAuxGen++;
        mCleanupHandler.removeCallbacksAndMessages(null);
        releaseTrack(mPermitTrack);
        mPermitTrack = null;
        releaseTrack(mBusyTrack);
        mBusyTrack = null;
        releaseTrack(mReleaseTrack);
        mReleaseTrack = null;
        releaseTrack(mIncomingTrack);
        mIncomingTrack = null;
        releaseTrack(mAuxTrack);
        mAuxTrack = null;
    }

    private static void stopTrackQuietly(AudioTrack track) {
        if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
            try {
                if (track.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                    track.stop();
                }
            } catch (Exception ignored) {}
        }
    }

    private static void releaseTrack(AudioTrack track) {
        if (track != null) {
            try {
                if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                    track.stop();
                }
            } catch (Exception ignored) {}
            try {
                track.release();
            } catch (Exception ignored) {}
        }
    }
}
