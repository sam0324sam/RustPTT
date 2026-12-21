package se.lublin.mumla.channel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import se.lublin.mumla.db.UserPrefsStore;

public class LocalUserStateSaverTest {

    private static final class RecordingStore implements UserPrefsStore {
        final List<String> calls = new ArrayList<>();

        @Override public boolean isCommentSeen(String hash, byte[] commentHash) { return false; }
        @Override public void markCommentSeen(String hash, byte[] commentHash) {}
        @Override public List<Integer> getLocalMutedUsers(long serverId) { return new ArrayList<>(); }
        @Override public void addLocalMutedUser(long serverId, int userId) { calls.add("mute+" + serverId + "/" + userId); }
        @Override public void removeLocalMutedUser(long serverId, int userId) { calls.add("mute-" + serverId + "/" + userId); }
        @Override public List<Integer> getLocalIgnoredUsers(long serverId) { return new ArrayList<>(); }
        @Override public void addLocalIgnoredUser(long serverId, int userId) { calls.add("ignore+" + serverId + "/" + userId); }
        @Override public void removeLocalIgnoredUser(long serverId, int userId) { calls.add("ignore-" + serverId + "/" + userId); }
    }

    @Test
    public void onlyRegisteredUsersOnSavedServersAreRemembered() {
        assertTrue(LocalUserStateSaver.shouldSave(true, 0));
        assertFalse(LocalUserStateSaver.shouldSave(true, -1));
        assertFalse(LocalUserStateSaver.shouldSave(false, 5));
    }

    @Test
    public void writesBothFlags() {
        RecordingStore store = new RecordingStore();
        LocalUserStateSaver.save(store, 7L, 3, true, false);
        LocalUserStateSaver.save(store, 7L, 3, false, true);
        assertEquals(List.of("mute+7/3", "ignore-7/3", "mute-7/3", "ignore+7/3"), store.calls);
    }
}
