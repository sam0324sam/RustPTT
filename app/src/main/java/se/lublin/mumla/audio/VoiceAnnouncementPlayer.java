package se.lublin.mumla.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Calendar;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.mumla.R;
import se.lublin.mumla.util.AppExecutors;

/**
 * Dedicated in-memory PCM voice announcement engine for concise time, volume, & battery alerts.
 * Shares {@link AppExecutors} pools instead of dedicating a permanent thread, parses RIFF/WAV
 * chunks safely, checks {@link AudioTrack#STATE_INITIALIZED}, and guards WakeLock release by
 * playback generation to eliminate overlap races.
 */
public class VoiceAnnouncementPlayer {
    private static final String TAG = "VoiceAnnouncementPlayer";
    private static final int VOICE_SAMPLE_RATE = 16000;
    private static final int OPUS_FRAME_SAMPLES = 320; // 20 ms @ 16 kHz
    private static final long TIME_ANNOUNCE_DEBOUNCE_MS = 3000L;
    private static final long TRACK_RELEASE_MARGIN_MS = 300L;
    private static final long LOCAL_SOUND_GUARD_MARGIN_MS = 350L;

    private static final int[] HOUR_RES_IDS = {
            R.raw.hour_1, R.raw.hour_2, R.raw.hour_3, R.raw.hour_4,
            R.raw.hour_5, R.raw.hour_6, R.raw.hour_7, R.raw.hour_8,
            R.raw.hour_9, R.raw.hour_10, R.raw.hour_11, R.raw.hour_12
    };
    private static final int[] MIN_RES_IDS = {
            R.raw.min_0,  R.raw.min_1,  R.raw.min_2,  R.raw.min_3,  R.raw.min_4,  R.raw.min_5,
            R.raw.min_6,  R.raw.min_7,  R.raw.min_8,  R.raw.min_9,  R.raw.min_10, R.raw.min_11,
            R.raw.min_12, R.raw.min_13, R.raw.min_14, R.raw.min_15, R.raw.min_16, R.raw.min_17,
            R.raw.min_18, R.raw.min_19, R.raw.min_20, R.raw.min_21, R.raw.min_22, R.raw.min_23,
            R.raw.min_24, R.raw.min_25, R.raw.min_26, R.raw.min_27, R.raw.min_28, R.raw.min_29,
            R.raw.min_30, R.raw.min_31, R.raw.min_32, R.raw.min_33, R.raw.min_34, R.raw.min_35,
            R.raw.min_36, R.raw.min_37, R.raw.min_38, R.raw.min_39, R.raw.min_40, R.raw.min_41,
            R.raw.min_42, R.raw.min_43, R.raw.min_44, R.raw.min_45, R.raw.min_46, R.raw.min_47,
            R.raw.min_48, R.raw.min_49, R.raw.min_50, R.raw.min_51, R.raw.min_52, R.raw.min_53,
            R.raw.min_54, R.raw.min_55, R.raw.min_56, R.raw.min_57, R.raw.min_58, R.raw.min_59
    };
    private static final int[] VOL_RES_IDS = {
            R.raw.vol_0,  R.raw.vol_1,  R.raw.vol_2,  R.raw.vol_3,
            R.raw.vol_4,  R.raw.vol_5,  R.raw.vol_6,  R.raw.vol_7,
            R.raw.vol_8,  R.raw.vol_9,  R.raw.vol_10, R.raw.vol_11,
            R.raw.vol_12, R.raw.vol_13, R.raw.vol_14, R.raw.vol_15
    };

    public interface NativeVoiceRouter {
        int playNativeMop1(byte[] packedClips, float gain);
        void stopNative();
    }

    private final Context mAppContext;
    private final PttSoundManager.LocalSoundListener mLocalSoundListener;
    private final NativeVoiceRouter mNativeVoiceRouter;
    private final PowerManager.WakeLock mWakeLock;

