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

import android.net.SSLCertificateSocketFactory;
import android.util.Log;

import com.google.protobuf.MessageLite;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

import se.lublin.humla.model.Server;
import se.lublin.humla.util.HumlaException;

/**
 * Class to maintain and interface with the TCP connection to a Mumble server.
 * Parses Mumble protobuf packets according to the Mumble protocol specification.
 */
public class HumlaTCP extends HumlaNetworkThread {
    private static final String TAG = HumlaTCP.class.getName();
    private static final int MAX_PACKET_SIZE = 8 * 1024 * 1024; // 8MB upper bound to prevent OOM
    private static final HumlaTCPMessageType[] MESSAGE_TYPES = HumlaTCPMessageType.values();

    private final HumlaSSLSocketFactory mSocketFactory;
    private volatile Server mServer;
    private volatile String mHost;
    private volatile int mPort;
    private volatile boolean mUseTor;
    private volatile int mSoTimeoutMs = 60_000;
    private volatile SSLSocket mTCPSocket;
    private volatile DataInputStream mDataInput;
    private volatile DataOutputStream mDataOutput;
    private volatile boolean mRunning;
    private volatile boolean mConnected;
    private volatile TCPConnectionListener mListener;
    private final AtomicBoolean mDisconnectNotified = new AtomicBoolean(false);
    private final Object mWriteLock = new Object();
    private final byte[] mDirectFrameBuf = new byte[2048];

    public HumlaTCP(HumlaSSLSocketFactory socketFactory) {
        mSocketFactory = socketFactory;
    }

    public void setTCPConnectionListener(TCPConnectionListener listener) {
        mListener = listener;
    }

    public void setSoTimeoutMs(int timeoutMs) {
        mSoTimeoutMs = Math.max(15_000, timeoutMs);
        SSLSocket socket = mTCPSocket;
        if (socket != null && !socket.isClosed()) {
            try {
                socket.setSoTimeout(mSoTimeoutMs);
            } catch (SocketException e) {
                Log.w(TAG, "Failed updating socket read timeout", e);
            }
        }
    }

    public String getHost() {
        return mHost;
    }

    public int getPort() {
        return mPort;
    }

    public void connect(String host, int port, boolean useTor) throws ConnectException {
        if (mRunning) throw new ConnectException("TCP connection already established!");
        mServer = null;
        mHost = host;
        mPort = port;
        mUseTor = useTor;
        mDisconnectNotified.set(false);
        startThreads();
    }

    public void connect(Server server, boolean useTor) throws ConnectException {
        if (mRunning) throw new ConnectException("TCP connection already established!");
        mServer = server;
        mHost = server.getHost();
        mPort = server.getPort();
        mUseTor = useTor;
        mDisconnectNotified.set(false);
        startThreads();
    }

    public boolean isRunning() {
        return mRunning;
    }

