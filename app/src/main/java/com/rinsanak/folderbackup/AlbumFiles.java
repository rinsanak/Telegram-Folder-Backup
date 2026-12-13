package com.rinsanak.folderbackup;

import android.content.Context;
import android.text.format.Formatter;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.drinkless.tdlib.TdApi;

final class AlbumFiles {
    record Media(long chat, long id, String album, String marker, String digest, String type,
                 TdApi.Document document) {
        long size() { return document.document.size; }
        String label(Context context) {
            String name = type == null ? "Document" : type;
            return size() > 0 ? name + " · " + Formatter.formatShortFileSize(context, size()) : name;
        }
    }

    private final Context context;
    private final Telegram telegram;

    AlbumFiles(Context context, Telegram telegram) {
        this.context = context;
        this.telegram = telegram;
    }

    static Media media(TdApi.Message message, String album) {
        String marker = BackupStore.markerOf(message);
        if (marker == null || message.sendingState != null
                || !(message.content instanceof TdApi.MessageDocument entry)) return null;
        String[] caption = entry.caption.text.split("\\n", 3);
        String digest = caption.length > 1 && caption[1].matches("[0-9a-f]{64}") ? caption[1] : null;
        String type = caption.length == 3 && ("Photo".equals(caption[2]) || "Video".equals(caption[2]))
            ? caption[2] : Documents.mediaType(entry.document.mimeType, entry.document.fileName);
        return new Media(message.chatId, message.id, album, marker, digest, type, entry.document);
    }

    TdApi.FoundChatMessages page(long chat, long owner, long from) throws Exception {
        return telegram.request(new TdApi.SearchChatMessages(chat, null, "",
            new TdApi.MessageSenderUser(owner), from, 0, 45, new TdApi.SearchMessagesFilterDocument()), 45);
    }

    List<List<Media>> duplicates(Map<Long, String> albums, long owner) throws Exception {
        Map<Long, List<Media>> candidates = new LinkedHashMap<>();
        for (var album : albums.entrySet()) {
            long from = 0;
            while (true) {
                TdApi.FoundChatMessages page = page(album.getKey(), owner, from);
                for (TdApi.Message message : page.messages) {
                    Media media = media(message, album.getValue());
                    if (media != null) candidates.computeIfAbsent(media.size(), ignored -> new ArrayList<>()).add(media);
                }
                long next = page.nextFromMessageId;
                if (next == 0 || next == from) break;
                from = next;
            }
        }

        Map<String, List<Media>> groups = new LinkedHashMap<>();
        try (BackupStore store = new BackupStore(context)) {
            Map<Integer, String> seenFiles = new HashMap<>();
            boolean unknownSize = candidates.containsKey(0L);
            for (List<Media> files : candidates.values()) {
                if (files.size() < 2 && !unknownSize) continue;
                for (Media item : files) {
                    String digest = contentDigest(store, item, seenFiles);
                    groups.computeIfAbsent(digest, ignored -> new ArrayList<>()).add(item);
                }
            }
        }
        List<List<Media>> result = new ArrayList<>();
        for (List<Media> group : groups.values()) {
            if (group.size() > 1) result.add(group);
        }
        return result;
    }

    private String contentDigest(BackupStore store, Media entry, Map<Integer, String> seen) throws Exception {
        if (entry.digest() != null) return entry.digest();
        String cached = store.digest(entry.chat(), entry.id());
        if (cached != null) return cached;
        TdApi.File file = entry.document().document;
        String digest = seen.get(file.id);
        if (digest == null) {
            TdApi.File full = telegram.request(new TdApi.DownloadFile(file.id, 16, 0, 0, true), 900);
            if (!full.local.isDownloadingCompleted) throw new IOException("Could not read a file to check its contents.");
            digest = Documents.digest(new File(full.local.path));
            seen.put(file.id, digest);
        }
        store.digest(entry.chat(), entry.id(), digest);
        return digest;
    }

    void move(Media source, long target, long owner) throws Exception {
        SyncWorker.validateGroup(telegram, source.chat());
        SyncWorker.validateGroup(telegram, target);
        Media live = media(telegram.request(new TdApi.GetMessage(source.chat(), source.id()), 30), source.album());
        if (live == null) throw new IOException("The original Telegram message is unavailable.");
        String marker = BackupStore.tag("move:" + source.chat(), source.id(), 0);
        String caption = marker + (live.digest() == null ? "" : "\n" + live.digest() + "\n" + live.type());
        try (BackupStore store = new BackupStore(context)) {
            BackupStore.Receipt receipt = store.receipt(target, marker);
            TdApi.Message confirmed = receipt == null ? null : findCopy(target, owner, marker, receipt);
            if (confirmed == null) {
                long pending = receipt != null && !receipt.sent() ? receipt.id() : 0;
                store.remember(target, marker, pending, false);
                confirmed = telegram.sendDocument(target, marker, caption,
                    new TdApi.InputFileId(live.document().document.id), null, pending,
                    id -> store.remember(target, marker, id, false));
            }
            if (!marker.equals(BackupStore.markerOf(confirmed)) || confirmed.sendingState != null) {
                throw new IOException("Telegram did not confirm the destination copy.");
            }
            store.remember(target, marker, confirmed.id, true);
            store.remember(source.chat(), source.marker(), source.id(), true);
            telegram.request(new TdApi.DeleteMessages(source.chat(), new long[]{source.id()}, true), 45);
        }
    }

    private TdApi.Message findCopy(long target, long owner, String marker, BackupStore.Receipt receipt) throws Exception {
        if (receipt.sent()) {
            try {
                TdApi.Message found = telegram.request(new TdApi.GetMessage(target, receipt.id()), 30);
                if (marker.equals(BackupStore.markerOf(found)) && found.sendingState == null) return found;
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof Telegram.ApiException api) || api.code != 404) throw e;
            }
        }
        TdApi.FoundChatMessages found = telegram.request(new TdApi.SearchChatMessages(target,
            null, marker, new TdApi.MessageSenderUser(owner), 0, 0, 20, null), 45);
        for (TdApi.Message message : found.messages) {
            if (message.sendingState == null && marker.equals(BackupStore.markerOf(message))) return message;
        }
        return null;
    }

    void deleteCopy(Media copy, Media keep) throws Exception {
        SyncWorker.validateGroup(telegram, copy.chat());
        TdApi.Message remaining = telegram.request(new TdApi.GetMessage(keep.chat(), keep.id()), 30);
        if (media(remaining, keep.album()) == null) throw new IOException("The copy to keep is unavailable. Scan again.");
        try (BackupStore store = new BackupStore(context)) {
            store.remember(copy.chat(), copy.marker(), copy.id(), true);
            telegram.request(new TdApi.DeleteMessages(copy.chat(), new long[]{copy.id()}, true), 45);
        }
    }
}
