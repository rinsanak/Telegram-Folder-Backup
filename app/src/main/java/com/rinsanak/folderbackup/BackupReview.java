package com.rinsanak.folderbackup;

import android.content.Context;
import android.net.Uri;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.drinkless.tdlib.TdApi;

final class BackupReview {
    static List<TdApi.Message> messages(Telegram telegram, long chat, long owner) throws Exception {
        var messages = new ArrayList<TdApi.Message>();
        long cursor = 0;
        do {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var page = AlbumFiles.historyPage(telegram, chat, owner, cursor);
            java.util.Collections.addAll(messages, page.messages);
            if (cursor == page.nextFromMessageId) break;
            cursor = page.nextFromMessageId;
        } while (cursor != 0);
        return messages;
    }

    static String verify(Context context, Telegram telegram, BackupStore.Folder folder) throws Exception {
        var local = SyncWorker.scanFolder(context, folder, () -> false);
        SyncWorker.validateGroup(telegram, folder.chat());
        var markers = new HashSet<String>();
        var ids = new HashSet<Long>();
        var missingLocal = new HashSet<String>();
        for (var message : messages(telegram, folder.chat(), folder.owner())) {
            markers.add(BackupStore.markerOf(message));
            ids.add(message.id);
            String path = MediaCaption.path(((TdApi.MessageDocument) message.content).caption.text);
            if (path != null && !local.containsKey(path)) missingLocal.add(path);
        }
        int verified = 0;
        int missingRemote = 0;
        try (BackupStore store = new BackupStore(context)) {
            for (var entry : local.values()) {
                String marker = SyncWorker.marker(entry);
                var receipt = store.receipt(folder.chat(), marker);
                if (markers.contains(marker) || (receipt != null && receipt.sent() && ids.contains(receipt.id()))) verified++;
                else if (receipt != null && receipt.sent()) missingRemote++;
            }
        }
        return "Confirmed in Telegram · " + verified + "\nWaiting for backup · "
            + (local.size() - verified - missingRemote)
            + "\nPreviously backed up, now missing in Telegram · " + missingRemote
            + "\nBacked-up paths absent from the phone folder · " + missingLocal.size();
    }

    static String digest(Context context, Uri uri) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = "file".equals(uri.getScheme())
                ? new java.io.FileInputStream(SyncWorker.privateFile(context, uri))
                : context.getContentResolver().openInputStream(uri)) {
            if (stream == null) throw new IOException("The pending file is unavailable.");
            byte[] buffer = new byte[65536];
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                digest.update(buffer, 0, count);
            }
        }
        return BackupStore.hex(digest.digest());
    }

    static List<AlbumFiles.Media> matches(Telegram telegram, long owner, long target,
            List<BackupStore.Folder> folders, String digest) throws Exception {
        var matches = new ArrayList<AlbumFiles.Media>();
        for (var folder : folders) {
            if (folder.chat() == target) continue;
            try {
                for (var message : messages(telegram, folder.chat(), owner)) {
                    var media = AlbumFiles.media(message, folder.name());
                    if (media != null && digest.equals(media.digest())) matches.add(media);
                }
            } catch (java.util.concurrent.ExecutionException e) {
                if (!(e.getCause() instanceof Telegram.ApiException api)
                        || (api.code != 400 && api.code != 403 && api.code != 404)) throw e;
            }
        }
        return matches;
    }
}
