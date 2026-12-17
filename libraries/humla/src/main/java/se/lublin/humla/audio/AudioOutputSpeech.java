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

import android.util.Log;

import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.model.User;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.net.PacketBuffer;
import se.lublin.humla.protocol.AudioHandler;

/**
 * Created by andrew on 16/07/13.
 */
public class AudioOutputSpeech implements Callable<AudioOutputSpeech.Result> {
    private static final String TAG = "AudioOutputSpeech";

    interface TalkStateListener {
        void onTalkStateUpdated(int session, TalkState state);
    }

    private IDecoder mDecoder;
    private long mJitterHandle;
    private final Object mJitterLock = new Object();
    private final Object mDecoderLock = new Object();
    private final AtomicBoolean mDestroyed = new AtomicBoolean(false);

    private final User mUser;
    private final HumlaUDPMessageType mCodec;
    private int mAudioBufferSize = AudioHandler.FRAME_SIZE;
    private int mRequestedSamples; // Number of samples requested

    // State-specific
    private float[] mBuffer;
    private float[] mOut;
    private float[] mFadeOut;
    private float[] mFadeIn;
    private final Queue<ByteBuffer> mFrames = new ConcurrentLinkedQueue<>();
    private int mMissCount = 0;
    private boolean mHasTerminator = false;
    private boolean mLastAlive = true;
    private int mBufferFilled, mLastConsume = 0;
    private int ucFlags;
    private byte[] mPutBuffer = new byte[4096];
    private final byte[] mGetBuffer = new byte[4096];
    private final int[] mGetMeta = new int[2];
    private byte[] mOpusHeaderScratch = new byte[1024];
    private int mPendingOpusOffset = 0;
    private int mPendingOpusSize = 0;
    private final Result mReusableResult;
    private TalkState mLastReportedTalkState = null;

    // Lightweight RX quality counters (logged once on destroy to distinguish network vs mic issues)
    private int mPutPackets = 0;
    private int mExpectedNextSeq = -1;
    private int mLostFrames = 0;
    private int mMaxSeqGap = 0;
    private int mOkPackets = 0;
    private int mMissTicks = 0;
    private int mMaxConsecMiss = 0;
    private boolean mEndedByTerminator = false;

    private final TalkStateListener mTalkStateListener;
    private final AtomicLong mJitterMissingFrames;
    private final AtomicLong mOpusDecodeAvgUs;

    public AudioOutputSpeech(User user, HumlaUDPMessageType codec, int requestedSamples, TalkStateListener listener) throws NativeAudioException {
        this(user, codec, requestedSamples, listener, null, null);
    }

    public AudioOutputSpeech(User user, HumlaUDPMessageType codec, int requestedSamples,
                             TalkStateListener listener,
                             AtomicLong jitterMissingFrames,
                             AtomicLong opusDecodeAvgUs) throws NativeAudioException {
        // TODO: consider implementing resampling if some Android devices not support 48kHz?
        mUser = user;
        mCodec = codec;
        mRequestedSamples = requestedSamples;
        mTalkStateListener = listener;
        mJitterMissingFrames = jitterMissingFrames;
        mOpusDecodeAvgUs = opusDecodeAvgUs;
        switch (codec) {
            case UDPVoiceOpus:
                mAudioBufferSize *= 12;
                mDecoder = new NativeAudio.OpusDecoder(AudioHandler.SAMPLE_RATE, 1);
                break;
            case UDPVoiceSpeex:
                mDecoder = new NativeAudio.SpeexDecoder();
                break;
            default:
                throw new NativeAudioException("Unsupported legacy codec (Opus-only build): " + codec);
        }

        mBuffer = new float[mAudioBufferSize * 2]; // Make initial buffer size larger so we can save performance by not resizing at runtime.
        mOut = new float[mAudioBufferSize];
        mReusableResult = new Result(this, mBuffer);
        mFadeIn = new float[AudioHandler.FRAME_SIZE];
        mFadeOut = new float[AudioHandler.FRAME_SIZE];

        // Sine function to represent fade in/out. Period is FRAME_SIZE.
        float mul = (float) (Math.PI / (2.0 * (float) AudioHandler.FRAME_SIZE));
        for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
            mFadeIn[i] = mFadeOut[AudioHandler.FRAME_SIZE - i - 1] = (float) Math.sin((float) i * mul);
        }

