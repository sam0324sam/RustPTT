package se.lublin.mumla.servers;

import static org.junit.Assert.assertEquals;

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
    public void requestedNameIsTheServersThenTheDefaultThenUser() {
        assertEquals("小明", LoginName.requested("小明", "小華"));
        assertEquals("小華", LoginName.requested("Mumla_User", "小華"));
        assertEquals("User", LoginName.requested("", "Mumla_User"));
        assertEquals("User", LoginName.requested(null, null));
    }
}
