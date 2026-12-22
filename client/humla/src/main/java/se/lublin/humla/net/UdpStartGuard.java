package se.lublin.humla.net;

import android.util.Log;

/**
 * Enforces "UDP is never started more than once within one TCP connection". Once the native UDP
 * engine encrypts, the Java {@link CryptState} TX IV is stale; a second engine seeded from it would
 * reuse OCB2 nonces under the same key. {@link #reset()} is called when a new TCP connection starts
 * (fresh CryptSetup, fresh keys).
 */
final class UdpStartGuard {
    private static final String TAG = "UdpStartGuard";

    private boolean mStarted;

    /** @return true if UDP may start now; false (and an error log) if it already started. */
    synchronized boolean tryStart() {
        if (mStarted) {
            Log.e(TAG, "refusing second UDP start on one TCP connection (TX IV reuse risk)");
            return false;
        }
        mStarted = true;
        return true;
    }

    synchronized void reset() {
        mStarted = false;
    }
}
