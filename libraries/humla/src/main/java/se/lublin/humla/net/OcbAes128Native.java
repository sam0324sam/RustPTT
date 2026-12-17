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
 * Fast-path JNI bridge to the Rust {@code ocb_aes128_rs} native library.
 *
 * <p>Holds pre-expanded AES-128 key schedules behind opaque native handles to avoid per-packet
 * key setup and heap allocation on low-end devices. Gracefully reports {@link #isAvailable()} as
 * {@code false} if the shared library cannot be loaded in the current environment.</p>
 */
public final class OcbAes128Native {
    private static final boolean AVAILABLE;

    static {
        boolean loaded;
        try {
            System.loadLibrary("mumla_native");
            loaded = true;
        } catch (Throwable ignored) {
            loaded = false;
        }
        AVAILABLE = loaded;
    }

    private OcbAes128Native() {
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static long create(byte[] key) {
        if (!AVAILABLE || key == null || key.length < CryptState.AES_BLOCK_SIZE) {
            return 0L;
        }
        return nativeCreate(key);
    }

    public static void destroy(long handle) {
        if (AVAILABLE && handle != 0L) {
            nativeDestroy(handle);
        }
    }

    public static boolean ocbEncrypt(long handle, byte[] nonce, byte[] plain, int plainLen,
                                     byte[] outEncrypted, int outOffset, byte[] outTag) {
        if (!AVAILABLE || handle == 0L) {
            return false;
        }
        return nativeOcbEncrypt(handle, nonce, plain, plainLen, outEncrypted, outOffset, outTag);
    }

    public static boolean ocbDecrypt(long handle, byte[] nonce, byte[] encrypted, int srcOffset,
                                     int plainLen, byte[] outPlain, byte[] outTag) {
        if (!AVAILABLE || handle == 0L) {
            return false;
        }
        return nativeOcbDecrypt(handle, nonce, encrypted, srcOffset, plainLen, outPlain, outTag);
    }

    private static native long nativeCreate(byte[] key);

    private static native void nativeDestroy(long handle);

    private static native boolean nativeOcbEncrypt(long handle, byte[] nonce, byte[] plain, int plainLen,
                                                   byte[] outEncrypted, int outOffset, byte[] outTag);

    private static native boolean nativeOcbDecrypt(long handle, byte[] nonce, byte[] encrypted, int srcOffset,
                                                   int plainLen, byte[] outPlain, byte[] outTag);
}
