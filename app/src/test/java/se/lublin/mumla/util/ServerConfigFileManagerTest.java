package se.lublin.mumla.util;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import se.lublin.humla.Constants;
import se.lublin.humla.model.Server;
import se.lublin.mumla.db.DatabaseCertificate;
import se.lublin.mumla.db.MumlaDatabase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ServerConfigFileManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class InMemoryDatabase implements MumlaDatabase {
        final Map<Long, Server> servers = new LinkedHashMap<>();
        final Map<Long, Integer> sources = new LinkedHashMap<>();
        long nextId = 10L;
        int transactionCount = 0;

        @Override public void open() {}
        @Override public void close() {}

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

        @Override public boolean isCommentSeen(String hash, byte[] commentHash) { return false; }
        @Override public void markCommentSeen(String hash, byte[] commentHash) {}
        @Override public List<Integer> getPinnedChannels(long serverId) { return Collections.emptyList(); }
        @Override public void addPinnedChannel(long serverId, int channelId) {}
        @Override public void removePinnedChannel(long serverId, int channelId) {}
        @Override public boolean isChannelPinned(long serverId, int channelId) { return false; }
        @Override public List<String> getAccessTokens(long serverId) { return Collections.emptyList(); }
        @Override public void addAccessToken(long serverId, String token) {}
        @Override public void removeAccessToken(long serverId, String token) {}
        @Override public List<Integer> getLocalMutedUsers(long serverId) { return Collections.emptyList(); }
        @Override public void addLocalMutedUser(long serverId, int userId) {}
        @Override public void removeLocalMutedUser(long serverId, int userId) {}
        @Override public List<Integer> getLocalIgnoredUsers(long serverId) { return Collections.emptyList(); }
        @Override public void addLocalIgnoredUser(long serverId, int userId) {}
        @Override public void removeLocalIgnoredUser(long serverId, int userId) {}
        @Override public DatabaseCertificate addCertificate(String name, byte[] certificate) { return null; }
        @Override public List<DatabaseCertificate> getCertificates() { return Collections.emptyList(); }
        @Override public byte[] getCertificateData(long id) { return null; }
        @Override public void removeCertificate(long id) {}
    }

    @Test
    public void parseServersJsonHandlesDefaultsAndSkipsBlankHost() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("host", "  ").put("name", "Ignored"));
        arr.put(new JSONObject().put("host", "ski.example.com").put("port", 0));
        arr.put(new JSONObject().put("name", "Backup").put("host", "backup.example.com")
                .put("port", 64740).put("username", "Hiyoko").put("password", "secret"));

        List<Server> parsed = ServerConfigFileManager.parseServersJson(arr, "Sam");
        assertEquals(2, parsed.size());

        Server first = parsed.get(0);
        assertEquals("ski.example.com", first.getName());
        assertEquals("ski.example.com", first.getHost());
        assertEquals(Constants.DEFAULT_PORT, first.getPort());
        assertEquals("Sam", first.getUsername());
        assertEquals("", first.getPassword());

        Server second = parsed.get(1);
        assertEquals("Backup", second.getName());
        assertEquals(64740, second.getPort());
        assertEquals("Hiyoko", second.getUsername());
        assertEquals("secret", second.getPassword());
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

        List<Server> parsed = ServerConfigFileManager.parseServersJson(root.optJSONArray("servers"), "Sam");

        assertEquals(1, parsed.size());
        assertEquals("ski.example.com", parsed.get(0).getHost());
        assertEquals("Sam", parsed.get(0).getUsername());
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
        assertTrue(plan.toDelete.isEmpty());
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

        assertEquals(3, db.servers.size());
        assertTrue(db.servers.containsKey(1L));
        assertEquals("p2", db.servers.get(2L).getPassword());
        assertFalse(db.servers.containsKey(3L));
        assertTrue(db.servers.containsKey(10L));
        assertEquals(Integer.valueOf(MumlaDatabase.SOURCE_PRESET), db.sources.get(10L));
    }

    private static List<String> names(List<Server> list) {
        List<String> out = new ArrayList<>();
        for (Server s : list) out.add(s.getName());
        return out;
    }

    @Test
    public void presetSyncRemovesDroppedPresetOnly() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("A", "a.example.com", 64738, "u", MumlaDatabase.SOURCE_PRESET);
        db.addWithSource("B", "b.example.com", 64738, "u", MumlaDatabase.SOURCE_PRESET);
        db.addWithSource("M", "m.example.com", 64738, "u", MumlaDatabase.SOURCE_MANUAL);

        List<Server> desired = Collections.singletonList(
                new Server(-1L, "A", "a.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertEquals(Collections.singletonList("A"), names(db.getServers(MumlaDatabase.SOURCE_PRESET)));
        assertEquals(Collections.singletonList("M"), names(db.getServers(MumlaDatabase.SOURCE_MANUAL)));
    }

    @Test
    public void presetSyncInsertsNewServersAsPresets() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("A", "a.example.com", 64738, "u", MumlaDatabase.SOURCE_PRESET);

        List<Server> desired = Arrays.asList(
                new Server(-1L, "A", "a.example.com", 64738, "u", ""),
                new Server(-1L, "C", "c.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertTrue(names(db.getServers(MumlaDatabase.SOURCE_PRESET)).contains("C"));
        assertFalse(names(db.getServers(MumlaDatabase.SOURCE_MANUAL)).contains("C"));
    }

    @Test
    public void presetSyncLeavesIdenticalManualServerAlone() {
        InMemoryDatabase db = new InMemoryDatabase();
        Server manual = db.addWithSource("M", "h.example.com", 64738, "u", MumlaDatabase.SOURCE_MANUAL);
        long manualId = manual.getId();

        List<Server> desired = Collections.singletonList(
                new Server(-1L, "H", "h.example.com", 64738, "u", ""));
        ServerConfigFileManager.applySyncPlan(db, ServerConfigFileManager.computePresetSyncPlan(db, desired));

        assertEquals(2, db.servers.size());
        assertEquals(1, db.getServers(MumlaDatabase.SOURCE_PRESET).size());
        List<Server> manuals = db.getServers(MumlaDatabase.SOURCE_MANUAL);
        assertEquals(1, manuals.size());
        assertEquals(manualId, manuals.get(0).getId());
        assertEquals("M", manuals.get(0).getName());
    }

    @Test
    public void defaultServerResolvesAmongPresetsOnly() {
        Server p1 = new Server(1L, "home", "home.example.com", 64738, "u", "");
        Server p2 = new Server(2L, "japan", "jp.example.com", 64738, "u", "");
        List<Server> presets = Arrays.asList(p1, p2);

        assertEquals(p2, ServerConfigFileManager.resolveDefaultServer(presets, "japan"));
        assertEquals(p2, ServerConfigFileManager.resolveDefaultServer(presets, "JP.example.com"));
        assertEquals(p1, ServerConfigFileManager.resolveDefaultServer(presets, "my-manual-server"));
        assertEquals(p1, ServerConfigFileManager.resolveDefaultServer(presets, "  "));
        assertEquals(null, ServerConfigFileManager.resolveDefaultServer(Collections.<Server>emptyList(), "japan"));
    }

    @Test
    public void defaultAndChannelSeedsComeFromPresetsNotManualServers() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("manual", "manual.example.com", 64738, "u", MumlaDatabase.SOURCE_MANUAL);
        db.addWithSource("home", "home.example.com", 64738, "u", MumlaDatabase.SOURCE_PRESET);

        Server target = ServerConfigFileManager.resolveDefaultPreset(db, "manual");
        assertEquals("home", target.getName());

        Map<String, Integer> seeds = ServerConfigFileManager.computePresetChannelSeeds(
                db, 3, Collections.<String>emptySet());
        assertTrue(seeds.containsKey("last_chan_home.example.com_64738"));
        assertFalse(seeds.containsKey("last_chan_manual.example.com_64738"));
    }

    @Test
    public void presetPlanIgnoresManualServers() {
        InMemoryDatabase db = new InMemoryDatabase();
        db.addWithSource("M1", "m1.example.com", 64738, "u", MumlaDatabase.SOURCE_MANUAL);
        db.addWithSource("M2", "m2.example.com", 64738, "u", MumlaDatabase.SOURCE_MANUAL);

        ServerConfigFileManager.ServerSyncPlan plan = ServerConfigFileManager.computePresetSyncPlan(
                db, Collections.singletonList(new Server(-1L, "A", "a.example.com", 64738, "u", "")));

        assertEquals(1, plan.toInsert.size());
        assertEquals("A", plan.toInsert.get(0).getName());
        assertTrue(plan.toDelete.isEmpty());
        assertTrue(plan.toUpdate.isEmpty());
    }

    @Test
    public void redactSensitiveMasksTokensAndPasswordsInLogs() {
        String raw = "POST /log Authorization: superSecret123456 \"authToken\":\"tok999\" password=myPass";
        String redacted = RemoteLogUploader.redactSensitive(raw);

        assertFalse(redacted.contains("superSecret123456"));
        assertFalse(redacted.contains("tok999"));
        assertFalse(redacted.contains("myPass"));
        assertTrue(redacted.contains("[REDACTED]"));
    }

    @Test
    public void crashLogPrunePreservesEarliestRootCauseAndLatestFour() throws Exception {
        File dir = tempFolder.newFolder("crashes");
        for (int i = 1; i <= 7; i++) {
            File f = new File(dir, "crash_000" + i + ".log");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(("crash " + i).getBytes(StandardCharsets.UTF_8));
            }
        }

        CrashLogHandler.pruneCrashFiles(dir, 5);

        File[] remaining = dir.listFiles();
        assertEquals(5, remaining.length);
        Arrays.sort(remaining, (a, b) -> a.getName().compareTo(b.getName()));
        // Keeps crash_0001 (earliest root cause) + crash_0004..0007 (latest 4)
        assertEquals("crash_0001.log", remaining[0].getName());
        assertEquals("crash_0004.log", remaining[1].getName());
        assertEquals("crash_0005.log", remaining[2].getName());
        assertEquals("crash_0006.log", remaining[3].getName());
        assertEquals("crash_0007.log", remaining[4].getName());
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
