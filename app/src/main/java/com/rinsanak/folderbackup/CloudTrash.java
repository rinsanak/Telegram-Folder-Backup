package com.rinsanak.folderbackup;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.drinkless.tdlib.TdApi;

final class CloudTrash {
    private static final String TITLE = "TeleKeep • Trash";
    private static final String DESCRIPTION = "Private TeleKeep Cloud Trash. Contains recoverable copies of removed media.";
    private static final String RESTORE = "\ntelekeep-trash-v1 ";

    record Origin(long chat, long id, String caption) {}

    private final Telegram telegram;

    CloudTrash(Telegram telegram) { this.telegram = telegram; }

    long group(long owner, boolean create) throws Exception {
        String setting = "cloud-trash:" + owner;
        long saved = telegram.settings().getLong(setting, 0);
        if (saved != 0) {
            try {
                validate(telegram.request(new TdApi.GetChat(saved), 30));
                return saved;
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof Telegram.ApiException api) || (api.code != 404 && (api.code != 400
                        || (!"Chat not found".equalsIgnoreCase(api.getMessage())
                            && !"CHAT_ID_INVALID".equals(api.getMessage()))))) throw e;
            }
        }

        TdApi.Chat chat = find(telegram.request(new TdApi.SearchChats("TeleKeep", null, 100), 30).chatIds);
        if (chat == null) {
            chat = find(telegram.request(new TdApi.SearchChatsOnServer("TeleKeep", null, 100), 30).chatIds);
        }
        if (chat == null) {
            if (!create) return 0;
            chat = telegram.request(new TdApi.CreateNewSupergroupChat(TITLE, false, false,
                DESCRIPTION, null, 0, false), 60);
        }
        validate(chat);
        telegram.settings().edit().putLong(setting, chat.id).commit();
        return chat.id;
    }

    private TdApi.Chat find(long[] chatIds) throws Exception {
        for (long id : chatIds) {
            TdApi.Chat chat = telegram.request(new TdApi.GetChat(id), 15);
            if (!TITLE.equals(chat.title) || !(chat.type instanceof TdApi.ChatTypeSupergroup type)) continue;
            TdApi.SupergroupFullInfo info = telegram.request(new TdApi.GetSupergroupFullInfo(type.supergroupId), 30);
            if (DESCRIPTION.equals(info.description)) return chat;
        }
        return null;
    }

    private void validate(TdApi.Chat chat) throws Exception {
        if (!(chat.type instanceof TdApi.ChatTypeSupergroup type)) throw unsafe();
        TdApi.Supergroup group = telegram.request(new TdApi.GetSupergroup(type.supergroupId), 30);
        TdApi.SupergroupFullInfo info = telegram.request(new TdApi.GetSupergroupFullInfo(group.id), 30);
        if (group.isChannel || !(group.status instanceof TdApi.ChatMemberStatusCreator creator)
                || !creator.isMember || (group.usernames != null && group.usernames.activeUsernames.length > 0)
                || info.memberCount != 1 || !DESCRIPTION.equals(info.description)
                || chat.messageAutoDeleteTime != 0) throw unsafe();
    }

    private static IOException unsafe() {
        return new IOException("Cloud Trash must be a private Telegram group with only you and no auto-delete timer.");
    }

    static String marker(long chat, long id) throws Exception {
        return BackupStore.tag("trash:" + chat, id, 0);
    }

    static String caption(Origin original, String marker) {
        return MediaCaption.copy(original.caption(), marker) + RESTORE + original.chat() + " "
            + original.id() + " " + original.caption().split("\n", 2)[0];
    }

    static Origin origin(TdApi.Message message) throws Exception {
        String marker = BackupStore.markerOf(message);
        if (marker == null || !(message.content instanceof TdApi.MessageDocument document)) return null;
        String caption = document.caption.text;
        int start = caption.lastIndexOf(RESTORE);
        if (start == -1) return null;
        String[] fields = caption.substring(start + RESTORE.length()).split(" ", -1);
        if (fields.length != 3 || !fields[2].matches(BackupStore.TAG + "[0-9a-f]{64}")) return null;
        try {
            long chat = Long.parseLong(fields[0]);
            long id = Long.parseLong(fields[1]);
            if (chat == message.chatId || id <= 0 || !marker.equals(marker(chat, id))) return null;
            return new Origin(chat, id, MediaCaption.copy(caption.substring(0, start), fields[2]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static final class Moves extends SQLiteOpenHelper {
        Moves(Context context) { super(context, "cloud-moves.db", null, 1); }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE move(owner INTEGER NOT NULL, origin INTEGER NOT NULL, message INTEGER NOT NULL,"
                + " target INTEGER NOT NULL, caption TEXT NOT NULL, PRIMARY KEY(owner, origin, message))");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}

        void add(long owner, AlbumFiles.Move move) {
            Origin source = move.origin();
            getWritableDatabase().execSQL("INSERT INTO move VALUES(?,?,?,?,?)",
                new Object[]{owner, source.chat(), source.id(), move.target(), source.caption()});
        }

        AlbumFiles.Move find(long owner, long origin, long message) {
            try (Cursor rows = getReadableDatabase().rawQuery(
                    "SELECT target,caption FROM move WHERE owner=? AND origin=? AND message=?",
                    key(owner, origin, message))) {
                return rows.moveToFirst() ? new AlbumFiles.Move(new Origin(origin, message, rows.getString(1)),
                    rows.getLong(0)) : null;
            }
        }

        List<AlbumFiles.Move> recent(long owner) {
            List<AlbumFiles.Move> moves = new ArrayList<>();
            try (Cursor rows = getReadableDatabase().rawQuery(
                    "SELECT origin,message,target,caption FROM move WHERE owner=? ORDER BY rowid DESC LIMIT 50",
                    new String[]{Long.toString(owner)})) {
                while (rows.moveToNext()) {
                    moves.add(new AlbumFiles.Move(new Origin(rows.getLong(0), rows.getLong(1), rows.getString(3)),
                        rows.getLong(2)));
                }
            }
            return moves;
        }

        void remove(long owner, Origin source) {
            getWritableDatabase().delete("move", "owner=? AND origin=? AND message=?",
                key(owner, source.chat(), source.id()));
        }

        private static String[] key(long owner, long origin, long message) {
            return new String[]{Long.toString(owner), Long.toString(origin), Long.toString(message)};
        }
    }
}
