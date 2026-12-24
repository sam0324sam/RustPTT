/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.audio;

import se.lublin.humla.exception.NativeAudioException;

/**
 * The native RX mixer (decode, jitter, mix, local tones) and the AAudio playback engine.
 * The natives themselves stay declared on {@link NativeAudio}, whose JNI names the Rust
 * exports bind to; this facade holds the guarded wrappers its owners call.
 */
public final class RxEngineNative {
    private RxEngineNative() {
    }

    public static boolean parseUdpVoiceHeader(byte[] data, int len, long[] outMeta) {
        if (!NativeAudio.isAvailable() || data == null || outMeta == null || outMeta.length < 3 || len < 3) {
            return false;
        }
        return NativeAudio.nativeParseUdpVoiceHeader(data, len, outMeta);
    }

    public static long rxMixerCreate(int requestedSamples) throws NativeAudioException {
        NativeAudio.ensureLoaded();
        return NativeAudio.nativeRxMixerCreate(requestedSamples);
    }

    public static void rxMixerPushPacket(long handle, int session, int flags, int seq,
                                         byte[] payload, int offset, int len) {
        if (NativeAudio.isAvailable() && handle != 0L && payload != null && len > 0) {
            NativeAudio.nativeRxMixerPushPacket(handle, session, flags, seq, payload, offset, len);
        }
    }

    public static int rxMixerMixFrame(long handle, short[] outPcm, int requestedSamples,
                                      int[] outTalkEvents, long[] outStats) {
        if (!NativeAudio.isAvailable() || handle == 0L || outPcm == null) {
            return -1;
        }
        return NativeAudio.nativeRxMixerMixFrame(handle, outPcm, requestedSamples, outTalkEvents, outStats);
    }

    public static boolean rxMixerWaitForAudio(long handle, long timeoutMs) {
        return NativeAudio.isAvailable() && handle != 0L && NativeAudio.nativeRxMixerWaitForAudio(handle, timeoutMs);
    }

    public static void rxMixerNotifyAudio(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeRxMixerNotifyAudio(handle);
        }
    }

    public static final int RX_LOCAL_TONE_STOP = 0;
    public static final int RX_LOCAL_TONE_START = 1;
    public static final int RX_LOCAL_TONE_END = 2;
    public static final int RX_LOCAL_TONE_BUSY = 3;
    public static final int RX_LOCAL_TONE_LOCK = 4;
    public static final int RX_LOCAL_TONE_UNLOCK_ACK = 5;
    public static final int RX_LOCAL_TONE_TOT_WARNING = 6;
    public static final int RX_LOCAL_TONE_SERVER_DOWN = 7;

    /**
     * Talk-event state (not a talk state) from {@link #rxMixerMixFrame}: the event's session
     * slot holds the offset in the chunk just mixed where the local permit tone ended.
     * Mirrors {@code rx_mixer::TALK_EVENT_PERMIT_TONE_END}.
     */
    public static final int TALK_EVENT_PERMIT_TONE_END = 0xFE;

    /** Talk states in {@link #rxMixerMixFrame} talk events; mirror {@code rx_mixer::TALK_STATE_*}. */
    public static final int TALK_STATE_TALKING = 0;
    public static final int TALK_STATE_SHOUTING = 1;
    public static final int TALK_STATE_WHISPERING = 2;
    public static final int TALK_STATE_PASSIVE = 0xFF;

    /** Length of the local permit tone; mirrors {@code rx_mixer::PERMIT_TONE_DURATION_MS}. */
    public static final long PERMIT_TONE_DURATION_MS = 50L;

    public static void rxMixerSetTonesEnabled(long handle, boolean enabled) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeRxMixerSetTonesEnabled(handle, enabled);
        }
    }

    public static boolean rxMixerPlayLocalTone(long handle, int toneType) {
        return NativeAudio.isAvailable() && handle != 0L && NativeAudio.nativeRxMixerPlayLocalTone(handle, toneType);
    }

    public static int rxMixerPlayMop1(long handle, byte[] packedClips, float gain) {
        if (!NativeAudio.isAvailable() || handle == 0L || packedClips == null || packedClips.length == 0) {
            return 0;
        }
        return NativeAudio.nativeRxMixerPlayMop1(handle, packedClips, gain);
    }

    /**
     * Floor control: the server freed the floor that {@code session} held (IDLE). A spurt of it
     * still playing ends once its jitter buffer drains, or 300 ms after its last packet, instead
     * of the 4 s timeout; its end tone plays once. @return true if such a spurt was playing
     */
    public static boolean rxMixerEndSessionOnIdle(long handle, int session) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            return NativeAudio.nativeRxMixerEndSessionOnIdle(handle, session);
        }
        return false;
    }

    public static void rxMixerClear(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeRxMixerClear(handle);
        }
    }

    public static void rxMixerDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeRxMixerDestroy(handle);
        }
    }

    /** {@link #replayOpen}: nobody has said anything yet. */
    public static final long REPLAY_NOTHING = 0L;
    /** {@link #replayOpen}: somebody is talking right now. */
    public static final long REPLAY_LIVE = -1L;
    /** {@link #replayRead}: all of it was read. */
    public static final int REPLAY_DONE = 0;
    /** {@link #replayRead}: somebody began to talk; the replay is over. */
    public static final int REPLAY_INTERRUPTED = -1;
    /** The most samples one {@link #replayRead} gives. */
    public static final int REPLAY_MAX_SAMPLES = 5760;

    /**
     * Opens the last thing another user said for playing; it needs no mixer and no connection.
     *
     * @return a handle for {@link #replayRead} and {@link #replayClose}, {@link #REPLAY_NOTHING} or
     *         {@link #REPLAY_LIVE}
     */
    public static long replayOpen() {
        return NativeAudio.isAvailable() ? NativeAudio.nativeReplayOpen() : REPLAY_NOTHING;
    }

    /**
     * Decodes the next piece as 48 kHz mono.
     *
     * @param outPcm holds {@link #REPLAY_MAX_SAMPLES}
     * @return the number of samples, {@link #REPLAY_DONE} or {@link #REPLAY_INTERRUPTED}
     */
    public static int replayRead(long handle, short[] outPcm) {
        return NativeAudio.isAvailable() ? NativeAudio.nativeReplayRead(handle, outPcm) : REPLAY_INTERRUPTED;
    }

    public static void replayClose(long handle) {
        if (NativeAudio.isAvailable() && handle > 0L) {
            NativeAudio.nativeReplayClose(handle);
        }
    }

    public static long aaudioOutputCreate(long rxHandle, int usage) {
        if (!NativeAudio.isAvailable() || rxHandle == 0L) {
            return 0L;
        }
        return NativeAudio.nativeAaudioOutputCreate(rxHandle, usage);
    }

    public static boolean aaudioOutputStart(long handle) {
        return NativeAudio.isAvailable() && handle != 0L && NativeAudio.nativeAaudioOutputStart(handle);
    }

    public static void aaudioOutputStop(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeAaudioOutputStop(handle);
        }
    }

    public static int aaudioOutputPollEvents(long handle, long timeoutMs,
                                             int[] outTalkEvents, long[] outStats) {
        if (!NativeAudio.isAvailable() || handle == 0L) {
            return Integer.MIN_VALUE;
        }
        return NativeAudio.nativeAaudioOutputPollEvents(handle, timeoutMs, outTalkEvents, outStats);
    }

    public static void aaudioOutputDestroy(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeAaudioOutputDestroy(handle);
        }
    }
}
