package se.lublin.mumla.servers;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

import se.lublin.humla.Constants;
import se.lublin.humla.model.Server;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.ServerStore;
import se.lublin.mumla.RuntimeState;
import se.lublin.mumla.service.LastChannelStore;
import se.lublin.mumla.logging.RemoteLogUploader;

/**
 * Manages file-based server configuration (mumla_config.json, see {@link #getCandidateConfigFiles}).
 * The file adds and updates servers and picks the default one; it never removes a server.
 * Uses transactional Upsert/Diff synchronization so existing Server IDs (and therefore
 * access tokens, local mutes, and local ignores) are preserved across
 * configuration updates.
 */
public final class ServerConfigFileManager {
    private static final String TAG = "ServerConfigFileMgr";
    public static final String CONFIG_FILE_NAME = "mumla_config.json";
    private static final String PREFS_SYNC = "mumla_config_file_sync";
    private static final String KEY_LAST_JSON_SNAPSHOT = "last_synced_json";

    /**
     * Pure-Java diff result between existing database servers and desired config servers.
     */
    public static final class ServerSyncPlan {
        public final List<Server> toUpdate;
        public final List<Server> toInsert;
        public final List<Server> unchanged;
        /**
         * For each desired server, in the same order, the entry it ends up as: a stored server (its
         * name may differ, see {@link #computeSyncPlan}), or the new one to insert.
         */
        final List<Server> results;

        ServerSyncPlan(List<Server> toUpdate,
                       List<Server> toInsert,
                       List<Server> unchanged,
                       List<Server> results) {
            this.toUpdate = Collections.unmodifiableList(toUpdate);
            this.toInsert = Collections.unmodifiableList(toInsert);
            this.unchanged = Collections.unmodifiableList(unchanged);
            this.results = Collections.unmodifiableList(results);
        }

        public boolean hasChanges() {
            return !toUpdate.isEmpty() || !toInsert.isEmpty();
        }
    }

    /**
     * Outcome of {@link #syncFromConfigFile}. Counts describe the applied preset sync plan.
     */
    public record SyncReport(Status status, int inserted, int updated,
                             boolean configChanged) {
        public enum Status { OK, NO_FILE, NO_PERMISSION, EMPTY, ERROR }

        static SyncReport of(Status status) {
            return new SyncReport(status, 0, 0, false);
        }
    }

    private ServerConfigFileManager() {}

    /**
     * Candidate paths checked in priority order:
     * 1. /sdcard/mumla_config.json
     * 2. /sdcard/Download/mumla_config.json
     * 3. /sdcard/Android/data/se.lublin.mumla/files/mumla_config.json (needs no permission)
     * The first readable one is used; they are not merged.
     */
    public static List<File> getCandidateConfigFiles(Context context) {
        List<File> files = new ArrayList<>();
        try {
            File extRoot = Environment.getExternalStorageDirectory();
            if (extRoot != null) {
                files.add(new File(extRoot, CONFIG_FILE_NAME));
            }
        } catch (Exception ignored) {}

        try {
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (downloads != null) {
                files.add(new File(downloads, CONFIG_FILE_NAME));
            }
        } catch (Exception ignored) {}

        try {
            File appExt = context.getExternalFilesDir(null);
            if (appExt != null) {
                files.add(new File(appExt, CONFIG_FILE_NAME));
            }
        } catch (Exception ignored) {}

        return files;
    }

    /** The candidate to use; null when none is there or none can be read. */
    @Nullable
    public static File firstReadable(@NonNull List<File> candidates) {
        for (File candidate : candidates) {
            if (candidate.isFile() && candidate.canRead()) {
                return candidate;
            }
        }
        return null;
    }

    /** Why {@link #firstReadable} found nothing: a file we may not read, or may not even see, or none. */
    @NonNull
    static SyncReport.Status whyNoFile(@NonNull List<File> candidates, boolean canReadShared) {
        if (!canReadShared) {
            return SyncReport.Status.NO_PERMISSION;
        }
        for (File candidate : candidates) {
            if (candidate.isFile()) {
                return SyncReport.Status.NO_PERMISSION;
            }
        }
        return SyncReport.Status.NO_FILE;
    }

