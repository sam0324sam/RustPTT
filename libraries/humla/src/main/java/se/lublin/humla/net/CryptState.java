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
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The OCB-AES128 key material from CryptSetup and the crypt counters of one connection, owned
 * by {@link CryptSession}. The cipher itself runs only in the Rust UDP engine. This class holds:
 * <ul>
 *     <li>the key and nonces to install there;</li>
 *     <li>the resync count;</li>
 *     <li>the engine's RX counters as last synced;</li>
 *     <li>the server's counters from Ping.</li>
 * </ul>
 * The Java OCB (javax AES/ECB) and the Java UDP path that used it are gone. The old
 * implementation is kept as a test-only reference (LegacyCryptState) for the parity tests.
 */
public class CryptState {
    public static final int AES_BLOCK_SIZE = 16;

    private final Object mLock = new Object();

    private final byte[] mRawKey = new byte[AES_BLOCK_SIZE];
    private final byte[] mEncryptIV = new byte[AES_BLOCK_SIZE];
    private final byte[] mDecryptIV = new byte[AES_BLOCK_SIZE];

    private volatile int mUiGood = 0;
    private volatile int mUiLate = 0;
    private volatile int mUiLost = 0;
    private volatile int mUiResync = 0;
    private volatile int mUiRemoteGood = 0;
    private volatile int mUiRemoteLate = 0;
    private volatile int mUiRemoteLost = 0;
    private volatile int mUiRemoteResync = 0;
    private final AtomicLong mRxDecryptErrors = new AtomicLong(0);

    private volatile boolean mInit = false;

    public boolean isValid() {
        return mInit;
    }

    /** Forgets the keys (connection teardown). */
    public void close() {
        synchronized (mLock) {
            mInit = false;
        }
    }

    public byte[] getEncryptIV() {
        synchronized (mLock) {
            return Arrays.copyOf(mEncryptIV, AES_BLOCK_SIZE);
        }
    }

    public byte[] getDecryptIV() {
        synchronized (mLock) {
            return Arrays.copyOf(mDecryptIV, AES_BLOCK_SIZE);
        }
    }

    public byte[] getRawKeyCopy() {
        synchronized (mLock) {
            return Arrays.copyOf(mRawKey, AES_BLOCK_SIZE);
        }
    }

    /** Takes the server's new nonce as our decrypt IV (CryptSetup resync) and counts the resync. */
    public void setDecryptIV(final byte[] div) {
        if (div == null || div.length < AES_BLOCK_SIZE) {
            return;
        }
        synchronized (mLock) {
            System.arraycopy(div, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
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
     * Mirrors the native Rust UDP engine's RX counters, so that TCP ping reports, diagnostics
     * and the UDP liveness checks see them.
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
        synchronized (mLock) {
            System.arraycopy(rkey, 0, mRawKey, 0, AES_BLOCK_SIZE);
            System.arraycopy(eiv, 0, mEncryptIV, 0, AES_BLOCK_SIZE);
            System.arraycopy(div, 0, mDecryptIV, 0, AES_BLOCK_SIZE);
            mInit = true;
        }
    }
}
