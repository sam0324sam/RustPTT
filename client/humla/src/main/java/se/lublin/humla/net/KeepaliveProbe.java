package se.lublin.humla.net;

import java.io.Closeable;
import java.io.IOException;

/**
 * Side TLS connection to the same RustPTT port, used only to test how long an idle TCP flow
 * survives the carrier NAT. It never authenticates: RustPTT-Server recognises the
 * {@code rustptt_probe} ping, answers it and exempts the connection from the handshake timeout.
 * The connection itself lives in Rust ({@link ProbeNative}). All calls block; use from one
 * background thread.
 */
final class KeepaliveProbe implements Closeable {
    private long mHandle;

    private KeepaliveProbe(long handle) {
        mHandle = handle;
    }

    /**
     * Connects and exchanges a first probe ping.
     *
     * @return the probe, or {@code null} if the server does not support probing.
     * @throws IOException if the server could not be reached.
     */
    static KeepaliveProbe open(String host, int port, int timeoutMs) throws IOException {
        if (!LinkNative.isAvailable()) {
            throw new IOException("native link library not loaded");
        }
        long handle = ProbeNative.open(host, port, timeoutMs);
        if (handle == 0L) {
            return null;
        }
        if (handle < 0L) {
            throw new IOException("probe connection to " + host + ":" + port + " failed");
        }
        return new KeepaliveProbe(handle);
    }

    synchronized int getServerTimeoutS() {
        return mHandle > 0L ? ProbeNative.serverTimeoutS(mHandle) : 0;
    }

    /**
     * Sends a probe ping and waits for its echo.
     *
     * @return round-trip time in milliseconds.
     * @throws IOException on reset, EOF or timeout (the flow is considered dead).
     */
    long ping(int timeoutMs) throws IOException {
        long handle;
        synchronized (this) {
            handle = mHandle;
        }
        if (handle <= 0L) {
            throw new IOException("probe closed");
        }
        long rtt = ProbeNative.ping(handle, timeoutMs);
        if (rtt < 0L) {
            throw new IOException("probe flow dead");
        }
        return rtt;
    }

    @Override
    public synchronized void close() {
        if (mHandle > 0L) {
            ProbeNative.close(mHandle);
            mHandle = 0L;
        }
    }
}
