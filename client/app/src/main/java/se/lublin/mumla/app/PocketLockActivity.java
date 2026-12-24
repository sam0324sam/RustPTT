package se.lublin.mumla.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import se.lublin.mumla.telemetry.TelemetryStore;
import se.lublin.mumla.service.PocketLockState;
import se.lublin.mumla.telemetry.TelemetryCodes;

/**
 * 口袋純淨防誤觸鎖定層：
 * - 關閉畫面顯示 (全螢幕純黑沉浸，允許系統自然滅屏休眠省電)
 * - 100% 阻擋吞噬正面按鍵與側鍵洩漏，所有手勢交由 {@link PocketLockKeyController} 處理：
 *   - 長按音量+ (≥600ms)：語音報時
 *   - 連點音量+ 2下：音量 +1 並語音報出目前音量數字
 *   - 連點音量- 2下：音量 -1 並語音報出目前音量數字（0 時走獨立聲道報「零」）
 *   - 乾淨快速連按方向鍵下鍵 5 下（中途按到其他鍵即歸零）：解鎖退出
 */
public class PocketLockActivity extends Activity {
    private static final String TAG = "PocketLockActivity";
    private static final long UNLOCK_GRACE_WINDOW_MS = 900L;
    private static final long CLOSE_DIALOGS_THROTTLE_MS = 400L;
    /** The shortest the G393 firmware accepts. */
    private static final long SCREEN_TIMEOUT_MS = 10_000L;
    /** The G393 needs 1.1 s to light its screen; before that the layout changes nothing. */
    private static final long RENEW_TIMEOUT_DELAY_MS = 3000;
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private static volatile PocketLockActivity sInstance;
    private static volatile long sUnlockFinishElapsedMs = -UNLOCK_GRACE_WINDOW_MS;

    private long mLastCloseDialogsElapsedMs = -CLOSE_DIALOGS_THROTTLE_MS;
    private PowerManager.WakeLock mFocusWakeLock;
    private PocketLockKeyController mKeyController;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private volatile boolean mIsUnlocking = false;
    private final Runnable mFinishRunnable = new Runnable() {
        @Override
        public void run() {
            Log.i(TAG, "Unlocking transition complete. Finishing PocketLockActivity.");
            sUnlockFinishElapsedMs = SystemClock.elapsedRealtime();
            finish();
            overridePendingTransition(0, 0);
            if (sInstance == PocketLockActivity.this) {
                sInstance = null;
            }
            PocketLockState.detach(mScreen);
        }
    };

    /** What the service forwards from the hardware keys while this screen is up. */
    private final PocketLockState.Screen mScreen = new PocketLockState.Screen() {
        private boolean accepting() {
            return !isFinishing() && !mIsUnlocking && mKeyController != null;
        }

        @Override
        public boolean isActive() {
            return !isFinishing();
        }

        @Override
        public void onVolumeUpEvent(boolean isDown) {
            if (accepting()) {
                mKeyController.onVolumeUpEvent(isDown, 0);
            }
        }

        @Override
        public void onVolumeDownPress() {
            if (accepting()) {
                // 短暫喚醒視窗搶回焦點，吃掉 ROM 放開時注入的合成音量下鍵 (25) 不外洩給系統 AudioService
                // 劇院模式下韌體不會點亮，也就不會注入，所以不點亮
                if (!isScreenKeptDark()) {
                    acquireWakeFocus(2500L);
                }
                mKeyController.onVolumeDownPress(false);
            }
        }

        @Override
        public void onVolumeDownRelease() {
            if (accepting()) {
                mKeyController.onVolumeDownRelease();
            }
        }

        @Override
        public void onDpadDownPress(long pressUptimeMs) {
            if (accepting()) {
                mKeyController.onDpadDownPress(0, pressUptimeMs);
            }
        }

        @Override
        public void onDpadDownRelease(long pressUptimeMs, long releaseUptimeMs) {
            if (accepting()) {
                mKeyController.onDpadDownRelease(pressUptimeMs, releaseUptimeMs);
            }
        }

        @Override
        public void onOtherKeyPress(int keyCode) {
            if (accepting()) {
                mKeyController.onOtherKeyPress(keyCode);
            }
        }
    };

    private static boolean isScreenKeptDark() {
        PocketLockState.Actions service = PocketLockState.actions();
        return service != null && service.isScreenKeptDark();
    }

    public static boolean isLocked() {
        PocketLockActivity instance = sInstance;
        return instance != null && !instance.isFinishing();
    }

