package se.lublin.humla.net;

import android.os.SystemClock;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;

import javax.net.ssl.SSLSocket;

import se.lublin.humla.protobuf.Mumble;

/**
 * Side TLS connection to the same Mumble port, used only to test how long an idle TCP flow
 * survives the carrier NAT. It never authenticates: RustPTT-Server recognises the
 * {@code rustptt_probe} ping, answers it and exempts the connection from the handshake timeout.
 * A stock Mumble server ignores the ping, so {@link #open} returns {@code null} and no learning
 * happens. All calls block; use from one background thread.
 */
final class KeepaliveProbe implements Closeable {
    /** Payloads larger than this are not pings; skip them without buffering. */
    private static final int MAX_PAYLOAD = 64 * 1024;
    private static final int PING_TYPE = HumlaTCPMessageType.Ping.ordinal();

    private final SSLSocket mSocket;
    private final DataInputStream mIn;
    private final DataOutputStream mOut;
    private int mServerTimeoutS;

    private KeepaliveProbe(SSLSocket socket) throws IOException {
        mSocket = socket;
        mIn = new DataInputStream(socket.getInputStream());
        mOut = new DataOutputStream(socket.getOutputStream());
    }

    /**
     * Connects and exchanges a first probe ping.
     *
     * @return the probe, or {@code null} if the server does not support probing.
     * @throws IOException if the server could not be reached.
     */
    static KeepaliveProbe open(HumlaSSLSocketFactory factory, String host, int port, int timeoutMs)
            throws IOException {
        SSLSocket socket = factory.createSocket(host, port);
        KeepaliveProbe probe = new KeepaliveProbe(socket);
        try {
            socket.setSoTimeout(timeoutMs);
            socket.startHandshake();
            Mumble.Ping reply;
            try {
                reply = probe.exchange(timeoutMs);
            } catch (SocketTimeoutException | java.io.EOFException e) {
                // Stock Mumble ignores unauthenticated pings and drops the connection after its handshake timeout.
                reply = null;
            }
            if (reply == null || !reply.getRustpttProbe() || reply.getRustpttTimeoutS() <= 0) {
                probe.close();
                return null;
            }
            probe.mServerTimeoutS = reply.getRustpttTimeoutS();
            return probe;
        } catch (IOException | RuntimeException e) {
            probe.close();
            throw e;
        }
    }

    int getServerTimeoutS() {
        return mServerTimeoutS;
    }

    /**
     * Sends a probe ping and waits for its echo.
     *
     * @return round-trip time in milliseconds.
     * @throws IOException on reset, EOF or timeout (the flow is considered dead).
     */
    long ping(int timeoutMs) throws IOException {
        long start = SystemClock.elapsedRealtime();
        exchange(timeoutMs);
        return SystemClock.elapsedRealtime() - start;
    }

    private Mumble.Ping exchange(int timeoutMs) throws IOException {
        long timestamp = SystemClock.elapsedRealtimeNanos();
        byte[] payload = Mumble.Ping.newBuilder()
                .setTimestamp(timestamp)
                .setRustpttProbe(true)
                .build()
                .toByteArray();
        mOut.writeShort(PING_TYPE);
        mOut.writeInt(payload.length);
        mOut.write(payload);
        mOut.flush();

        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                throw new SocketTimeoutException("probe ping timed out");
            }
            mSocket.setSoTimeout((int) remaining);
            int type = mIn.readUnsignedShort();
            int length = mIn.readInt();
            if (length < 0 || length > MAX_PAYLOAD) {
                throw new IOException("bad frame length " + length);
            }
            byte[] body = new byte[length];
            mIn.readFully(body);
            if (type != PING_TYPE) {
                continue; // e.g. the server's Version message on connect
            }
            Mumble.Ping reply = Mumble.Ping.parseFrom(body);
            if (reply.getTimestamp() == timestamp) {
                return reply;
            }
        }
    }

    @Override
    public void close() {
        try {
            mSocket.close();
        } catch (IOException ignored) {
        }
    }
}
