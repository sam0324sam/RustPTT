package se.lublin.mumla.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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

import se.lublin.humla.Constants;
import se.lublin.humla.model.Server;
import se.lublin.mumla.Settings;
import se.lublin.mumla.db.MumlaDatabase;
import se.lublin.mumla.RuntimeState;

/**
 * Manages file-based server configuration (/sdcard/mumla_config.json).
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
        public final List<Server> toDelete;
        public final List<Server> unchanged;

        ServerSyncPlan(List<Server> toUpdate,
                       List<Server> toInsert,
                       List<Server> toDelete,
                       List<Server> unchanged) {
            this.toUpdate = Collections.unmodifiableList(toUpdate);
            this.toInsert = Collections.unmodifiableList(toInsert);
            this.toDelete = Collections.unmodifiableList(toDelete);
            this.unchanged = Collections.unmodifiableList(unchanged);
        }

        public boolean hasChanges() {
            return !toUpdate.isEmpty() || !toInsert.isEmpty() || !toDelete.isEmpty();
        }
    }

    /**
     * Outcome of {@link #syncFromConfigFile}. Counts describe the applied preset sync plan.
     */
    public record SyncReport(Status status, int inserted, int updated, int deleted,
                             boolean configChanged) {
        public enum Status { OK, NO_FILE, EMPTY, ERROR }

        static SyncReport of(Status status) {
            return new SyncReport(status, 0, 0, 0, false);
        }
    }

    private ServerConfigFileManager() {}

    /**
     * Candidate paths checked in priority order:
     * 1. /sdcard/mumla_config.json
     * 2. /sdcard/Download/mumla_config.json
     * 3. /sdcard/Android/data/se.lublin.mumla/files/mumla_config.json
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

    /**
     * Pure-Java JSON parser for the {@code servers} array in mumla_config.json.
     */
    @NonNull
    public static List<Server> parseServersJson(@Nullable JSONArray serversArray,
                                                @Nullable String defaultUsername) {
        List<Server> desiredServers = new ArrayList<>();
        if (serversArray == null) {
            return desiredServers;
        }
        String fallbackUser = defaultUsername != null ? defaultUsername : Settings.DEFAULT_DEFAULT_USERNAME;
        for (int i = 0; i < serversArray.length(); i++) {
            JSONObject item = serversArray.optJSONObject(i);
            if (item == null) continue;
            String host = item.optString("host", "").trim();
            if (host.isEmpty()) continue;

            String name = item.optString("name", host).trim();
            if (name.isEmpty()) name = host;
            int port = item.optInt("port", Constants.DEFAULT_PORT);
            if (port <= 0) port = Constants.DEFAULT_PORT;
            String username = item.optString("username", fallbackUser).trim();
            if (username.isEmpty()) username = fallbackUser;
            String password = item.optString("password", "");

            desiredServers.add(new Server(-1, name, host, port, username, password));
        }
        return desiredServers;
    }

    /**
     * Computes an Upsert/Diff sync plan that preserves existing {@link Server#getId()} values
     * wherever possible (matching first by host+port+username, then fallback by host+port)
     * so tokens, local mutes, and ignores are never wiped on config edits.
     */
    @NonNull
    public static ServerSyncPlan computeSyncPlan(@Nullable List<Server> existing,
                                                 @Nullable List<Server> desired) {
        List<Server> existingList = existing != null ? existing : Collections.emptyList();
        List<Server> desiredList = desired != null ? desired : Collections.emptyList();

        List<Server> toUpdate = new ArrayList<>();
        List<Server> toInsert = new ArrayList<>();
        List<Server> unchanged = new ArrayList<>();
        List<Server> toDelete = new ArrayList<>();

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
            Integer matchIdx = claimFirstUnmatched(byFullKey.get(fullMatchKey(d)), matchedExistingIndices);
            if (matchIdx != null) {
                desiredMatches[i] = matchIdx;
            }
        }

        // Pass 2: fallback (host, port) match so renaming/editing username preserves Server ID
        for (int i = 0; i < desiredList.size(); i++) {
            if (desiredMatches[i] != null) continue;
            Server d = desiredList.get(i);
            if (d == null) continue;
            Integer matchIdx = claimFirstUnmatched(byEndpointKey.get(endpointMatchKey(d)), matchedExistingIndices);
            if (matchIdx != null) {
                desiredMatches[i] = matchIdx;
            }
        }

        for (int i = 0; i < desiredList.size(); i++) {
            Server d = desiredList.get(i);
            if (d == null) continue;
            Integer matchIdx = desiredMatches[i];
            if (matchIdx == null) {
                toInsert.add(d);
            } else {
                Server old = existingList.get(matchIdx);
                if (serverFieldsEqual(old, d)) {
                    unchanged.add(old);
                } else {
                    Server updated = new Server(
                            old.getId(),
                            d.getName(),
                            d.getHost(),
                            normalizePort(d.getPort()),
                            d.getUsername(),
                            d.getPassword());
                    toUpdate.add(updated);
                }
            }
        }

        for (int i = 0; i < existingList.size(); i++) {
            Server old = existingList.get(i);
            if (old != null && !matchedExistingIndices.contains(i)) {
                toDelete.add(old);
            }
        }

        return new ServerSyncPlan(toUpdate, toInsert, toDelete, unchanged);
    }

    /**
     * Sync plan against preset servers only: manual servers are never matched, updated or deleted.
     */
    @NonNull
    public static ServerSyncPlan computePresetSyncPlan(@NonNull MumlaDatabase db,
                                                       @Nullable List<Server> desired) {
        return computeSyncPlan(db.getServers(MumlaDatabase.SOURCE_PRESET), desired);
    }

    /**
     * Picks the default server among presets: the one whose name or host matches the key
     * (case-insensitive), otherwise the first preset. Null when there are no presets.
     */
    @Nullable
    public static Server resolveDefaultServer(@Nullable List<Server> presets,
                                              @Nullable String defaultServerKey) {
        if (presets == null || presets.isEmpty()) return null;
        String key = defaultServerKey != null ? defaultServerKey.trim() : "";
        if (!key.isEmpty()) {
            for (Server s : presets) {
                if (key.equalsIgnoreCase(s.getName()) || key.equalsIgnoreCase(s.getHost())) {
                    return s;
                }
            }
        }
        return presets.get(0);
    }

    /** Default server for the config file, chosen among the database's preset servers only. */
    @Nullable
    static Server resolveDefaultPreset(@NonNull MumlaDatabase db, @Nullable String defaultServerKey) {
        return resolveDefaultServer(db.getServers(MumlaDatabase.SOURCE_PRESET), defaultServerKey);
    }

    /** {@link #computeDefaultChannelSeeds} over the database's preset servers only. */
    @NonNull
    static Map<String, Integer> computePresetChannelSeeds(@NonNull MumlaDatabase db,
                                                          int defaultChannelId,
                                                          @NonNull Set<String> existingKeys) {
        return computeDefaultChannelSeeds(
                db.getServers(MumlaDatabase.SOURCE_PRESET), defaultChannelId, existingKeys);
    }

    /**
     * Applies a computed {@link ServerSyncPlan} atomically inside a single database transaction.
     */
    public static boolean applySyncPlan(@NonNull MumlaDatabase database, @NonNull ServerSyncPlan plan) {
        if (!plan.hasChanges()) {
            return false;
        }
        database.runInTransaction(() -> {
            for (Server s : plan.toUpdate) {
                database.updateServer(s);
            }
            for (Server s : plan.toInsert) {
                database.addServer(s, MumlaDatabase.SOURCE_PRESET);
            }
            for (Server s : plan.toDelete) {
                database.removeServer(s);
            }
        });
        return true;
    }

    /**
     * Synchronizes the preset servers in the internal SQLite database from mumla_config.json.
     * Manually added servers are never touched.
     */
    @NonNull
    public static SyncReport syncFromConfigFile(Context context, MumlaDatabase database, Settings settings) {
        if (context == null || database == null || settings == null) {
            return SyncReport.of(SyncReport.Status.ERROR);
        }

        File activeFile = null;
        for (File candidate : getCandidateConfigFiles(context)) {
            if (candidate != null && candidate.exists() && candidate.isFile() && candidate.canRead()) {
                activeFile = candidate;
                break;
            }
        }

        if (activeFile == null) {
            return SyncReport.of(SyncReport.Status.NO_FILE);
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

            List<Server> desiredServers = parseServersJson(serversArray, settings.getDefaultUsername());
            if (desiredServers.isEmpty()) {
                return SyncReport.of(SyncReport.Status.EMPTY);
            }

            SharedPreferences syncPrefs = context.getSharedPreferences(PREFS_SYNC, Context.MODE_PRIVATE);
            String normalizedSnapshot = root.toString();
            String lastSnapshot = syncPrefs.getString(KEY_LAST_JSON_SNAPSHOT, "");

            ServerSyncPlan plan = computePresetSyncPlan(database, desiredServers);
            boolean configChanged = !normalizedSnapshot.equals(lastSnapshot) || plan.hasChanges();

            if (plan.hasChanges()) {
                applySyncPlan(database, plan);
                Log.i(TAG, "Upsert-synced servers from " + activeFile.getAbsolutePath()
                        + " (updated=" + plan.toUpdate.size()
                        + ", inserted=" + plan.toInsert.size()
                        + ", deleted=" + plan.toDelete.size()
                        + ", unchanged=" + plan.unchanged.size() + ")");
            }

            // Resolve defaultServer among presets and store its ID in Settings.setLastServer
            Server target = resolveDefaultPreset(database, defaultServerKey);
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
                    SharedPreferences chanPrefs = context.getSharedPreferences("humla_channels", Context.MODE_PRIVATE);
                    Map<String, Integer> seeds = computePresetChannelSeeds(
                            database, defaultChannelId, chanPrefs.getAll().keySet());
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
                    plan.toDelete.size(), configChanged);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse config file " + activeFile.getAbsolutePath(), e);
            return SyncReport.of(SyncReport.Status.ERROR);
        }
    }

    @Nullable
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
            String[] keys = {
                    "last_chan_" + s.getHost() + "_" + s.getPort(),
                    "last_chan_" + s.getHost() + "_" + Constants.DEFAULT_PORT,
                    "last_chan_" + s.getHost() + "_0"
            };
            for (String key : keys) {
                if (!existingKeys.contains(key)) seeds.put(key, defaultChannelId);
            }
        }
        return seeds;
    }

    private static Integer claimFirstUnmatched(@Nullable List<Integer> candidates,
                                               @NonNull Set<Integer> claimed) {
        if (candidates == null) return null;
        for (Integer idx : candidates) {
            if (!claimed.contains(idx)) {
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
