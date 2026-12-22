package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

public class HardwareKeyRouterTest {
    private static final int PTT = 142;  // a side key that is not a navigation key

    private static final class FakeHost implements HardwareKeyRouter.Host {
        boolean locked;
        boolean drawerOpen;
        boolean drawerListFocused;
        boolean focusStuck;
        boolean recoverable = true;
        boolean bound = true;
        Integer ptt = PTT;
        int activity, closed, drawerFocused, recovered, down, up;

        @Override public void notifyUserActivity() { activity++; }
        @Override public boolean isPocketLockedOrRecentlyUnlocked() { return locked; }
        @Override public boolean isDrawerOpen() { return drawerOpen; }
        @Override public void closeDrawer() { closed++; }
        @Override public boolean drawerListHasFocus() { return drawerListFocused; }
        @Override public void focusFirstDrawerItem() { drawerFocused++; }
        @Override public boolean isFocusStuck() { return focusStuck; }
        @Override public boolean recoverPageFocus() { recovered++; return recoverable; }
        @Override public Integer pttKeyCode() { return ptt; }
        @Override public boolean canTalk() { return bound; }
        @Override public void onTalkKeyDown() { down++; }
        @Override public void onTalkKeyUp() { up++; }
    }

    @Test
    public void pocketLockSwallowsItsKeysOnly() {
        FakeHost h = new FakeHost();
        h.locked = true;
        HardwareKeyRouter r = new HardwareKeyRouter(h);
        for (int code : new int[]{KeyEvent.KEYCODE_F4, KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_DOWN}) {
            assertTrue(r.dispatch(code, KeyEvent.ACTION_DOWN));
        }
        assertFalse(r.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN));
        assertEquals(5, h.activity);
    }

    @Test
    public void pocketLockKeysAreTheNamedOnes() {
        // The old code also compared raw numbers: they are the same keys.
        assertTrue(HardwareKeyRouter.isPocketLockKey(134));
        assertTrue(HardwareKeyRouter.isPocketLockKey(25));
        assertTrue(HardwareKeyRouter.isPocketLockKey(24));
        assertTrue(HardwareKeyRouter.isPocketLockKey(20));
        assertFalse(HardwareKeyRouter.isPocketLockKey(KeyEvent.KEYCODE_DPAD_UP));
    }

    @Test
    public void openDrawerClosesOnLeftAndTakesFocus() {
        FakeHost h = new FakeHost();
        h.drawerOpen = true;
        HardwareKeyRouter r = new HardwareKeyRouter(h);
        assertTrue(r.dispatch(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.ACTION_DOWN));
        assertEquals(1, h.closed);
        r.dispatch(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN);
        assertEquals(1, h.drawerFocused);
        h.drawerListFocused = true;
        r.dispatch(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN);
        assertEquals(1, h.drawerFocused);
    }

    @Test
    public void lostFocusIsRecoveredExceptForThePttKey() {
        FakeHost h = new FakeHost();
        h.focusStuck = true;
        HardwareKeyRouter r = new HardwareKeyRouter(h);
        assertTrue(r.dispatch(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN));
        assertFalse(r.dispatch(PTT, KeyEvent.ACTION_DOWN));
        assertEquals(1, h.recovered);
    }

    @Test
    public void pttKeyIsForwardedWhenBound() {
        FakeHost h = new FakeHost();
        HardwareKeyRouter r = new HardwareKeyRouter(h);
        assertTrue(r.onKeyDown(PTT, 0));
        assertTrue(r.onKeyUp(PTT));
        assertFalse(r.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, 0));
        assertEquals(1, h.down);
        assertEquals(1, h.up);
        h.bound = false;
        assertFalse(r.onKeyDown(PTT, 0));
        assertFalse(r.onKeyUp(PTT));
        assertEquals(1, h.down);
    }
}