    public static boolean isLockedOrRecentlyUnlocked() {
        if (isLocked()) {
            return true;
        }
        long unlockElapsed = sUnlockFinishElapsedMs;
        return unlockElapsed > 0 && (SystemClock.elapsedRealtime() - unlockElapsed < UNLOCK_GRACE_WINDOW_MS);
    }

    public static void dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            sMainHandler.post(PocketLockActivity::dismiss);
            return;
        }
        PocketLockActivity instance = sInstance;
        if (instance != null && !instance.isFinishing()) {
            sUnlockFinishElapsedMs = SystemClock.elapsedRealtime();
            instance.finish();
            sInstance = null;
            PocketLockState.detach(instance.mScreen);
        }
    }

    /** Installed by the app so the service can show the lock screen without knowing this class. */
    public static void show(Context context) {
        Intent lockIntent = new Intent(context, PocketLockActivity.class);
        lockIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        context.startActivity(lockIntent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sInstance = this;
        PocketLockState.attach(mScreen);

        mKeyController = new PocketLockKeyController(new PocketLockKeyController.Callback() {
            @Override
            public void onAnnounceTime() {
                PocketLockState.Actions service = PocketLockState.actions();
                if (service != null) {
                    service.announceTime();
                } else {
                    // Announcing lives in the service, so there is nobody to forward to.
                    Log.w(TAG, "Announce time ignored: service not running");
                }
            }

            @Override
            public void onVolumeStep(int delta) {
                PocketLockState.Actions service = PocketLockState.actions();
                if (service != null) {
                    service.adjustVolume(delta);
                }
            }

            @Override
            public void onReplay() {
                PocketLockState.Actions service = PocketLockState.actions();
                if (service != null) {
                    service.replayLastTalk();
                }
            }

            @Override
            public void onUnlock() {
                unlockAndFinish(PocketLockState.actions());
            }

            @Override
            public void onUnlockProgress() {
                PocketLockState.Actions service = PocketLockState.actions();
                if (service != null) {
                    service.playUnlockProgress();
                }
            }

            @Override
            public void onUnlockBroken() {
                PocketLockState.Actions service = PocketLockState.actions();
                if (service != null) {
                    service.playUnlockBroken();
                }
            }
        });

        // 綁定音量控制串流，防止音量鍵彈出系統面板或發出系統音效
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        // 全螢幕沉浸式純黑，不常駐 FLAG_KEEP_SCREEN_ON 以允許系統自然滅屏休眠省電
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window win = getWindow();
        win.addFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN |
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        );
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
        }

        WindowManager.LayoutParams lp = win.getAttributes();
        lp.screenBrightness = 0.01f;
        shortenScreenTimeout(lp, SCREEN_TIMEOUT_MS);
        win.setAttributes(lp);

        View blackView = new View(this);
        blackView.setBackgroundColor(Color.BLACK);
        blackView.setFocusable(true);
        blackView.setFocusableInTouchMode(true);
        blackView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LOW_PROFILE
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );
        setContentView(blackView);
        blackView.requestFocus();

        Log.i(TAG, "PocketLockActivity active (Display Blackout, Sleep Power-Save Enabled & Decoupled KeyController)");
    }

    /**
     * The screen goes off after 10 s here, not after the system's 30 s. There is no public API for
     * a single window; where the field is missing or blocked, the system timeout stays.
     */
    private static void shortenScreenTimeout(WindowManager.LayoutParams lp, long timeoutMs) {
        try {
            WindowManager.LayoutParams.class.getField("userActivityTimeout").setLong(lp, timeoutMs);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.i(TAG, "No screen timeout of its own: " + e);
        }
    }

    @SuppressWarnings("deprecation")
    private void acquireWakeFocus(long timeoutMs) {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (mFocusWakeLock == null) {
                    mFocusWakeLock = pm.newWakeLock(
                            PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                            "Mumla:PocketLockFocus"
                    );
                    mFocusWakeLock.setReferenceCounted(false);
                }
                mFocusWakeLock.acquire(timeoutMs);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire PocketLock WakeLock", e);
            TelemetryStore.getInstance(this).recordEvent(TelemetryCodes.UI_POCKET_LOCK_WAKELOCK, 1, 0);
        }
    }

    private void releaseWakeFocus() {
        if (mFocusWakeLock != null) {
            try {
                if (mFocusWakeLock.isHeld()) {
                    mFocusWakeLock.release();
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to release PocketLock WakeLock", e);
                TelemetryStore.getInstance(this).recordEvent(TelemetryCodes.UI_POCKET_LOCK_WAKELOCK, 2, 0);
            }
            mFocusWakeLock = null;
        }
    }

    /**
     * Android drops the window's timeout while the screen is off, and takes it up again only at a
     * later layout with the window on show. Nothing moves on a black screen, so ask for one: the
     * changed value is what makes it a layout.
     */
    private final Runnable mRenewScreenTimeout = new Runnable() {
        @Override
        public void run() {
            mTimeoutToggle = !mTimeoutToggle;
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            shortenScreenTimeout(lp, SCREEN_TIMEOUT_MS + (mTimeoutToggle ? 1 : 0));
            getWindow().setAttributes(lp);
        }
    };
    private boolean mTimeoutToggle;

    @Override
    protected void onResume() {
        super.onResume();
        mHandler.removeCallbacks(mRenewScreenTimeout);
        mHandler.postDelayed(mRenewScreenTimeout, RENEW_TIMEOUT_DELAY_MS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && isLocked() && !mIsUnlocking) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isInteractive()) {
                closeSystemDialogsThrottled();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void closeSystemDialogsThrottled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - mLastCloseDialogsElapsedMs >= CLOSE_DIALOGS_THROTTLE_MS) {
            mLastCloseDialogsElapsedMs = now;
            try {
                sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
            } catch (Exception e) {
                Log.w(TAG, "ACTION_CLOSE_SYSTEM_DIALOGS failed", e);
            }
        }
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        // 解鎖過渡期間徹底吞噬所有按鍵與放開事件，防止多按或放開事件洩漏給底層 MumlaActivity
        if (mIsUnlocking) {
            sUnlockFinishElapsedMs = SystemClock.elapsedRealtime();
            if (action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                mHandler.removeCallbacks(mFinishRunnable);
                mHandler.postDelayed(mFinishRunnable, 380);
            }
            return true;
        }

        // 1. 實體「F4 / 音量下鍵」(134)：連點 2 下減音量、長按重播上一句
        if (keyCode == KeyEvent.KEYCODE_F4) {
            if (action == KeyEvent.ACTION_DOWN) {
                mKeyController.onVolumeDownPress(event.getRepeatCount() > 0);
            } else if (action == KeyEvent.ACTION_UP) {
                mKeyController.onVolumeDownRelease();
            }
            return true;
        }

        // 吞噬放開時 ROM 注入的合成音量下鍵 (KEYCODE_VOLUME_DOWN 25)，不重置任何連點計數、不改系統音量
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return true;
        }

        // 2. 音量鍵+ (KEYCODE_VOLUME_UP 24)：長按報時、連點 2 下加音量
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (action == KeyEvent.ACTION_DOWN) {
                mKeyController.onVolumeUpEvent(true, event.getRepeatCount());
            } else if (action == KeyEvent.ACTION_UP) {
                mKeyController.onVolumeUpEvent(false, event.getRepeatCount());
            }
            return true;
        }

        // 3. 方向鍵下鍵 (KEYCODE_DPAD_DOWN 20)：乾淨快速連按 5 下解鎖
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (action == KeyEvent.ACTION_DOWN) {
                mKeyController.onDpadDownPress(event.getRepeatCount(), event.getEventTime());
            }
            return true;
        }

        // 4. 返回鍵 (KEYCODE_BACK 4)：防系統關機選單並重置解鎖計數
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            closeSystemDialogsThrottled();
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                mKeyController.onOtherKeyPress(keyCode);
            }
            return true;
        }

        // 5. 其餘所有正面按鍵：徹底吞噬，並立即重置方向鍵下鍵的 5 連按計數
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            mKeyController.onOtherKeyPress(keyCode);
        }
        return true;
    }

    private void unlockAndFinish(PocketLockState.Actions service) {
        if (mIsUnlocking) return;
        mIsUnlocking = true;
        sUnlockFinishElapsedMs = SystemClock.elapsedRealtime();
        Log.i(TAG, "Unlocked by 5 clean DPAD_DOWN clicks! Playing ACK and buffering release event.");

        if (service != null) {
            service.onUnlocking();
            service.playUnlockAck();
        }
        acquireWakeFocus(2000L); // 解鎖才點亮螢幕

        mHandler.removeCallbacks(mFinishRunnable);
        mHandler.postDelayed(mFinishRunnable, 500);
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        // 嚴禁返回鍵退出
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacksAndMessages(null);
        if (mKeyController != null) {
            mKeyController.destroy();
            mKeyController = null;
        }
        releaseWakeFocus();
        if (sInstance == this) {
            sInstance = null;
        }
        PocketLockState.detach(mScreen);
        super.onDestroy();
    }
}
