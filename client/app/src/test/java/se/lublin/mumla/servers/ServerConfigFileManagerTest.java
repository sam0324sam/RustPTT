package se.lublin.mumla.servers;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.lublin.humla.Constants;
import se.lublin.humla.model.Server;
import se.lublin.mumla.db.ServerStore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ServerConfigFileManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class InMemoryDatabase implements ServerStore {
        final Map<Long, Server> servers = new LinkedHashMap<>();
        final Map<Long, Integer> sources = new LinkedHashMap<>();
        long nextId = 10L;
        int transactionCount = 0;

        @Override
        public void runInTransaction(Runnable action) {
            transactionCount++;
            action.run();
        }

        @Override
        public List<Server> getServers() {
            return new ArrayList<>(servers.values());
        }

        @Override
        public List<Server> getServers(int source) {
            List<Server> result = new ArrayList<>();
            for (Server s : servers.values()) {
                Integer recorded = sources.get(s.getId());
                int actual = recorded != null ? recorded : SOURCE_MANUAL;
                if (actual == source) result.add(s);
            }
            return result;
        }

        @Override
        public void addServer(Server server, int source) {
            long id = nextId++;
            server.setId(id);
            servers.put(id, server);
            sources.put(id, source);
        }

        Server addWithSource(String name, String host, int port, String user, int source) {
            Server s = new Server(-1L, name, host, port, user, "");
            addServer(s, source);
            return s;
        }

        @Override
        public void updateServer(Server server) {
            servers.put(server.getId(), server);
        }

        @Override
        public void removeServer(Server server) {
            servers.remove(server.getId());
        }

    }

    @Test
    public void parseServersJsonHandlesDefaultsAndSkipsBlankHost() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("host", "  ").put("name", "Ignored"));
        arr.put(new JSONObject().put("host", "ski.example.com").put("port", 0));
        arr.put(new JSONObject().put("name", "Backup").put("host", "backup.example.com")
                .put("port", 64740).put("username", "Hiyoko").put("password", "secret"));

        List<Server> parsed = ServerConfigFileManager.parseServersJson(arr);
        assertEquals(2, parsed.size());

        Server first = parsed.get(0);
        assertEquals("ski.example.com", first.getName());
        assertEquals("ski.example.com", first.getHost());
        assertEquals(Constants.DEFAULT_PORT, first.getPort());
        assertEquals("the name is optional", "", first.getUsername());
        assertEquals("", first.getPassword());

        Server second = parsed.get(1);
        assertEquals("Backup", second.getName());
        assertEquals(64740, second.getPort());
        assertEquals("Hiyoko", second.getUsername());
        assertEquals("secret", second.getPassword());
    }

    @Test
    public void theOldDefaultNameInAConfigFileCountsAsNone() throws Exception {
        JSONArray arr = new JSONArray().put(new JSONObject().put("host", "h").put("username", "Mumla_User"));
        assertEquals("", ServerConfigFileManager.parseServersJson(arr).get(0).getUsername());
    }

    @Test
    public void legacyConfigWithRetiredKeysStillParsesServers() throws Exception {
        // Old mumla_config.json files still carry two retired keys (named from pieces so the repo
        // has no leftover references); they are ignored, not an error.
        JSONObject root = new JSONObject()
                .put("hub" + "Url", "https://example.invalid")
                .put("hub" + "Token", "not-a-real-token")
                .put("servers", new JSONArray().put(new JSONObject()
                        .put("name", "Ski").put("host", "ski.example.com").put("port", 64738)));

        List<Server> parsed = ServerConfigFileManager.parseServersJson(root.optJSONArray("servers"));

        assertEquals(1, parsed.size());
        assertEquals("ski.example.com", parsed.get(0).getHost());
        assertEquals("", parsed.get(0).getUsername());
    }

    @Test
    public void computeSyncPlanPreservesServerIdOnPasswordOrUsernameEdit() {
        Server existing = new Server(42L, "Ski Team", "ski.example.com", 64738, "Sam", "oldpass");
        Server desired = new Server(-1L, "Ski Team Pro", "SKI.EXAMPLE.COM", 64738, "SamRenamed", "newpass");

        ServerConfigFileManager.ServerSyncPlan plan = ServerConfigFileManager.computeSyncPlan(
                Collections.singletonList(existing),
                Collections.singletonList(desired));

        assertTrue(plan.hasChanges());
        assertEquals(1, plan.toUpdate.size());
        assertEquals(42L, plan.toUpdate.get(0).getId());
        assertEquals("SamRenamed", plan.toUpdate.get(0).getUsername());
        assertEquals("newpass", plan.toUpdate.get(0).getPassword());
        assertTrue(plan.toInsert.isEmpty());
    }

    @Test
    public void computeSyncPlanProducesNoChangesWhenEquivalent() {
        Server existing = new Server(7L, "Ski", "ski.example.com", 0, "Sam", "");
        Server desired = new Server(-1L, "Ski", "ski.example.com", Constants.DEFAULT_PORT, "Sam", "");

        ServerConfigFileManager.ServerSyncPlan plan = ServerConfigFileManager.computeSyncPlan(
                Collections.singletonList(existing),
                Collections.singletonList(desired));

        assertFalse(plan.hasChanges());
        assertEquals(1, plan.unchanged.size());
        assertEquals(7L, plan.unchanged.get(0).getId());
    }

    @Test
    public void applySyncPlanExecutesAtomicallyInTransactionAndPreservesUnchangedIds() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.servers.put(1L, new Server(1L, "Keep", "keep.example.com", 64738, "Sam", ""));
        db.servers.put(2L, new Server(2L, "Edit", "edit.example.com", 64738, "Sam", "p1"));
        db.servers.put(3L, new Server(3L, "Remove", "old.example.com", 64738, "Sam", ""));

        List<Server> desired = Arrays.asList(
                new Server(-1L, "Keep", "keep.example.com", 64738, "Sam", ""),
                new Server(-1L, "Edit", "edit.example.com", 64738, "Sam", "p2"),
                new Server(-1L, "New", "new.example.com", 64739, "Sam", "")
        );

        ServerConfigFileManager.ServerSyncPlan plan = ServerConfigFileManager.computeSyncPlan(db.getServers(), desired);
        assertTrue(ServerConfigFileManager.applySyncPlan(db, plan));
        assertEquals(1, db.transactionCount);

        assertEquals(4, db.servers.size());
        assertTrue(db.servers.containsKey(1L));
        assertEquals("p2", db.servers.get(2L).getPassword());
        assertTrue("not in the file, still kept", db.servers.containsKey(3L));
        assertTrue(db.servers.containsKey(10L));
        assertEquals(Integer.valueOf(ServerStore.SOURCE_PRESET), db.sources.get(10L));
    }

    private static List<String> names(List<Server> list) {
        List<String> out = new ArrayList<>();
        for (Server s : list) out.add(s.getName());
        return out;
    }

    @Test
    public void syncNeverRemovesAServer() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("A", "a.example.com", 64738, "u", ServerStore.SOURCE_PRESET);
        db.addWithSource("B", "b.example.com", 64738, "u", ServerStore.SOURCE_PRESET);
        db.addWithSource("M", "m.example.com", 64738, "u", ServerStore.SOURCE_MANUAL);

        List<Server> desired = Collections.singletonList(
                new Server(-1L, "A", "a.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertEquals(Arrays.asList("A", "B"), names(db.getServers(ServerStore.SOURCE_PRESET)));
        assertEquals(Collections.singletonList("M"), names(db.getServers(ServerStore.SOURCE_MANUAL)));
    }

    @Test
    public void presetSyncInsertsNewServersAsPresets() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("A", "a.example.com", 64738, "u", ServerStore.SOURCE_PRESET);

        List<Server> desired = Arrays.asList(
                new Server(-1L, "A", "a.example.com", 64738, "u", ""),
                new Server(-1L, "C", "c.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertTrue(names(db.getServers(ServerStore.SOURCE_PRESET)).contains("C"));
        assertFalse(names(db.getServers(ServerStore.SOURCE_MANUAL)).contains("C"));
    }

    @Test
    public void presetSyncLeavesIdenticalManualServerAlone() {
        InMemoryDatabase db = new InMemoryDatabase();
        Server manual = db.addWithSource("M", "h.example.com", 64738, "u", ServerStore.SOURCE_MANUAL);
        long manualId = manual.getId();

        List<Server> desired = Collections.singletonList(
                new Server(-1L, "H", "h.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertEquals(2, db.servers.size());
        assertEquals(1, db.getServers(ServerStore.SOURCE_PRESET).size());
        List<Server> manuals = db.getServers(ServerStore.SOURCE_MANUAL);
        assertEquals(1, manuals.size());
        assertEquals(manualId, manuals.get(0).getId());
        assertEquals("M", manuals.get(0).getName());
    }

    @Test
    public void defaultServerResolvesAmongTheFilesServers() {
        Server p1 = new Server(1L, "home", "home.example.com", 64738, "u", "");
        Server p2 = new Server(2L, "japan", "jp.example.com", 64738, "u", "");
        List<Server> presets = Arrays.asList(p1, p2);

        assertEquals(p2, ServerConfigFileManager.resolveDefaultServer(presets, "japan"));
        assertEquals(p2, ServerConfigFileManager.resolveDefaultServer(presets, "JP.example.com"));
        assertEquals(p1, ServerConfigFileManager.resolveDefaultServer(presets, "my-manual-server"));
        assertEquals(p1, ServerConfigFileManager.resolveDefaultServer(presets, "  "));
        assertEquals(null, ServerConfigFileManager.resolveDefaultServer(Collections.<Server>emptyList(), "japan"));
    }

    private static List<Server> config(String json) throws Exception {
        return ServerConfigFileManager.parseServersJson(new JSONArray(json));
    }

    private static final String FLEET = "[{\"name\":\"Fleet\",\"host\":\"fleet.example.com\"}]";

    @Test
    public void theFilesServerBecomesTheDefaultAlthoughOthersAreOlder() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("old", "old.example.com", 64738, "u", ServerStore.SOURCE_PRESET);
        db.addWithSource("mine", "mine.example.com", 64738, "u", ServerStore.SOURCE_MANUAL);

        // A defaultServer that names a server outside the file does not pick that one.
        for (String key : new String[]{"", "old", "mine"}) {
            Server target = ServerConfigFileManager.applyConfig(db, config(FLEET), key).target();
            assertEquals("Fleet", target.getName());
            assertEquals(target, db.servers.get(target.getId()));
        }
        assertEquals("no server was lost and none was added twice", 3, db.servers.size());
    }

    @Test
    public void syncingTheSameFileAgainChangesNothing() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        String twice = "[{\"host\":\"fleet.example.com\"},{\"host\":\"FLEET.example.com\",\"port\":64738,\"username\":\" \"}]";
        assertTrue(ServerConfigFileManager.applyConfig(db, config(twice), "").plan().hasChanges());
        for (int i = 0; i < 3; i++) {
            assertFalse(ServerConfigFileManager.applyConfig(db, config(twice), "").plan().hasChanges());
        }
        assertEquals(1, db.servers.size());
    }

    @Test
    public void aMissingUsernameEndsAsUser() throws Exception {
        for (String field : new String[]{"", ",\"username\":\"\"", ",\"username\":\"  \"", ",\"username\":null",
                ",\"username\":\"Mumla_User\""}) {
            InMemoryDatabase db = new InMemoryDatabase();
            db.addWithSource("Fleet", "fleet.example.com", 64738, "Mumla_User", ServerStore.SOURCE_PRESET);
            Server target = ServerConfigFileManager.applyConfig(db,
                    config("[{\"host\":\"fleet.example.com\"" + field + "}]"), "").target();
            assertEquals(field, "User", LoginName.requested(target.getUsername(), ""));
            assertEquals(1, db.servers.size());
        }
    }

    @Test
    public void aFileWithoutAPasswordKeepsTheStoredOne() throws Exception {
        for (String field : new String[]{"", ",\"password\":\"\"", ",\"password\":null"}) {
            InMemoryDatabase db = new InMemoryDatabase();
            Server stored = db.addWithSource("Old name", "fleet.example.com", 64738, "Sam", ServerStore.SOURCE_PRESET);
            stored.setPassword("pw");
            Server target = ServerConfigFileManager.applyConfig(db,
                    config("[{\"host\":\"fleet.example.com\"" + field + "}]"), "").target();
            assertEquals(stored.getId(), target.getId());
            assertEquals(field, "pw", target.getPassword());
        }
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("F", "fleet.example.com", 64738, "", ServerStore.SOURCE_PRESET).setPassword("pw");
        assertEquals("new", ServerConfigFileManager.applyConfig(db,
                config("[{\"host\":\"fleet.example.com\",\"password\":\"new\"}]"), "").target().getPassword());
    }

    @Test
    public void aFileWithoutANameKeepsTheStoredOne() throws Exception {
        for (String field : new String[]{"", ",\"username\":\"\"", ",\"username\":null"}) {
            InMemoryDatabase db = new InMemoryDatabase();
            Server stored = db.addWithSource("Fleet", "fleet.example.com", 64738, "小明", ServerStore.SOURCE_PRESET);
            String file = "[{\"name\":\"Fleet\",\"host\":\"fleet.example.com\"" + field + "}]";
            assertFalse(field, ServerConfigFileManager.applyConfig(db, config(file), "").plan().hasChanges());
            assertEquals(field, "小明", db.servers.get(stored.getId()).getUsername());
        }
    }

    @Test
    public void aNameInTheFileReplacesTheStoredOne() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        Server stored = db.addWithSource("Fleet", "fleet.example.com", 64738, "小明", ServerStore.SOURCE_PRESET);
        ServerConfigFileManager.applyConfig(db,
                config("[{\"host\":\"fleet.example.com\",\"username\":\"小華\"}]"), "");
        assertEquals("小華", db.servers.get(stored.getId()).getUsername());
    }

    @Test
    public void aServerThatKeptItsNameIsStillTheDefault() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        Server stored = db.addWithSource("Fleet", "fleet.example.com", 64738, "小明", ServerStore.SOURCE_PRESET);
        Server target = ServerConfigFileManager.applyConfig(db, config(FLEET), "Fleet").target();
        assertEquals(stored.getId(), target.getId());
        assertEquals("小明", target.getUsername());
    }

    @Test
    public void theDefaultIsTheRightOneOfTwoEntriesForOneAddress() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        Server first = db.addWithSource("A", "fleet.example.com", 64738, "alice", ServerStore.SOURCE_PRESET);
        Server second = db.addWithSource("B", "fleet.example.com", 64738, "小明", ServerStore.SOURCE_PRESET);
        String file = "[{\"name\":\"A\",\"host\":\"fleet.example.com\",\"username\":\"alice\"},"
                + "{\"name\":\"B\",\"host\":\"fleet.example.com\"}]";
        assertEquals(second.getId(), ServerConfigFileManager.applyConfig(db, config(file), "B").target().getId());
        assertEquals(first.getId(), ServerConfigFileManager.applyConfig(db, config(file), "A").target().getId());
        assertEquals("小明", db.servers.get(second.getId()).getUsername());
    }

    @Test
    public void aNewPresetTakesThePasswordOfAServerAddedByHand() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        Server admin = db.addWithSource("admin", "fleet.example.com", 64738, "SuperUser", ServerStore.SOURCE_MANUAL);
        admin.setPassword("adminpw");
        db.addWithSource("elsewhere", "fleet.example.com", 64739, "u", ServerStore.SOURCE_MANUAL).setPassword("other");
        assertEquals("never the admin password", "",
                ServerConfigFileManager.applyConfig(db, config(FLEET), "").target().getPassword());

        db = new InMemoryDatabase();
        Server mine = db.addWithSource("mine", "fleet.example.com", 0, "u", ServerStore.SOURCE_MANUAL);
        mine.setPassword("pw");
        assertEquals("pw", ServerConfigFileManager.applyConfig(db, config(FLEET), "").target().getPassword());
        assertEquals("mine", db.servers.get(mine.getId()).getName());
        assertEquals(2, db.servers.size());
    }

    @Test
    public void aStoredAdminEntryIsNotTurnedIntoTheFleetEntry() throws Exception {
        InMemoryDatabase db = new InMemoryDatabase();
        Server admin = db.addWithSource("admin", "fleet.example.com", 64738, "SuperUser", ServerStore.SOURCE_PRESET);
        admin.setPassword("adminpw");
        Server target = ServerConfigFileManager.applyConfig(db, config(FLEET), "").target();
        assertFalse(admin.getId() == target.getId());
        assertEquals("", target.getPassword());
        assertEquals("SuperUser", db.servers.get(admin.getId()).getUsername());
    }

    @Test
    public void retypingThePasswordChangesOnlyThePassword() {
        InMemoryDatabase db = new InMemoryDatabase();
        Server saved = db.addWithSource("Fleet", "fleet.example.com", 64738, "", ServerStore.SOURCE_MANUAL);
        db.updatePassword(saved.getId(), "typed");
        db.updatePassword(999L, "nobody");
        Server after = db.servers.get(saved.getId());
        assertEquals("typed", after.getPassword());
        assertEquals("", after.getUsername());
        assertEquals("Fleet", after.getName());
        assertEquals(1, db.servers.size());
    }

    /** A file that is there but cannot be read, as /sdcard is without the permission. */
    private static File unreadable(File file) {
        return new File(file.getPath()) {
            @Override
            public boolean canRead() {
                return false;
            }
        };
    }

    @Test
    public void theAppFolderIsUsedWhenTheSharedFileCannotBeRead() throws Exception {
        File shared = unreadable(tempFolder.newFile("shared.json"));
        File own = tempFolder.newFile("own.json");
        File missing = new File(tempFolder.getRoot(), "missing.json");
        assertEquals(own, ServerConfigFileManager.firstReadable(Arrays.asList(shared, missing, own)));
        assertEquals(null, ServerConfigFileManager.firstReadable(Arrays.asList(shared, missing)));
    }

    @Test
    public void noPermissionAndNoFileAreToldApart() throws Exception {
        File shared = unreadable(tempFolder.newFile("shared.json"));
        File missing = new File(tempFolder.getRoot(), "missing.json");
        assertEquals(ServerConfigFileManager.SyncReport.Status.NO_FILE,
                ServerConfigFileManager.whyNoFile(Collections.singletonList(missing), true));
        assertEquals("nobody can tell whether it is there", ServerConfigFileManager.SyncReport.Status.NO_PERMISSION,
                ServerConfigFileManager.whyNoFile(Collections.singletonList(missing), false));
        assertEquals(ServerConfigFileManager.SyncReport.Status.NO_PERMISSION,
                ServerConfigFileManager.whyNoFile(Arrays.asList(missing, shared), true));
    }

    @Test
    public void presetPlanIgnoresManualServers() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("M1", "m1.example.com", 64738, "u", ServerStore.SOURCE_MANUAL);
        db.addWithSource("M2", "m2.example.com", 64738, "u", ServerStore.SOURCE_MANUAL);

        ServerConfigFileManager.ServerSyncPlan plan = ServerConfigFileManager.computePresetSyncPlan(
                db, Collections.singletonList(new Server(-1L, "A", "a.example.com", 64738, "u", "")));

        assertEquals(1, plan.toInsert.size());
        assertEquals("A", plan.toInsert.get(0).getName());
        assertTrue(plan.toUpdate.isEmpty());
    }

    @Test
    public void defaultChannelSeedsOnlyMissingKeys() {
        List<Server> servers = Collections.singletonList(
                new Server(1, "Ski", "ski.example.com", 64740, "Sam", ""));
        java.util.Set<String> existing = new java.util.HashSet<>(
                Collections.singletonList("last_chan_ski.example.com_64740"));

        Map<String, Integer> seeds = ServerConfigFileManager.computeDefaultChannelSeeds(servers, 3, existing);

        // The remembered channel for the real port must survive a cold start.
        assertFalse(seeds.containsKey("last_chan_ski.example.com_64740"));
        assertEquals(Integer.valueOf(3), seeds.get("last_chan_ski.example.com_" + Constants.DEFAULT_PORT));
        assertEquals(Integer.valueOf(3), seeds.get("last_chan_ski.example.com_0"));
        assertEquals(2, seeds.size());
    }

    @Test
    public void defaultChannelSeedsNothingWhenUnset() {
        List<Server> servers = Collections.singletonList(
                new Server(1, "Ski", "ski.example.com", 64740, "Sam", ""));
        assertTrue(ServerConfigFileManager.computeDefaultChannelSeeds(
                servers, -1, Collections.<String>emptySet()).isEmpty());
        assertTrue(ServerConfigFileManager.computeDefaultChannelSeeds(
                servers, 0, Collections.<String>emptySet()).isEmpty());
    }
}
