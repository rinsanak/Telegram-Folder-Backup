package com.rinsanak.folderbackup;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.drinkless.tdlib.TdApi;

final class BackupStore extends SQLiteOpenHelper {
    static final String GROUP_PREFIX = "Folder Backup • ";
    static final String TAG = "tfbackup";
    static final Object PICK_LOCK = new Object();
    record Folder(String uri, String name, long chat, long owner, String status) {
        boolean linked() { return uri.startsWith("content://"); }
    }
    record Pick(long chat, String uri) {}
    record CopyChoice(long chat, String marker, String uri, String existing, int decision) {}
    record Receipt(long id, boolean sent) {}

    BackupStore(Context context) { super(context, "backup.db", null, 4); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE folder(uri TEXT NOT NULL, name TEXT NOT NULL, chat INTEGER NOT NULL,"
            + " owner INTEGER NOT NULL, status TEXT NOT NULL, PRIMARY KEY(uri,owner), UNIQUE(chat))");
        db.execSQL("CREATE TABLE receipt(chat INTEGER NOT NULL, marker TEXT NOT NULL,"
            + " id INTEGER NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY(chat,marker))");
        createMediaTables(db);
        createCopyChoices(db);
        createLinkedScans(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion == 1) createMediaTables(db);
        if (oldVersion < 3) createCopyChoices(db);
        if (oldVersion < 4) createLinkedScans(db);
    }

