/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

/**
 * JNI bridge to the keepalive probe connection in Rust ({@code rustptt-link}, {@code probe.rs}).
 * Handles are {@code long}; every call is safe on a closed or zero handle.
 */
final class ProbeNative {
    private ProbeNative() {
    }

    /** &gt; 0 handle; 0 = server does not support probing; -1 = could not connect. */
    static native long open(String host, int port, int timeoutMs);

    static native int serverTimeoutS(long probe);

    /** Round-trip time in ms, -1 = the flow is dead. */
    static native long ping(long probe, int timeoutMs);

    static native void close(long probe);
}
