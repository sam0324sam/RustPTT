package se.lublin.mumla.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;

import java.util.concurrent.Executor;

import se.lublin.humla.audio.RxEngineNative;

/**
 * Plays the last thing another user said, decoding it as it plays. It has an output of its own:
 * the RX mixer is gone while there is no connection. Somebody talking, or {@link #stop}, cuts it.
 */
public final class LastTalkPlayer {
    private static final String TAG = "LastTalkPlayer";
    private static final int SAMPLE_RATE = 48_000;

    public enum Result { PLAYING, NOTHING_TO_PLAY, SOMEBODY_TALKS }

    /** {@link RxEngineNative}'s replay functions. */
    interface Source {
        long open();

        int read(long handle, short[] pcm);

        void close(long handle);
    }

    /** Plays 48 kHz mono; one per playback. */
    interface Speaker {
        /** Blocks while enough is waiting to be played; false when it cannot play. */
        boolean write(short[] pcm, int samples);

        /** Samples played so far. */
        long played();

        /** Silence at once, dropping what waits. Any thread, also during {@link #write}. */
        void cut();

        void release();
    }

    interface Host {
        /** Null when there is no output. */
        @Nullable
        Speaker openSpeaker();

        void keepAwake(boolean on);
    }

    /** A press is cut off after 60 s. */
    private static final long MAX_PLAY_MS = 75_000L;
    private static final int SILENCE_SAMPLES = 960; // 20 ms
    /** The most silence that pushes the last words out of the speaker's buffer. */
    private static final int MAX_SILENCE_SAMPLES = 48_000;

    private final Source mSource;
    private final Host mHost;
    private final Executor mExecutor;
    @Nullable
    private Playback mCurrent; // guarded by this

    LastTalkPlayer(Source source, Host host, Executor executor) {
        mSource = source;
        mHost = host;
        mExecutor = executor;
    }

    public static LastTalkPlayer create(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        // The CPU only: the screen stays as it is.
        PowerManager.WakeLock wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:Replay");
        wakeLock.setReferenceCounted(false);
        return new LastTalkPlayer(new Source() {
            @Override
            public long open() {
                return RxEngineNative.replayOpen();
            }

            @Override
            public int read(long handle, short[] pcm) {
                return RxEngineNative.replayRead(handle, pcm);
            }

            @Override
            public void close(long handle) {
                RxEngineNative.replayClose(handle);
            }
        }, new Host() {
            @Override
            public Speaker openSpeaker() {
                return TrackSpeaker.open();
            }

            @Override
            public void keepAwake(boolean on) {
                if (on) {
                    wakeLock.acquire(MAX_PLAY_MS);
                } else if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            }
        }, task -> new Thread(task, "MumlaReplay").start());
    }

    /** Starts from the beginning, also while it is playing. */
    public synchronized Result play() {
        long handle = mSource.open();
        if (handle == RxEngineNative.REPLAY_LIVE) {
            return Result.SOMEBODY_TALKS;
        }
        if (handle <= 0L) {
            return Result.NOTHING_TO_PLAY;
        }
        stop();
        mCurrent = new Playback(handle);
        mHost.keepAwake(true);
        mExecutor.execute(mCurrent);
        return Result.PLAYING;
    }

    /** Any thread. */
    public synchronized void stop() {
        if (mCurrent != null) {
            mCurrent.mStopped = true;
            if (mCurrent.mSpeaker != null) {
                mCurrent.mSpeaker.cut();
            }
            mCurrent = null;
            mHost.keepAwake(false);
        }
    }

    private final class Playback implements Runnable {
        private final long mHandle;
        private volatile boolean mStopped;
        @Nullable
        private Speaker mSpeaker; // guarded by LastTalkPlayer.this

        Playback(long handle) {
            mHandle = handle;
        }

        @Override
        public void run() {
            Speaker speaker = mStopped ? null : mHost.openSpeaker();
            try {
                synchronized (LastTalkPlayer.this) {
                    if (speaker == null || mStopped) {
                        return;
                    }
                    mSpeaker = speaker;
                }
                playOn(speaker);
            } finally {
                synchronized (LastTalkPlayer.this) {
                    mSpeaker = null;
                    if (mCurrent == this) {
                        mCurrent = null;
                        mHost.keepAwake(false);
                    }
                }
                if (speaker != null) {
                    speaker.release();
                }
                mSource.close(mHandle);
            }
        }

        private void playOn(Speaker speaker) {
            short[] pcm = new short[RxEngineNative.REPLAY_MAX_SAMPLES];
            short[] silence = new short[SILENCE_SAMPLES];
            long voice = 0;
            int silent = 0;
            while (!mStopped) {
                // Read on through the end too: it tells when somebody begins to talk.
                int n = mSource.read(mHandle, pcm);
                boolean ok;
                if (n > 0) {
                    voice += n;
                    ok = speaker.write(pcm, n);
                } else if (n == RxEngineNative.REPLAY_DONE) {
                    if (speaker.played() >= voice || silent >= MAX_SILENCE_SAMPLES) {
                        return;
                    }
                    silent += SILENCE_SAMPLES;
                    ok = speaker.write(silence, SILENCE_SAMPLES);
                } else {
                    speaker.cut();
                    return;
                }
                if (!ok) {
                    return;
                }
            }
        }
    }

    /** A music stream like the received voice, so the volume keys work on both alike. */
    private static final class TrackSpeaker implements Speaker {
        private static final int BUFFER_BYTES = SAMPLE_RATE * 2 / 5; // 200 ms

        private final AudioTrack mTrack;

        private TrackSpeaker(AudioTrack track) {
            mTrack = track;
        }

        @Nullable
        static Speaker open() {
            AudioTrack track = null;
            try {
                int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                track = new AudioTrack(
                        new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        new AudioFormat.Builder()
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        Math.max(min, BUFFER_BYTES),
                        AudioTrack.MODE_STREAM,
                        AudioManager.AUDIO_SESSION_ID_GENERATE);
                track.play();
                return new TrackSpeaker(track);
            } catch (RuntimeException e) {
                Log.w(TAG, "No output for the replay", e);
                if (track != null) {
                    track.release();
                }
                return null;
            }
        }

        @Override
        public boolean write(short[] pcm, int samples) {
            return mTrack.write(pcm, 0, samples) >= 0;
        }

        @Override
        public long played() {
            return mTrack.getPlaybackHeadPosition();
        }

        @Override
        public void cut() {
            try {
                mTrack.pause();
                mTrack.flush();
            } catch (IllegalStateException e) {
                Log.w(TAG, "Could not cut the replay", e);
            }
        }

        @Override
        public void release() {
            mTrack.release();
        }
    }
}