    /** Whether a file others put in /sdcard can be read. The app's own folder is always readable. */
    private static boolean canReadSharedStorage(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Pure-Java JSON parser for the {@code servers} array in mumla_config.json.
     */
    @NonNull
    public static List<Server> parseServersJson(@Nullable JSONArray serversArray) {
        List<Server> desiredServers = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (serversArray == null) {
            return desiredServers;
        }
        for (int i = 0; i < serversArray.length(); i++) {
            JSONObject item = serversArray.optJSONObject(i);
            if (item == null) continue;
            String host = item.optString("host", "").trim();
            if (host.isEmpty()) continue;

            String name = item.optString("name", host).trim();
            if (name.isEmpty()) name = host;
            int port = item.optInt("port", Constants.DEFAULT_PORT);
            if (port <= 0) port = Constants.DEFAULT_PORT;
            String username = LoginName.clean(text(item, "username")); // optional
            Server server = new Server(-1, name, host, port, username, text(item, "password"));
            if (seen.add(fullMatchKey(server))) {
                desiredServers.add(server);
            }
        }
        return desiredServers;
    }

    /** A string field; missing and {@code null} are both empty (Android gives "null" for the latter). */
    @NonNull
    private static String text(@NonNull JSONObject item, @NonNull String key) {
        return item.isNull(key) ? "" : item.optString(key, "");
    }

    /**
     * Computes an Upsert/Diff sync plan that preserves existing {@link Server#getId()} values
     * wherever possible (matching first by host+port+username, then fallback by host+port)
     * so tokens, local mutes, and ignores are never wiped on config edits. A desired server without
     * a username or a password keeps the stored one. An admin entry and an ordinary one never match each other.
     */
    @NonNull
    public static ServerSyncPlan computeSyncPlan(@Nullable List<Server> existing,
                                                 @Nullable List<Server> desired) {
        List<Server> existingList = existing != null ? existing : Collections.emptyList();
        List<Server> desiredList = desired != null ? desired : Collections.emptyList();

        List<Server> toUpdate = new ArrayList<>();
        List<Server> toInsert = new ArrayList<>();
        List<Server> unchanged = new ArrayList<>();
        List<Server> results = new ArrayList<>();

        Map<String, List<Integer>> byFullKey = new HashMap<>();
        Map<String, List<Integer>> byEndpointKey = new HashMap<>();
        for (int i = 0; i < existingList.size(); i++) {
            Server s = existingList.get(i);
            if (s == null) continue;
            String fullKey = fullMatchKey(s);
            String epKey = endpointMatchKey(s);
            List<Integer> fullBucket = byFullKey.get(fullKey);
            if (fullBucket == null) {
                fullBucket = new ArrayList<>();
                byFullKey.put(fullKey, fullBucket);
            }
            fullBucket.add(i);
            List<Integer> epBucket = byEndpointKey.get(epKey);
            if (epBucket == null) {
                epBucket = new ArrayList<>();
                byEndpointKey.put(epKey, epBucket);
            }
            epBucket.add(i);
        }

        Set<Integer> matchedExistingIndices = new HashSet<>();
        Integer[] desiredMatches = new Integer[desiredList.size()];

        // Pass 1: exact (host, port, username) match
        for (int i = 0; i < desiredList.size(); i++) {
            Server d = desiredList.get(i);
            if (d == null) continue;
            Integer matchIdx = claimFirstUnmatched(byFullKey.get(fullMatchKey(d)), matchedExistingIndices, idx -> true);
            if (matchIdx != null) {
                desiredMatches[i] = matchIdx;
            }
        }

        // Pass 2: fallback (host, port) match so renaming/editing username preserves Server ID
        for (int i = 0; i < desiredList.size(); i++) {
            if (desiredMatches[i] != null) continue;
            Server d = desiredList.get(i);
            if (d == null) continue;
            Integer matchIdx = claimFirstUnmatched(byEndpointKey.get(endpointMatchKey(d)), matchedExistingIndices,
                    idx -> isAdmin(existingList.get(idx)) == isAdmin(d));
            if (matchIdx != null) {
                desiredMatches[i] = matchIdx;
            }
        }

        for (int i = 0; i < desiredList.size(); i++) {
            Server d = desiredList.get(i);
            if (d == null) {
                results.add(null);
                continue;
            }
            Integer matchIdx = desiredMatches[i];
            if (matchIdx == null) {
                toInsert.add(d);
                results.add(d);
            } else {
                Server old = existingList.get(matchIdx);
                Server updated = new Server(
                        old.getId(),
                        d.getName(),
                        d.getHost(),
                        normalizePort(d.getPort()),
                        hasUsername(d) ? d.getUsername() : LoginName.clean(old.getUsername()),
                        hasPassword(d) ? d.getPassword() : old.getPassword());
                if (serverFieldsEqual(old, updated)) {
                    unchanged.add(old);
                    results.add(old);
                } else {
                    toUpdate.add(updated);
                    results.add(updated);
                }
            }
        }

        return new ServerSyncPlan(toUpdate, toInsert, unchanged, results);
    }

    /**
     * Sync plan against preset servers only: manual servers are never matched, updated or deleted.
     */
    @NonNull
    public static ServerSyncPlan computePresetSyncPlan(@NonNull ServerStore db,
                                                       @Nullable List<Server> desired) {
        ServerSyncPlan plan = computeSyncPlan(db.getServers(ServerStore.SOURCE_PRESET), desired);
        List<Server> all = db.getServers();
        for (Server s : plan.toInsert) {
            if (!hasPassword(s)) {
                s.setPassword(knownPassword(all, s));
            }
        }
        return plan;
    }

    /** The password stored for the same host and port, such as in a server added by hand; else empty. */
    @NonNull
    private static String knownPassword(@NonNull List<Server> servers, @NonNull Server wanted) {
        for (Server s : servers) {
            if (hasPassword(s) && isAdmin(s) == isAdmin(wanted)
                    && endpointMatchKey(s).equals(endpointMatchKey(wanted))) {
                return s.getPassword();
            }
        }
        return "";
    }

    private static boolean hasUsername(@NonNull Server s) {
        return !LoginName.clean(s.getUsername()).isEmpty();
    }

    private static boolean hasPassword(@NonNull Server s) {
        return s.getPassword() != null && !s.getPassword().isEmpty();
    }

    private static boolean isAdmin(@NonNull Server s) {
        return LoginName.isAdmin(s.getUsername());
    }

    /** What {@link #applyConfig} did, and the file's default server as stored in the database. */
    record Applied(ServerSyncPlan plan, @Nullable Server target) {}

    /** Brings the file's servers into the database; all other servers stay as they are. */
    @NonNull
    static Applied applyConfig(@NonNull ServerStore db, @NonNull List<Server> desired,
                               @Nullable String defaultServerKey) {
        ServerSyncPlan plan = computePresetSyncPlan(db, desired);
        applySyncPlan(db, plan);
        Server wanted = resolveDefaultServer(desired, defaultServerKey);
        if (wanted != null) {
            // By id: the stored server may have kept its own username. An insert has set the id.
            long id = plan.results.get(desired.indexOf(wanted)).getId();
            for (Server s : db.getServers(ServerStore.SOURCE_PRESET)) {
                if (s.getId() == id) {
                    return new Applied(plan, s);
                }
            }
        }
        return new Applied(plan, null);
    }

    /**
     * Picks the default among the file's servers: the one whose name or host matches the key
     * (case-insensitive), otherwise the first. Null when there are none.
     */
    @Nullable
    public static Server resolveDefaultServer(@Nullable List<Server> servers,
                                              @Nullable String defaultServerKey) {
        if (servers == null || servers.isEmpty()) return null;
        String key = defaultServerKey != null ? defaultServerKey.trim() : "";
        if (!key.isEmpty()) {
            for (Server s : servers) {
                if (key.equalsIgnoreCase(s.getName()) || key.equalsIgnoreCase(s.getHost())) {
                    return s;
                }
            }
        }
        return servers.get(0);
    }

    /**
     * Applies a computed {@link ServerSyncPlan} atomically inside a single database transaction.
     */
    public static boolean applySyncPlan(@NonNull ServerStore database, @NonNull ServerSyncPlan plan) {
        if (!plan.hasChanges()) {
            return false;
        }
        database.runInTransaction(() -> {
            for (Server s : plan.toUpdate) {
                database.updateServer(s);
            }
            for (Server s : plan.toInsert) {
                database.addServer(s, ServerStore.SOURCE_PRESET);
            }
        });
        return true;
    }

    /**
     * Synchronizes the preset servers in the internal SQLite database from mumla_config.json.
     * Manually added servers are never touched.
     */
    @NonNull
    public static SyncReport syncFromConfigFile(Context context, ServerStore database, Settings settings) {
        if (context == null || database == null || settings == null) {
            return SyncReport.of(SyncReport.Status.ERROR);
        }

        List<File> candidates = getCandidateConfigFiles(context);
        File activeFile = firstReadable(candidates);
        if (activeFile == null) {
            return SyncReport.of(whyNoFile(candidates, canReadSharedStorage(context)));
        }

        try {
            String rawJson = readFileText(activeFile);
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return SyncReport.of(SyncReport.Status.OK);
            }

            JSONObject root = new JSONObject(rawJson);

            // Keys this client does not read (including ones retired from older configs) are ignored.
            if (root.has("deviceRole")) {
                settings.setDeviceRole(root.optString("deviceRole", ""));
            }

            JSONArray serversArray = root.optJSONArray("servers");
            if (serversArray == null || serversArray.length() == 0) {
                Log.w(TAG, "Config file has empty 'servers' array: " + activeFile.getAbsolutePath());
                return SyncReport.of(SyncReport.Status.EMPTY);
            }

            String defaultServerKey = root.optString("defaultServer", "").trim();
            int defaultChannelId = root.optInt("defaultChannelId", -1);

            List<Server> desiredServers = parseServersJson(serversArray);
            if (desiredServers.isEmpty()) {
                return SyncReport.of(SyncReport.Status.EMPTY);
            }

            SharedPreferences syncPrefs = context.getSharedPreferences(PREFS_SYNC, Context.MODE_PRIVATE);
            String normalizedSnapshot = root.toString();
            String lastSnapshot = syncPrefs.getString(KEY_LAST_JSON_SNAPSHOT, "");

            Applied applied = applyConfig(database, desiredServers, defaultServerKey);
            ServerSyncPlan plan = applied.plan();
            boolean configChanged = !normalizedSnapshot.equals(lastSnapshot) || plan.hasChanges();

            if (plan.hasChanges()) {
                Log.i(TAG, "Upsert-synced servers from " + activeFile.getAbsolutePath()
                        + " (updated=" + plan.toUpdate.size()
                        + ", inserted=" + plan.toInsert.size()
                        + ", unchanged=" + plan.unchanged.size() + ")");
            }

            Server target = applied.target();
            if (target != null) {
                if (target.getUsername() != null && !target.getUsername().trim().isEmpty()) {
                    RemoteLogUploader.cacheUsername(context, target.getUsername());
                }

                if (configChanged || RuntimeState.getInstance(context).getLastServer() == -1) {
                    RuntimeState.getInstance(context).setLastServer(target.getId());
                }

                // defaultChannelId only seeds servers that have no remembered channel yet;
                // it must never overwrite the channel a device was last in.
                if (defaultChannelId > 0) {
                    SharedPreferences chanPrefs = LastChannelStore.prefs(context);
                    Map<String, Integer> seeds = computeDefaultChannelSeeds(
                            desiredServers, defaultChannelId, chanPrefs.getAll().keySet());
                    if (!seeds.isEmpty()) {
                        SharedPreferences.Editor editor = chanPrefs.edit();
                        for (Map.Entry<String, Integer> e : seeds.entrySet()) {
                            editor.putInt(e.getKey(), e.getValue());
                        }
                        editor.apply();
                    }
                }
            }

            if (configChanged) {
                settings.setAutoConnectOnStartEnabled(true);
                syncPrefs.edit().putString(KEY_LAST_JSON_SNAPSHOT, normalizedSnapshot).apply();
            }

            return new SyncReport(SyncReport.Status.OK, plan.toInsert.size(), plan.toUpdate.size(),
                    configChanged);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse config file " + activeFile.getAbsolutePath(), e);
            return SyncReport.of(SyncReport.Status.ERROR);
        }
    }

