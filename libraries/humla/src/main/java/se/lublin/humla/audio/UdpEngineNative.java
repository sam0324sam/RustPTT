/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.audio;

/**
 * The native UDP voice engine (socket, OCB crypt, RX hand-off to the mixer).
 * The natives themselves stay declared on {@link NativeAudio}, whose JNI names the Rust
 * exports bind to; this facade holds the guarded wrappers its owners call.
 */
public final class UdpEngineNative {
    private UdpEngineNative() {
    }

    // udpEnginePollEvent results: > 0 is the length of a datagram for Java (ping reply or floor
    // message), 0 is a timeout, below zero one of these. Mirror udp_engine.rs EVENT_*.
    public static final int EVENT_RESYNC = -1;
    public static final int EVENT_SOCKET_ERROR = -2;
    public static final int EVENT_STOPPED = -3;

    public static long udpEngineConnect(String host, int port, long rxMixerHandle) {
        if (!NativeAudio.isAvailable() || host == null) {
            return 0L;
        }
        return NativeAudio.nativeUdpEngineConnect(host, port, rxMixerHandle);
    }

    public static boolean udpEngineSetCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv) {
        return NativeAudio.isAvailable() && handle != 0L && key != null && encIv != null && decIv != null
                && NativeAudio.nativeUdpEngineSetCryptKeys(handle, key, encIv, decIv);
    }

    /** Replaces only the decrypt IV; the encrypt IV and cipher stay as they are. */
    public static boolean udpEngineSetDecryptIv(long handle, byte[] decIv) {
        return NativeAudio.isAvailable() && handle != 0L && decIv != null && decIv.length >= 16
                && NativeAudio.nativeUdpEngineSetDecryptIv(handle, decIv);
    }

    /** Copies the current encrypt IV into the first 16 bytes of {@code outEncIv}. */
    public static boolean udpEngineGetEncryptIv(long handle, byte[] outEncIv) {
        return NativeAudio.isAvailable() && handle != 0L && outEncIv != null && outEncIv.length >= 16
                && NativeAudio.nativeUdpEngineGetEncryptIv(handle, outEncIv);
    }

    public static void udpEngineSetRxMixer(long handle, long rxMixerHandle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeUdpEngineSetRxMixer(handle, rxMixerHandle);
        }
    }

    public static boolean udpEngineSend(long handle, byte[] plainData, int len) {
        return NativeAudio.isAvailable() && handle != 0L && plainData != null && len > 0
                && NativeAudio.nativeUdpEngineSend(handle, plainData, len);
    }

    public static int udpEnginePollEvent(long handle, byte[] outPingBytes, long timeoutMs) {
        if (!NativeAudio.isAvailable() || handle == 0L) {
            return -3;
        }
        return NativeAudio.nativeUdpEnginePollEvent(handle, outPingBytes, timeoutMs);
    }

    public static void udpEngineGetStats(long handle, long[] outStats) {
        if (NativeAudio.isAvailable() && handle != 0L && outStats != null && outStats.length >= 5) {
            NativeAudio.nativeUdpEngineGetStats(handle, outStats);
        }
    }

    /** Milliseconds since the engine last received an authenticated datagram, or -1 if none. */
    public static long udpEngineLastRxAgeMs(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            return NativeAudio.nativeUdpEngineLastRxAgeMs(handle);
        }
        return -1L;
    }

    public static void udpEngineDisconnect(long handle) {
        if (NativeAudio.isAvailable() && handle != 0L) {
            NativeAudio.nativeUdpEngineDisconnect(handle);
        }
    }
}
