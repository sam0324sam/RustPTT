/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.db;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import se.lublin.humla.model.Server;

public class MumlaSQLiteDatabase extends SQLiteOpenHelper implements MumlaDatabase {
    private static final String TAG = MumlaSQLiteDatabase.class.getName();

    public static final String DATABASE_NAME = "mumble.db";

    public static final String TABLE_SERVER = "server";
    public static final String SERVER_ID = "_id";
    public static final String SERVER_NAME = "name";
    public static final String SERVER_HOST = "host";
    public static final String SERVER_PORT = "port";
    public static final String SERVER_USERNAME = "username";
    public static final String SERVER_PASSWORD = "password";
    public static final String SERVER_SOURCE = "source";
    public static final String TABLE_SERVER_CREATE_SQL = "CREATE TABLE IF NOT EXISTS `" + TABLE_SERVER + "` ("
            + "`" + SERVER_ID + "` INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "`" + SERVER_NAME + "` TEXT NOT NULL,"
            + "`" + SERVER_HOST + "` TEXT NOT NULL,"
            + "`" + SERVER_PORT + "` INTEGER,"
            + "`" + SERVER_USERNAME + "` TEXT NOT NULL,"
            + "`" + SERVER_PASSWORD + "` TEXT,"
            + "`" + SERVER_SOURCE + "` INTEGER NOT NULL DEFAULT 1"
            + ");";

    public static final String TABLE_FAVOURITES = "favourites";
    public static final String FAVOURITES_ID = "_id";
    public static final String FAVOURITES_CHANNEL = "channel";
    public static final String FAVOURITES_SERVER = "server";
    public static final String TABLE_FAVOURITES_CREATE_SQL = "CREATE TABLE IF NOT EXISTS `" + TABLE_FAVOURITES + "` ("
            + "`" + FAVOURITES_ID + "` INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "`" + FAVOURITES_CHANNEL + "` TEXT NOT NULL,"
            + "`" + FAVOURITES_SERVER + "` INTEGER NOT NULL"
            + ");";

    public static final String TABLE_TOKENS = "tokens";
    public static final String TOKENS_ID = "_id";
    public static final String TOKENS_VALUE = "value";
    public static final String TOKENS_SERVER = "server";
    public static final String TABLE_TOKENS_CREATE_SQL = "CREATE TABLE IF NOT EXISTS `" + TABLE_TOKENS + "` ("
            + "`" + TOKENS_ID + "` INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "`" + TOKENS_VALUE + "` TEXT NOT NULL,"
            + "`" + TOKENS_SERVER + "` INTEGER NOT NULL"
            + ");";

    public static final String TABLE_COMMENTS = "comments";
    public static final String COMMENTS_WHO = "who";
    public static final String COMMENTS_COMMENT = "comment";
    public static final String COMMENTS_SEEN = "seen";
    public static final String TABLE_COMMENTS_CREATE_SQL = "CREATE TABLE IF NOT EXISTS `" + TABLE_COMMENTS + "` ("
            + "`" + COMMENTS_WHO + "` TEXT NOT NULL,"
            + "`" + COMMENTS_COMMENT + "` TEXT NOT NULL,"
            + "`" + COMMENTS_SEEN + "` TEXT NOT NULL"
            + ");";

    public static final String TABLE_LOCAL_MUTE = "local_mute";
    public static final String LOCAL_MUTE_SERVER = "server";
    public static final String LOCAL_MUTE_USER = "user";
    public static final String TABLE_LOCAL_MUTE_CREATE_SQL = "CREATE TABLE IF NOT EXISTS " + TABLE_LOCAL_MUTE + " ("
            + "`" + LOCAL_MUTE_SERVER + "` INTEGER NOT NULL,"
            + "`" + LOCAL_MUTE_USER + "` INTEGER NOT NULL,"
            + "CONSTRAINT server_user UNIQUE(" + LOCAL_MUTE_SERVER + "," + LOCAL_MUTE_USER + ")"
            + ");";

