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

package se.lublin.mumla.service;

import android.os.SystemClock;

/**
 * The walkie-talkie top hardware LED, moved out of {@link MumlaService} unchanged: the state
 * priority (busy, TX, RX, disconnected, low battery, idle), the busy flash, the resync timer
 * and the final LED_OFF. It reads the talk, floor and connection state from the service.
 */
final class HardwareLedController {
    /** Set once by the constructor; not final only because the field lambda below reads it. */
    private MumlaService s;

    private static final long LED_BUSY_FLASH_MS = 500L;
    static final long LED_KEY_RESYNC_MS = 80L;
    private volatile boolean mLowBatteryLedActive = false;
    private volatile long mLedBusyUntilMs = 0L;
    private final Runnable mLedResyncRunnable = () -> updateHardwareLed(true);
    /** Set once by onDestroy after its last LED write; no LED write or resync may follow. */
    private volatile boolean mLedShutdown = false;
    private final Object mLedLock = new Object();

    HardwareLedController(MumlaService service) {
        s = service;
    }

    /**
     * Synchronizes the walkie-talkie top hardware LED via Rust sysfs controller using
     * international two-way radio (DMR/LMR/PoC) conventions.
     */
    void updateHardwareLed(boolean force) {
        long now = SystemClock.elapsedRealtime();
        int state;
        if (now < mLedBusyUntilMs) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_BUSY_ERROR;
        } else if (s.mPtt.isPendingPermitTx() || s.mPtt.isNearTimeLimit()) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_TX_NOTICE;
        } else if (s.isTalking()) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_TX_TALKING;
        } else if (!s.mActiveRemoteSpeakers.isEmpty()) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_RX_RECEIVING;
        } else if (!s.isConnected()) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_DISCONNECTED;
        } else if (mLowBatteryLedActive) {
            state = se.lublin.humla.audio.HardwareLedNative.LED_LOW_BATTERY_IDLE;
        } else {
            state = se.lublin.humla.audio.HardwareLedNative.LED_IDLE_CONNECTED;
        }
        synchronized (mLedLock) {
            if (mLedShutdown) {
                return; // the service is gone: LED_OFF must stay
            }
            se.lublin.humla.audio.HardwareLedNative.setHardwareLedState(state, force);
        }
    }

    void triggerBusyLed() {
        mLedBusyUntilMs = SystemClock.elapsedRealtime() + LED_BUSY_FLASH_MS;
        updateHardwareLed(true);
        scheduleHardwareLedResync(LED_BUSY_FLASH_MS + 20L);
    }

    void scheduleHardwareLedResync(long delayMs) {
        if (s.mUiHandler != null && !mLedShutdown) {
            s.mUiHandler.removeCallbacks(mLedResyncRunnable);
            s.mUiHandler.postDelayed(mLedResyncRunnable, delayMs);
        }
    }

    void onLowBatteryLed(boolean lowBatt) {
        if (lowBatt != mLowBatteryLedActive) {
            mLowBatteryLedActive = lowBatt;
            updateHardwareLed(false);
        }
    }

    /** The final LED_OFF (service onDestroy); no LED write or resync may follow it. */
    void shutdown() {
        synchronized (mLedLock) {
            mLedShutdown = true;
            se.lublin.humla.audio.HardwareLedNative.setHardwareLedState(
                    se.lublin.humla.audio.HardwareLedNative.LED_OFF, true);
        }
        if (s.mUiHandler != null) {
            s.mUiHandler.removeCallbacks(mLedResyncRunnable);
        }
    }
}
