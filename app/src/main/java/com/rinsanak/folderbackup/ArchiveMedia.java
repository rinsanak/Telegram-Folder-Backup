package com.rinsanak.folderbackup;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.format.DateFormat;
import java.util.Comparator;
import java.util.Date;
import java.util.function.Consumer;
import org.drinkless.tdlib.TdApi;

record ArchiveMedia(AlbumFiles.Media media, String path, long uploaded, long captured, boolean dateChecked) {
    static final Comparator<ArchiveMedia> BY_CAPTURE_DATE = Comparator
        .comparingLong(ArchiveMedia::sortDate).reversed()
        .thenComparing(Comparator.comparingLong(ArchiveMedia::uploaded).reversed())
        .thenComparingLong(entry -> entry.media().chat())
        .thenComparing(Comparator.comparingLong((ArchiveMedia entry) -> entry.media().id()).reversed());

    private long sortDate() { return captured > 0 ? captured : uploaded; }

    boolean canReadDate() {
        return !dateChecked && ("Photo".equals(media.type()) || "Video".equals(media.type()));
    }

    String dateLabel(Context context) {
        if (captured > 0) return "Captured " + formatDate(context, captured);
        if (uploaded > 0) return "Uploaded " + formatDate(context, uploaded) + " · Capture date unknown";
        return "Capture date unknown";
    }

    static String formatDate(Context context, long millis) {
        return DateFormat.getMediumDateFormat(context).format(new Date(millis));
    }

    static void scan(AlbumFiles files, long chat, long owner, String title, Dates dates,
                     Consumer<ArchiveMedia> found) throws Exception {
        long from = 0;
        do {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            TdApi.FoundChatMessages page = files.page(chat, owner, from);
            for (TdApi.Message message : page.messages) {
                AlbumFiles.Media media = AlbumFiles.media(message, title);
                if (media == null) continue;
                String caption = ((TdApi.MessageDocument) message.content).caption.text;
                long captured = MediaCaption.capturedAt(caption);
                Long cached = captured == 0 ? dates.find(media) : null;
                found.accept(new ArchiveMedia(media, MediaCaption.path(caption), message.date * 1000L,
                    cached == null ? captured : cached, captured > 0 || cached != null));
            }
            long next = page.nextFromMessageId;
            if (next != 0 && from != 0 && next >= from) {
                throw new IllegalStateException("Telegram repeated a history page.");
            }
            from = next;
        } while (from != 0);
    }

    static final class Dates extends SQLiteOpenHelper {
        private final long owner;

        Dates(Context context, long owner) {
            super(context, "capture-dates.db", null, 1);
            this.owner = owner;
        }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE capture_date(owner INTEGER NOT NULL, file_key TEXT NOT NULL,"
                + " millis INTEGER NOT NULL, PRIMARY KEY(owner, file_key))");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}

        Long find(AlbumFiles.Media media) {
            try (var row = getReadableDatabase().query("capture_date", new String[]{"millis"},
                    "owner=? AND file_key=?", new String[]{Long.toString(owner), key(media)},
                    null, null, null)) {
                return row.moveToFirst() ? row.getLong(0) : null;
            }
        }

        void remember(AlbumFiles.Media media, long millis) {
            ContentValues values = new ContentValues(3);
            values.put("owner", owner);
            values.put("file_key", key(media));
            values.put("millis", millis);
            getWritableDatabase().replaceOrThrow("capture_date", null, values);
        }

        private static String key(AlbumFiles.Media media) {
            if (media.digest() != null) return "sha256:" + media.digest();
            TdApi.RemoteFile remote = media.document().document.remote;
            if (remote != null && remote.uniqueId != null && !remote.uniqueId.isEmpty()) {
                return "telegram:" + remote.uniqueId;
            }
            return "message:" + media.chat() + ":" + media.id();
        }
    }
}
