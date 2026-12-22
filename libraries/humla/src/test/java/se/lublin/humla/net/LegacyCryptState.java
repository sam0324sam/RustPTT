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

package se.lublin.humla.net;

import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.ShortBufferException;
import javax.crypto.spec.SecretKeySpec;

/**
 * TEST-ONLY reference: the Java OCB-AES128 CryptState (javax AES/ECB, or the Rust OCB through
 * {@link OcbAes128Native}) that the Java UDP path used until it was removed. Kept verbatim as
 * the oracle the Rust UDP engine is checked against (CryptParityTest, CryptStateTest).
 *
 * Based off of the official Mumble project's 'CryptState.h' and 'CryptState.cpp' files.
 *
 * Implements OCB-AES128 with separated TX/RX locks, dedicated ciphers, and pre-allocated
 * per-direction scratch buffers for zero-GC hot-path packet encryption/decryption.
 */
public class LegacyCryptState {
    public static final int AES_BLOCK_SIZE = 16;
    private static final String AES_TRANSFORMATION = "AES/ECB/NoPadding";

    private final Object mEncryptLock = new Object();
    private final Object mDecryptLock = new Object();

    byte[] mRawKey = new byte[AES_BLOCK_SIZE];
    byte[] mEncryptIV = new byte[AES_BLOCK_SIZE];
    byte[] mDecryptIV = new byte[AES_BLOCK_SIZE];
    byte[] mDecryptHistory = new byte[0x100];

    volatile int mUiGood = 0;
    volatile int mUiLate = 0;
    volatile int mUiLost = 0;
    volatile int mUiResync = 0;
    volatile int mUiRemoteGood = 0;
    volatile int mUiRemoteLate = 0;
    volatile int mUiRemoteLost = 0;
    volatile int mUiRemoteResync = 0;
    private final AtomicLong mRxDecryptErrors = new AtomicLong(0);

    // Separate cipher instances per direction so TX and RX never contend on the same lock or Cipher
    Cipher mEncryptCipher;
    Cipher mDecryptCipher;
    private Cipher mDecryptEncCipher;

    // Pre-allocated TX scratch buffers (guarded by mEncryptLock)
    private final byte[] mEncTag = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncChecksum = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncTmp = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncDelta = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncBuffer = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncPad = new byte[AES_BLOCK_SIZE];

    // Pre-allocated RX scratch buffers (guarded by mDecryptLock)
    private final byte[] mDecSaveIV = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecTag = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecChecksum = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecTmp = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecDelta = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecBuffer = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecPad = new byte[AES_BLOCK_SIZE];

    private final boolean mPreferNative;
    private volatile long mNativeHandle = 0L;

    volatile long mLastGoodStart;
    volatile long mLastRequestStart;
    volatile boolean mInit = false;

    public LegacyCryptState() {
        this(true);
    }

    public LegacyCryptState(boolean preferNative) {
        mPreferNative = preferNative;
    }

    public boolean isValid() {
        return mInit;
    }

    public boolean isNativeEnabled() {
        return mInit && mNativeHandle != 0L;
    }

    public boolean isNativeSupported() {
        return mPreferNative && OcbAes128Native.isAvailable();
    }

    /**
     * Releases any native OCB-AES128 cipher handle and resets initialized state.
     */
    public void close() {
        synchronized (mEncryptLock) {
            synchronized (mDecryptLock) {
                long oldHandle = mNativeHandle;
                mNativeHandle = 0L;
                mInit = false;
                mEncryptCipher = null;
                mDecryptCipher = null;
                mDecryptEncCipher = null;
                if (oldHandle != 0L) {
                    OcbAes128Native.destroy(oldHandle);
                }
            }
        }
    }

    /**
     * @return The time since the last good decrypt in microseconds.
     */
    public long getLastGoodElapsed() {
        return (System.nanoTime() - mLastGoodStart) / 1000L;
    }

    /**
     * @return The time since the last request in microseconds.
     */
    public long getLastRequestElapsed() {
        return (System.nanoTime() - mLastRequestStart) / 1000L;
    }

    /**
     * Resets the recorded time of the last request to the current time.
     */
    public void resetLastRequestTime() {
        mLastRequestStart = System.nanoTime();
    }

    public byte[] getEncryptIV() {
        synchronized (mEncryptLock) {
            return Arrays.copyOf(mEncryptIV, AES_BLOCK_SIZE);
        }
    }

