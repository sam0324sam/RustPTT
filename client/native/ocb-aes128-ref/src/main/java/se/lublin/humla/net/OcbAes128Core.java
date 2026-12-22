/*
 * Copyright (C) 2026 Mumla PoC Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package se.lublin.humla.net;

import java.util.Arrays;

/**
 * Pure stateless Java reference implementation of Mumble OCB-AES128 with built-in FIPS-197 AES-128.
 *
 * <p>Avoids {@code Cipher.getInstance(...)} and Android SDK imports so {@code rust-anything} can
 * analyze, bridge, record, diff, benchmark, and gate the Rust port cleanly on the host JVM.</p>
 */
public final class OcbAes128Core {
    public static final int AES_BLOCK_SIZE = 16;

    private static final int[] SBOX = {
            0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
            0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
            0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
            0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
            0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
            0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
            0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
            0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
            0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
            0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
            0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
            0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
            0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
            0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
            0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
            0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16
    };

    private static final int[] INV_SBOX = {
            0x52, 0x09, 0x6a, 0xd5, 0x30, 0x36, 0xa5, 0x38, 0xbf, 0x40, 0xa3, 0x9e, 0x81, 0xf3, 0xd7, 0xfb,
            0x7c, 0xe3, 0x39, 0x82, 0x9b, 0x2f, 0xff, 0x87, 0x34, 0x8e, 0x43, 0x44, 0xc4, 0xde, 0xe9, 0xcb,
            0x54, 0x7b, 0x94, 0x32, 0xa6, 0xc2, 0x23, 0x3d, 0xee, 0x4c, 0x95, 0x0b, 0x42, 0xfa, 0xc3, 0x4e,
            0x08, 0x2e, 0xa1, 0x66, 0x28, 0xd9, 0x24, 0xb2, 0x76, 0x5b, 0xa2, 0x49, 0x6d, 0x8b, 0xd1, 0x25,
            0x72, 0xf8, 0xf6, 0x64, 0x86, 0x68, 0x98, 0x16, 0xd4, 0xa4, 0x5c, 0xcc, 0x5d, 0x65, 0xb6, 0x92,
            0x6c, 0x70, 0x48, 0x50, 0xfd, 0xed, 0xb9, 0xda, 0x5e, 0x15, 0x46, 0x57, 0xa7, 0x8d, 0x9d, 0x84,
            0x90, 0xd8, 0xab, 0x00, 0x8c, 0xbc, 0xd3, 0x0a, 0xf7, 0xe4, 0x58, 0x05, 0xb8, 0xb3, 0x45, 0x06,
            0xd0, 0x2c, 0x1e, 0x8f, 0xca, 0x3f, 0x0f, 0x02, 0xc1, 0xaf, 0xbd, 0x03, 0x01, 0x13, 0x8a, 0x6b,
            0x3a, 0x91, 0x11, 0x41, 0x4f, 0x67, 0xdc, 0xea, 0x97, 0xf2, 0xcf, 0xce, 0xf0, 0xb4, 0xe6, 0x73,
            0x96, 0xac, 0x74, 0x22, 0xe7, 0xad, 0x35, 0x85, 0xe2, 0xf9, 0x37, 0xe8, 0x1c, 0x75, 0xdf, 0x6e,
            0x47, 0xf1, 0x1a, 0x71, 0x1d, 0x29, 0xc5, 0x89, 0x6f, 0xb7, 0x62, 0x0e, 0xaa, 0x18, 0xbe, 0x1b,
            0xfc, 0x56, 0x3e, 0x4b, 0xc6, 0xd2, 0x79, 0x20, 0x9a, 0xdb, 0xc0, 0xfe, 0x78, 0xcd, 0x5a, 0xf4,
            0x1f, 0xdd, 0xa8, 0x33, 0x88, 0x07, 0xc7, 0x31, 0xb1, 0x12, 0x10, 0x59, 0x27, 0x80, 0xec, 0x5f,
            0x60, 0x51, 0x7f, 0xa9, 0x19, 0xb5, 0x4a, 0x0d, 0x2d, 0xe5, 0x7a, 0x9f, 0x93, 0xc9, 0x9c, 0xef,
            0xa0, 0xe0, 0x3b, 0x4d, 0xae, 0x2a, 0xf5, 0xb0, 0xc8, 0xeb, 0xbb, 0x3c, 0x83, 0x53, 0x99, 0x61,
            0x17, 0x2b, 0x04, 0x7e, 0xba, 0x77, 0xd6, 0x26, 0xe1, 0x69, 0x14, 0x63, 0x55, 0x21, 0x0c, 0x7d
    };

    private static final int[] RCON = {
            0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36
    };

    private OcbAes128Core() {
    }

