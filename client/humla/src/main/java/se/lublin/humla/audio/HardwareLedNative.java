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
 * The radio's top hardware LED (sysfs, through the native library).
 * The natives themselves stay declared on {@link NativeAudio}, whose JNI names the Rust
 * exports bind to; this facade holds the guarded wrappers its owners call.
 */
public final class HardwareLedNative {
    private HardwareLedNative() {
    }

    public static final int LED_OFF = 0;
    public static final int LED_IDLE_CONNECTED = 1;
    public static final int LED_DISCONNECTED = 2;
    public static final int LED_TX_TALKING = 3;
    public static final int LED_RX_RECEIVING = 4;
    public static final int LED_LOW_BATTERY_IDLE = 5;
    public static final int LED_BUSY_ERROR = 6;
    /** The key is down, but nobody hears us yet, or the time limit is near. */
    public static final int LED_TX_NOTICE = 7;

    public static boolean setHardwareLedState(int state, boolean force) {
        return NativeAudio.isAvailable() && NativeAudio.nativeLedSetState(state, force);
    }
}