    public static final String TABLE_LOCAL_IGNORE = "local_ignore";
    public static final String LOCAL_IGNORE_SERVER = "server";
    public static final String LOCAL_IGNORE_USER = "user";
    public static final String TABLE_LOCAL_IGNORE_CREATE_SQL = "CREATE TABLE IF NOT EXISTS " + TABLE_LOCAL_IGNORE + " ("
            + "`" + LOCAL_IGNORE_SERVER + "` INTEGER NOT NULL,"
            + "`" + LOCAL_IGNORE_USER + "` INTEGER NOT NULL,"
            + "CONSTRAINT server_user UNIQUE(" + LOCAL_IGNORE_SERVER + "," + LOCAL_IGNORE_USER + ")"
            + ");";

    public static final String TABLE_CERTIFICATES = "certificates";
    public static final String COLUMN_CERTIFICATES_ID = "_id";
    public static final String COLUMN_CERTIFICATES_DATA = "data";
    public static final String COLUMN_CERTIFICATES_NAME = "name";
    public static final String TABLE_CERTIFICATES_CREATE_SQL = "CREATE TABLE IF NOT EXISTS " + TABLE_CERTIFICATES + " ("
            + "`" + COLUMN_CERTIFICATES_ID + "` INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "`" + COLUMN_CERTIFICATES_DATA + "` BLOB NOT NULL,"
            + "`" + COLUMN_CERTIFICATES_NAME + "` TEXT NOT NULL"
            + ");";

    public static final Integer PRE_FAVOURITES_DB_VERSION = 2;
    public static final Integer PRE_TOKENS_DB_VERSION = 3;
    public static final Integer PRE_COMMENTS_DB_VERSION = 4;
    public static final Integer PRE_LOCAL_MUTE_DB_VERSION = 5;
    public static final Integer PRE_LOCAL_IGNORE_DB_VERSION = 6;
    public static final Integer PRE_CERTIFICATES_DB_VERSION = 7;
    public static final Integer CURRENT_DB_VERSION = 8;

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private static volatile MumlaSQLiteDatabase sInstance;

    private final boolean mIsSingleton;

