package se.lublin.mumla.channel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import se.lublin.humla.net.Permissions;

public class ChannelAdminTest {

    @Test
    public void superUserGetsAllPermissionsBecauseMurmurNeverSendsThem() {
        // Murmur skips PermissionQuery replies for SuperUser (user id 0), so perms stay 0.
        int perms = ChannelAdmin.effectivePermissions(0, 0);
        assertTrue(ChannelAdmin.canCreateChannel(perms));
        assertTrue(ChannelAdmin.canDeleteChannel(perms, 5));
        assertTrue(ChannelAdmin.canMoveUser(perms, false));
    }

    @Test
    public void otherUsersKeepServerPermissions() {
        assertEquals(0, ChannelAdmin.effectivePermissions(0, 7));
        assertEquals(0, ChannelAdmin.effectivePermissions(0, -1)); // unregistered
        assertEquals(Permissions.Move, ChannelAdmin.effectivePermissions(Permissions.Move, 7));
    }

    @Test
    public void rootChannelUsesSessionPermissionsOthersTheChannels() {
        assertEquals(Permissions.MakeChannel,
                ChannelAdmin.resolvePermissions(0, Permissions.MakeChannel, Permissions.Write, 7));
        assertEquals(Permissions.Write,
                ChannelAdmin.resolvePermissions(3, Permissions.MakeChannel, Permissions.Write, 7));
    }

    @Test
    public void resolvedPermissionsAreAllForSuperUserAndZeroWhenUnknown() {
        assertEquals(Permissions.All, ChannelAdmin.resolvePermissions(3, 0, 0, ChannelAdmin.SUPERUSER_ID));
        assertEquals(Permissions.All, ChannelAdmin.resolvePermissions(0, 0, 0, ChannelAdmin.SUPERUSER_ID));
        assertEquals(0, ChannelAdmin.resolvePermissions(3, Permissions.Write, 0, -1));
    }

    @Test
    public void moveRequiresMoveBitAndNotSelf() {
        assertTrue(ChannelAdmin.canMoveUser(Permissions.Move | Permissions.Cached, false));
        assertFalse(ChannelAdmin.canMoveUser(Permissions.Move, true));
        assertFalse(ChannelAdmin.canMoveUser(Permissions.Enter | Permissions.Speak, false));
        assertFalse(ChannelAdmin.canMoveUser(0, false));
    }

    @Test
    public void createRequiresMakeChannel() {
        assertTrue(ChannelAdmin.canCreateChannel(Permissions.MakeChannel));
        assertTrue(ChannelAdmin.canCreateChannel(Permissions.MakeChannel | Permissions.Cached));
        assertFalse(ChannelAdmin.canCreateChannel(Permissions.MakeTempChannel));
        assertFalse(ChannelAdmin.canCreateChannel(0));
    }

    @Test
    public void deleteRequiresWriteAndNotRoot() {
        assertTrue(ChannelAdmin.canDeleteChannel(Permissions.Write, 3));
        assertFalse(ChannelAdmin.canDeleteChannel(Permissions.All, 0));
        assertFalse(ChannelAdmin.canDeleteChannel(Permissions.MakeChannel, 3));
    }

    @Test
    public void normalizeName() {
        assertEquals("A隊", ChannelAdmin.normalizeChannelName("  A隊 "));
        assertNull(ChannelAdmin.normalizeChannelName("   "));
        assertNull(ChannelAdmin.normalizeChannelName(""));
        assertNull(ChannelAdmin.normalizeChannelName(null));
    }

    @Test
    public void flattenIndentsAndExcludes() {
        ChannelAdmin.Node a1 = new ChannelAdmin.Node(3, "A1", Collections.<ChannelAdmin.Node>emptyList());
        ChannelAdmin.Node a = new ChannelAdmin.Node(1, "A", Collections.singletonList(a1));
        ChannelAdmin.Node b = new ChannelAdmin.Node(2, "B", Collections.<ChannelAdmin.Node>emptyList());
        ChannelAdmin.Node root = new ChannelAdmin.Node(0, "Root", Arrays.asList(a, b));

        List<ChannelAdmin.Entry> entries = ChannelAdmin.flatten(root, 1);

        List<Integer> ids = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (ChannelAdmin.Entry e : entries) {
            ids.add(e.id);
            labels.add(e.label);
        }
        assertEquals(Arrays.asList(0, 3, 2), ids);
        assertEquals(Arrays.asList("Root", "    A1", "  B"), labels);
    }

    @Test
    public void deleteImpactCountsWholeSubtree() {
        // A(0 users) -> [A1(5 users) -> [A1x(2 users)], A2(1 user)]
        ChannelAdmin.Node a1x = new ChannelAdmin.Node(4, "A1x", 2, Collections.<ChannelAdmin.Node>emptyList());
        ChannelAdmin.Node a1 = new ChannelAdmin.Node(3, "A1", 5, Collections.singletonList(a1x));
        ChannelAdmin.Node a2 = new ChannelAdmin.Node(5, "A2", 1, Collections.<ChannelAdmin.Node>emptyList());
        ChannelAdmin.Node a = new ChannelAdmin.Node(1, "A", 0, Arrays.asList(a1, a2));

        assertEquals(8, ChannelAdmin.countUsersInSubtree(a));
        assertEquals(3, ChannelAdmin.countSubchannels(a));
        assertEquals(0, ChannelAdmin.countSubchannels(a2));
        assertEquals(1, ChannelAdmin.countUsersInSubtree(a2));
    }

    @Test
    public void flattenWithoutExclusionListsAll() {
        ChannelAdmin.Node root = new ChannelAdmin.Node(0, "Root", Collections.<ChannelAdmin.Node>emptyList());
        List<ChannelAdmin.Entry> entries = ChannelAdmin.flatten(root, -1);
        assertEquals(1, entries.size());
        assertEquals("Root", entries.get(0).label);
    }
}