    public byte[] getDecryptIV() {
        synchronized (mDecryptLock) {
            return Arrays.copyOf(mDecryptIV, AES_BLOCK_SIZE);
        }
    }

    public byte[] getRawKeyCopy() {
        synchronized (mEncryptLock) {
            return Arrays.copyOf(mRawKey, AES_BLOCK_SIZE);
        }
    }

    /**
     * Thread-safely updates the server/decrypt IV during CryptSetup resync.
     */
    public void setDecryptIV(final byte[] div) {
        if (div == null || div.length < AES_BLOCK_SIZE) {
            return;
        }
        synchronized (mDecryptLock) {
            System.arraycopy(div, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
            Arrays.fill(mDecryptHistory, (byte) (mDecryptIV[1] - 1));
            mUiResync++;
        }
    }

    public long getGood() {
        return mUiGood & 0xFFFFFFFFL;
    }

    public long getLate() {
        return mUiLate & 0xFFFFFFFFL;
    }

    public long getLost() {
        return mUiLost & 0xFFFFFFFFL;
    }

    public long getResync() {
        return mUiResync & 0xFFFFFFFFL;
    }

    public long getRxDecryptErrors() {
        return mRxDecryptErrors.get();
    }

    public void recordDecryptError() {
        mRxDecryptErrors.incrementAndGet();
    }

    public long getRemoteGood() {
        return mUiRemoteGood & 0xFFFFFFFFL;
    }

    public long getRemoteLate() {
        return mUiRemoteLate & 0xFFFFFFFFL;
    }

    public long getRemoteLost() {
        return mUiRemoteLost & 0xFFFFFFFFL;
    }

    public long getRemoteResync() {
        return mUiRemoteResync & 0xFFFFFFFFL;
    }

    public void setRemoteStats(int good, int late, int lost, int resync) {
        mUiRemoteGood = good;
        mUiRemoteLate = late;
        mUiRemoteLost = lost;
        mUiRemoteResync = resync;
    }

    /**
     * Mirrors native Rust UDP engine RX counters into this CryptState so TCP ping reports,
     * diagnostics, and UDP liveness checks observe accurate stats when native UDP is active.
     */
    public void setNativeRxStats(long good, long late, long lost, long rxDecryptErrors) {
        mUiGood = (int) good;
        mUiLate = (int) late;
        mUiLost = (int) lost;
        mRxDecryptErrors.set(rxDecryptErrors);
    }

    public void setKeys(final byte[] rkey, final byte[] eiv, final byte[] div) throws InvalidKeyException {
        if (rkey == null || rkey.length < AES_BLOCK_SIZE
                || eiv == null || eiv.length < AES_BLOCK_SIZE
                || div == null || div.length < AES_BLOCK_SIZE) {
            throw new InvalidKeyException("Key and IVs must be at least " + AES_BLOCK_SIZE + " bytes");
        }

        synchronized (mEncryptLock) {
            synchronized (mDecryptLock) {
                long oldHandle = mNativeHandle;
                mNativeHandle = 0L;
                if (oldHandle != 0L) {
                    OcbAes128Native.destroy(oldHandle);
                }

                System.arraycopy(rkey, 0, mRawKey, 0, AES_BLOCK_SIZE);
                System.arraycopy(eiv, 0, mEncryptIV, 0, AES_BLOCK_SIZE);
                System.arraycopy(div, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
                // Seed history with previous epoch so initial forward jumps never false-positive when div[1] == 0
                Arrays.fill(mDecryptHistory, (byte) (mDecryptIV[1] - 1));

                long nativeHandle = (mPreferNative && OcbAes128Native.isAvailable())
                        ? OcbAes128Native.create(mRawKey)
                        : 0L;
                if (nativeHandle != 0L) {
                    mNativeHandle = nativeHandle;
                    mEncryptCipher = null;
                    mDecryptCipher = null;
                    mDecryptEncCipher = null;
                } else {
                    try {
                        mEncryptCipher = Cipher.getInstance(AES_TRANSFORMATION);
                        mDecryptCipher = Cipher.getInstance(AES_TRANSFORMATION);
                        mDecryptEncCipher = Cipher.getInstance(AES_TRANSFORMATION);
                    } catch (final NoSuchAlgorithmException | NoSuchPaddingException e) {
                        throw new InvalidKeyException("AES/ECB/NoPadding cipher unavailable", e);
                    }

                    final SecretKeySpec cryptKey = new SecretKeySpec(rkey, 0, AES_BLOCK_SIZE, "AES");
                    mEncryptCipher.init(Cipher.ENCRYPT_MODE, cryptKey);
                    mDecryptCipher.init(Cipher.DECRYPT_MODE, cryptKey);
                    mDecryptEncCipher.init(Cipher.ENCRYPT_MODE, cryptKey);
                }

                mLastGoodStart = System.nanoTime();
                mInit = true;
            }
        }
    }

    /**
     * Decrypts data using the OCB-AES128 standard.
     * @param source The encoded audio data.
     * @param length The length of the source array.
     */
    public byte[] decrypt(final byte[] source, final int length) throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        if (source == null || length < 4) {
            mRxDecryptErrors.incrementAndGet();
            return null;
        }
        final byte[] dst = new byte[length - 4];
        return decryptInto(source, length, dst) >= 0 ? dst : null;
    }

    /**
     * Zero-allocation decryption into {@code dst}.
     * @return decrypted payload length (>= 0), or -1 if invalid/corrupted.
     */
    public int decryptInto(final byte[] source, final int length, final byte[] dst)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        if (source == null || dst == null || length < 4 || dst.length < length - 4 || !mInit) {
            mRxDecryptErrors.incrementAndGet();
            return -1;
        }

        synchronized (mDecryptLock) {
            if (!mInit) {
                mRxDecryptErrors.incrementAndGet();
                return -1;
            }

            final int plainLength = length - 4;

            final byte[] saveiv = mDecSaveIV;
            final int ivbyte = source[0] & 0xFF;
            boolean restore = false;
            final byte[] tag = mDecTag;

            int lost = 0;
            int late = 0;

            System.arraycopy(mDecryptIV, 0, saveiv, 0, AES_BLOCK_SIZE);

            final int curIv0 = mDecryptIV[0] & 0xFF;
            if (((curIv0 + 1) & 0xFF) == ivbyte) {
                // In order as expected.
                if (ivbyte > curIv0) {
                    mDecryptIV[0] = (byte) ivbyte;
                } else if (ivbyte < curIv0) {
                    mDecryptIV[0] = (byte) ivbyte;
                    for (int i = 1; i < AES_BLOCK_SIZE; i++) {
                        if ((++mDecryptIV[i]) != 0) {
                            break;
                        }
                    }
                } else {
                    mRxDecryptErrors.incrementAndGet();
                    return -1;
                }
            } else {
                // This is either out of order or a repeat.
                int diff = ivbyte - curIv0;
                if (diff > 128) {
                    diff -= 256;
                } else if (diff < -128) {
                    diff += 256;
                }

                if ((ivbyte < curIv0) && (diff > -30) && (diff < 0)) {
                    // Late packet, but no wraparound.
                    late = 1;
                    lost = -1;
                    mDecryptIV[0] = (byte) ivbyte;
                    restore = true;
                } else if ((ivbyte > curIv0) && (diff > -30) && (diff < 0)) {
                    // Last was 0x02, here comes 0xff from last round
                    late = 1;
                    lost = -1;
                    mDecryptIV[0] = (byte) ivbyte;
                    for (int i = 1; i < AES_BLOCK_SIZE; i++) {
                        if ((mDecryptIV[i]--) != 0) {
                            break;
                        }
                    }
                    restore = true;
                } else if ((ivbyte > curIv0) && (diff > 0)) {
                    // Lost a few packets, but beyond that we're good.
                    lost = ivbyte - curIv0 - 1;
                    mDecryptIV[0] = (byte) ivbyte;
                } else if ((ivbyte < curIv0) && (diff > 0)) {
                    // Lost a few packets, and wrapped around
                    lost = 256 - curIv0 + ivbyte - 1;
                    mDecryptIV[0] = (byte) ivbyte;
                    for (int i = 1; i < AES_BLOCK_SIZE; i++) {
                        if ((++mDecryptIV[i]) != 0) {
                            break;
                        }
                    }
                } else {
                    mRxDecryptErrors.incrementAndGet();
                    return -1;
                }

                if (mDecryptHistory[mDecryptIV[0] & 0xFF] == mDecryptIV[1]) {
                    System.arraycopy(saveiv, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
                    mRxDecryptErrors.incrementAndGet();
                    return -1;
                }
            }

            ocbDecrypt(source, 4, dst, plainLength, mDecryptIV, tag);

            if (tag[0] != source[1] || tag[1] != source[2] || tag[2] != source[3]) {
                System.arraycopy(saveiv, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
                mRxDecryptErrors.incrementAndGet();
                return -1;
            }
            mDecryptHistory[mDecryptIV[0] & 0xFF] = mDecryptIV[1];

            if (restore) {
                System.arraycopy(saveiv, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
            }

            mUiGood++;
            mUiLate += late;
            mUiLost += lost;

            mLastGoodStart = System.nanoTime();
            return plainLength;
        }
    }

    public void ocbDecrypt(byte[] encrypted, byte[] plain, byte[] nonce, byte[] tag)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        synchronized (mDecryptLock) {
            ocbDecrypt(encrypted, 0, plain, encrypted.length, nonce, tag);
        }
    }

    private void ocbDecrypt(byte[] encrypted, int srcOffset, byte[] plain, int plainLength, byte[] nonce, byte[] tag)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        final long nativeHandle = mNativeHandle;
        if (nativeHandle != 0L) {
            if (!OcbAes128Native.ocbDecrypt(nativeHandle, nonce, encrypted, srcOffset, plainLength, plain, tag)) {
                throw new IllegalBlockSizeException("Native OCB-AES128 decrypt failed");
            }
            return;
        }

        final byte[] checksum = mDecChecksum;
        final byte[] tmp = mDecTmp;
        final byte[] delta = mDecDelta;
        final byte[] buffer = mDecBuffer;
        final byte[] pad = mDecPad;

        CryptSupport.ZERO(checksum);
        mDecryptEncCipher.doFinal(nonce, 0, AES_BLOCK_SIZE, delta, 0);

        int offset = 0;
        int len = plainLength;
        while (len > AES_BLOCK_SIZE) {
            CryptSupport.S2(delta);
            System.arraycopy(encrypted, srcOffset + offset, buffer, 0, AES_BLOCK_SIZE);

            CryptSupport.XOR(tmp, delta, buffer);
            mDecryptCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, buffer, 0);

            CryptSupport.XOR(buffer, delta, buffer);
            System.arraycopy(buffer, 0, plain, offset, AES_BLOCK_SIZE);

            CryptSupport.XOR(checksum, checksum, buffer);
            len -= AES_BLOCK_SIZE;
            offset += AES_BLOCK_SIZE;
        }

        CryptSupport.S2(delta);
        CryptSupport.ZERO(tmp);

        final long num = (long) len * 8L;
        tmp[AES_BLOCK_SIZE - 2] = (byte) ((num >> 8) & 0xFF);
        tmp[AES_BLOCK_SIZE - 1] = (byte) (num & 0xFF);
        CryptSupport.XOR(tmp, tmp, delta);

        mDecryptEncCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, pad, 0);
        CryptSupport.ZERO(tmp);
        System.arraycopy(encrypted, srcOffset + offset, tmp, 0, len);