    /**
     * Encrypts plaintext bytes using Mumble OCB-AES128.
     *
     * @param key   16 elements in range 0..255
     * @param nonce 16 elements in range 0..255
     * @param plain plaintext elements in range 0..255
     * @return {@code int[plain.length + 16]} containing ciphertext followed by the 16-byte tag
     */
    public static int[] ocbEncrypt(int[] key, int[] nonce, int[] plain) {
        byte[] keyBytes = toFixedByteArray(key, "key");
        byte[] nonceBytes = toFixedByteArray(nonce, "nonce");
        byte[] plainBytes = toByteArray(plain, "plain");

        int[] roundKeys = expandKey(keyBytes);
        byte[] encrypted = new byte[plainBytes.length];
        byte[] tag = new byte[AES_BLOCK_SIZE];

        byte[] checksum = new byte[AES_BLOCK_SIZE];
        byte[] tmp = new byte[AES_BLOCK_SIZE];
        byte[] delta = new byte[AES_BLOCK_SIZE];
        byte[] buffer = new byte[AES_BLOCK_SIZE];
        byte[] pad = new byte[AES_BLOCK_SIZE];

        aesEncryptBlock(nonceBytes, 0, delta, 0, roundKeys);

        int offset = 0;
        int len = plainBytes.length;
        while (len > AES_BLOCK_SIZE) {
            s2(delta);
            System.arraycopy(plainBytes, offset, buffer, 0, AES_BLOCK_SIZE);
            xor(checksum, checksum, buffer);
            xor(tmp, delta, buffer);

            aesEncryptBlock(tmp, 0, buffer, 0, roundKeys);

            xor(buffer, delta, buffer);
            System.arraycopy(buffer, 0, encrypted, offset, AES_BLOCK_SIZE);
            len -= AES_BLOCK_SIZE;
            offset += AES_BLOCK_SIZE;
        }

        s2(delta);
        Arrays.fill(tmp, (byte) 0);
        long num = (long) len * 8L;
        tmp[AES_BLOCK_SIZE - 2] = (byte) ((num >> 8) & 0xFF);
        tmp[AES_BLOCK_SIZE - 1] = (byte) (num & 0xFF);
        xor(tmp, tmp, delta);

        aesEncryptBlock(tmp, 0, pad, 0, roundKeys);

        System.arraycopy(plainBytes, offset, tmp, 0, len);
        System.arraycopy(pad, len, tmp, len, AES_BLOCK_SIZE - len);
        xor(checksum, checksum, tmp);
        xor(tmp, pad, tmp);

        System.arraycopy(tmp, 0, encrypted, offset, len);
        s3(delta);
        xor(tmp, delta, checksum);
        aesEncryptBlock(tmp, 0, tag, 0, roundKeys);

        return concatToUnsignedInts(encrypted, tag);
    }

    /**
     * Decrypts ciphertext bytes using Mumble OCB-AES128 and computes the authentication tag.
     *
     * @param key        16 elements in range 0..255
     * @param nonce      16 elements in range 0..255
     * @param ciphertext ciphertext elements in range 0..255
     * @return {@code int[ciphertext.length + 16]} containing plaintext followed by the 16-byte tag
     */
    public static int[] ocbDecrypt(int[] key, int[] nonce, int[] ciphertext) {
        byte[] keyBytes = toFixedByteArray(key, "key");
        byte[] nonceBytes = toFixedByteArray(nonce, "nonce");
        byte[] cipherBytes = toByteArray(ciphertext, "ciphertext");

        int[] roundKeys = expandKey(keyBytes);
        byte[] plain = new byte[cipherBytes.length];
        byte[] tag = new byte[AES_BLOCK_SIZE];

        byte[] checksum = new byte[AES_BLOCK_SIZE];
        byte[] tmp = new byte[AES_BLOCK_SIZE];
        byte[] delta = new byte[AES_BLOCK_SIZE];
        byte[] buffer = new byte[AES_BLOCK_SIZE];
        byte[] pad = new byte[AES_BLOCK_SIZE];

        aesEncryptBlock(nonceBytes, 0, delta, 0, roundKeys);

        int offset = 0;
        int len = cipherBytes.length;
        while (len > AES_BLOCK_SIZE) {
            s2(delta);
            System.arraycopy(cipherBytes, offset, buffer, 0, AES_BLOCK_SIZE);
            xor(tmp, delta, buffer);
            aesDecryptBlock(tmp, 0, buffer, 0, roundKeys);
            xor(buffer, delta, buffer);
            System.arraycopy(buffer, 0, plain, offset, AES_BLOCK_SIZE);
            xor(checksum, checksum, buffer);
            len -= AES_BLOCK_SIZE;
            offset += AES_BLOCK_SIZE;
        }

        s2(delta);
        Arrays.fill(tmp, (byte) 0);
        long num = (long) len * 8L;
        tmp[AES_BLOCK_SIZE - 2] = (byte) ((num >> 8) & 0xFF);
        tmp[AES_BLOCK_SIZE - 1] = (byte) (num & 0xFF);
        xor(tmp, tmp, delta);

        aesEncryptBlock(tmp, 0, pad, 0, roundKeys);
        Arrays.fill(tmp, (byte) 0);
        System.arraycopy(cipherBytes, offset, tmp, 0, len);
        xor(tmp, tmp, pad);
        xor(checksum, checksum, tmp);
        System.arraycopy(tmp, 0, plain, offset, len);

        s3(delta);
        xor(tmp, delta, checksum);
        aesEncryptBlock(tmp, 0, tag, 0, roundKeys);

        return concatToUnsignedInts(plain, tag);
    }

