package se.lublin.mumla.channel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import se.lublin.humla.model.IChannel;
import se.lublin.humla.net.Permissions;

/**
 * Pure logic for admin channel actions (move user, add/delete channel).
 * Permission ints come from the server and may carry extra flags such as
 * {@link Permissions#Cached}, so every check is a bit test.
 */
public final class ChannelAdmin {
    private static final String INDENT = "  ";

    private ChannelAdmin() {
    }

    /** Murmur's SuperUser always has registered user id 0. */
    public static final int SUPERUSER_ID = 0;

    /**
     * Murmur never answers PermissionQuery for SuperUser (it implicitly has every
     * permission), so the client would otherwise see 0 forever and hide admin items.
     */
    public static int effectivePermissions(int serverPerms, int selfUserId) {
        return selfUserId == SUPERUSER_ID ? Permissions.All : serverPerms;
    }

    /**
     * Our permissions in a channel: the root channel's come from the session (PermissionQuery
     * on channel 0), others from the channel; SuperUser always has all of them.
     */
    public static int resolvePermissions(int channelId, int sessionPerms, int channelPerms,
                                         int selfUserId) {
        int serverPerms = channelId == 0 ? sessionPerms : channelPerms;
        return effectivePermissions(serverPerms, selfUserId);
    }

    public static boolean canMoveUser(int perms, boolean isSelf) {
        return !isSelf && (perms & Permissions.Move) != 0;
    }

    public static boolean canCreateChannel(int perms) {
        return (perms & Permissions.MakeChannel) != 0;
    }

    public static boolean canDeleteChannel(int perms, int channelId) {
        return channelId != 0 && (perms & Permissions.Write) != 0;
    }

    /** Returns the trimmed name, or null when it is null or blank. */
    public static String normalizeChannelName(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Depth-first pre-order list of the tree, indented by depth. The node whose id is
     * {@code excludeId} is left out, but its children are still listed.
     */
    public static List<Entry> flatten(Node root, int excludeId) {
        List<Entry> out = new ArrayList<>();
        if (root != null) {
            flattenInto(root, 0, excludeId, out);
        }
        return out;
    }

    private static void flattenInto(Node node, int depth, int excludeId, List<Entry> out) {
        if (node.id != excludeId) {
            StringBuilder label = new StringBuilder();
            for (int i = 0; i < depth; i++) label.append(INDENT);
            label.append(node.name);
            out.add(new Entry(node.id, label.toString()));
        }
        for (Node child : node.children) {
            flattenInto(child, depth + 1, excludeId, out);
        }
    }

    /** Users in this channel plus every channel below it (all are moved when it is deleted). */
    public static int countUsersInSubtree(Node node) {
        int total = node.userCount;
        for (Node child : node.children) total += countUsersInSubtree(child);
        return total;
    }

    /** Channels below this one, at any depth (all are deleted with it). */
    public static int countSubchannels(Node node) {
        int total = 0;
        for (Node child : node.children) total += 1 + countSubchannels(child);
        return total;
    }

    /** Snapshots a live Humla channel tree into plain nodes. */
    public static Node fromChannel(IChannel channel) {
        List<Node> children = new ArrayList<>();
        List<? extends IChannel> subs = channel.getSubchannels();
        if (subs != null) {
            for (IChannel sub : subs) {
                if (sub != null) children.add(fromChannel(sub));
            }
        }
        int users = channel.getUsers() != null ? channel.getUsers().size() : 0;
        return new Node(channel.getId(), channel.getName(), users, children);
    }

    public static final class Node {
        final int id;
        final String name;
        final int userCount;
        final List<Node> children;

        public Node(int id, String name, List<Node> children) {
            this(id, name, 0, children);
        }

        public Node(int id, String name, int userCount, List<Node> children) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.userCount = userCount;
            this.children = children == null ? Collections.<Node>emptyList() : children;
        }
    }

    public static final class Entry {
        public final int id;
        public final String label;

        Entry(int id, String label) {
            this.id = id;
            this.label = label;
        }
    }
}
