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

    record TrashEntry(Media media, String originalAlbum, CloudTrash.Origin origin) {}
    record Move(CloudTrash.Origin origin, long target) {}

    private static final Object CHANGE_LOCK = new Object();
    private final Context context;
    private final Telegram telegram;
    private final CloudTrash cloudTrash;

    AlbumFiles(Context context, Telegram telegram) {
        this.context = context;
        this.telegram = telegram;
        cloudTrash = new CloudTrash(telegram);
    }

    static Media media(TdApi.Message message, String album) {
        String marker = BackupStore.markerOf(message);
        if (marker == null || message.sendingState != null
                || !(message.content instanceof TdApi.MessageDocument entry)) return null;
        String[] caption = entry.caption.text.split("\\n", 4);
        String digest = caption.length > 1 && caption[1].matches("[0-9a-f]{64}") ? caption[1] : null;
        String type = caption.length >= 3 && ("Photo".equals(caption[2]) || "Video".equals(caption[2]))
            ? caption[2] : Documents.mediaType(entry.document.mimeType, entry.document.fileName);
        return new Media(message.chatId, message.id, album, marker, digest, type, entry.document);
    }

    TdApi.FoundChatMessages page(long chat, long owner, long from) throws Exception {
        return historyPage(telegram, chat, owner, from);
    }

    static TdApi.FoundChatMessages historyPage(Telegram telegram, long chat, long owner, long from)
            throws Exception {
        // Telegram does not support every combination of sender, query and file search filters.
        // Keep the Telegram history cursor even when this page contains only service messages.
        TdApi.Messages history = telegram.request(new TdApi.GetChatHistory(chat, from, 0, 100, false), 45);
        return filterHistoryPage(history, owner, from);
    }

    static TdApi.FoundChatMessages filterHistoryPage(TdApi.Messages history, long owner, long from) {
        var media = new ArrayList<TdApi.Message>();
        long next = 0;
        for (TdApi.Message message : history.messages) {
            if (message == null || message.id <= 0 || (from != 0 && message.id >= from)) continue;
            if (next == 0 || message.id < next) next = message.id;
            if (ownedBy(message, owner) && message.sendingState == null
                    && BackupStore.markerOf(message) != null) media.add(message);
        }
        return new TdApi.FoundChatMessages(-1, media.toArray(new TdApi.Message[0]), next);
    }

    static TdApi.Message findMarker(Telegram telegram, long chat, long owner, String marker, String caption)
            throws Exception {
        long from = 0;
        do {
            TdApi.FoundChatMessages page = historyPage(telegram, chat, owner, from);
            for (TdApi.Message message : page.messages) {
                if (matches(message, owner, marker, caption)) return message;
            }
            from = page.nextFromMessageId;
        } while (from != 0);
        return null;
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

    Move move(Media source, long target, long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            if (source.chat() == target) throw new IOException("Choose a different destination album.");
            SyncWorker.validateGroup(telegram, source.chat());
            SyncWorker.validateGroup(telegram, target);
            try (CloudTrash.Moves moves = new CloudTrash.Moves(context); BackupStore store = new BackupStore(context)) {
                Move move = moves.find(owner, source.chat(), source.id());
                if (move != null && move.target() != target) {
                    throw new IOException("Finish or undo the earlier move before choosing another album.");
                }
                TdApi.Message live = get(source.chat(), source.id());
                String marker = moveMarker(source.chat(), source.id());
                if (live == null) {
                    if (move != null && findCopy(store, target, owner, marker, moveCaption(move, marker)) != null) {
                        return move;
                    }
                    throw new IOException("The original Telegram message is unavailable.");
                }
                CloudTrash.Origin original = origin(live, source, owner);
                if (move == null) {
                    move = new Move(original, target);
                    moves.add(owner, move);
                } else if (!move.origin().equals(original)) {
                    throw new IOException("The original Telegram caption changed. Reopen the album and try again.");
                }
                copy(store, target, owner, marker, moveCaption(move, marker), live);
                store.remember(source.chat(), source.marker(), source.id(), true);
                delete(source.chat(), source.id());
                return move;
            }
        }
    }

    List<Move> recentMoves(long owner) {
        try (CloudTrash.Moves moves = new CloudTrash.Moves(context)) {
            return moves.recent(owner);
        }
    }

    void undoMove(Move move, long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            CloudTrash.Origin original = move.origin();
            try (CloudTrash.Moves moves = new CloudTrash.Moves(context); BackupStore store = new BackupStore(context)) {
                if (!move.equals(moves.find(owner, original.chat(), original.id()))) return;
                SyncWorker.validateGroup(telegram, original.chat());
                SyncWorker.validateGroup(telegram, move.target());
                String marker = moveMarker(original.chat(), original.id());
                String caption = moveCaption(move, marker);
                TdApi.Message destination = findCopy(store, move.target(), owner, marker, caption);
                BackupStore.Receipt receipt = store.receipt(move.target(), marker);
                if (destination == null && receipt != null && !receipt.sent()) {
                    TdApi.Message live = get(original.chat(), original.id());
                    if (!matches(live, owner, original.caption().split("\n", 2)[0], original.caption())) {
                        throw new IOException("The original Telegram message is unavailable while the move is pending.");
                    }
                    destination = copy(store, move.target(), owner, marker, caption, live);
                }
                ensureOriginal(store, original, owner, destination);
                if (destination != null) delete(move.target(), destination.id);
                moves.remove(owner, original);
            }
        }
    }

    TrashEntry trash(Media source, long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            return trashLocked(source, owner);
        }
    }

    List<TrashEntry> trashEntries(long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            List<TrashEntry> entries = new ArrayList<>();
            long chat = cloudTrash.group(owner, false);
            if (chat == 0) return entries;
            Map<Long, String> albums = new HashMap<>();
            long from = 0;
            while (true) {
                TdApi.FoundChatMessages result = page(chat, owner, from);
                for (TdApi.Message message : result.messages) {
                    CloudTrash.Origin original = CloudTrash.origin(message);
                    Media item = media(message, "Cloud Trash");
                    if (item == null || original == null || !ownedBy(message, owner)) continue;
                    String album = albums.get(original.chat());
                    if (album == null) {
                        album = originalAlbum(original.chat());
                        albums.put(original.chat(), album);
                    }
                    entries.add(new TrashEntry(item, album, original));
                }
                if (result.nextFromMessageId == 0 || result.nextFromMessageId == from) return entries;
                from = result.nextFromMessageId;
            }
        }
    }

    void restore(TrashEntry entry, long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            long chat = cloudTrash.group(owner, false);
            if (chat == 0 || chat != entry.media().chat()) throw new IOException("The Cloud Trash group is unavailable.");
            CloudTrash.Origin original = entry.origin();
            SyncWorker.validateGroup(telegram, original.chat());
            TdApi.Message discarded = get(chat, entry.media().id());
            if (discarded != null && (!original.equals(CloudTrash.origin(discarded))
                    || discarded.sendingState != null || !ownedBy(discarded, owner))) {
                throw new IOException("The Cloud Trash message changed. Reload Cloud Trash and try again.");
            }
            try (BackupStore store = new BackupStore(context)) {
                ensureOriginal(store, original, owner, discarded);
                if (discarded != null) delete(chat, discarded.id);
            }
        }
    }

    void deleteCopy(Media copy, Media keep) throws Exception {
        deleteCopy(copy, keep, telegram.request(new TdApi.GetMe(), 30).id);
    }

    TrashEntry deleteCopy(Media copy, Media keep, long owner) throws Exception {
        synchronized (CHANGE_LOCK) {
            requireOwner(owner);
            if (copy.chat() == keep.chat() && copy.id() == keep.id()) {
                throw new IOException("Choose a different copy to keep.");
            }
            TdApi.Message remaining = get(keep.chat(), keep.id());
            if (remaining == null || media(remaining, keep.album()) == null || !ownedBy(remaining, owner)
                    || !keep.marker().equals(BackupStore.markerOf(remaining))) {
                throw new IOException("The copy to keep is unavailable. Scan again.");
            }
            return trashLocked(copy, owner);
        }
    }

    private TrashEntry trashLocked(Media source, long owner) throws Exception {
        SyncWorker.validateGroup(telegram, source.chat());
        TdApi.Message live = get(source.chat(), source.id());
        CloudTrash.Origin original = live == null ? null : origin(live, source, owner);
        long chat = cloudTrash.group(owner, live != null);
        if (chat == 0) throw new IOException("The original Telegram message is unavailable.");
        String marker = CloudTrash.marker(source.chat(), source.id());
        try (BackupStore store = new BackupStore(context)) {
            TdApi.Message confirmed;
            if (original == null) {
                confirmed = findCopy(store, chat, owner, marker, null);
                original = confirmed == null ? null : CloudTrash.origin(confirmed);
                if (original == null || !source.marker().equals(original.caption().split("\n", 2)[0])) {
                    throw new IOException("The original Telegram message is unavailable.");
                }
            } else {
                String caption = CloudTrash.caption(original, marker);
                confirmed = copy(store, chat, owner, marker, caption, live);
                store.remember(source.chat(), source.marker(), source.id(), true);
                delete(source.chat(), source.id());
            }
            return new TrashEntry(media(confirmed, "Cloud Trash"), source.album(), original);
        }
    }

    private void ensureOriginal(BackupStore store, CloudTrash.Origin original, long owner, TdApi.Message copy)
            throws Exception {
        String marker = original.caption().split("\n", 2)[0];
        TdApi.Message restored = get(original.chat(), original.id());
        if (!matches(restored, owner, marker, original.caption())) {
            restored = copy == null ? findCopy(store, original.chat(), owner, marker, original.caption())
                : copy(store, original.chat(), owner, marker, original.caption(), copy);
            if (restored == null) throw new IOException("The recovery copy is unavailable in Telegram.");
        }
        if (copy != null) verifyFile(restored, ((TdApi.MessageDocument) copy.content).document.document);
        store.remember(original.chat(), marker, restored.id, true);
    }

    private TdApi.Message copy(BackupStore store, long target, long owner, String marker, String caption,
                               TdApi.Message source) throws Exception {
        TdApi.Message confirmed = findCopy(store, target, owner, marker, caption);
        if (confirmed == null) {
            BackupStore.Receipt receipt = store.receipt(target, marker);
            long pending = receipt != null && !receipt.sent() ? receipt.id() : 0;
            store.remember(target, marker, pending, false);
            TdApi.MessageDocument document = (TdApi.MessageDocument) source.content;
            confirmed = telegram.sendDocument(target, marker, caption,
                new TdApi.InputFileId(document.document.document.id), null, pending,
                id -> store.remember(target, marker, id, false));
        }
        if (!matches(confirmed, owner, marker, caption)) {
            throw new IOException("Telegram did not confirm the destination copy.");
        }
        verifyFile(confirmed, ((TdApi.MessageDocument) source.content).document.document);
        store.remember(target, marker, confirmed.id, true);
        return confirmed;
    }

    private static void verifyFile(TdApi.Message message, TdApi.File expected) throws IOException {
        TdApi.File actual = ((TdApi.MessageDocument) message.content).document.document;
        String expectedId = expected.remote == null ? "" : expected.remote.uniqueId;
        String actualId = actual.remote == null ? "" : actual.remote.uniqueId;
        if ((expectedId != null && !expectedId.isEmpty() && actualId != null && !actualId.isEmpty()
                && !expectedId.equals(actualId)) || (expected.size > 0 && actual.size > 0 && expected.size != actual.size)) {
            throw new IOException("The confirmed Telegram message contains a different file.");
        }
    }

    private TdApi.Message findCopy(BackupStore store, long target, long owner, String marker, String caption)
            throws Exception {
        BackupStore.Receipt receipt = store.receipt(target, marker);
        if (receipt != null && receipt.id() != 0) {
            TdApi.Message found = get(target, receipt.id());
            if (matches(found, owner, marker, caption)) return found;
        }
        TdApi.Message match = findMarker(telegram, target, owner, marker, caption);
        if (match == null) return null;
        TdApi.Message current = get(target, match.id);
        return matches(current, owner, marker, caption) ? current : null;
    }

    private static boolean matches(TdApi.Message message, long owner, String marker, String caption) {
        return message != null && message.sendingState == null && ownedBy(message, owner)
            && marker.equals(BackupStore.markerOf(message)) && (caption == null
                || caption.equals(((TdApi.MessageDocument) message.content).caption.text));
    }

    private static boolean ownedBy(TdApi.Message message, long owner) {
        return message.senderId instanceof TdApi.MessageSenderUser sender && sender.userId == owner;
    }

    private TdApi.Message get(long chat, long id) throws Exception {
        try {
            return telegram.request(new TdApi.GetMessage(chat, id), 30);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Telegram.ApiException api && (api.code == 404 || (api.code == 400
                    && ("Message not found".equalsIgnoreCase(api.getMessage())
                        || "MESSAGE_ID_INVALID".equals(api.getMessage()))))) return null;
            throw e;
        }
    }

    private void delete(long chat, long id) throws Exception {
        telegram.request(new TdApi.DeleteMessages(chat, new long[]{id}, true), 45);
    }

    private void requireOwner(long owner) throws Exception {
        if (telegram.request(new TdApi.GetMe(), 30).id != owner) {
            throw new IOException("The active Telegram account changed. Reopen Library and try again.");
        }
    }

    private static CloudTrash.Origin origin(TdApi.Message live, Media source, long owner) throws IOException {
        if (!matches(live, owner, source.marker(), null)) {
            throw new IOException("The original Telegram message changed. Reload the album and try again.");
        }
        return new CloudTrash.Origin(source.chat(), source.id(), ((TdApi.MessageDocument) live.content).caption.text);
    }

    private static String moveMarker(long chat, long id) throws Exception {
        return BackupStore.tag("move:" + chat, id, 0);
    }

    private static String moveCaption(Move move, String marker) {
        return MediaCaption.copy(move.origin().caption(), marker);
    }

    private String originalAlbum(long chat) throws Exception {
        try {
            String title = telegram.request(new TdApi.GetChat(chat), 30).title;
            return title.startsWith(BackupStore.GROUP_PREFIX) ? title.substring(BackupStore.GROUP_PREFIX.length()) : title;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Telegram.ApiException api && (api.code == 400 || api.code == 404)) {
                return "Original album";
            }
            throw e;
        }
    }
}