    private static int[] expandKey(byte[] key) {
        int[] w = new int[44];
        for (int i = 0; i < 4; i++) {
            w[i] = ((key[4 * i] & 0xFF) << 24)
                    | ((key[4 * i + 1] & 0xFF) << 16)
                    | ((key[4 * i + 2] & 0xFF) << 8)
                    | (key[4 * i + 3] & 0xFF);
        }
        for (int i = 4; i < 44; i++) {
            int temp = w[i - 1];
            if (i % 4 == 0) {
                int rot = (temp << 8) | (temp >>> 24);
                int sub = (SBOX[(rot >>> 24) & 0xFF] << 24)
                        | (SBOX[(rot >>> 16) & 0xFF] << 16)
                        | (SBOX[(rot >>> 8) & 0xFF] << 8)
                        | SBOX[rot & 0xFF];
                temp = sub ^ (RCON[i / 4] << 24);
            }
            w[i] = w[i - 4] ^ temp;
        }
        return w;
    }

    private static void aesEncryptBlock(byte[] src, int srcOff, byte[] dst, int dstOff, int[] w) {
        int[] s = new int[16];
        for (int i = 0; i < 16; i++) {
            s[i] = src[srcOff + i] & 0xFF;
        }
        addRoundKey(s, w, 0);
        for (int round = 1; round <= 9; round++) {
            for (int i = 0; i < 16; i++) {
                s[i] = SBOX[s[i]];
            }
            shiftRows(s);
            mixColumns(s);
            addRoundKey(s, w, round);
        }
        for (int i = 0; i < 16; i++) {
            s[i] = SBOX[s[i]];
        }
        shiftRows(s);
        addRoundKey(s, w, 10);
        for (int i = 0; i < 16; i++) {
            dst[dstOff + i] = (byte) s[i];
        }
    }

    private static void aesDecryptBlock(byte[] src, int srcOff, byte[] dst, int dstOff, int[] w) {
        int[] s = new int[16];
        for (int i = 0; i < 16; i++) {
            s[i] = src[srcOff + i] & 0xFF;
        }
        addRoundKey(s, w, 10);
        for (int round = 9; round >= 1; round--) {
            invShiftRows(s);
            for (int i = 0; i < 16; i++) {
                s[i] = INV_SBOX[s[i]];
            }
            addRoundKey(s, w, round);
            invMixColumns(s);
        }
        invShiftRows(s);
        for (int i = 0; i < 16; i++) {
            s[i] = INV_SBOX[s[i]];
        }
        addRoundKey(s, w, 0);
        for (int i = 0; i < 16; i++) {
            dst[dstOff + i] = (byte) s[i];
        }
    }

    private static void addRoundKey(int[] s, int[] w, int round) {
        for (int c = 0; c < 4; c++) {
            int rk = w[round * 4 + c];
            int b = 4 * c;
            s[b] ^= (rk >>> 24) & 0xFF;
            s[b + 1] ^= (rk >>> 16) & 0xFF;
            s[b + 2] ^= (rk >>> 8) & 0xFF;
            s[b + 3] ^= rk & 0xFF;
        }
    }

    private static void shiftRows(int[] s) {
        int t = s[1];
        s[1] = s[5];
        s[5] = s[9];
        s[9] = s[13];
        s[13] = t;

        t = s[2];
        s[2] = s[10];
        s[10] = t;
        t = s[6];
        s[6] = s[14];
        s[14] = t;

        t = s[15];
        s[15] = s[11];
        s[11] = s[7];
        s[7] = s[3];
        s[3] = t;
    }

