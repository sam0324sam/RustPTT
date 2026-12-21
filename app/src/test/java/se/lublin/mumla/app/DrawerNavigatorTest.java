package se.lublin.mumla.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import se.lublin.mumla.channel.ChannelFragment;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.map.MapFragment;
import se.lublin.mumla.channel.ServerInfoFragment;
import se.lublin.mumla.servers.ServerListFragment;

public class DrawerNavigatorTest {

    @Test
    public void infoNeedsAConnection() {
        assertEquals(DrawerNavigator.Kind.NOT_CONNECTED,
                DrawerNavigator.resolve(DrawerAdapter.ITEM_INFO, false, true).kind);
        assertEquals(ServerInfoFragment.class,
                DrawerNavigator.resolve(DrawerAdapter.ITEM_INFO, true, true).fragmentClass);
    }

    @Test
    public void serverListsCarryTheirSource() {
        DrawerNavigator.Target presets = DrawerNavigator.resolve(DrawerAdapter.ITEM_PRESETS, false, false);
        assertEquals(ServerListFragment.class, presets.fragmentClass);
        assertEquals(MumlaDatabase.SOURCE_PRESET, presets.serverSource);
        assertEquals(MumlaDatabase.SOURCE_MANUAL,
                DrawerNavigator.resolve(DrawerAdapter.ITEM_FAVOURITES, false, false).serverSource);
    }

    @Test
    public void mapIsPhoneOnlyAndNeedsNoConnection() {
        assertEquals(MapFragment.class, DrawerNavigator.resolve(DrawerAdapter.ITEM_MAP, false, true).fragmentClass);
        assertEquals(DrawerNavigator.Kind.NONE, DrawerNavigator.resolve(DrawerAdapter.ITEM_MAP, true, false).kind);
    }

    @Test
    public void channelSettingsAndUnknown() {
        assertEquals(ChannelFragment.class, DrawerNavigator.resolve(DrawerAdapter.ITEM_SERVER, false, false).fragmentClass);
        assertEquals(DrawerNavigator.Kind.SETTINGS, DrawerNavigator.resolve(DrawerAdapter.ITEM_SETTINGS, false, false).kind);
        assertEquals(DrawerNavigator.Kind.NONE, DrawerNavigator.resolve(-42, true, true).kind);
    }
}