    /**
     * Last-channel pref keys to seed with {@code defaultChannelId}: only keys that do not
     * exist yet, so a remembered channel survives every cold start.
     */
    @NonNull
    public static Map<String, Integer> computeDefaultChannelSeeds(@Nullable List<Server> servers,
                                                                 int defaultChannelId,
                                                                 @NonNull Set<String> existingKeys) {
        Map<String, Integer> seeds = new LinkedHashMap<>();
        if (defaultChannelId <= 0 || servers == null) return seeds;
        for (Server s : servers) {
            for (String key : LastChannelStore.seedKeys(s)) {
                if (!existingKeys.contains(key)) seeds.put(key, defaultChannelId);
            }
        }
        return seeds;
    }

    private static Integer claimFirstUnmatched(@Nullable List<Integer> candidates,
                                               @NonNull Set<Integer> claimed,
                                               @NonNull IntPredicate allowed) {
        if (candidates == null) return null;
        for (Integer idx : candidates) {
            if (!claimed.contains(idx) && allowed.test(idx)) {
                claimed.add(idx);
                return idx;
            }
        }
        return null;
    }

    private static int normalizePort(int port) {
        return port > 0 ? port : Constants.DEFAULT_PORT;
    }

    private static String endpointMatchKey(@NonNull Server s) {
        String host = s.getHost() != null ? s.getHost().trim().toLowerCase(Locale.US) : "";
        return host + ":" + normalizePort(s.getPort());
    }

    private static String fullMatchKey(@NonNull Server s) {
        String user = s.getUsername() != null ? s.getUsername().trim() : "";
        return endpointMatchKey(s) + "|" + user;
    }

    private static boolean serverFieldsEqual(@NonNull Server s1, @NonNull Server s2) {
        return safeEq(s1.getName(), s2.getName())
                && safeEq(s1.getHost(), s2.getHost())
                && normalizePort(s1.getPort()) == normalizePort(s2.getPort())
                && safeEq(s1.getUsername(), s2.getUsername())
                && safeEq(s1.getPassword(), s2.getPassword());
    }

    private static boolean safeEq(String s1, String s2) {
        String v1 = s1 != null ? s1 : "";
        String v2 = s2 != null ? s2 : "";
        return v1.equals(v2);
    }

    private static String readFileText(File file) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        String text = sb.toString();
        // Strip UTF-8 BOM if saved by Windows Notepad
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        return text;
    }
}
