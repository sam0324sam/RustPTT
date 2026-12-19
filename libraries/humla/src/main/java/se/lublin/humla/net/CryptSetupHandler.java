package se.lublin.humla.net;

import android.util.Log;

import org.jetbrains.annotations.Nullable;

import java.security.InvalidKeyException;

/**
 * Applies a Mumble CryptSetup message to the Java {@link CryptState} and, when it is running,
 * the native UDP engine. With the native engine running, Rust owns the TX IV: a server-nonce
 * resync only updates the native decrypt IV, and the reply to an empty CryptSetup carries the
 * TX IV read back from Rust.
 */
final class CryptSetupHandler {
    private static final String TAG = "CryptSetup";

    interface NativeCrypt {
        /** Full sync of the key and both IVs from the Java CryptState into the native engine. */
        void syncCryptStateKeys();

        /** @return false when there is no native engine or it has no keys yet. */
        boolean setNativeDecryptIv(byte[] div);

        /** @return null when there is no native engine or it has no keys yet. */
        @Nullable byte[] getNativeEncryptIv();

        /** @return true when a native UDP engine handle exists (used only for log labels). */
        default boolean hasNativeEngine() {
            return true;
        }
    }

    private CryptSetupHandler() {
    }

    /** @return the client_nonce for the reply CryptSetup, or null when no reply is needed. */
    static @Nullable byte[] apply(CryptState crypt, @Nullable NativeCrypt udp,
            @Nullable byte[] key, @Nullable byte[] clientNonce, @Nullable byte[] serverNonce)
            throws InvalidKeyException {
        if (key != null && clientNonce != null && serverNonce != null) {
            if (key.length == CryptState.AES_BLOCK_SIZE
                    && clientNonce.length == CryptState.AES_BLOCK_SIZE
                    && serverNonce.length == CryptState.AES_BLOCK_SIZE) {
                crypt.setKeys(key, clientNonce, serverNonce);
                if (udp != null) {
                    udp.syncCryptStateKeys();
                }
            }
            return null;
        } else if (serverNonce != null) {
            if (serverNonce.length == CryptState.AES_BLOCK_SIZE) {
                // Java copy stays current for the fallback path and the resync statistics.
                crypt.setDecryptIV(serverNonce);
                if (udp == null) {
                    Log.i(TAG, "server nonce resync: java");
                } else if (udp.setNativeDecryptIv(serverNonce)) {
                    Log.i(TAG, "server nonce resync: native");
                } else {
                    // Engine has no keys yet; the Java IVs are the right values to push.
                    udp.syncCryptStateKeys();
                    // Without a native handle Java did the encrypting; the label must say so.
                    Log.i(TAG, udp.hasNativeEngine()
                            ? "server nonce resync: full-sync fallback"
                            : "server nonce resync: java");
                }
            }
            return null;
        } else {
            byte[] encryptIv = udp != null ? udp.getNativeEncryptIv() : null;
            if (encryptIv != null) {
                Log.i(TAG, "client nonce reply: native");
                return encryptIv;
            }
            Log.i(TAG, "client nonce reply: java");
            return crypt.getEncryptIV();
        }
    }
}