    private static void invShiftRows(int[] s) {
        int t = s[13];
        s[13] = s[9];
        s[9] = s[5];
        s[5] = s[1];
        s[1] = t;

        t = s[2];
        s[2] = s[10];
        s[10] = t;
        t = s[6];
        s[6] = s[14];
        s[14] = t;

        t = s[3];
        s[3] = s[7];
        s[7] = s[11];
        s[11] = s[15];
        s[15] = t;
    }

    private static void mixColumns(int[] s) {
        for (int c = 0; c < 4; c++) {
            int b = 4 * c;
            int a0 = s[b];
            int a1 = s[b + 1];
            int a2 = s[b + 2];
            int a3 = s[b + 3];
            s[b] = gmul(a0, 2) ^ gmul(a1, 3) ^ a2 ^ a3;
            s[b + 1] = a0 ^ gmul(a1, 2) ^ gmul(a2, 3) ^ a3;
            s[b + 2] = a0 ^ a1 ^ gmul(a2, 2) ^ gmul(a3, 3);
            s[b + 3] = gmul(a0, 3) ^ a1 ^ a2 ^ gmul(a3, 2);
        }
    }

    private static void invMixColumns(int[] s) {
        for (int c = 0; c < 4; c++) {
            int b = 4 * c;
            int a0 = s[b];
            int a1 = s[b + 1];
            int a2 = s[b + 2];
            int a3 = s[b + 3];
            s[b] = gmul(a0, 0x0e) ^ gmul(a1, 0x0b) ^ gmul(a2, 0x0d) ^ gmul(a3, 0x09);
            s[b + 1] = gmul(a0, 0x09) ^ gmul(a1, 0x0e) ^ gmul(a2, 0x0b) ^ gmul(a3, 0x0d);
            s[b + 2] = gmul(a0, 0x0d) ^ gmul(a1, 0x09) ^ gmul(a2, 0x0e) ^ gmul(a3, 0x0b);
            s[b + 3] = gmul(a0, 0x0b) ^ gmul(a1, 0x0d) ^ gmul(a2, 0x09) ^ gmul(a3, 0x0e);
        }
    }

    private static int gmul(int a, int b) {
        int p = 0;
        int aa = a;
        int bb = b;
        for (int i = 0; i < 8; i++) {
            if ((bb & 1) != 0) {
                p ^= aa;
            }
            boolean hi = (aa & 0x80) != 0;
            aa = (aa << 1) & 0xFF;
            if (hi) {
                aa ^= 0x1b;
            }
            bb >>>= 1;
        }
        return p;
    }

    private static byte[] toFixedByteArray(int[] src, String name) {
        if (src == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        if (src.length != AES_BLOCK_SIZE) {
            throw new IllegalArgumentException(name + " length must be " + AES_BLOCK_SIZE + ", got " + src.length);
        }
        return toByteArray(src, name);
    }

    private static byte[] toByteArray(int[] src, String name) {
        if (src == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
        byte[] out = new byte[src.length];
        for (int i = 0; i < src.length; i++) {
            int v = src[i];
            if (v < 0 || v > 255) {
                throw new IllegalArgumentException(name + "[" + i + "] out of byte range 0..255: " + v);
            }
            out[i] = (byte) v;
        }
        return out;
    }

    private static int[] concatToUnsignedInts(byte[] body, byte[] tag) {
        int[] result = new int[body.length + tag.length];
        for (int i = 0; i < body.length; i++) {
            result[i] = body[i] & 0xFF;
        }
        for (int i = 0; i < tag.length; i++) {
            result[body.length + i] = tag[i] & 0xFF;
        }
        return result;
    }

    private static void xor(byte[] dst, byte[] a, byte[] b) {
        for (int i = 0; i < AES_BLOCK_SIZE; i++) {
            dst[i] = (byte) (a[i] ^ b[i]);
        }
    }

    private static void s2(byte[] block) {
        int carry = (block[0] >> 7) & 0x1;
        for (int i = 0; i < AES_BLOCK_SIZE - 1; i++) {
            block[i] = (byte) ((block[i] << 1) | ((block[i + 1] >> 7) & 0x1));
        }
        block[AES_BLOCK_SIZE - 1] = (byte) ((block[AES_BLOCK_SIZE - 1] << 1) ^ (carry * 0x87));
    }

    private static void s3(byte[] block) {
        int carry = (block[0] >> 7) & 0x1;
        for (int i = 0; i < AES_BLOCK_SIZE - 1; i++) {
            block[i] = (byte) (block[i] ^ ((block[i] << 1) | ((block[i + 1] >> 7) & 0x1)));
        }
        block[AES_BLOCK_SIZE - 1] = (byte) (block[AES_BLOCK_SIZE - 1] ^ ((block[AES_BLOCK_SIZE - 1] << 1) ^ (carry * 0x87)));
    }
}