    /**
     * Returns the application-scoped singleton database helper with WAL enabled.
     * Prefer this over {@code new MumlaSQLiteDatabase(context)} to avoid multi-handle lock contention.
     */
    public static MumlaSQLiteDatabase getInstance(Context context) {
        MumlaSQLiteDatabase inst = sInstance;
        if (inst == null) {
            synchronized (MumlaSQLiteDatabase.class) {
                inst = sInstance;
                if (inst == null) {
                    Context appCtx = context.getApplicationContext();
                    inst = new MumlaSQLiteDatabase(appCtx != null ? appCtx : context, DATABASE_NAME, true);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    public MumlaSQLiteDatabase(Context context) {
        this(context.getApplicationContext() != null ? context.getApplicationContext() : context,
                DATABASE_NAME, false);
    }

    public MumlaSQLiteDatabase(Context context, String name) {
        this(context.getApplicationContext() != null ? context.getApplicationContext() : context,
                name, false);
    }

    private MumlaSQLiteDatabase(Context context, String name, boolean isSingleton) {
        super(context, name, null, CURRENT_DB_VERSION);
        mIsSingleton = isSingleton;
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.enableWriteAheadLogging();
    }

    /**
     * Adds the {@code source} column to {@code server} when it is missing.
     *
     * <p>NEVER pair this column with a DB version bump. An OTA rollback ships old code with a
     * lower DB version; SQLiteOpenHelper's default onDowngrade throws on every open, which would
     * leave the radio with an empty server list and no auto-connect, unable to ever receive the
     * fix. Old code simply ignores the extra column, so the schema stays at version 8.
     *
     * <p>Not covered by a JVM unit test (needs a real SQLiteDatabase). Verified by hand against a
     * v8-shaped table with the sqlite3 CLI: first run adds the column, second run is a no-op.
     */
    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (db.isReadOnly()) {
            // The next writable open adds the column.
            return;
        }
        boolean hasSource = false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(`" + TABLE_SERVER + "`)", null)) {
            int nameIdx = c.getColumnIndex("name");
            while (c.moveToNext()) {
                if (SERVER_SOURCE.equals(c.getString(nameIdx))) {
                    hasSource = true;
                    break;
                }
            }
        }
        if (hasSource) {
            return;
        }
        try {
            // Every server that exists before this column came from the config file sync,
            // so DEFAULT 1 (preset) backfills them.
            db.execSQL("ALTER TABLE `" + TABLE_SERVER + "` ADD COLUMN `" + SERVER_SOURCE
                    + "` INTEGER NOT NULL DEFAULT 1");
        } catch (SQLiteException e) {
            // Two helper instances opening the same file at once: the other one won.
            String msg = e.getMessage();
            if (msg == null || !msg.toLowerCase(java.util.Locale.ROOT).contains("duplicate column")) {
                throw e;
            }
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(TABLE_SERVER_CREATE_SQL);
        db.execSQL(TABLE_FAVOURITES_CREATE_SQL);
        db.execSQL(TABLE_TOKENS_CREATE_SQL);
        db.execSQL(TABLE_COMMENTS_CREATE_SQL);
        db.execSQL(TABLE_LOCAL_MUTE_CREATE_SQL);
        db.execSQL(TABLE_LOCAL_IGNORE_CREATE_SQL);
        db.execSQL(TABLE_CERTIFICATES_CREATE_SQL);
    }

    @Override
    public void onUpgrade(
            SQLiteDatabase db,
            int oldVersion,
            int newVersion) {
        Log.w(TAG, "Database upgrade from " + oldVersion + " to " + newVersion);
        if (oldVersion <= PRE_FAVOURITES_DB_VERSION) {
            db.execSQL(TABLE_FAVOURITES_CREATE_SQL);
        }

        if (oldVersion <= PRE_TOKENS_DB_VERSION) {
            db.execSQL(TABLE_TOKENS_CREATE_SQL);
        }

        if (oldVersion <= PRE_COMMENTS_DB_VERSION) {
            db.execSQL(TABLE_COMMENTS_CREATE_SQL);
        }

        if (oldVersion <= PRE_LOCAL_MUTE_DB_VERSION) {
            db.execSQL(TABLE_LOCAL_MUTE_CREATE_SQL);
        }

        if (oldVersion <= PRE_LOCAL_IGNORE_DB_VERSION) {
            db.execSQL(TABLE_LOCAL_IGNORE_CREATE_SQL);
        }

        if (oldVersion <= PRE_CERTIFICATES_DB_VERSION) {
            db.execSQL(TABLE_CERTIFICATES_CREATE_SQL);
        }
    }

    @Override
    public void open() {
        // Do nothing. Database will be opened automatically when accessing it.
    }

    @Override
    public synchronized void close() {
        if (mIsSingleton) {
            // Keep application-scoped singleton database open across concurrent callers.
            return;
        }
        super.close();
    }

    @Override
    public void runInTransaction(Runnable action) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            action.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override
    public List<Server> getServers() {
        return queryServers(null, null);
    }

    @Override
    public List<Server> getServers(int source) {
        return queryServers(SERVER_SOURCE + "=?", new String[]{String.valueOf(source)});
    }

    private List<Server> queryServers(String selection, String[] selectionArgs) {
        List<Server> servers = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE_SERVER,
                new String[]{SERVER_ID, SERVER_NAME, SERVER_HOST,
                        SERVER_PORT, SERVER_USERNAME, SERVER_PASSWORD},
                selection,
                selectionArgs,
                null,
                null,
                null)) {
            while (c.moveToNext()) {
                Server server = new Server(
                        c.getLong(0),
                        c.getString(1),
                        c.getString(2),
                        c.getInt(3),
                        c.getString(4),
                        c.getString(5));
                servers.add(server);
            }
        }
        return servers;
    }

    @Override
    public void addServer(Server server, int source) {
        ContentValues values = new ContentValues();
        values.put(SERVER_NAME, server.getName());
        values.put(SERVER_HOST, server.getHost());
        values.put(SERVER_PORT, server.getPort());
        values.put(SERVER_USERNAME, server.getUsername());
        values.put(SERVER_PASSWORD, server.getPassword());
        values.put(SERVER_SOURCE, source);

        server.setId(getWritableDatabase().insert(TABLE_SERVER, null, values));
    }

    @Override
    public void updateServer(Server server) {
        ContentValues values = new ContentValues();
        values.put(SERVER_NAME, server.getName());
        values.put(SERVER_HOST, server.getHost());
        values.put(SERVER_PORT, server.getPort());
        values.put(SERVER_USERNAME, server.getUsername());
        values.put(SERVER_PASSWORD, server.getPassword());
        getWritableDatabase().update(
                TABLE_SERVER,
                values,
                SERVER_ID + "=?",
                new String[]{Long.toString(server.getId())});
    }

    @Override
    public void removeServer(Server server) {
        final String[] idArg = new String[]{String.valueOf(server.getId())};
        runInTransaction(() -> {
            SQLiteDatabase db = getWritableDatabase();
            db.delete(TABLE_SERVER, SERVER_ID + "=?", idArg);
            db.delete(TABLE_FAVOURITES, FAVOURITES_SERVER + "=?", idArg);
            db.delete(TABLE_TOKENS, TOKENS_SERVER + "=?", idArg);
            db.delete(TABLE_LOCAL_MUTE, LOCAL_MUTE_SERVER + "=?", idArg);
            db.delete(TABLE_LOCAL_IGNORE, LOCAL_IGNORE_SERVER + "=?", idArg);
        });
    }

    @Override
    public List<Integer> getPinnedChannels(long serverId) {
        List<Integer> favourites = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                TABLE_FAVOURITES,
                new String[]{FAVOURITES_CHANNEL},
                FAVOURITES_SERVER + "=?",
                new String[]{String.valueOf(serverId)},
                null,
                null,
                null)) {
            while (c.moveToNext()) {
                favourites.add(c.getInt(0));
            }
        }
        return favourites;
    }

    @Override
    public void addPinnedChannel(long serverId, int channelId) {
        ContentValues contentValues = new ContentValues();
        contentValues.put(FAVOURITES_CHANNEL, channelId);
        contentValues.put(FAVOURITES_SERVER, serverId);
        getWritableDatabase().insert(TABLE_FAVOURITES, null, contentValues);
    }

    @Override
    public boolean isChannelPinned(long serverId, int channelId) {
        try (Cursor c = getReadableDatabase().query(
                TABLE_FAVOURITES,
                new String[]{FAVOURITES_CHANNEL},
                FAVOURITES_SERVER + "=? AND " + FAVOURITES_CHANNEL + "=?",
                new String[]{String.valueOf(serverId), String.valueOf(channelId)},
                null,
                null,
                null)) {
            return c.moveToFirst();
        }
    }

    @Override
    public void removePinnedChannel(long serverId, int channelId) {
        getWritableDatabase().delete(TABLE_FAVOURITES, "server = ? AND channel = ?",
                new String[]{Long.toString(serverId), Integer.toString(channelId)});
    }

    @Override
    public List<String> getAccessTokens(long serverId) {
        List<String> tokens = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_TOKENS,
                new String[]{TOKENS_VALUE},
                TOKENS_SERVER + "=?",
                new String[]{String.valueOf(serverId)},
                null, null, null)) {
            while (cursor.moveToNext()) {
                tokens.add(cursor.getString(0));
            }
        }
        return tokens;
    }

    @Override
    public void addAccessToken(long serverId, String token) {
        ContentValues contentValues = new ContentValues();
        contentValues.put(TOKENS_SERVER, serverId);
        contentValues.put(TOKENS_VALUE, token);
        getWritableDatabase().insert(TABLE_TOKENS, null, contentValues);
    }

    @Override
    public void removeAccessToken(long serverId, String token) {
        getWritableDatabase().delete(TABLE_TOKENS, TOKENS_SERVER + "=? AND " + TOKENS_VALUE + "=?",
                new String[]{String.valueOf(serverId), token});
    }

    @Override
    public List<Integer> getLocalMutedUsers(long serverId) {
        List<Integer> users = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_LOCAL_MUTE,
                new String[]{LOCAL_MUTE_USER},
                LOCAL_MUTE_SERVER + "=?",
                new String[]{String.valueOf(serverId)},
                null, null, null)) {
            while (cursor.moveToNext()) {
                users.add(cursor.getInt(0));
            }
        }
        return users;
    }

    @Override
    public void addLocalMutedUser(long serverId, int userId) {
        ContentValues values = new ContentValues();
        values.put(LOCAL_MUTE_SERVER, serverId);
        values.put(LOCAL_MUTE_USER, userId);
        getWritableDatabase().insertWithOnConflict(TABLE_LOCAL_MUTE, null, values, SQLiteDatabase.CONFLICT_IGNORE);
    }

    @Override
    public void removeLocalMutedUser(long serverId, int userId) {
        getWritableDatabase().delete(TABLE_LOCAL_MUTE,
                LOCAL_MUTE_SERVER + "=? AND " + LOCAL_MUTE_USER + "=?",
                new String[]{String.valueOf(serverId), String.valueOf(userId)});
    }

    @Override
    public List<Integer> getLocalIgnoredUsers(long serverId) {
        List<Integer> users = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_LOCAL_IGNORE,
                new String[]{LOCAL_IGNORE_USER},
                LOCAL_IGNORE_SERVER + "=?",
                new String[]{String.valueOf(serverId)},
                null, null, null)) {
            while (cursor.moveToNext()) {
                users.add(cursor.getInt(0));
            }
        }
        return users;
    }

    @Override
    public void addLocalIgnoredUser(long serverId, int userId) {
        ContentValues values = new ContentValues();
        values.put(LOCAL_IGNORE_SERVER, serverId);
        values.put(LOCAL_IGNORE_USER, userId);
        getWritableDatabase().insertWithOnConflict(TABLE_LOCAL_IGNORE, null, values, SQLiteDatabase.CONFLICT_IGNORE);
    }

    @Override
    public void removeLocalIgnoredUser(long serverId, int userId) {
        getWritableDatabase().delete(TABLE_LOCAL_IGNORE,
                LOCAL_IGNORE_SERVER + "=? AND " + LOCAL_IGNORE_USER + "=?",
                new String[]{String.valueOf(serverId), String.valueOf(userId)});
    }

    @Override
    public DatabaseCertificate addCertificate(String name, byte[] certificate) {
        ContentValues values = new ContentValues();
        values.put(COLUMN_CERTIFICATES_NAME, name);
        values.put(COLUMN_CERTIFICATES_DATA, certificate);
        long id = getWritableDatabase().insert(TABLE_CERTIFICATES, null, values);
        return new DatabaseCertificate(id, name);
    }

    @Override
    public List<DatabaseCertificate> getCertificates() {
        List<DatabaseCertificate> certificates = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_CERTIFICATES,
                new String[]{COLUMN_CERTIFICATES_ID, COLUMN_CERTIFICATES_NAME},
                null, null, null, null, null)) {
            while (cursor.moveToNext()) {
                certificates.add(new DatabaseCertificate(cursor.getLong(0), cursor.getString(1)));
            }
        }
        return certificates;
    }

    @Override
    public byte[] getCertificateData(long id) {
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_CERTIFICATES,
                new String[]{COLUMN_CERTIFICATES_DATA},
                COLUMN_CERTIFICATES_ID + "=?",
                new String[]{String.valueOf(id)}, null, null, null)) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return cursor.getBlob(0);
        }
    }

    @Override
    public void removeCertificate(long id) {
        getWritableDatabase().delete(TABLE_CERTIFICATES,
                COLUMN_CERTIFICATES_ID + "=?",
                new String[]{String.valueOf(id)});
    }

    @Override
    public boolean isCommentSeen(String hash, byte[] commentHash) {
        if (hash == null || commentHash == null) {
            return false;
        }
        String commentHex = bytesToHex(commentHash);
        try (Cursor cursor = getReadableDatabase().query(
                TABLE_COMMENTS,
                new String[]{COMMENTS_WHO},
                COMMENTS_WHO + "=? AND " + COMMENTS_COMMENT + "=?",
                new String[]{hash, commentHex},
                null, null, null)) {
            return cursor.moveToFirst();
        }
    }

    @Override
    public void markCommentSeen(String hash, byte[] commentHash) {
        if (hash == null || commentHash == null) {
            return;
        }
        final String commentHex = bytesToHex(commentHash);
        runInTransaction(() -> {
            SQLiteDatabase db = getWritableDatabase();
            db.delete(TABLE_COMMENTS,
                    COMMENTS_WHO + "=? AND " + COMMENTS_COMMENT + "=?",
                    new String[]{hash, commentHex});
            ContentValues values = new ContentValues();
            values.put(COMMENTS_WHO, hash);
            values.put(COMMENTS_COMMENT, commentHex);
            values.put(COMMENTS_SEEN, String.valueOf(System.currentTimeMillis()));
            db.insert(TABLE_COMMENTS, null, values);
        });
    }

    static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }
}