        mJitterHandle = NativeAudio.jitterBufferCreate(AudioHandler.FRAME_SIZE);
        if (mJitterHandle == 0L) {
            mDecoder.destroy();
            mDecoder = null;
            throw new NativeAudioException("Failed to initialize Speex jitter buffer");
        }
        // Balanced walkie-talkie jitter margin: 70ms (7 x 10ms frames) absorbs Wi-Fi PSM / 4G jitter
        // bursts without premature frame-skipping while staying 30ms leaner than upstream 100ms.
        NativeAudio.jitterBufferCtlSetInt(
                mJitterHandle, NativeAudio.JITTER_BUFFER_SET_MARGIN, 7 * AudioHandler.FRAME_SIZE);
    }

    public boolean isDestroyed() {
        return mDestroyed.get();
    }

    public void addFrameToBuffer(PacketBuffer pb, byte flags, int seq) {
        if (mDestroyed.get() || pb == null || pb.capacity() < 2) {
            return;
        }

        synchronized (mJitterLock) {
            if (mDestroyed.get() || mJitterHandle == 0L) {
                return;
            }
            try {
                int samples = 0;
                if (mCodec == HumlaUDPMessageType.UDPVoiceOpus) {
                    long header = pb.readLong();
                    int size = (int) (header & ((1 << 13) - 1));

                    if (size > 0 && size <= pb.left()) {
                        if (size > mOpusHeaderScratch.length) {
                            mOpusHeaderScratch = new byte[size];
                        }
                        pb.readBytes(mOpusHeaderScratch, 0, size);

                        int frames = NativeAudio.opusPacketGetNbFrames(mOpusHeaderScratch, size);
                        if (frames <= 0) {
                            return;
                        }
                        int spf = NativeAudio.opusPacketGetSamplesPerFrame(
                                mOpusHeaderScratch, AudioHandler.SAMPLE_RATE);
                        if (spf <= 0) {
                            return;
                        }
                        samples = frames * spf;
                    } else {
                        return;
                    }
                } else {
                    try {
                        int header;
                        do {
                            header = pb.next();
                            samples += AudioHandler.FRAME_SIZE;
                            pb.skip(header & 0x7f);
                        } while ((header & 0x80) > 0);
                    } catch (BufferUnderflowException e) {
                        // reached end of buffer
                    }
                }
                pb.rewind();

                int size = pb.left();
                if (size <= 0) {
                    return;
                }
                mPutPackets++;
                int framesInPacket = Math.max(1, samples / AudioHandler.FRAME_SIZE);
                if (mExpectedNextSeq >= 0 && seq > mExpectedNextSeq) {
                    int gap = seq - mExpectedNextSeq;
                    mLostFrames += gap;
                    if (gap > mMaxSeqGap) {
                        mMaxSeqGap = gap;
                    }
                }
                if (seq + framesInPacket > mExpectedNextSeq) {
                    mExpectedNextSeq = seq + framesInPacket;
                }
                if (size > mPutBuffer.length) {
                    mPutBuffer = new byte[size];
                }
                pb.readBytes(mPutBuffer, 0, size);

                NativeAudio.jitterBufferPut(
                        mJitterHandle,
                        mPutBuffer,
                        0,
                        size,
                        AudioHandler.FRAME_SIZE * seq,
                        samples,
                        0,
                        flags & 0xFF);
            } catch (BufferOverflowException | BufferUnderflowException e) {
                Log.w(TAG, "Malformed voice packet dropped for user " + mUser.getName(), e);
            }
        }
    }

    @Override
    public Result call() throws Exception {
        if (mDestroyed.get()) {
            return mReusableResult.set(false, mBuffer, 0);
        }

        if (mBufferFilled - mLastConsume > 0) {
            // Shift over the remaining unconsumed data in the buffer.
            System.arraycopy(mBuffer, mLastConsume, mBuffer, 0, mBufferFilled - mLastConsume);
        }
        mBufferFilled -= mLastConsume;
        if (mBufferFilled < 0) {
            mBufferFilled = 0;
        }

        mLastConsume = mRequestedSamples;

        if (mBufferFilled >= mRequestedSamples) {
            return mReusableResult.set(mLastAlive, mBuffer, mBufferFilled);
        }

        boolean nextAlive = mLastAlive;

        while (mBufferFilled < mRequestedSamples) {
            if (mDestroyed.get()) {
                return mReusableResult.set(false, mBuffer, 0);
            }

            int decodedSamples = AudioHandler.FRAME_SIZE;
            resizeBuffer(mBufferFilled + mAudioBufferSize);

            if (!mLastAlive) {
                Arrays.fill(mOut, 0);
            } else {
                int ts;
                float availPackets;
                synchronized (mJitterLock) {
                    if (mDestroyed.get() || mJitterHandle == 0L) {
                        return mReusableResult.set(false, mBuffer, 0);
                    }
                    ts = NativeAudio.jitterBufferGetPointerTimestamp(mJitterHandle);
                    int availCount = NativeAudio.jitterBufferCtlGetInt(
                            mJitterHandle, NativeAudio.JITTER_BUFFER_GET_AVAILABLE_COUNT);
                    availPackets = (float) Math.max(0, availCount);
                }

                // Ensure enough packets are buffered before starting decoding to prevent metallic 'twang'
                if (ts == 0) {
                    int want = (int) Math.ceil(mUser.getAverageAvailable());
                    if (availPackets < want) {
                        mMissCount++;
                        if (mMissCount < 20) {
                            Arrays.fill(mOut, 0);
                            System.arraycopy(mOut, 0, mBuffer, mBufferFilled, decodedSamples);
                            mBufferFilled += decodedSamples;
                            continue;
                        }
                    }
                }

                if (mFrames.isEmpty() && mPendingOpusSize == 0) {
                    int result;
                    int packetLength = 0;
                    int packetUserData = 0;

                    synchronized (mJitterLock) {
                        if (mDestroyed.get() || mJitterHandle == 0L) {
                            return mReusableResult.set(false, mBuffer, 0);
                        }
                        mGetMeta[0] = 0;
                        mGetMeta[1] = 0;
                        result = NativeAudio.jitterBufferGet(
                                mJitterHandle, mGetBuffer, mGetBuffer.length, AudioHandler.FRAME_SIZE, mGetMeta);
                        if (result == NativeAudio.JITTER_BUFFER_OK) {
                            packetLength = mGetMeta[0];
                            packetUserData = mGetMeta[1];
                        } else {
                            NativeAudio.jitterBufferUpdateDelay(mJitterHandle);
                        }
                    }

                    if (result == NativeAudio.JITTER_BUFFER_OK) {
                        if (packetLength >= 0 && packetLength <= mGetBuffer.length) {
                            mOkPackets++;
                            mMissCount = 0;
                            ucFlags = packetUserData;

                            mHasTerminator = false;
                            if (mCodec == HumlaUDPMessageType.UDPVoiceOpus) {
                                parseOpusJitterPacket(packetLength);
                            } else {
                                PacketBuffer pb = new PacketBuffer(mGetBuffer, packetLength);
                                try {
                                    int header;
                                    do {
                                        header = pb.next();
                                        int size = header & 0x7f;
                                        if (header > 0) {
                                            mFrames.add(pb.bufferBlock(size));
                                        } else {
                                            mHasTerminator = true;
                                        }
                                    } while ((header & 0x80) > 0);
                                } catch (BufferOverflowException | BufferUnderflowException e) {
                                    Log.w(TAG, "Failed parsing jitter buffer packet", e);
                                }
                            }

                            if (availPackets >= mUser.getAverageAvailable()) {
                                mUser.setAverageAvailable(availPackets);
                            } else {
                                mUser.setAverageAvailable(mUser.getAverageAvailable() * 0.99f);
                            }
                        }
                    } else {
                        if (mJitterMissingFrames != null) {
                            mJitterMissingFrames.incrementAndGet();
                        }
                        mMissCount++;
                        mMissTicks++;
                        if (mMissCount > mMaxConsecMiss) {
                            mMaxConsecMiss = mMissCount;
                        }
                        // Tolerate up to 350ms transient Wi-Fi/4G jitter before tearing down the speech stream;
                        // normal PTT releases include the Opus terminator bit and still end immediately.
                        if (mMissCount > 35) {
                            nextAlive = false;
                        }
                    }
                }

                try {
                    long decodeStartNs = System.nanoTime();
                    boolean decoded = false;
                    if (mPendingOpusSize > 0 && mDecoder instanceof NativeAudio.OpusDecoder) {
                        int offset = mPendingOpusOffset;
                        int size = mPendingOpusSize;
                        mPendingOpusOffset = 0;
                        mPendingOpusSize = 0;
                        synchronized (mDecoderLock) {
                            if (mDestroyed.get() || mDecoder == null) {
                                return mReusableResult.set(false, mBuffer, 0);
                            }
                            decodedSamples = ((NativeAudio.OpusDecoder) mDecoder)
                                    .decodeFloat(mGetBuffer, offset, size, mOut, mAudioBufferSize);
                            decoded = true;
                        }
                        synchronized (mJitterLock) {
                            if (mDestroyed.get() || mJitterHandle == 0L) {
                                return mReusableResult.set(false, mBuffer, 0);
                            }
                            NativeAudio.jitterBufferUpdateDelay(mJitterHandle);
                        }
                        if (mHasTerminator) {
                            mEndedByTerminator = true;
                            nextAlive = false;
                        }
                    } else if (!mFrames.isEmpty()) {
                        ByteBuffer data = mFrames.poll();

                        synchronized (mDecoderLock) {
                            if (mDestroyed.get() || mDecoder == null) {
                                return mReusableResult.set(false, mBuffer, 0);
                            }
                            decodedSamples = mDecoder.decodeFloat(data, data.limit(), mOut, mAudioBufferSize);
                            decoded = true;
                        }

                        if (mFrames.isEmpty()) {
                            synchronized (mJitterLock) {
                                if (mDestroyed.get() || mJitterHandle == 0L) {
                                    return mReusableResult.set(false, mBuffer, 0);
                                }
                                NativeAudio.jitterBufferUpdateDelay(mJitterHandle);
                            }
                        }

                        if (mFrames.isEmpty() && mHasTerminator) {
                            mEndedByTerminator = true;
                            nextAlive = false;
                        }
                    } else {
                        synchronized (mDecoderLock) {
                            if (mDestroyed.get() || mDecoder == null) {
                                return mReusableResult.set(false, mBuffer, 0);
                            }
                            decodedSamples = mDecoder.decodeFloat(null, 0, mOut, AudioHandler.FRAME_SIZE);
                            decoded = true;
                        }
                    }
                    if (decoded && mOpusDecodeAvgUs != null) {
                        long elapsedUs = (System.nanoTime() - decodeStartNs) / 1000L;
                        updateEma(mOpusDecodeAvgUs, elapsedUs);
                    }
                } catch (NativeAudioException e) {
                    Log.w(TAG, "Decode error for user " + mUser.getName(), e);
                    decodedSamples = AudioHandler.FRAME_SIZE;
                }

                if (!nextAlive) {
                    for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
                        mOut[i] *= mFadeOut[i];
                    }
                } else if (ts == 0) {
                    for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
                        mOut[i] *= mFadeIn[i];
                    }
                }

                synchronized (mJitterLock) {
                    if (mDestroyed.get() || mJitterHandle == 0L) {
                        return mReusableResult.set(false, mBuffer, 0);
                    }
                    for (int i = decodedSamples / AudioHandler.FRAME_SIZE; i > 0; i--) {
                        NativeAudio.jitterBufferTick(mJitterHandle);
                    }
                }
            }

            System.arraycopy(mOut, 0, mBuffer, mBufferFilled, decodedSamples);
            mBufferFilled += decodedSamples;
        }

        if (!nextAlive) {
            ucFlags = 0xFF;
        }

        TalkState talkState;
        switch (ucFlags) {
            case 0:
                talkState = TalkState.TALKING;
                break;
            case 1:
                talkState = TalkState.SHOUTING;
                break;
            case 0xFF:
                talkState = TalkState.PASSIVE;
                break;
            default:
                talkState = TalkState.WHISPERING;
                break;
        }

        if (talkState != mLastReportedTalkState) {
            mLastReportedTalkState = talkState;
            mTalkStateListener.onTalkStateUpdated(mUser.getSession(), talkState);
        }

        boolean tmp = mLastAlive;
        mLastAlive = nextAlive;

        return mReusableResult.set(tmp, mBuffer, mRequestedSamples);
    }

    /**
     * Parses a Mumble Opus jitter packet header in-place from {@code mGetBuffer} with zero allocations.
     */
    private void parseOpusJitterPacket(int packetLength) {
        if (packetLength <= 0) {
            return;
        }
        int offset = 0;
        int v = mGetBuffer[offset++] & 0xFF;
        long header;
        if ((v & 0x80) == 0x00) {
            header = v & 0x7F;
        } else if ((v & 0xC0) == 0x80) {
            if (offset >= packetLength) return;
            header = ((long) (v & 0x3F) << 8) | (mGetBuffer[offset++] & 0xFF);
        } else if ((v & 0xE0) == 0xC0) {
            if (offset + 1 >= packetLength) return;
            header = ((long) (v & 0x1F) << 16)
                    | ((long) (mGetBuffer[offset++] & 0xFF) << 8)
                    | (mGetBuffer[offset++] & 0xFF);
        } else if ((v & 0xF0) == 0xE0) {
            if (offset + 2 >= packetLength) return;
            header = ((long) (v & 0x0F) << 24)
                    | ((long) (mGetBuffer[offset++] & 0xFF) << 16)
                    | ((long) (mGetBuffer[offset++] & 0xFF) << 8)
                    | (mGetBuffer[offset++] & 0xFF);
        } else {
            // Fallback to PacketBuffer only for rare 5/9-byte or negative headers
            PacketBuffer pb = new PacketBuffer(mGetBuffer, packetLength);
            header = pb.readLong();
            offset = packetLength - pb.left();
        }
        int size = (int) (header & ((1 << 13) - 1));
        mHasTerminator = (header & (1 << 13)) > 0;
        if (size > 0 && offset + size <= packetLength) {
            mPendingOpusOffset = offset;
            mPendingOpusSize = size;
        }
    }

    private static void updateEma(AtomicLong avg, long sampleUs) {
        long prev = avg.get();
        long next = prev == 0L ? sampleUs : ((prev * 7L + sampleUs) / 8L);
        avg.lazySet(next);
    }

    private void resizeBuffer(int newSize) {
        if (newSize > mBuffer.length) {
            mBuffer = Arrays.copyOf(mBuffer, newSize);
        }
    }

    /**
     * Sets the preferred number of samples to return when the callable is executed.
     * @param samples The number of floating point samples to retrieve.
     */
    public void setRequestedSamples(int samples) {
        mRequestedSamples = samples;
    }

    public HumlaUDPMessageType getCodec() {
        return mCodec;
    }

    public User getUser() {
        return mUser;
    }

    public int getSession() {
        return mUser.getSession();
    }

    /**
     * Cleans up all JNI refs linked to this instance.
     * Thread-safe and idempotent.
     */
    public void destroy() {
        if (!mDestroyed.compareAndSet(false, true)) {
            return;
        }
        Log.i(TAG, "RX stats [" + (mUser != null ? mUser.getName() : "?") + "]: "
                + "put=" + mPutPackets
                + " ok=" + mOkPackets
                + " missTicks=" + mMissTicks
                + " maxConsecMiss=" + mMaxConsecMiss + "(" + (mMaxConsecMiss * 10) + "ms)"
                + " lostFrames=" + mLostFrames
                + " maxSeqGap=" + mMaxSeqGap + "(" + (mMaxSeqGap * 10) + "ms)"
                + " end=" + (mEndedByTerminator ? "terminator" : "timeout"));
        synchronized (mDecoderLock) {
            if (mDecoder != null) {
                mDecoder.destroy();
                mDecoder = null;
            }
        }
        synchronized (mJitterLock) {
            if (mJitterHandle != 0L) {
                NativeAudio.jitterBufferDestroy(mJitterHandle);
                mJitterHandle = 0L;
            }
        }
    }

    /**
     * The outcome of a decoding pass.
     */
    protected static class Result implements IAudioMixerSource<float[]> {
        private final AudioOutputSpeech mSpeechOutput;
        private boolean mAlive;
        private float[] mSamples;
        private int mNumSamples;

        private Result(AudioOutputSpeech speechOutput, float[] samples) {
            mSpeechOutput = speechOutput;
            mSamples = samples;
        }

        private Result set(boolean alive, float[] samples, int numSamples) {
            mAlive = alive;
            mSamples = samples;
            mNumSamples = numSamples;
            return this;
        }

        public AudioOutputSpeech getSpeechOutput() {
            return mSpeechOutput;
        }

        public boolean isAlive() {
            return mAlive;
        }

        public float[] getSamples() {
            return mSamples;
        }

        public int getNumSamples() {
            return mNumSamples;
        }
    }
}