    @Override
    public void run() {
        mRunning = true;
        try {
            // Perform SRV resolution on this background network thread (never blocks UI Main Thread)
            Server server = mServer;
            if (server != null) {
                mHost = server.getSrvHost();
                mPort = server.getSrvPort();
            }

            Log.i(TAG, "Connecting to " + mHost + ":" + mPort);

            SSLSocket socket;
            if (mUseTor) {
                socket = mSocketFactory.createTorSocket(mHost, mPort, HumlaConnection.TOR_HOST, HumlaConnection.TOR_PORT);
            } else {
                socket = mSocketFactory.createSocket(mHost, mPort);
            }
            mTCPSocket = socket;

            SSLCertificateSocketFactory scsf = (SSLCertificateSocketFactory) SSLCertificateSocketFactory.getDefault(0);
            scsf.setHostname(socket, mHost);

            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(mSoTimeoutMs);
            socket.startHandshake();

            Log.v(TAG, "Started handshake");

            mDataInput = new DataInputStream(socket.getInputStream());
            mDataOutput = new DataOutputStream(socket.getOutputStream());

            Log.v(TAG, "Now listening");
            mConnected = true;

            final TCPConnectionListener establishedListener = mListener;
            if (establishedListener != null) {
                executeOnMainThread(new Runnable() {
                    @Override
                    public void run() {
                        establishedListener.onTCPConnectionEstablished();
                    }
                });
            }

            byte[] tunnelScratch = new byte[4096];
            while (mConnected && mRunning) {
                final short messageType = mDataInput.readShort();
                final int messageLength = mDataInput.readInt();
                if (messageLength < 0 || messageLength > MAX_PACKET_SIZE) {
                    throw new IOException("Invalid TCP packet length: " + messageLength);
                }

                final HumlaTCPMessageType tcpMessageType =
                        (messageType >= 0 && messageType < MESSAGE_TYPES.length)
                                ? MESSAGE_TYPES[messageType]
                                : null;

                final byte[] data;
                if (tcpMessageType == HumlaTCPMessageType.UDPTunnel) {
                    if (tunnelScratch.length < messageLength) {
                        tunnelScratch = new byte[messageLength];
                    }
                    mDataInput.readFully(tunnelScratch, 0, messageLength);
                    data = tunnelScratch;
                } else {
                    data = new byte[messageLength];
                    mDataInput.readFully(data);
                }

                if (tcpMessageType == null) {
                    Log.w(TAG, "Got unsupported messageType: " + messageType);
                    continue;
                }

                final TCPConnectionListener listener = mListener;
                if (listener != null) {
                    if (tcpMessageType == HumlaTCPMessageType.UDPTunnel) {
                        // Direct network-thread dispatch for TCP-tunneled voice (never hops through Main Thread)
                        listener.onTCPMessageReceived(tcpMessageType, messageLength, data);
                    } else {
                        executeOnMainThread(new Runnable() {
                            @Override
                            public void run() {
                                listener.onTCPMessageReceived(tcpMessageType, messageLength, data);
                            }
                        });
                    }
                }
            }
        } catch (UnknownHostException e) {
            error("Could not resolve host", e, HumlaException.HumlaDisconnectReason.DNS_FAILED);
        } catch (SocketTimeoutException e) {
            if (!mConnected) {
                error("Connection timed out", e, HumlaException.HumlaDisconnectReason.CONNECT_TIMEOUT);
            } else {
                error("TCP read timed out", e, HumlaException.HumlaDisconnectReason.PING_TIMEOUT);
            }
        } catch (SSLHandshakeException e) {
            final X509Certificate[] chain = mSocketFactory.getServerChain();
            final TCPConnectionListener listener = mListener;
            if (chain != null && listener != null) {
                if (!mRunning) return;
                // Mark disconnect notified so finally block does not double-fire onTCPConnectionDisconnect
                mDisconnectNotified.set(true);
                executeOnMainThread(new Runnable() {
                    @Override
                    public void run() {
                        listener.onTLSHandshakeFailed(chain);
                    }
                });
            } else {
                error("Could not verify host certificate", e, HumlaException.HumlaDisconnectReason.TLS_HANDSHAKE_FAILED);
            }
        } catch (EOFException e) {
            error("Connection closed by remote host", e, HumlaException.HumlaDisconnectReason.SOCKET_EOF);
        } catch (SocketException e) {
            error("Socket error while communicating with host", e, HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
        } catch (IOException e) {
            error("An error occurred when communicating with the host", e, HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
        } finally {
            mConnected = false;
            closeQuietly();
            mRunning = false;
            notifyDisconnectOnce();
            stopThreads();
        }
    }

    private void closeQuietly() {
        try {
            if (mDataInput != null) mDataInput.close();
        } catch (IOException ignored) {
        }
        try {
            if (mDataOutput != null) mDataOutput.close();
        } catch (IOException ignored) {
        }
        try {
            if (mTCPSocket != null) mTCPSocket.close();
        } catch (IOException ignored) {
        }
    }

    private void notifyDisconnectOnce() {
        if (mDisconnectNotified.compareAndSet(false, true)) {
            final TCPConnectionListener listener = mListener;
            if (listener != null) {
                executeOnMainThread(new Runnable() {
                    @Override
                    public void run() {
                        listener.onTCPConnectionDisconnect();
                    }
                });
            }
        }
    }

    /**
     * Attempts to send a protobuf message over TCP. Thread-safe, executes on a single threaded executor.
     */
    public void sendMessage(final MessageLite message, final HumlaTCPMessageType messageType) {
        if (!mConnected || !mRunning) {
            return;
        }
        executeOnSendThread(new Runnable() {
            @Override
            public void run() {
                DataOutputStream out = mDataOutput;
                if (!mConnected || out == null) {
                    return;
                }
                if (!HumlaConnection.UNLOGGED_MESSAGES.contains(messageType)) {
                    Log.v(TAG, "OUT: " + messageType);
                }
                try {
                    synchronized (mWriteLock) {
                        out.writeShort(messageType.ordinal());
                        out.writeInt(message.getSerializedSize());
                        message.writeTo(out);
                        out.flush();
                    }
                } catch (IOException e) {
                    Log.w(TAG, "TCP sendMessage(protobuf) failed: " + e.getMessage());
                    error("Failed to write TCP message", e, HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
                    closeQuietly();
                }
            }
        });
    }

    /**
     * Attempts to send raw bytes over TCP (e.g. UDPTunnel). Thread-safe, executes on a single threaded executor.
     */
    public void sendMessage(final byte[] message, final int length, final HumlaTCPMessageType messageType) {
        if (!mConnected || !mRunning) {
            return;
        }
        // Defensive copy so callers (such as AudioHandler's reusable buffer) can safely reuse the input array
        final byte[] payload = Arrays.copyOf(message, length);
        executeOnSendThread(new Runnable() {
            @Override
            public void run() {
                DataOutputStream out = mDataOutput;
                if (!mConnected || out == null) {
                    return;
                }
                if (!HumlaConnection.UNLOGGED_MESSAGES.contains(messageType)) {
                    Log.v(TAG, "OUT: " + messageType);
                }
                try {
                    synchronized (mWriteLock) {
                        out.writeShort(messageType.ordinal());
                        out.writeInt(length);
                        out.write(payload, 0, length);
                        out.flush();
                    }
                } catch (IOException e) {
                    Log.w(TAG, "TCP sendMessage(raw) failed: " + e.getMessage());
                    error("Failed to write TCP message", e, HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
                    closeQuietly();
                }
            }
        });
    }

    /**
     * Zero-allocation, single-TLS-record direct write for UDPTunnel voice packets from
     * background audio threads (avoids per-packet Arrays.copyOf and Runnable allocation).
     */
    public void sendTunnelDirect(final byte[] message, final int length) {
        if (!mConnected || !mRunning || message == null || length <= 0 || length > message.length) {
            return;
        }
        if (length + 6 > mDirectFrameBuf.length) {
            sendMessage(message, length, HumlaTCPMessageType.UDPTunnel);
            return;
        }
        DataOutputStream out = mDataOutput;
        if (out == null) {
            return;
        }
        try {
            synchronized (mWriteLock) {
                if (!mConnected) {
                    return;
                }
                int ordinal = HumlaTCPMessageType.UDPTunnel.ordinal();
                mDirectFrameBuf[0] = (byte) ((ordinal >>> 8) & 0xFF);
                mDirectFrameBuf[1] = (byte) (ordinal & 0xFF);
                mDirectFrameBuf[2] = (byte) ((length >>> 24) & 0xFF);
                mDirectFrameBuf[3] = (byte) ((length >>> 16) & 0xFF);
                mDirectFrameBuf[4] = (byte) ((length >>> 8) & 0xFF);
                mDirectFrameBuf[5] = (byte) (length & 0xFF);
                System.arraycopy(message, 0, mDirectFrameBuf, 6, length);
                out.write(mDirectFrameBuf, 0, 6 + length);
                out.flush();
            }
        } catch (IOException e) {
            Log.w(TAG, "TCP sendTunnelDirect failed: " + e.getMessage());
            error("Failed to write TCP tunnel voice packet", e, HumlaException.HumlaDisconnectReason.SOCKET_IO_ERROR);
            closeQuietly();
        }
    }

    /**
     * Attempts to disconnect gracefully.
     * Suppresses all future errors on this connection.
     */
    public void disconnect() {
        if (!mRunning) return;

        mRunning = false;
        mConnected = false;
        executeOnSendThread(new Runnable() {
            @Override
            public void run() {
                closeQuietly();
            }
        });
        notifyDisconnectOnce();
    }

    private void error(String desc, Exception e, HumlaException.HumlaDisconnectReason reason) {
        if (!mRunning) {
            return; // Don't handle errors post-disconnection.
        }
        final HumlaException ce = new HumlaException(desc, e, reason);
        final TCPConnectionListener listener = mListener;
        if (listener != null) {
            executeOnMainThread(new Runnable() {
                @Override
                public void run() {
                    listener.onTCPConnectionFailed(ce);
                }
            });
        }
    }

    public interface TCPConnectionListener {
        void onTCPConnectionEstablished();
        void onTLSHandshakeFailed(X509Certificate[] chain);
        void onTCPConnectionFailed(HumlaException e);
        void onTCPConnectionDisconnect();
        void onTCPMessageReceived(HumlaTCPMessageType type, int length, byte[] data);
    }
}
