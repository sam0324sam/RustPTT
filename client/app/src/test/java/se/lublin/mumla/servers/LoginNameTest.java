package se.lublin.mumla.servers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LoginNameTest {

    @Test
    public void theOldDefaultNameCountsAsNotFilledIn() {
        assertEquals("", LoginName.clean("Mumla_User"));
        assertEquals("", LoginName.clean(" mumla_user "));
        assertEquals("", LoginName.clean(null));
        assertEquals("小明", LoginName.clean(" 小明 "));
        assertEquals("Mumla_User2", LoginName.clean("Mumla_User2"));
    }

    @Test
    public void requestedNameIsTheServersThenTheDefaultThenNone() {
        assertEquals("小明", LoginName.requested("小明", "小華"));
        assertEquals("小華", LoginName.requested("Mumla_User", "小華"));
        assertEquals("", LoginName.requested("", "Mumla_User"));
        assertEquals("", LoginName.requested(null, null));
    }

    @Test
    public void renamedOnlyWhenANameWasAskedForAndAnotherGiven() {
        assertTrue(LoginName.renamed("小明", "小明_2"));
        assertFalse(LoginName.renamed("小明", "小明"));
        assertFalse(LoginName.renamed("superuser", "SuperUser"));
        assertFalse("no name asked for", LoginName.renamed("", "對講機_2"));
        assertFalse(LoginName.renamed("小明", null));
    }

    @Test
    public void theSameResultIsToldOnce() {
        String told = LoginName.noticeKey("小明", "小明_2");
        assertEquals(told, LoginName.noticeKey("小明", "小明_2"));
        assertFalse(told.equals(LoginName.noticeKey("小明", "小明_3")));
        assertEquals("", LoginName.noticeKey("小明", "小明"));
    }
}
