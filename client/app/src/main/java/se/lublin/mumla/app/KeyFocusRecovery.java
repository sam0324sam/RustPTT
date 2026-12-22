package se.lublin.mumla.app;

import android.view.KeyEvent;

/**
 * Keypad radios have no touch screen to fall back on. When a page has nothing
 * focusable (an empty server list hides its grid), focus drops to the full-screen
 * DrawerLayout, and directional focus search from a view that covers the whole
 * screen finds nothing: every arrow key goes dead and only Back works. This
 * decides when a key press should first move focus back into the page.
 */
final class KeyFocusRecovery {
    private KeyFocusRecovery() {
    }

    /**
     * @param drawerOpen whether the navigation drawer is open (it moves focus itself)
     * @param focusStuck whether nothing has focus, or only the DrawerLayout root does
     */
    static boolean shouldRecover(int keyCode, int action, boolean drawerOpen, boolean focusStuck) {
        if (action != KeyEvent.ACTION_DOWN || drawerOpen || !focusStuck) {
            return false;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                return true;
            default:
                return false;
        }
    }
}
