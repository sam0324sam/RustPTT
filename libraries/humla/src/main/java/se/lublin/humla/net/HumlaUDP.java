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

import android.os.Handler;
import android.os.Process;
import android.util.Log;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.ShortBufferException;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.UdpEngineNative;

/**
 * UDP connection with native Rust UdpSocket + OCB-AES128 RX/TX fast path and zero-GC Java fallback.
 * Class to maintain and receive packets from the UDP connection to a Mumble server.
 */
public class HumlaUDP implements Runnable, CryptSetupHandler.NativeCrypt {
    private static final String TAG = HumlaUDP.class.getName();

    private static final int BUFFER_SIZE = 2048;
    private static final int SEND_QUEUE_CAPACITY = 32;
    private static final int MAX_CONSECUTIVE_SEND_ERRORS = 3;

    private final CryptState mCryptState;

    private volatile DatagramSocket mUDPSocket;
    private final UDPConnectionListener mListener;
    private volatile String mHost;
    private volatile int mPort;
    private volatile InetAddress mResolvedHost;
    private volatile boolean mConnected;
    private volatile boolean mStopping;
    private final AtomicBoolean mErrorReported = new AtomicBoolean(false);

    /** Main datagram thread hosting this runnable. */
    private Thread mDatagramThread;

    /** Handler to invoke listener callback invocations on. */
    private final Handler mCallbackHandler;

    /** Bounded queue of outgoing packets to be sent (drops oldest voice packet when congested). */
    private final BlockingQueue<DatagramPacket> mSendQueue;
    private final BlockingQueue<DatagramPacket> mFreePackets;
    private final byte[] mDecryptScratch = new byte[BUFFER_SIZE];
    private volatile long mNativeUdpHandle = 0L;
    private volatile long mNativeRxMixerHandle = 0L;
    private final byte[] mPingScratch = new byte[64];
    private final long[] mNativeStatsScratch = new long[5];

