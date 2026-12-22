/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla;

/**
 * Loads {@code libmumla_native.so} once, the single Rust library behind the audio and crypto
 * bindings ({@link se.lublin.humla.audio.NativeAudio}, {@link se.lublin.humla.net.OcbAes128Native}).
 * Reports {@link #isLoaded()} as {@code false} where it cannot load (e.g. host unit tests without
 * a built library), so each binding can degrade instead of crashing.
 */
public final class NativeLibrary {
    private static final boolean LOADED;

    static {
        boolean loaded;
        try {
            System.loadLibrary("mumla_native");
            loaded = true;
        } catch (Throwable ignored) {
            loaded = false;
        }
        LOADED = loaded;
    }

    private NativeLibrary() {
    }

    public static boolean isLoaded() {
        return LOADED;
    }
}
