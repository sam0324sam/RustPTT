package se.lublin.mumla.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.Nullable;

import se.lublin.humla.audio.RxEngineNative;
import se.lublin.mumla.util.AppExecutors;

/**
 * PTT & UI sound router backed primarily by the unified Rust {@code RxMixerEngine}
 * (zero permanent Java AudioTracks, zero HAL contention while connected).
 * Falls back to a single lazy short-lived {@link AudioTrack} only when offline.
 */
public class PttSoundManager {
    private static final String TAG = "PttSoundManager";
    private static final int SAMPLE_RATE = 48000;
    private static final long TRACK_STOP_MARGIN_MS = 220L;
    private static final long LOCAL_SOUND_GUARD_MARGIN_MS = 100L;
    private static final int FALLBACK_AMPLITUDE = 2700;

    public interface LocalSoundListener {
        void onLocalSoundStarted(long guardDurationMs);
    }

    public interface NativeToneRouter {
        boolean playNativeTone(int toneType);
    }

    private final Handler mCleanupHandler;
    private final LocalSoundListener mLocalSoundListener;
    @Nullable
    private final NativeToneRouter mNativeToneRouter;

    private AudioTrack mAuxTrack;
    private long mAuxGen = 0;
    private boolean mReleased = false;

    public PttSoundManager() {
        this(null, null);
    }

    public PttSoundManager(LocalSoundListener listener) {
        this(listener, null);
    }

    public PttSoundManager(@Nullable LocalSoundListener listener,
                           @Nullable NativeToneRouter nativeToneRouter) {
        mLocalSoundListener = listener;
        mNativeToneRouter = nativeToneRouter;
        mCleanupHandler = AppExecutors.mainHandler();
    }

    public synchronized void playPermitTone() {
        if (mReleased) return;
        // Same short 25 + 25 ms rising pair as the native permit tone (rx_mixer.rs).
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_START, 230L)) return;
        playAuxSamples(generateDualTone(900, 25, 1200, 25, FALLBACK_AMPLITUDE));
    }

    public synchronized void playBusyTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_BUSY, 380L)) return;
        playAuxSamples(generateChirp(320, 90, 30, 260, 120, FALLBACK_AMPLITUDE));
    }

    public synchronized void playReleaseTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_END, 220L)) return;
        playAuxSamples(generateTone(650, 45, FALLBACK_AMPLITUDE));
    }

    public synchronized void playLockTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_LOCK, 510L)) return;
        playAuxSamples(generateSequence(FALLBACK_AMPLITUDE,
                1400, 40, 1000, 40, 1400, 40, 1000, 40, 1400, 40, 1000, 40,
                0, 30, 600, 120));
    }

    /** The server did not answer: a rising three-note sequence, unlike the busy tone. */
    public synchronized void playServerDownTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_SERVER_DOWN, 560L)) return;
        playAuxSamples(generateSequence(FALLBACK_AMPLITUDE, 950, 130, 1400, 130, 1800, 200));
    }

    public synchronized void playUnlockAckTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_UNLOCK_ACK, 300L)) return;
        playAuxSamples(generateChirp(800, 60, 25, 1200, 90, FALLBACK_AMPLITUDE));
    }

    public synchronized void playTotWarningTone() {
        if (mReleased) return;
        if (tryPlayNative(RxEngineNative.RX_LOCAL_TONE_TOT_WARNING, 450L)) return;
        playAuxSamples(generateTripleBeep(1000, 80, 40, FALLBACK_AMPLITUDE));
    }

    public synchronized void stopAllActiveTones() {
        mAuxGen++;
        if (mNativeToneRouter != null) {
            mNativeToneRouter.playNativeTone(RxEngineNative.RX_LOCAL_TONE_STOP);
        }
        releaseTrack(mAuxTrack);
        mAuxTrack = null;
    }

    public synchronized void release() {
        mReleased = true;
        mAuxGen++;
        mCleanupHandler.removeCallbacksAndMessages(null);
        releaseTrack(mAuxTrack);
        mAuxTrack = null;
    }

    private boolean tryPlayNative(int toneType, long guardMs) {
        if (mNativeToneRouter != null && mNativeToneRouter.playNativeTone(toneType)) {
            notifyLocalSound(guardMs);
            return true;
        }
        return false;
    }

    private void playAuxSamples(short[] samples) {
        if (mReleased || samples == null || samples.length == 0) return;
        long gen = ++mAuxGen;
        long durMs = (samples.length * 1000L) / SAMPLE_RATE;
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
            Log.e(TAG, "Error playing fallback audio track", e);
            releaseTrack(mAuxTrack);
            mAuxTrack = null;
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
    private static AudioTrack createTrack(short[] samples) {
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
            if (track.getState() == AudioTrack.STATE_UNINITIALIZED) {
                releaseTrack(track);
                return null;
            }
            int written = track.write(samples, 0, samples.length);
            if (written < 0 || track.getState() != AudioTrack.STATE_INITIALIZED) {
                releaseTrack(track);
                return null;
            }
            return track;
        } catch (Exception e) {
            Log.w(TAG, "Exception creating fallback AudioTrack", e);
            releaseTrack(track);
            return null;
        }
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

    /** Pairs of (frequency Hz, length ms); a frequency of 0 is silence. */
    private static short[] generateSequence(int amplitude, int... freqMsPairs) {
        int total = 0;
        for (int i = 1; i < freqMsPairs.length; i += 2) {
            total += (SAMPLE_RATE * freqMsPairs[i]) / 1000;
        }
        short[] buffer = new short[total];
        int offset = 0;
        for (int i = 0; i + 1 < freqMsPairs.length; i += 2) {
            int freq = freqMsPairs[i];
            int count = (SAMPLE_RATE * freqMsPairs[i + 1]) / 1000;
            if (freq > 0) {
                for (int j = 0; j < count; j++) {
                    double angle = 2.0 * Math.PI * j / (SAMPLE_RATE / (double) freq);
                    buffer[offset + j] = (short) (Math.sin(angle) * amplitude);
                }
            }
            offset += count;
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