    /**
     * Sets up a new UDP connection context.
     * @param cryptState Cryptographic state provider.
     * @param listener Callback target. Messages will be posted on the callback handler given.
     * @param callbackHandler Handler to post listener invocations on.
     */
    public HumlaUDP(@NotNull CryptState cryptState, @NotNull UDPConnectionListener listener,
                    @NotNull Handler callbackHandler) {
        mCryptState = cryptState;
        mListener = listener;
        mCallbackHandler = callbackHandler;
        mSendQueue = new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY);
        mFreePackets = new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY);
        for (int i = 0; i < SEND_QUEUE_CAPACITY; i++) {
            mFreePackets.offer(new DatagramPacket(new byte[BUFFER_SIZE], BUFFER_SIZE));
        }
    }

    public void connect(@NotNull String host, int port) {
        mHost = host;
        mPort = port;
        mStopping = false;
        mErrorReported.set(false);
        mDatagramThread = new Thread(this, "HumlaUDP");
        mDatagramThread.start();
    }

    public boolean isRunning() {
        return mConnected && !mStopping;
    }

    public long getNativeUdpHandle() {
        return mNativeUdpHandle;
    }

    private void reportConnectionError(final Exception e) {
        if (mStopping) {
            return;
        }
        if (mErrorReported.compareAndSet(false, true) && mListener != null) {
            mCallbackHandler.post(new Runnable() {
                @Override
                public void run() {
                    mListener.onUDPConnectionError(e);
                }
            });
        }
    }

    @Override
    public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        Thread outgoingConsumerThread = null;
        try {
            if (NativeAudio.isAvailable() && mCryptState.isNativeSupported()) {
                long nativeHandle = UdpEngineNative.udpEngineConnect(mHost, mPort, mNativeRxMixerHandle);
                if (nativeHandle != 0L) {
                    mNativeUdpHandle = nativeHandle;
                    syncCryptStateKeys();
                    if (mStopping) {
                        UdpEngineNative.udpEngineDisconnect(nativeHandle);
                        mNativeUdpHandle = 0L;
                        return;
                    }
                    mConnected = true;
                    Log.i(TAG, "Created native Rust UDP engine (handle=" + nativeHandle + ")");
                    runNativeEventLoop(nativeHandle);
                    return;
                }
            }

            mResolvedHost = InetAddress.getByName(mHost);
            if (mStopping) {
                return;
            }
            DatagramSocket socket = new DatagramSocket();
            mUDPSocket = socket;
            socket.connect(mResolvedHost, mPort);
            if (mStopping) {
                return;
            }
            mConnected = true;
            Log.d(TAG, "Created socket");

            // Start outgoing consumer once the UDP socket is open, as a child thread.
            final OutgoingConsumer outgoingConsumer = new OutgoingConsumer(socket, mSendQueue);
            outgoingConsumerThread = new Thread(outgoingConsumer, "HumlaUDPOut");
            outgoingConsumerThread.start();

            final DatagramPacket packet = new DatagramPacket(new byte[BUFFER_SIZE], BUFFER_SIZE);
            while (mConnected && !mStopping) {
                packet.setLength(BUFFER_SIZE);
                socket.receive(packet);
                final byte[] data = packet.getData();
                final int length = packet.getLength();

                if (!mCryptState.isValid()) {
                    Log.d(TAG, "CryptState invalid, discarding packet");
                    continue;
                }
                if (length < 5) {
                    Log.d(TAG, "Packet too short, discarding");
                    mCryptState.recordDecryptError();
                    continue;
                }

                try {
                    final int plainLength = mCryptState.decryptInto(data, length, mDecryptScratch);

                    if (mListener != null) {
                        if (plainLength >= 0) {
                            // Direct dispatch on the AUDIO-priority UDP thread (bypasses UI Main Thread queue)
                            mListener.onUDPDataReceived(mDecryptScratch, plainLength);
                        } else if (mCryptState.getLastGoodElapsed() > 5_000_000L &&
                                mCryptState.getLastRequestElapsed() > 5_000_000L) {
                            mCryptState.resetLastRequestTime();
                            mCallbackHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    mListener.resyncCryptState();
                                }
                            });
                            Log.d(TAG, "Packet failed to decrypt, discarding and requesting crypt state resync");
                        } else {
                            Log.d(TAG, "Packet failed to decrypt, discarding");
                        }
                    }
                } catch (BadPaddingException | IllegalBlockSizeException | ShortBufferException e) {
                    mCryptState.recordDecryptError();
                    Log.d(TAG, "Discarding packet", e);
                }
            }
        } catch (final IOException e) {
            if (!mStopping) {
                Log.w(TAG, "UDP socket error: " + e.getMessage());
                reportConnectionError(e);
            } else {
                Log.d(TAG, "UDP socket closed in response to user disconnect");
            }
        } finally {
            mConnected = false;

            if (outgoingConsumerThread != null) {
                outgoingConsumerThread.interrupt();
            }

            drainQueueToPool();

            DatagramSocket socket = mUDPSocket;
            if (socket != null) {
                socket.close();
            }
            long nativeHandle = mNativeUdpHandle;
            if (nativeHandle != 0L) {
                mNativeUdpHandle = 0L;
                UdpEngineNative.udpEngineDisconnect(nativeHandle);
            }
        }
    }

    private void runNativeEventLoop(long handle) {
        while (mConnected && !mStopping) {
            int evt = UdpEngineNative.udpEnginePollEvent(handle, mPingScratch, 250);
            if (evt > 0) {
                if (mListener != null) {
                    mListener.onUDPDataReceived(mPingScratch, evt);
                }
            } else if (evt == -1) {
                if (mListener != null) {
                    mCallbackHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            mListener.resyncCryptState();
                        }
                    });
                }
            } else if (evt == -2) {
                if (!mStopping) {
                    reportConnectionError(new IOException("Native Rust UDP socket error"));
                }
                break;
            } else if (evt == -3) {
                break;
            }
        }
    }

    public void setNativeRxMixerHandle(long rxHandle) {
        mNativeRxMixerHandle = rxHandle;
        long udpHandle = mNativeUdpHandle;
        if (udpHandle != 0L) {
            UdpEngineNative.udpEngineSetRxMixer(udpHandle, rxHandle);
        }
    }

    @Override
    public boolean hasNativeEngine() {
        return mNativeUdpHandle != 0L;
    }

    /**
     * Pushes the Java TX IV into the native engine. SAFETY: this is only safe because UDP is never
     * restarted within one TCP connection (see {@link UdpStartGuard}); once Rust encrypts, the Java
     * TX IV is stale, and reusing it under the same key would be OCB2 nonce reuse.
     */
    public void syncCryptStateKeys() {
        long udpHandle = mNativeUdpHandle;
        if (udpHandle != 0L && mCryptState.isValid()) {
            UdpEngineNative.udpEngineSetCryptKeys(
                    udpHandle,
                    mCryptState.getRawKeyCopy(),
                    mCryptState.getEncryptIV(),
                    mCryptState.getDecryptIV());
        }
    }

    @Override
    public boolean setNativeDecryptIv(byte[] div) {
        long udpHandle = mNativeUdpHandle;
        return udpHandle != 0L && UdpEngineNative.udpEngineSetDecryptIv(udpHandle, div);
    }

    @Override
    @Nullable
    public byte[] getNativeEncryptIv() {
        long udpHandle = mNativeUdpHandle;
        if (udpHandle == 0L) {
            return null;
        }
        byte[] encIv = new byte[CryptState.AES_BLOCK_SIZE];
        return UdpEngineNative.udpEngineGetEncryptIv(udpHandle, encIv) ? encIv : null;
    }

    public void syncNativeCryptStats() {
        long udpHandle = mNativeUdpHandle;
        if (udpHandle == 0L) {
            return;
        }
        synchronized (mNativeStatsScratch) {
            UdpEngineNative.udpEngineGetStats(udpHandle, mNativeStatsScratch);
            mCryptState.setNativeRxStats(
                    mNativeStatsScratch[0],
                    mNativeStatsScratch[1],
                    mNativeStatsScratch[2],
                    mNativeStatsScratch[3]);
        }
    }

    public void setMutedSessions(int[] sessions, int count) {
        long udpHandle = mNativeUdpHandle;
        if (udpHandle != 0L) {
            UdpEngineNative.udpEngineSetMutedSessions(udpHandle, sessions, count);
        }
    }

    private void drainQueueToPool() {
        DatagramPacket stale;
        while ((stale = mSendQueue.poll()) != null) {
            mFreePackets.offer(stale);
        }
    }

    public void sendMessage(@NotNull final byte[] data, final int length) {
        if (!mCryptState.isValid()) {
            Log.w(TAG, "Invalid cryptstate prior to sendMessage call.");
            return;
        }
        if (!mConnected || mStopping) {
            return;
        }
        long udpHandle = mNativeUdpHandle;
        if (udpHandle != 0L) {
            UdpEngineNative.udpEngineSend(udpHandle, data, length);
            return;
        }
        InetAddress host = mResolvedHost;
        if (host == null || length + 4 > BUFFER_SIZE) {
            return;
        }

        DatagramPacket packet = mFreePackets.poll();
        if (packet == null) {
            packet = mSendQueue.poll();
            if (packet == null) {
                packet = new DatagramPacket(new byte[BUFFER_SIZE], BUFFER_SIZE);
            }
        }

        try {
            int encryptedLen = mCryptState.encryptInto(data, length, packet.getData());
            packet.setLength(encryptedLen);
            packet.setAddress(host);
            packet.setPort(mPort);
            // Bounded send queue: if full, drop oldest stale voice packet rather than growing unboundedly
            if (!mSendQueue.offer(packet)) {
                DatagramPacket dropped = mSendQueue.poll();
                if (dropped != null) {
                    mFreePackets.offer(dropped);
                }
                if (!mSendQueue.offer(packet)) {
                    mFreePackets.offer(packet);
                }
            }
        } catch (BadPaddingException | IllegalBlockSizeException | ShortBufferException e) {
            mFreePackets.offer(packet);
            Log.w(TAG, "Failed encrypting outgoing UDP packet", e);
        }
    }

    /**
     * Lazy, non-blocking idempotent disconnect.
     */
    public void disconnect() {
        mStopping = true;
        mConnected = false;
        long udpHandle = mNativeUdpHandle;
        if (udpHandle != 0L) {
            mNativeUdpHandle = 0L;
            UdpEngineNative.udpEngineDisconnect(udpHandle);
        }
        DatagramSocket socket = mUDPSocket;
        if (socket != null) {
            socket.close();
        }
    }

    /**
     * Note that all connection state related calls are made on the main thread.
     * onUDPDataReceived is always called on the UDP receive thread.
     */
    public interface UDPConnectionListener {
        void onUDPDataReceived(byte[] data);
        default void onUDPDataReceived(byte[] data, int length) {
            onUDPDataReceived(data != null && length == data.length ? data : java.util.Arrays.copyOf(data, length));
        }
        void onUDPConnectionError(Exception e);
        void resyncCryptState();
    }

    /**
     * Runnable that reads from a shared bounded blocking queue, dispatching datagrams when available.
     */
    private class OutgoingConsumer implements Runnable {
        private final DatagramSocket mSocket;
        private final BlockingQueue<DatagramPacket> mQueue;

        public OutgoingConsumer(@NotNull DatagramSocket socket,
                                @NotNull BlockingQueue<DatagramPacket> queue) {
            mSocket = socket;
            mQueue = queue;
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            Log.d(TAG, "Datagram outbox consumer active");
            int consecutiveErrors = 0;
            while (!mStopping && !Thread.currentThread().isInterrupted()) {
                try {
                    DatagramPacket packet = mQueue.take();
                    try {
                        mSocket.send(packet);
                        consecutiveErrors = 0;
                    } finally {
                        mFreePackets.offer(packet);
                    }
                } catch (IOException e) {
                    if (mStopping) {
                        break;
                    }
                    consecutiveErrors++;
                    Log.w(TAG, "UDP send failed (" + consecutiveErrors + "): " + e.getMessage());
                    if (consecutiveErrors >= MAX_CONSECUTIVE_SEND_ERRORS) {
                        reportConnectionError(e);
                        mSocket.close();
                        break;
                    }
                } catch (InterruptedException e) {
                    break;
                }
            }
            Log.d(TAG, "Datagram outbox consumer shutdown");
        }
    }
}
