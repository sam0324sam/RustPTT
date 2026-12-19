package se.lublin.mumla.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

public class KeyFocusRecoveryTest {

    @Test
    public void dpadPressWithFocusStuckOnRootRecovers() {
        for (int code : new int[]{
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER}) {
            assertTrue("key " + code,
                    KeyFocusRecovery.shouldRecover(code, KeyEvent.ACTION_DOWN, false, true));
        }
    }

    @Test
    public void focusOnARealViewIsLeftAlone() {
        assertFalse(KeyFocusRecovery.shouldRecover(
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, false, false));
    }

    @Test
    public void openDrawerKeepsItsOwnKeyHandling() {
        assertFalse(KeyFocusRecovery.shouldRecover(
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, true, true));
    }

    @Test
    public void onlyKeyDownTriggersRecovery() {
        assertFalse(KeyFocusRecovery.shouldRecover(
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_UP, false, true));
    }

    @Test
    public void nonNavigationKeysAreNotTouched() {
        // Back must still leave the page; PTT and volume keys have their own handlers.
        for (int code : new int[]{
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_F4, 134}) {
            assertFalse("key " + code,
                    KeyFocusRecovery.shouldRecover(code, KeyEvent.ACTION_DOWN, false, true));
        }
    }
}
