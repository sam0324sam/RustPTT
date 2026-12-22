package se.lublin.mumla.channel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.MenuItem;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import se.lublin.humla.net.Permissions;
import se.lublin.mumla.R;

/**
 * The user menu that a user row's tap, D-pad OK, long press and more button all open: its
 * "private message" item does what tapping a user row used to do (pick the chat target).
 */
public class UserMenuTest {

    private static MenuItem item(int id) {
        return (MenuItem) Proxy.newProxyInstance(MenuItem.class.getClassLoader(),
                new Class<?>[]{MenuItem.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getItemId")) {
                        return id;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    public void privateMessagePicksTheChatTarget() {
        AtomicInteger picked = new AtomicInteger();
        UserMenu menu = new UserMenu(null, null, null, picked::incrementAndGet);
        assertTrue(menu.onMenuItemClick(item(R.id.context_private_message)));
        assertEquals(1, picked.get());
    }

    @Test
    public void ownRowAsNonAdminHasNoMenu() {
        assertFalse(UserMenu.hasVisibleItems(true, 0));
        assertFalse(UserMenu.showsPrivateMessage(true));
    }

    @Test
    public void otherRowOffersPrivateMessage() {
        assertTrue(UserMenu.hasVisibleItems(false, 0));
        assertTrue(UserMenu.showsPrivateMessage(false));
        assertFalse(UserMenu.showsMove(0, false));
    }

    @Test
    public void adminOwnRowStillHasNoItems() {
        // Move never applies to your own row and private message is hidden there, so even an
        // admin's own row has no menu.
        int admin = Permissions.Move | Permissions.MakeChannel;
        assertFalse(UserMenu.showsMove(admin, true));
        assertFalse(UserMenu.hasVisibleItems(true, admin));
    }

    @Test
    public void adminOtherRowOffersMove() {
        assertTrue(UserMenu.showsMove(Permissions.Move, false));
        assertTrue(UserMenu.hasVisibleItems(false, Permissions.Move));
    }

    @Test
    public void unknownItemsAreNotHandled() {
        AtomicInteger picked = new AtomicInteger();
        UserMenu menu = new UserMenu(null, null, null, picked::incrementAndGet);
        assertFalse(menu.onMenuItemClick(item(R.id.context_move_user + 12345)));
        assertEquals(0, picked.get());
    }
}
