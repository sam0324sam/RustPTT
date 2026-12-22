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

package se.lublin.humla;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.util.Log;

/**
 * The service's WakeLock and WifiLock, and the high-performance voice Wi-Fi boost held through
 * TX/RX plus a tail, moved out of {@link HumlaService} unchanged.
 */
final class PowerLockManager {
    private static final String TAG = HumlaService.class.getName();
    private static final long VOICE_WIFI_BOOST_HOLD_MS = 5000L;

    /** Set once by the constructor; not final only because the field runnable below reads it. */
    private HumlaService s;
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    private WifiManager.WifiLock mVoiceWifiLock;

    PowerLockManager(HumlaService service) {
        s = service;
    }

    /** Creates the locks (service onCreate). */
    void create() {
        PowerManager powerManager = (PowerManager) s.getSystemService(Context.POWER_SERVICE);
        mWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Humla:HumlaService");
        mWakeLock.setReferenceCounted(false);
        try {
            WifiManager wifiManager = (WifiManager) s.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                // Use WIFI_MODE_FULL instead of WIFI_MODE_FULL_HIGH_PERF to allow 802.11 PSM DTIM sleep
                // while keeping the Wi-Fi link active during screen-off standby (~30-60mA savings).
                mWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL, "Humla:WifiLock");
                mWifiLock.setReferenceCounted(false);
                // Secondary lock acquired only during active voice TX/RX (+5s tail) to eliminate
                // 100-300ms 802.11 PSM DTIM jitter without affecting overnight standby power.
                mVoiceWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Humla:VoiceWifiLock");
                mVoiceWifiLock.setReferenceCounted(false);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to create WifiLock", e);
        }
    }

    /** The connection is synchronized: a brief wake window and the standby WifiLock. */
    void acquireOnSynchronized() {
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            // Brief 10s wake window for initial channel join; active voice bursts manage WakeLock on-demand.
            mWakeLock.acquire(10_000L);
        }
        if (mWifiLock != null && !mWifiLock.isHeld()) {
            try {
                mWifiLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire WifiLock", e);
            }
        }
    }

    void releaseWakeLockOnDestroy() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    void releaseWifiLockOnDestroy() {
        if (mWifiLock != null && mWifiLock.isHeld()) {
            try {
                mWifiLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release WifiLock on destroy", e);
            }
        }
    }

    void releaseWakeLockOnDisconnect() {
        if (mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    void releaseWifiLockOnDisconnect() {
        if (mWifiLock != null && mWifiLock.isHeld()) {
            try {
                mWifiLock.release();
            } catch (Exception ex) {
                Log.w(TAG, "Failed to release WifiLock", ex);
            }
        }
    }

    private final Runnable mReleaseVoiceWifiBoostRunnable = new Runnable() {
        @Override
        public void run() {
            if (s.mLocalTalking || (s.mAudioHandler != null && s.mAudioHandler.isAudioOutputActive())) {
                s.mHandler.postDelayed(this, 2000L);
                return;
            }
            releaseVoiceWifiBoostNow();
        }
    };

    void acquireVoiceWifiBoost() {
        if (s.mHandler != null) {
            s.mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
        }
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            try {
                mWakeLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire WakeLock for voice", e);
            }
        }
        if (mVoiceWifiLock != null && !mVoiceWifiLock.isHeld()) {
            try {
                mVoiceWifiLock.acquire();
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire VoiceWifiLock", e);
            }
        }
    }

    void scheduleVoiceWifiBoostRelease() {
        if (s.mHandler != null && ((mVoiceWifiLock != null && mVoiceWifiLock.isHeld())
                || (mWakeLock != null && mWakeLock.isHeld()))) {
            s.mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
            s.mHandler.postDelayed(mReleaseVoiceWifiBoostRunnable, VOICE_WIFI_BOOST_HOLD_MS);
        }
    }

    void releaseVoiceWifiBoostNow() {
        if (s.mHandler != null) {
            s.mHandler.removeCallbacks(mReleaseVoiceWifiBoostRunnable);
        }
        if (mVoiceWifiLock != null && mVoiceWifiLock.isHeld()) {
            try {
                mVoiceWifiLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release VoiceWifiLock", e);
            }
        }
        if (mWakeLock != null && mWakeLock.isHeld()) {
            try {
                mWakeLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Failed to release WakeLock", e);
            }
        }
    }
}
