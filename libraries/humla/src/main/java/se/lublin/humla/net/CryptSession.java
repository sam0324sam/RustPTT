/*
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

import android.util.Log;

import org.jetbrains.annotations.Nullable;

import java.security.InvalidKeyException;

import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.ShortBufferException;

import se.lublin.humla.audio.UdpEngineNative;

/**
 * The one owner of a connection's OCB crypt state.
 *
 * <p>Owns:
 * <ul>
 *     <li>the key and nonces from CryptSetup, and the counters (held in {@link CryptState});</li>
 *     <li>the link to the native UDP engine that shares them.</li>
 * </ul>
 * While the engine runs, Rust encrypts and decrypts and owns the live nonces: this class
 * installs the keys there once and forwards every later change. Without an engine, the Java
 * cipher in CryptState does the work.
 *
 * <p>Everything that used to touch the crypt state from several places goes through here:
 * <ul>
 *     <li>the CryptSetup key install, the server-nonce resync and the client-nonce reply
 *     (formerly CryptSetupHandler);</li>
 *     <li>the key, IV and counter syncs with the engine (formerly HumlaUDP);</li>
 *     <li>the counters reported in Ping (formerly HumlaConnection).</li>
 * </ul>
 * Calls, order and log text are unchanged.
 *
 * <p>TCP-tunnelled voice (UDPTunnel) is not OCB-encrypted in the Mumble protocol: TLS protects it.
 * It never touched this state, and it still doesn't.
 */
public final class CryptSession {
    private static final String TAG = "CryptSetup";
    public static final int AES_BLOCK_SIZE = CryptState.AES_BLOCK_SIZE;

    /** The native UDP engine's crypt calls (a seam for tests). */
    interface Engine {
        boolean setCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv);

        boolean setDecryptIv(long handle, byte[] decIv);

        boolean getEncryptIv(long handle, byte[] outEncIv);

