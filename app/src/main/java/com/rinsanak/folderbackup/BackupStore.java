package com.rinsanak.folderbackup;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.drinkless.tdlib.TdApi;

final class BackupStore extends SQLiteOpenHelper {
    static final String GROUP_PREFIX = "Folder Backup • ";
    static final String TAG = "tfbackup";
    record Folder(String uri, String name, long chat, long owner, String status) {}
    record Receipt(long id, boolean sent) {}

    BackupStore(Context context) { super(context, "backup.db", null, 1); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE folder(uri TEXT NOT NULL, name TEXT NOT NULL, chat INTEGER NOT NULL,"
            + " owner INTEGER NOT NULL, status TEXT NOT NULL, PRIMARY KEY(uri,owner), UNIQUE(chat))");
        db.execSQL("CREATE TABLE receipt(chat INTEGER NOT NULL, marker TEXT NOT NULL,"
            + " id INTEGER NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY(chat,marker))");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Database migration is missing");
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
        String text = document.caption.text;
        return text.matches(TAG + "[0-9a-f]{64}") ? text : null;
    }

    static String tag(String identity, long size, long modified) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            (identity + "\n" + size + "\n" + modified).getBytes(StandardCharsets.UTF_8));
        StringBuilder tag = new StringBuilder(TAG);
        for (byte value : digest) {
            tag.append(Character.forDigit((value >>> 4) & 15, 16));
            tag.append(Character.forDigit(value & 15, 16));
        }
        return tag.toString();
    }
}