    private AudioTrack mActiveTrack;
    private ScheduledFuture<?> mReleaseFuture;
    private long mPlaybackGeneration = 0;
    private boolean mReleased = false;
    private volatile long mLastTimeAnnounceTimestamp = 0;

    public VoiceAnnouncementPlayer(Context context, PttSoundManager.LocalSoundListener listener) {
        this(context, listener, null);
    }

    public VoiceAnnouncementPlayer(Context context,
                                   PttSoundManager.LocalSoundListener listener,
                                   NativeVoiceRouter nativeVoiceRouter) {
        mAppContext = context.getApplicationContext();
        mLocalSoundListener = listener;
        mNativeVoiceRouter = nativeVoiceRouter;

        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) mAppContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:VoiceAnnounce");
                wl.setReferenceCounted(false);
            }
        } catch (Exception ignored) {}
        mWakeLock = wl;
    }

    public void announceCurrentTime(boolean isTalking) {
        if (isTalking) {
            Log.d(TAG, "Ignore time announcement because PTT is active");
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (now - mLastTimeAnnounceTimestamp < TIME_ANNOUNCE_DEBOUNCE_MS) {
            Log.d(TAG, "Ignore time announcement within debounce window (" + (now - mLastTimeAnnounceTimestamp) + "ms)");
            return;
        }
        mLastTimeAnnounceTimestamp = now;

        Calendar cal = Calendar.getInstance();
        int hour24 = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int hour12 = hour24 % 12;
        if (hour12 == 0) {
            hour12 = 12;
        }

        final int hourResId = HOUR_RES_IDS[hour12 - 1];
        final int minResId = (minute >= 0 && minute < MIN_RES_IDS.length) ? MIN_RES_IDS[minute] : MIN_RES_IDS[0];
        Log.i(TAG, "Announcing concise time: 24h=" + hour24 + " -> " + hour12 + "點 " + minute + "分");

        enqueuePlayback(new int[]{ hourResId, minResId }, 0.50f, false);
    }

    public void announceVolumeLevel(int level, boolean isTalking) {
        if (isTalking) {
            Log.d(TAG, "Ignore volume announcement because PTT is active");
            return;
        }
        int clamped = Math.max(0, Math.min(VOL_RES_IDS.length - 1, level));
        boolean useAlarmStream = (clamped == 0);
        float gain = useAlarmStream ? 0.25f : 0.30f;
        Log.i(TAG, "Announcing volume level: " + clamped + (useAlarmStream ? " (alarm stream)" : ""));
        enqueuePlayback(new int[]{ VOL_RES_IDS[clamped] }, gain, useAlarmStream);
    }

    public void playBatteryVoice(int resId) {
        if (resId == 0) return;
        enqueuePlayback(new int[]{ resId }, 0.20f, false);
    }

    public synchronized void stop() {
        mPlaybackGeneration++;
        if (mNativeVoiceRouter != null) {
            mNativeVoiceRouter.stopNative();
        }
        releaseActiveTrackLocked();
        releaseWakeLock();
    }

    public void release() {
        synchronized (this) {
            mReleased = true;
            mPlaybackGeneration++;
            releaseActiveTrackLocked();
            releaseWakeLock();
        }
    }

    private void enqueuePlayback(final int[] resIds, final float volume, final boolean useAlarmStream) {
        final long gen;
        synchronized (this) {
            if (mReleased) {
                return;
            }
            gen = ++mPlaybackGeneration;
        }
        acquireWakeLock(3500L);
        try {
            AppExecutors.io().execute(() -> playRawWavResourcesInMemory(resIds, volume, useAlarmStream, gen));
        } catch (Exception e) {
            Log.w(TAG, "Failed to enqueue voice announcement", e);
            releaseWakeLockIfCurrent(gen);
        }
    }

    private void playRawWavResourcesInMemory(int[] resIds, float volume, boolean useAlarmStream, long gen) {
        AudioTrack track = null;
        try {
            ByteArrayOutputStream pcmStream = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[4096];

            // Fast-path: route normal announcements (non-alarm) directly into Rust RxMixerEngine
            // (native 48 kHz Opus decode, zero extra AudioTrack, zero HAL contention).
            if (!useAlarmStream && mNativeVoiceRouter != null) {
                ByteArrayOutputStream packed = new ByteArrayOutputStream(16384);
                boolean allMop1 = true;
                for (int resId : resIds) {
                    ByteArrayOutputStream rawStream = new ByteArrayOutputStream(8192);
                    try (InputStream is = mAppContext.getResources().openRawResource(resId)) {
                        int read;
                        while ((read = is.read(buf)) != -1) {
                            rawStream.write(buf, 0, read);
                        }
                    }
                    byte[] raw = rawStream.toByteArray();
                    if (raw.length < 8 || raw[0] != 'M' || raw[1] != 'O' || raw[2] != 'P' || raw[3] != '1') {
                        allMop1 = false;
                        break;
                    }
                    int len = raw.length;
                    packed.write(len & 0xFF);
                    packed.write((len >> 8) & 0xFF);
                    packed.write((len >> 16) & 0xFF);
                    packed.write((len >> 24) & 0xFF);
                    packed.write(raw);
                }
                if (allMop1) {
                    synchronized (this) {
                        if (mReleased || mPlaybackGeneration != gen) {
                            return;
                        }
                    }
                    int nativeDurMs = mNativeVoiceRouter.playNativeMop1(packed.toByteArray(), volume);
                    if (nativeDurMs > 0) {
                        long dur = Math.max(200L, nativeDurMs);
                        synchronized (this) {
                            if (mReleased || mPlaybackGeneration != gen) {
                                return;
                            }
                            releaseActiveTrackLocked();
                            notifyLocalSound(dur + LOCAL_SOUND_GUARD_MARGIN_MS);
                            acquireWakeLock(dur + 500L);
                            mReleaseFuture = AppExecutors.scheduled().schedule(() -> {
                                synchronized (VoiceAnnouncementPlayer.this) {
                                    if (mPlaybackGeneration == gen) {
                                        mReleaseFuture = null;
                                        releaseWakeLock();
                                    }
                                }
                            }, dur + TRACK_RELEASE_MARGIN_MS, TimeUnit.MILLISECONDS);
                        }
                        return;
                    }
                }
            }

            for (int resId : resIds) {
                ByteArrayOutputStream rawStream = new ByteArrayOutputStream(32768);
                try (InputStream is = mAppContext.getResources().openRawResource(resId)) {
                    int read;
                    while ((read = is.read(buf)) != -1) {
                        rawStream.write(buf, 0, read);
                    }
                }
                appendPcmData(rawStream.toByteArray(), pcmStream);
            }

            byte[] allPcm = pcmStream.toByteArray();
            if (allPcm.length == 0) {
                releaseWakeLockIfCurrent(gen);
                return;
            }

            long durationMs = Math.max(200L, (allPcm.length * 1000L) / (VOICE_SAMPLE_RATE * 2L));

            synchronized (this) {
                if (mReleased || mPlaybackGeneration != gen) {
                    return;
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                track = new AudioTrack(
                        new AudioAttributes.Builder()
                                .setUsage(useAlarmStream ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        new AudioFormat.Builder()
                                .setSampleRate(VOICE_SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        allPcm.length,
                        AudioTrack.MODE_STATIC,
                        AudioManager.AUDIO_SESSION_ID_GENERATE
                );
                // MODE_STATIC tracks start in STATE_NO_STATIC_DATA until write() loads PCM data.
                if (track.getState() == AudioTrack.STATE_UNINITIALIZED) {
                    Log.w(TAG, "Voice AudioTrack failed to initialize (STATE_UNINITIALIZED)");
                    releaseTrackQuietly(track);
                    releaseWakeLockIfCurrent(gen);
                    return;
                }
                track.setVolume(volume);
            } else {
                track = new AudioTrack(
                        useAlarmStream ? AudioManager.STREAM_ALARM : AudioManager.STREAM_MUSIC,
                        VOICE_SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        allPcm.length,
                        AudioTrack.MODE_STATIC
                );
                if (track.getState() == AudioTrack.STATE_UNINITIALIZED) {
                    Log.w(TAG, "Voice AudioTrack failed to initialize (STATE_UNINITIALIZED)");
                    releaseTrackQuietly(track);
                    releaseWakeLockIfCurrent(gen);
                    return;
                }
                track.setStereoVolume(volume, volume);
            }

            int written = track.write(allPcm, 0, allPcm.length);
            if (written < 0 || track.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "Voice AudioTrack static write failed: written=" + written + ", state=" + track.getState());
                releaseTrackQuietly(track);
                releaseWakeLockIfCurrent(gen);
                return;
            }

            synchronized (this) {
                if (mReleased || mPlaybackGeneration != gen) {
                    releaseTrackQuietly(track);
                    return;
                }

                notifyLocalSound(durationMs + LOCAL_SOUND_GUARD_MARGIN_MS);
                acquireWakeLock(durationMs + 500L);

                releaseActiveTrackLocked();
                mActiveTrack = track;
                track.play();

                final AudioTrack launchedTrack = track;
                mReleaseFuture = AppExecutors.scheduled().schedule(() -> {
                    synchronized (VoiceAnnouncementPlayer.this) {
                        if (mActiveTrack == launchedTrack) {
                            releaseTrackQuietly(launchedTrack);
                            mActiveTrack = null;
                            mReleaseFuture = null;
                            if (mPlaybackGeneration == gen) {
                                releaseWakeLock();
                            }
                        }
                    }
                }, durationMs + TRACK_RELEASE_MARGIN_MS, TimeUnit.MILLISECONDS);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error playing in-memory voice AudioTrack: " + e.getMessage(), e);
            releaseTrackQuietly(track);
            releaseWakeLockIfCurrent(gen);
        }
    }

    private void notifyLocalSound(long guardDurationMs) {
        if (mLocalSoundListener != null) {
            mLocalSoundListener.onLocalSoundStarted(guardDurationMs);
        }
    }

    private void acquireWakeLock(long timeoutMs) {
        if (mWakeLock != null) {
            try {
                mWakeLock.acquire(timeoutMs);
            } catch (Exception ignored) {}
        }
    }

    private void releaseWakeLock() {
        if (mWakeLock != null) {
            try {
                if (mWakeLock.isHeld()) {
                    mWakeLock.release();
                }
            } catch (Exception ignored) {}
        }
    }

    private synchronized void releaseWakeLockIfCurrent(long gen) {
        if (mPlaybackGeneration == gen && mActiveTrack == null) {
            releaseWakeLock();
        }
    }

    private void releaseActiveTrackLocked() {
        if (mReleaseFuture != null) {
            mReleaseFuture.cancel(false);
            mReleaseFuture = null;
        }
        if (mActiveTrack != null) {
            releaseTrackQuietly(mActiveTrack);
            mActiveTrack = null;
        }
    }

    private static void releaseTrackQuietly(AudioTrack track) {
        if (track != null) {
            try {
                if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                    track.stop();
                }
            } catch (Exception ignored) {}
            try { track.release(); } catch (Exception ignored) {}
        }
    }

    /**
     * Parses MOP1 (Mumla Opus Pack v1) or RIFF/WAVE chunks cleanly into 16-bit little-endian PCM.
     */
    static void appendPcmData(byte[] rawData, ByteArrayOutputStream out) {
        if (rawData == null || rawData.length < 8) {
            return;
        }
        // Fast-path: MOP1 Opus frame pack ("MOP1" + u32 total_samples + [u16 frame_len + frame_bytes]*)
        if (rawData[0] == 'M' && rawData[1] == 'O' && rawData[2] == 'P' && rawData[3] == '1') {
            appendMop1OpusData(rawData, out);
            return;
        }
        if (rawData.length < 12) {
            return;
        }
        // Verify RIFF....WAVE header
        if (rawData[0] == 'R' && rawData[1] == 'I' && rawData[2] == 'F' && rawData[3] == 'F'
                && rawData[8] == 'W' && rawData[9] == 'A' && rawData[10] == 'V' && rawData[11] == 'E') {
            int offset = 12;
            while (offset + 8 <= rawData.length) {
                int chunkSize = (rawData[offset + 4] & 0xFF)
                        | ((rawData[offset + 5] & 0xFF) << 8)
                        | ((rawData[offset + 6] & 0xFF) << 16)
                        | ((rawData[offset + 7] & 0xFF) << 24);
                if (chunkSize < 0) {
                    break;
                }
                int dataStart = offset + 8;
                if (rawData[offset] == 'd' && rawData[offset + 1] == 'a'
                        && rawData[offset + 2] == 't' && rawData[offset + 3] == 'a') {
                    int len = Math.min(chunkSize, rawData.length - dataStart);
                    if (len > 0) {
                        out.write(rawData, dataStart, len);
                    }
                    return;
                }
                // RIFF chunks are word-aligned (odd chunk sizes have 1 pad byte)
                long nextOffset = (long) dataStart + chunkSize + (chunkSize & 1);
                if (nextOffset <= offset || nextOffset > rawData.length) {
                    break;
                }
                offset = (int) nextOffset;
            }
        }
    }

    private static void appendMop1OpusData(byte[] rawData, ByteArrayOutputStream out) {
        long totalSamples = (rawData[4] & 0xFFL)
                | ((rawData[5] & 0xFFL) << 8)
                | ((rawData[6] & 0xFFL) << 16)
                | ((rawData[7] & 0xFFL) << 24);
        if (totalSamples <= 0) {
            return;
        }
        int[] err = new int[1];
        long decoderHandle;
        try {
            decoderHandle = NativeAudio.opusDecoderCreate(VOICE_SAMPLE_RATE, 1, err);
        } catch (Exception e) {
            Log.w(TAG, "Failed to create OpusDecoder for MOP1 voice clip", e);
            return;
        }
        if (decoderHandle == 0L || err[0] < 0) {
            if (decoderHandle != 0L) {
                NativeAudio.opusDecoderDestroy(decoderHandle);
            }
            return;
        }
        try {
            short[] pcmFrame = new short[OPUS_FRAME_SAMPLES];
            byte[] pcmBytes = new byte[OPUS_FRAME_SAMPLES * 2];
            int offset = 8;
            long remaining = totalSamples;
            while (remaining > 0 && offset + 2 <= rawData.length) {
                int frameLen = (rawData[offset] & 0xFF) | ((rawData[offset + 1] & 0xFF) << 8);
                offset += 2;
                if (frameLen <= 0 || offset + frameLen > rawData.length) {
                    break;
                }
                int decoded = NativeAudio.opusDecodeShort(
                        decoderHandle, rawData, offset, frameLen, pcmFrame, OPUS_FRAME_SAMPLES, 0);
                offset += frameLen;
                if (decoded <= 0) {
                    break;
                }
                int emitSamples = (int) Math.min(decoded, remaining);
                for (int i = 0; i < emitSamples; i++) {
                    short s = pcmFrame[i];
                    pcmBytes[i * 2] = (byte) (s & 0xFF);
                    pcmBytes[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
                }
                out.write(pcmBytes, 0, emitSamples * 2);
                remaining -= emitSamples;
            }
        } finally {
            NativeAudio.opusDecoderDestroy(decoderHandle);
        }
    }
}