        void getStats(long handle, long[] outStats);
    }

    private static final Engine NATIVE_ENGINE = new Engine() {
        @Override
        public boolean setCryptKeys(long handle, byte[] key, byte[] encIv, byte[] decIv) {
            return UdpEngineNative.udpEngineSetCryptKeys(handle, key, encIv, decIv);
        }

        @Override
        public boolean setDecryptIv(long handle, byte[] decIv) {
            return UdpEngineNative.udpEngineSetDecryptIv(handle, decIv);
        }

        @Override
        public boolean getEncryptIv(long handle, byte[] outEncIv) {
            return UdpEngineNative.udpEngineGetEncryptIv(handle, outEncIv);
        }

        @Override
        public void getStats(long handle, long[] outStats) {
            UdpEngineNative.udpEngineGetStats(handle, outStats);
        }
    };

    private final CryptState mState;
    private final Engine mEngine;
    /** The native UDP engine sharing this crypt state, or 0. */
    private volatile long mEngineHandle = 0L;
    private final long[] mNativeStatsScratch = new long[5];

    public CryptSession() {
        this(new CryptState(), NATIVE_ENGINE);
    }

    CryptSession(CryptState state, Engine engine) {
        mState = state;
        mEngine = engine;
    }

    // ---------------------------------------------------------------------------------------
    // Native engine link (HumlaUDP)
    // ---------------------------------------------------------------------------------------

    /** The UDP engine {@code handle} now runs; it gets the keys from {@link #syncKeysToEngine}. */
    void attachEngine(long handle) {
        mEngineHandle = handle;
    }

    /** The UDP engine is gone (disconnect or failure); call before destroying it. */
    void detachEngine() {
        mEngineHandle = 0L;
    }

    boolean hasEngine() {
        return mEngineHandle != 0L;
    }

    /**
     * Pushes the key and both IVs into the native engine. SAFETY: this is only safe because UDP
     * is never restarted within one TCP connection (see {@link UdpStartGuard}). Once Rust
     * encrypts, the Java TX IV is stale, and reusing it under the same key would be OCB2 nonce
     * reuse.
     */
    void syncKeysToEngine() {
        long udpHandle = mEngineHandle;
        if (udpHandle != 0L && mState.isValid()) {
            mEngine.setCryptKeys(
                    udpHandle,
                    mState.getRawKeyCopy(),
                    mState.getEncryptIV(),
                    mState.getDecryptIV());
        }
    }

    /** @return false when there is no native engine or it has no keys yet. */
    boolean setEngineDecryptIv(byte[] div) {
        long udpHandle = mEngineHandle;
        return udpHandle != 0L && mEngine.setDecryptIv(udpHandle, div);
    }

    /** @return null when there is no native engine or it has no keys yet. */
    @Nullable
    byte[] getEngineEncryptIv() {
        long udpHandle = mEngineHandle;
        if (udpHandle == 0L) {
            return null;
        }
        byte[] encIv = new byte[AES_BLOCK_SIZE];
        return mEngine.getEncryptIv(udpHandle, encIv) ? encIv : null;
    }

    /** Copies the engine's RX counters into the reported statistics. */
    void syncEngineStats() {
        long udpHandle = mEngineHandle;
        if (udpHandle == 0L) {
            return;
        }
        synchronized (mNativeStatsScratch) {
            mEngine.getStats(udpHandle, mNativeStatsScratch);
            mState.setNativeRxStats(
                    mNativeStatsScratch[0],
                    mNativeStatsScratch[1],
                    mNativeStatsScratch[2],
                    mNativeStatsScratch[3]);
        }
    }

    // ---------------------------------------------------------------------------------------
    // CryptSetup (formerly CryptSetupHandler.apply)
    // ---------------------------------------------------------------------------------------

    /**
     * Applies a Mumble CryptSetup message.
     *
     * <ul>
     *     <li>Full key: installs it, and in the engine too if one is running.</li>
     *     <li>Server nonce only: a resync. While the engine runs, only its decrypt IV changes;
     *     Rust owns the TX IV.</li>
     *     <li>Empty message: returns the TX IV to send back, read from Rust while the engine
     *     runs.</li>
     * </ul>
     *
     * @param udpStarted whether the connection currently has a UDP socket (the old non-null
     *                   HumlaUDP argument); it only decides between the "java" and the engine
     *                   paths and their log labels
     * @return the client_nonce for the reply CryptSetup, or null when no reply is needed
     */
    @Nullable
    byte[] applyCryptSetup(boolean udpStarted, @Nullable byte[] key, @Nullable byte[] clientNonce,
                           @Nullable byte[] serverNonce) throws InvalidKeyException {
        if (key != null && clientNonce != null && serverNonce != null) {
            if (key.length == AES_BLOCK_SIZE
                    && clientNonce.length == AES_BLOCK_SIZE
                    && serverNonce.length == AES_BLOCK_SIZE) {
                mState.setKeys(key, clientNonce, serverNonce);
                if (udpStarted) {
                    syncKeysToEngine();
                }
            }
            return null;
        } else if (serverNonce != null) {
            if (serverNonce.length == AES_BLOCK_SIZE) {
                // Java copy stays current for the fallback path and the resync statistics.
                mState.setDecryptIV(serverNonce);
                if (!udpStarted) {
                    Log.i(TAG, "server nonce resync: java");
                } else if (setEngineDecryptIv(serverNonce)) {
                    Log.i(TAG, "server nonce resync: native");
                } else {
                    // Engine has no keys yet; the Java IVs are the right values to push.
                    syncKeysToEngine();
                    // Without a native handle Java did the encrypting; the label must say so.
                    Log.i(TAG, hasEngine()
                            ? "server nonce resync: full-sync fallback"
                            : "server nonce resync: java");
                }
            }
            return null;
        } else {
            byte[] encryptIv = udpStarted ? getEngineEncryptIv() : null;
            if (encryptIv != null) {
                Log.i(TAG, "client nonce reply: native");
                return encryptIv;
            }
            Log.i(TAG, "client nonce reply: java");
            return mState.getEncryptIV();
        }
    }

    // ---------------------------------------------------------------------------------------
    // Java UDP path and statistics (delegated to CryptState, unchanged)
    // ---------------------------------------------------------------------------------------

    public boolean isValid() {
        return mState.isValid();
    }

    boolean isNativeSupported() {
        return mState.isNativeSupported();
    }

    int decryptInto(byte[] source, int length, byte[] dst)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        return mState.decryptInto(source, length, dst);
    }

    int encryptInto(byte[] source, int length, byte[] dst)
            throws BadPaddingException, IllegalBlockSizeException, ShortBufferException {
        return mState.encryptInto(source, length, dst);
    }

    void recordDecryptError() {
        mState.recordDecryptError();
    }

    long getLastGoodElapsed() {
        return mState.getLastGoodElapsed();
    }

    long getLastRequestElapsed() {
        return mState.getLastRequestElapsed();
    }

    void resetLastRequestTime() {
        mState.resetLastRequestTime();
    }

    public long getGood() {
        return mState.getGood();
    }

    public long getLate() {
        return mState.getLate();
    }

    public long getLost() {
        return mState.getLost();
    }

    public long getResync() {
        return mState.getResync();
    }

    public long getRxDecryptErrors() {
        return mState.getRxDecryptErrors();
    }

    public long getRemoteGood() {
        return mState.getRemoteGood();
    }

    public long getRemoteLate() {
        return mState.getRemoteLate();
    }

    public long getRemoteLost() {
        return mState.getRemoteLost();
    }

    void setRemoteStats(int good, int late, int lost, int resync) {
        mState.setRemoteStats(good, late, lost, resync);
    }

    void close() {
        mState.close();
    }
}
