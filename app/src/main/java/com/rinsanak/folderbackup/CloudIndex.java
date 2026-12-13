package com.rinsanak.folderbackup;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.drinkless.tdlib.TdApi;

final class CloudIndex {
    private record Album(Map<String, Long> hashes, List<AlbumFiles.Media> legacy,
                         java.util.Set<String> markers) {}
    private final Telegram telegram;
    private final BackupStore store;
    private final long owner;
    private final List<BackupStore.Folder> folders;
    private final Map<Long, Album> albums = new HashMap<>();

    CloudIndex(Telegram telegram, BackupStore store, long owner, List<BackupStore.Folder> folders) {
        this.telegram = telegram;
        this.store = store;
        this.owner = owner;
        this.folders = folders;
    }

    private Album album(long chat) throws Exception {
        Album existing = albums.get(chat);
        if (existing != null) return existing;
        var hashes = new HashMap<String, Long>();
        var legacy = new ArrayList<AlbumFiles.Media>();
        var markers = new java.util.HashSet<String>();
        long from = 0;
        do {
            var page = AlbumFiles.historyPage(telegram, chat, owner, from);
            for (TdApi.Message message : page.messages) {
                AlbumFiles.Media media = AlbumFiles.media(message, "");
                if (media == null) continue;
                markers.add(media.marker());
                String hash = media.digest() == null ? store.digest(chat, media.id()) : media.digest();
                if (hash == null) legacy.add(media);
                else hashes.put(hash, media.id());
            }
            if (page.nextFromMessageId == from) break;
            from = page.nextFromMessageId;
        } while (from != 0);
        Album loaded = new Album(hashes, legacy, markers);
        albums.put(chat, loaded);
        return loaded;
    }

    java.util.Set<String> markers(long chat) throws Exception {
        return album(chat).markers();
    }

    long find(long chat, String digest, long size, boolean includeLegacy) throws Exception {
        Album album = album(chat);
        Long id = album.hashes().get(digest);
        if (id != null && available(chat, id)) return id;
        if (!includeLegacy) return 0;
        var candidates = album.legacy().iterator();
        while (candidates.hasNext()) {
            AlbumFiles.Media old = candidates.next();
            if (old.size() > 0 && old.size() != size) continue;
            if (!available(chat, old.id())) {
                candidates.remove();
                continue;
            }
            TdApi.File local = telegram.request(new TdApi.DownloadFile(
                old.document().document.id, 4, 0, 0, true), 900);
            if (!local.local.isDownloadingCompleted) throw new IOException("Could not verify an older Telegram copy.");
            String hash = Documents.digest(new File(local.local.path));
            store.digest(chat, old.id(), hash);
            album.hashes().put(hash, old.id());
            candidates.remove();
            if (hash.equals(digest)) return old.id();
        }
        return 0;
    }

    String otherAlbum(long destination, String digest, long size) throws Exception {
        for (BackupStore.Folder folder : folders) {
            if (folder.chat() == destination) continue;
            try {
                if (find(folder.chat(), digest, size, false) != 0) return folder.name();
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof Telegram.ApiException api)
                        || (api.code != 400 && api.code != 403 && api.code != 404)) throw e;
            }
        }
        return null;
    }

    void sent(long chat, String hash, long message) {
        Album known = albums.get(chat);
        if (known != null) known.hashes().put(hash, message);
        store.digest(chat, message, hash);
    }

    private boolean available(long chat, long id) throws Exception {
        try {
            return AlbumFiles.media(telegram.request(new TdApi.GetMessage(chat, id), 30), "") != null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Telegram.ApiException api && api.code == 404) return false;
            throw e;
        }
    }
}
