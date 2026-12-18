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
import java.io.FileOutputStream;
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

/**
 * Manages file-based server configuration (/sdcard/mumla_config.json).
 * Uses transactional Upsert/Diff synchronization so existing Server IDs (and therefore
 * pinned channels, access tokens, local mutes, and local ignores) are preserved across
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
     * so pinned channels, tokens, local mutes, and ignores are never wiped on config edits.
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
                database.addServer(s);
            }
            for (Server s : plan.toDelete) {
                database.removeServer(s);
            }
        });
        return true;
    }

    /**
     * Synchronizes the internal SQLite server database from mumla_config.json.
     * If no config file exists yet, exports the current database as a template file.
     *
     * @return true if the active configuration was updated from the file.
     */
    public static boolean syncFromConfigFile(Context context, MumlaDatabase database, Settings settings) {
        if (context == null || database == null || settings == null) {
            return false;
        }

        File activeFile = null;
        for (File candidate : getCandidateConfigFiles(context)) {
            if (candidate != null && candidate.exists() && candidate.isFile() && candidate.canRead()) {
                activeFile = candidate;
                break;
            }
        }

        if (activeFile == null) {
            exportCurrentDatabaseAsTemplate(context, database, settings);
            return false;
        }

        try {
            String rawJson = readFileText(activeFile);
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return false;
            }

            JSONObject root = new JSONObject(rawJson);

            // Sync optional NAS Hub OTA/Log settings (independent of server list)
            if (root.has("hubUrl")) {
                settings.setHubUrl(root.optString("hubUrl", ""));
            }
            if (root.has("hubToken")) {
                settings.setHubToken(root.optString("hubToken", ""));
            }
            if (root.has("deviceRole")) {
                settings.setDeviceRole(root.optString("deviceRole", ""));
            }

            JSONArray serversArray = root.optJSONArray("servers");
            if (serversArray == null || serversArray.length() == 0) {
                Log.w(TAG, "Config file has empty 'servers' array: " + activeFile.getAbsolutePath());
                return false;
            }

            String defaultServerKey = root.optString("defaultServer", "").trim();
            int defaultChannelId = root.optInt("defaultChannelId", -1);

            List<Server> desiredServers = parseServersJson(serversArray, settings.getDefaultUsername());
            if (desiredServers.isEmpty()) {
                return false;
            }

            SharedPreferences syncPrefs = context.getSharedPreferences(PREFS_SYNC, Context.MODE_PRIVATE);
            String normalizedSnapshot = root.toString();
            String lastSnapshot = syncPrefs.getString(KEY_LAST_JSON_SNAPSHOT, "");

            List<Server> existingServers = database.getServers();
            ServerSyncPlan plan = computeSyncPlan(existingServers, desiredServers);
            boolean configChanged = !normalizedSnapshot.equals(lastSnapshot) || plan.hasChanges();

            if (plan.hasChanges()) {
                applySyncPlan(database, plan);
                Log.i(TAG, "Upsert-synced servers from " + activeFile.getAbsolutePath()
                        + " (updated=" + plan.toUpdate.size()
                        + ", inserted=" + plan.toInsert.size()
                        + ", deleted=" + plan.toDelete.size()
                        + ", unchanged=" + plan.unchanged.size() + ")");
            }

            // Resolve defaultServer and store its ID in Settings.setLastServer
            List<Server> currentServers = database.getServers();
            if (currentServers != null && !currentServers.isEmpty()) {
                Server target = currentServers.get(0);
                if (!defaultServerKey.isEmpty()) {
                    for (Server s : currentServers) {
                        if (defaultServerKey.equalsIgnoreCase(s.getName())
                                || defaultServerKey.equalsIgnoreCase(s.getHost())) {
                            target = s;
                            break;
                        }
                    }
                }

                if (target.getUsername() != null && !target.getUsername().trim().isEmpty()) {
                    RemoteLogUploader.cacheUsername(context, target.getUsername());
                }

                if (configChanged || settings.getLastServer() == -1) {
                    settings.setLastServer(target.getId());
                }

                // defaultChannelId only seeds servers that have no remembered channel yet;
                // it must never overwrite the channel a device was last in.
                if (defaultChannelId > 0) {
                    SharedPreferences chanPrefs = context.getSharedPreferences("humla_channels", Context.MODE_PRIVATE);
                    Map<String, Integer> seeds = computeDefaultChannelSeeds(
                            currentServers, defaultChannelId, chanPrefs.getAll().keySet());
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
                settings.setFirstRun(false);
                settings.setAutoConnectOnStartEnabled(true);
                syncPrefs.edit().putString(KEY_LAST_JSON_SNAPSHOT, normalizedSnapshot).apply();
            }

            return configChanged;
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse config file " + activeFile.getAbsolutePath(), e);
            return false;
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

    /**
     * Exports existing servers in the database to /sdcard/mumla_config.json when no file exists yet.
     */
    public static void exportCurrentDatabaseAsTemplate(Context context, MumlaDatabase database, Settings settings) {
        try {
            List<Server> existing = database.getServers();
            if (existing == null || existing.isEmpty()) {
                return;
            }

            String defaultName = existing.get(0).getName();
            long lastId = settings.getLastServer();
            for (Server s : existing) {
                if (s.getId() == lastId) {
                    defaultName = s.getName();
                    break;
                }
            }

            JSONObject root = new JSONObject();
            root.put("defaultServer", defaultName != null && !defaultName.isEmpty() ? defaultName : existing.get(0).getHost());
            root.put("defaultChannelId", 3);
            String deviceRole = settings.getDeviceRole();
            if (!deviceRole.isEmpty()) {
                root.put("deviceRole", deviceRole);
            }

            JSONArray arr = new JSONArray();
            for (Server s : existing) {
                JSONObject obj = new JSONObject();
                obj.put("name", s.getName() != null ? s.getName() : s.getHost());
                obj.put("host", s.getHost());
                obj.put("port", normalizePort(s.getPort()));
                obj.put("username", s.getUsername() != null ? s.getUsername() : settings.getDefaultUsername());
                obj.put("password", s.getPassword() != null ? s.getPassword() : "");
                arr.put(obj);
            }
            root.put("servers", arr);

            String prettyJson = root.toString(2);
            for (File target : getCandidateConfigFiles(context)) {
                if (target == null) continue;
                try {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(target, false)) {
                        fos.write(prettyJson.getBytes(StandardCharsets.UTF_8));
                        fos.flush();
                    }
                    Log.i(TAG, "Exported template config file to: " + target.getAbsolutePath());
                    break;
                } catch (Exception ignored) {
                    // Try next writable candidate
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not export template config file", e);
        }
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
