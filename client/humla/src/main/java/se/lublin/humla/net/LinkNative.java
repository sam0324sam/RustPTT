/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

import se.lublin.humla.NativeLibrary;

/**
 * JNI bridge to the connection core in Rust ({@code client/native/rustptt-link}): TLS, framing,
 * UDP and its crypto, keepalive and the TCP/UDP transport rules. Handles are {@code long}, 0 =
 * none; every method is safe on a freed or zero handle (no-op / false / 0 / -1).
 */
final class LinkNative {
    static final int M_TCP_RTT_US = 0, M_TCP_RTT_AVG_US = 1, M_UDP_RTT_US = 2,
            M_UDP_RTT_AVG_US = 3, M_USING_UDP = 4, M_UDP_FALLBACKS = 5, M_PING_TIMEOUTS = 6,
            M_GOOD = 7, M_LATE = 8, M_LOST = 9, M_RESYNC = 10, M_RX_DECRYPT_ERRORS = 11,
            M_REMOTE_GOOD = 12, M_REMOTE_LATE = 13, M_REMOTE_LOST = 14, METRICS_LEN = 15;

    private LinkNative() {
    }

    static boolean isAvailable() {
        return NativeLibrary.isLoaded();
    }

    /** Starts connecting on a Rust thread and returns at once; callbacks report progress. */
    static native long connect(String host, int port, boolean forceTcp, int pingIntervalS,
                               boolean tcpStandby, LinkCallbacks callbacks);

    /** 0 = no sink. */
    static native void setRxMixer(long link, long rxMixerHandle);

    static native void send(long link, int msgType, byte[] body, int length);

    /** UDP or the TCP tunnel, decided in Rust. */
    static native void sendVoice(long link, byte[] packet, int length);

    static native boolean sendFloorDatagram(long link, byte[] body, int length);

    /** UDP engine handle for TxEngineNative, or 0 when TX voice must use the tunnel now. */
    static native long activeUdpHandle(long link);

    static native void setPingInterval(long link, int seconds);

    static native void setTcpStandby(long link, boolean on);

    static native void onVoiceActivity(long link, boolean localTx);

    static native void onTxPress(long link);

    static native void onTxTalk(long link, boolean talking);

    static native void onRemoteFloorTaken(long link);

    static native void onRemoteTalkState(long link, int session, boolean talking);

    static native void pingNow(long link);

    static native void probeNetwork(long link);

    /** {@link #probeNetwork}, unless one is still waiting for its pong. */
    static native void checkLink(long link);

    /** Round-trip time in ms, -1 = no pong. */
    static native long pingAndAwaitPongMs(long link, long timeoutMs);

    static native boolean isUsingUdp(long link);

    static native boolean isTcpStandby(long link);

    static native int pingIntervalS(long link);

    /** out.length &gt;= {@link #METRICS_LEN}; see the index constants. */
    static native void metrics(long link, long[] out);

    /** Stops everything and frees the handle. No callback runs after this returns. */
    static native void disconnect(long link);
}
