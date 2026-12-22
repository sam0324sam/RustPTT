/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

/** Called on Rust threads (attached to the JVM as daemons), never on the main thread. */
interface LinkCallbacks {
    void onConnected();

    /** @param maxBandwidth -1 = not sent */
    void onSynchronized(int session, int maxBandwidth);

    /** Every TCP message except tunnelled voice, plus floor messages that came over UDP. */
    void onMessage(int msgType, byte[] body);

    void onNextHeartbeat(long delayMs, int intervalS);

    void onWarning(String text);

    void onLog(boolean keepalive, String line);

    /**
     * Exactly once per link unless {@link LinkNative#disconnect} was called first.
     *
     * @param reason a {@code HumlaException.HumlaDisconnectReason} name, e.g. "PING_TIMEOUT"
     */
    void onDisconnected(String reason, String message);

    /** Serialized {@code Mumble.Ping} holding only the RustPTT fields; null or empty = none. */
    byte[] pingExtras();

    boolean isVoiceActive();
}
