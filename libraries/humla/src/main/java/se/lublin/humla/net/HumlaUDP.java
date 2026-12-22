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

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.audio.UdpEngineNative;

/**
 * UDP connection through the native Rust UDP engine (UdpSocket + OCB-AES128, RX straight into the
 * native mixer). There is no Java fallback: without the engine, UDP reports a failure and the
 * connection uses the TCP tunnel.
 * Class to maintain and receive packets from the UDP connection to a Mumble server.
 */
public class HumlaUDP implements Runnable {
    private static final String TAG = HumlaUDP.class.getName();

    private final CryptSession mCryptState;

    private final UDPConnectionListener mListener;
    private volatile String mHost;
    private volatile int mPort;
    private volatile boolean mConnected;
    private volatile boolean mStopping;
    private final AtomicBoolean mErrorReported = new AtomicBoolean(false);

    /** Main datagram thread hosting this runnable. */
    private Thread mDatagramThread;

    /** Handler to invoke listener callback invocations on. */
    private final Handler mCallbackHandler;

    private volatile long mNativeUdpHandle = 0L;
    private volatile long mNativeRxMixerHandle = 0L;
    /** Receives ping replies and floor messages (each well under 256 bytes). */
    private final byte[] mPingScratch = new byte[256];

    /**
     * Sets up a new UDP connection context.
     * @param cryptState The connection's crypt owner; this socket links its native engine to it.
     * @param listener Callback target. Messages will be posted on the callback handler given.
     * @param callbackHandler Handler to post listener invocations on.
     */
    public HumlaUDP(@NotNull CryptSession cryptState, @NotNull UDPConnectionListener listener,
                    @NotNull Handler callbackHandler) {
        mCryptState = cryptState;
        mListener = listener;
        mCallbackHandler = callbackHandler;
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

    /** Milliseconds since a UDP datagram (pong or voice) last arrived, or -1 if none has. */
    public long lastRxAgeMs() {
        return UdpEngineNative.udpEngineLastRxAgeMs(mNativeUdpHandle);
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
        try {
            // UDP voice runs only in the Rust engine (socket + OCB); there is no Java UDP path.
            // Without it, report a UDP failure: the connection then uses the TCP tunnel.
            if (!NativeAudio.isAvailable()) {
                Log.e(TAG, "Native library not loaded; UDP voice needs the Rust UDP engine."
                        + " Falling back to the TCP tunnel.");
                reportConnectionError(new IOException("Native UDP engine unavailable (library not loaded)"));
                return;
            }
            long nativeHandle = UdpEngineNative.udpEngineConnect(mHost, mPort, mNativeRxMixerHandle);
            if (nativeHandle == 0L) {
                Log.e(TAG, "Native Rust UDP engine failed to start for " + mHost + ":" + mPort
                        + "; falling back to the TCP tunnel.");
                reportConnectionError(new IOException("Native UDP engine failed to start"));
                return;
            }
            mNativeUdpHandle = nativeHandle;
            mCryptState.attachEngine(nativeHandle);
            mCryptState.syncKeysToEngine();
            if (mStopping) {
                UdpEngineNative.udpEngineDisconnect(nativeHandle);
                mNativeUdpHandle = 0L;
                mCryptState.detachEngine();
                return;
            }
            mConnected = true;
            Log.i(TAG, "Created native Rust UDP engine (handle=" + nativeHandle + ")");
            runNativeEventLoop(nativeHandle);
        } finally {
            mConnected = false;

            long nativeHandle = mNativeUdpHandle;
            if (nativeHandle != 0L) {
                mNativeUdpHandle = 0L;
                mCryptState.detachEngine();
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
            } else if (evt == UdpEngineNative.EVENT_RESYNC) {
                if (mListener != null) {
                    mCallbackHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            mListener.resyncCryptState();
                        }
                    });
                }
            } else if (evt == UdpEngineNative.EVENT_SOCKET_ERROR) {
                if (!mStopping) {
                    reportConnectionError(new IOException("Native Rust UDP socket error"));
                }
                break;
            } else if (evt == UdpEngineNative.EVENT_STOPPED) {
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

    /** Copies the native engine's RX counters into the connection's crypt statistics. */
    public void syncNativeCryptStats() {
        mCryptState.syncEngineStats();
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
            mCryptState.detachEngine();
            UdpEngineNative.udpEngineDisconnect(udpHandle);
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
}