        CryptSupport.XOR(tmp, tmp, pad);
        CryptSupport.XOR(checksum, checksum, tmp);

        System.arraycopy(tmp, 0, plain, offset, len);

        CryptSupport.S3(delta);
        CryptSupport.XOR(tmp, delta, checksum);

        mDecryptEncCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, tag, 0);
    }

    public byte[] encrypt(final byte[] source, final int length)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        final byte[] dst = new byte[length + 4];
        encryptInto(source, length, dst);
        return dst;
    }

    /**
     * Zero-allocation encryption into {@code dst}.
     * @return encrypted packet length ({@code length + 4}).
     */
    public int encryptInto(final byte[] source, final int length, final byte[] dst)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        if (dst == null || dst.length < length + 4) {
            throw new ShortBufferException("Destination buffer too small");
        }
        synchronized (mEncryptLock) {
            final byte[] tag = mEncTag;

            // First, increase our IV.
            for (int i = 0; i < AES_BLOCK_SIZE; i++) {
                if ((++mEncryptIV[i]) != 0) {
                    break;
                }
            }

            ocbEncrypt(source, dst, 4, length, mEncryptIV, tag);

            dst[0] = mEncryptIV[0];
            dst[1] = tag[0];
            dst[2] = tag[1];
            dst[3] = tag[2];

            return length + 4;
        }
    }

    public void ocbEncrypt(byte[] plain, byte[] encrypted, int plainLength, byte[] nonce, byte[] tag)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        synchronized (mEncryptLock) {
            ocbEncrypt(plain, encrypted, 0, plainLength, nonce, tag);
        }
    }

    private void ocbEncrypt(byte[] plain, byte[] encrypted, int encOffset, int plainLength, byte[] nonce, byte[] tag)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        final long nativeHandle = mNativeHandle;
        if (nativeHandle != 0L) {
            if (!OcbAes128Native.ocbEncrypt(nativeHandle, nonce, plain, plainLength, encrypted, encOffset, tag)) {
                throw new IllegalBlockSizeException("Native OCB-AES128 encrypt failed");
            }
            return;
        }

        final byte[] checksum = mEncChecksum;
        final byte[] tmp = mEncTmp;
        final byte[] delta = mEncDelta;
        final byte[] buffer = mEncBuffer;
        final byte[] pad = mEncPad;

        CryptSupport.ZERO(checksum);
        mEncryptCipher.doFinal(nonce, 0, AES_BLOCK_SIZE, delta, 0);

        int offset = 0;
        int len = plainLength;
        while (len > AES_BLOCK_SIZE) {
            CryptSupport.S2(delta);
            System.arraycopy(plain, offset, buffer, 0, AES_BLOCK_SIZE);
            CryptSupport.XOR(checksum, checksum, buffer);
            CryptSupport.XOR(tmp, delta, buffer);

            mEncryptCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, buffer, 0);

            CryptSupport.XOR(buffer, delta, buffer);
            System.arraycopy(buffer, 0, encrypted, encOffset + offset, AES_BLOCK_SIZE);
            len -= AES_BLOCK_SIZE;
            offset += AES_BLOCK_SIZE;
        }

        CryptSupport.S2(delta);
        CryptSupport.ZERO(tmp);
        final long num = (long) len * 8L;
        tmp[AES_BLOCK_SIZE - 2] = (byte) ((num >> 8) & 0xFF);
        tmp[AES_BLOCK_SIZE - 1] = (byte) (num & 0xFF);
        CryptSupport.XOR(tmp, tmp, delta);

        mEncryptCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, pad, 0);

        System.arraycopy(plain, offset, tmp, 0, len);
        System.arraycopy(pad, len, tmp, len, AES_BLOCK_SIZE - len);
        CryptSupport.XOR(checksum, checksum, tmp);
        CryptSupport.XOR(tmp, pad, tmp);

        System.arraycopy(tmp, 0, encrypted, encOffset + offset, len);
        CryptSupport.S3(delta);
        CryptSupport.XOR(tmp, delta, checksum);
        mEncryptCipher.doFinal(tmp, 0, AES_BLOCK_SIZE, tag, 0);
    }

    /**
     * Some functions that provide helpful cryptographic support, like being able to XOR a byte array.
     */
    private static class CryptSupport {

        private static final int SHIFTBITS = 7;

        public static void XOR(final byte[] dst, final byte[] a, final byte[] b) {
            for (int i = 0; i < AES_BLOCK_SIZE; i++) {
                dst[i] = (byte) (a[i] ^ b[i]);
            }
        }

        public static void S2(final byte[] block) {
            int carry = (block[0] >> SHIFTBITS) & 0x1;
            for (int i = 0; i < AES_BLOCK_SIZE - 1; i++) {
                block[i] = (byte) ((block[i] << 1) | ((block[i + 1] >> SHIFTBITS) & 0x1));
            }
            block[AES_BLOCK_SIZE - 1] = (byte) ((block[AES_BLOCK_SIZE - 1] << 1) ^ (carry * 0x87));
        }

        public static void S3(final byte[] block) {
            final int carry = (block[0] >> SHIFTBITS) & 0x1;
            for (int i = 0; i < AES_BLOCK_SIZE - 1; i++) {
                block[i] = (byte) (block[i] ^ ((block[i] << 1) | ((block[i + 1] >> SHIFTBITS) & 0x1)));
            }
            block[AES_BLOCK_SIZE - 1] = (byte) (block[AES_BLOCK_SIZE - 1] ^ ((block[AES_BLOCK_SIZE - 1] << 1) ^ (carry * 0x87)));
        }

        public static void ZERO(final byte[] block) {
            Arrays.fill(block, (byte) 0);
        }
    }
}