    private static void createMediaTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE media_pick(owner INTEGER NOT NULL, chat INTEGER NOT NULL,"
            + " uri TEXT NOT NULL, PRIMARY KEY(owner,chat,uri))");
        db.execSQL("CREATE TABLE media_digest(chat INTEGER NOT NULL, message INTEGER NOT NULL,"
            + " digest TEXT NOT NULL, PRIMARY KEY(chat,message))");
    }

    private static void createCopyChoices(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE copy_choice(owner INTEGER NOT NULL,chat INTEGER NOT NULL,marker TEXT NOT NULL,"
            + " uri TEXT NOT NULL,existing TEXT NOT NULL,decision INTEGER NOT NULL,PRIMARY KEY(owner,chat,marker))");
    }

    private static void createLinkedScans(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE linked_scan(owner INTEGER NOT NULL,chat INTEGER NOT NULL,uri TEXT NOT NULL,"
            + " scanned INTEGER NOT NULL,PRIMARY KEY(owner,chat))");
        db.execSQL("CREATE TABLE linked_media(owner INTEGER NOT NULL,chat INTEGER NOT NULL,uri TEXT NOT NULL,"
            + " type TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,confirmed INTEGER NOT NULL,"
            + " seen INTEGER NOT NULL,PRIMARY KEY(owner,chat,uri))");
    }

    void link(long owner, long chat, String name, String uri) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.execSQL("INSERT OR IGNORE INTO folder VALUES(?,?,?,?,?)",
                new Object[]{"telegram:" + chat, name, chat, owner, "Telegram folder"});
            ContentValues values = new ContentValues();
            values.put("uri", uri);
            values.put("status", "Existing Telegram album linked");
            if (db.update("folder", values, "owner=? AND chat=?",
                    new String[]{Long.toString(owner), Long.toString(chat)}) != 1) {
                throw new IllegalStateException("This album belongs to a different account.");
            }
            db.execSQL("DELETE FROM linked_media WHERE owner=? AND chat=? AND EXISTS"
                + " (SELECT 1 FROM linked_scan WHERE owner=? AND chat=? AND uri<>?)",
                new Object[]{owner, chat, owner, chat, uri});
            db.execSQL("DELETE FROM linked_scan WHERE owner=? AND chat=? AND uri<>?",
                new Object[]{owner, chat, uri});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void recordLinkedScan(long owner, long chat, String treeUri, List<Dashboard.LocalMedia> media) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            try (Cursor folder = db.rawQuery("SELECT 1 FROM folder WHERE owner=? AND chat=? AND uri=?",
                    new String[]{Long.toString(owner), Long.toString(chat), treeUri})) {
                if (!folder.moveToFirst()) return;
            }
            db.execSQL("UPDATE linked_media SET seen=0 WHERE owner=? AND chat=?", new Object[]{owner, chat});
            // Keep confirmations only for unchanged entries still present in the linked folder.
            try (SQLiteStatement entry = db.compileStatement("INSERT OR REPLACE INTO linked_media"
                    + " (owner,chat,uri,type,size,modified,confirmed,seen) VALUES (?1,?2,?3,?4,?5,?6,"
                    + " COALESCE((SELECT confirmed FROM linked_media WHERE owner=?1 AND chat=?2 AND uri=?3"
                    + " AND type=?4 AND size=?5 AND modified=?6),0),1)")) {
                entry.bindLong(1, owner);
                entry.bindLong(2, chat);
                for (Dashboard.LocalMedia item : media) {
                    entry.bindString(3, item.uri());
                    entry.bindString(4, item.type());
                    entry.bindLong(5, item.size());
                    entry.bindLong(6, item.modified());
                    entry.execute();
                }
            }
            db.execSQL("DELETE FROM linked_media WHERE owner=? AND chat=? AND seen=0", new Object[]{owner, chat});
            db.execSQL("INSERT OR REPLACE INTO linked_scan(owner,chat,uri,scanned) VALUES (?,?,?,?)",
                new Object[]{owner, chat, treeUri, System.currentTimeMillis()});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void confirmLinkedMedia(long owner, long chat, Dashboard.LocalMedia media) {
        getWritableDatabase().execSQL("UPDATE linked_media SET confirmed=1 WHERE owner=? AND chat=? AND uri=?"
            + " AND type=? AND size=? AND modified=? AND confirmed=0",
            new Object[]{owner, chat, media.uri(), media.type(), media.size(), media.modified()});
    }

    Map<Long, Dashboard.LocalCounts> localCounts(long owner) {
        Map<Long, Dashboard.LocalCounts> result = new LinkedHashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT s.chat,s.scanned,"
                + " COUNT(CASE WHEN m.type='Photo' THEN 1 END),COUNT(CASE WHEN m.type='Video' THEN 1 END),"
                + " COUNT(CASE WHEN m.type='Photo' AND m.confirmed=1 THEN 1 END),"
                + " COUNT(CASE WHEN m.type='Video' AND m.confirmed=1 THEN 1 END)"
                + " FROM linked_scan s JOIN folder f ON f.owner=s.owner AND f.chat=s.chat AND f.uri=s.uri"
                + " LEFT JOIN linked_media m ON m.owner=s.owner AND m.chat=s.chat"
                + " WHERE s.owner=? GROUP BY s.chat,s.scanned", new String[]{Long.toString(owner)})) {
            while (c.moveToNext()) result.put(c.getLong(0), new Dashboard.LocalCounts(
                c.getInt(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getLong(1)));
        }
        return result;
    }

    int copyChoice(long owner, long chat, String marker) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT decision FROM copy_choice WHERE owner=? AND chat=? AND marker=?",
                new String[]{Long.toString(owner), Long.toString(chat), marker})) {
            return c.moveToFirst() ? c.getInt(0) : -1;
        }
    }

    void addCopyChoice(long owner, long chat, String marker, String uri, String existing) {
        getWritableDatabase().execSQL("INSERT OR IGNORE INTO copy_choice VALUES(?,?,?,?,?,0)",
            new Object[]{owner, chat, marker, uri, existing});
    }

    List<CopyChoice> copyChoices(long owner) {
        ArrayList<CopyChoice> choices = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT chat,marker,uri,existing,decision FROM copy_choice WHERE owner=? AND decision=0",
                new String[]{Long.toString(owner)})) {
            while (c.moveToNext()) choices.add(new CopyChoice(c.getLong(0), c.getString(1), c.getString(2),
                c.getString(3), c.getInt(4)));
        }
        return choices;
    }

    void decide(long owner, CopyChoice choice, boolean upload) {
        getWritableDatabase().execSQL("UPDATE copy_choice SET decision=? WHERE owner=? AND chat=? AND marker=?",
            new Object[]{upload ? 1 : 2, owner, choice.chat(), choice.marker()});
    }

    void ensureAlbum(long owner, long chat, String name) {
        getWritableDatabase().execSQL("INSERT OR IGNORE INTO folder VALUES(?,?,?,?,?)",
            new Object[]{"telegram:" + chat, name, chat, owner, "Telegram folder"});
    }

    void rename(long owner, long chat, String name) {
        getWritableDatabase().execSQL("UPDATE folder SET name=? WHERE owner=? AND chat=?",
            new Object[]{name, owner, chat});
    }

    boolean configured(long owner, long chat) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM folder WHERE owner=? AND chat=?",
                new String[]{Long.toString(owner), Long.toString(chat)})) {
            return c.moveToFirst();
        }
    }

    void unlink(long owner, long chat) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String table : new String[]{"folder", "media_pick", "copy_choice", "linked_media", "linked_scan"}) {
                db.delete(table, "owner=? AND chat=?", new String[]{Long.toString(owner), Long.toString(chat)});
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void queue(long owner, long chat, List<String> uris) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String uri : uris) db.execSQL("INSERT OR IGNORE INTO media_pick VALUES(?,?,?)",
                new Object[]{owner, chat, uri});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    List<Pick> queued(long owner) {
        ArrayList<Pick> picks = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT chat,uri FROM media_pick WHERE owner=? ORDER BY rowid",
                new String[]{Long.toString(owner)})) {
            while (c.moveToNext()) picks.add(new Pick(c.getLong(0), c.getString(1)));
        }
        return picks;
    }

    boolean finishPick(long owner, Pick pick) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("media_pick", "owner=? AND chat=? AND uri=?", new String[]{
            Long.toString(owner), Long.toString(pick.chat()), pick.uri()});
        try (Cursor c = db.rawQuery("SELECT 1 FROM media_pick WHERE uri=? LIMIT 1",
                new String[]{pick.uri()})) {
            return !c.moveToFirst();
        }
    }

    String digest(long chat, long message) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT digest FROM media_digest WHERE chat=? AND message=?",
                new String[]{Long.toString(chat), Long.toString(message)})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    void digest(long chat, long message, String digest) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO media_digest VALUES(?,?,?)",
            new Object[]{chat, message, digest});
    }

    List<Folder> folders(long owner) {
        ArrayList<Folder> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT uri,name,chat,owner,status FROM folder WHERE owner=? ORDER BY name COLLATE NOCASE",
                new String[]{Long.toString(owner)})) {
            while (c.moveToNext()) result.add(new Folder(c.getString(0), c.getString(1),
                c.getLong(2), c.getLong(3), c.getString(4)));
        }
        return result;
    }

    void add(Folder folder) {
        ContentValues values = new ContentValues();
        values.put("uri", folder.uri());
        values.put("name", folder.name());
        values.put("chat", folder.chat());
        values.put("owner", folder.owner());
        values.put("status", folder.status());
        getWritableDatabase().insertOrThrow("folder", null, values);
    }

    void status(long chat, String status) {
        ContentValues values = new ContentValues();
        values.put("status", status);
        getWritableDatabase().update("folder", values, "chat=?", new String[]{Long.toString(chat)});
    }

    Receipt receipt(long chat, String marker) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,sent FROM receipt WHERE chat=? AND marker=?",
                new String[]{Long.toString(chat), marker})) {
            return c.moveToFirst() ? new Receipt(c.getLong(0), c.getInt(1) != 0) : null;
        }
    }

    void remember(long chat, String marker, long message, boolean sent) {
        ContentValues values = new ContentValues();
        values.put("chat", chat);
        values.put("marker", marker);
        values.put("id", message);
        values.put("sent", sent ? 1 : 0);
        getWritableDatabase().replaceOrThrow("receipt", null, values);
    }

    static String markerOf(TdApi.Message message) {
        if (!(message.content instanceof TdApi.MessageDocument document)) return null;
        String marker = document.caption.text.split("\n", 2)[0];
        return marker.matches(TAG + "[0-9a-f]{64}") ? marker : null;
    }

    static String tag(String identity, long size, long modified) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            (identity + "\n" + size + "\n" + modified).getBytes(StandardCharsets.UTF_8));
        return TAG + hex(digest);
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
