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
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Base class for TCP protocol implementation.
 * Provides a common threading model (single threaded queue for write).
 */
public abstract class HumlaNetworkThread implements Runnable {
    private static final String TAG = HumlaNetworkThread.class.getName();

    private volatile ExecutorService mExecutor;
    private volatile ExecutorService mSendExecutor;
    private final Handler mMainHandler;
    private volatile boolean mInitialized;

    public HumlaNetworkThread() {
        mMainHandler = new Handler(Looper.getMainLooper());
    }

    protected synchronized void startThreads() {
        if (mInitialized) {
            throw new IllegalArgumentException("Threads already initialized.");
        }
        mExecutor = Executors.newSingleThreadExecutor();
        mSendExecutor = Executors.newSingleThreadExecutor();
        mInitialized = true;
        mExecutor.execute(this);
    }

    protected synchronized void stopThreads() {
        if (!mInitialized) {
            return;
        }
        mInitialized = false;
        ExecutorService sendExec = mSendExecutor;
        ExecutorService exec = mExecutor;
        mSendExecutor = null;
        mExecutor = null;
        if (sendExec != null) {
            sendExec.shutdownNow();
        }
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    protected void executeOnSendThread(Runnable r) {
        ExecutorService sendExec = mSendExecutor;
        if (sendExec == null || sendExec.isShutdown()) {
            return;
        }
        try {
            sendExec.execute(r);
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "Send task rejected during shutdown");
        }
    }

    protected void executeOnMainThread(Runnable r) {
        mMainHandler.post(r);
    }

    protected Handler getMainHandler() {
        return mMainHandler;
    }
}
