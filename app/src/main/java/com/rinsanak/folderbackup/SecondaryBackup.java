package com.rinsanak.folderbackup;

import android.content.Context;
import java.io.IOException;
import java.util.HashMap;
import org.drinkless.tdlib.TdApi;

final class SecondaryBackup {
    static final String PREFIX = "TeleKeep secondary/";
    interface Check { void run() throws Exception; }

    private static String key(long owner, long chat) { return "secondary/" + owner + "/" + chat; }

    static long target(Context context, long owner, long chat) {
        return Telegram.preferences(context).getLong(key(owner, chat), 0);
    }

    static String status(Context context, long owner, long chat) {
        return Telegram.preferences(context).getString(key(owner, chat) + "/status", "Secondary backup pending");
    }

    private static void status(Context context, long owner, long chat, String text) {
        Telegram.preferences(context).edit().putString(key(owner, chat) + "/status", text).apply();
    }

    static void link(Context context, Telegram telegram, long owner, long primary, long secondary) throws Exception {
        if (primary == secondary) throw new IOException("Choose a separate secondary group.");
        validate(telegram, secondary, false);
        var prefs = Telegram.preferences(context);
        for (var item : prefs.getAll().entrySet()) {
            if (!item.getKey().equals(key(owner, primary)) && item.getKey().startsWith("secondary/" + owner + "/")
                    && item.getValue() instanceof Long id && id == secondary) {
                throw new IOException("This secondary group is linked to another album.");
            }
        }
        prefs.edit().putLong(key(owner, primary), secondary)
            .putString(key(owner, primary) + "/status", "Secondary backup pending").apply();
    }

    static TdApi.Chat join(Telegram telegram, String invite) throws Exception {
        if (!invite.startsWith("https://t.me/+") && !invite.startsWith("https://t.me/joinchat/")) {
            throw new IOException("Enter the private Telegram group invite link.");
        }
        var info = telegram.request(new TdApi.CheckChatInviteLink(invite), 30);
        if (info.chatId == 0) {
            telegram.request(new TdApi.JoinChatByInviteLink(invite), 30);
            info = telegram.request(new TdApi.CheckChatInviteLink(invite), 30);
        }
        if (info.chatId == 0) throw new IOException("Telegram has not confirmed group access. If approval is required, try after approval.");
        return telegram.request(new TdApi.GetChat(info.chatId), 30);
    }

    static void validate(Telegram telegram, long id, boolean recovery) throws Exception {
        var chat = telegram.request(new TdApi.GetChat(id), 30);
        if (!(chat.type instanceof TdApi.ChatTypeSupergroup type)) throw unsafe();
        var group = telegram.request(new TdApi.GetSupergroup(type.supergroupId), 30);
        var info = telegram.request(new TdApi.GetSupergroupFullInfo(type.supergroupId), 30);
        boolean creator = group.status instanceof TdApi.ChatMemberStatusCreator c && c.isMember;
        boolean member = group.status instanceof TdApi.ChatMemberStatusMember
            || group.status instanceof TdApi.ChatMemberStatusAdministrator;
        if (group.isChannel || (!member && !(recovery && creator)) || info.memberCount < (recovery ? 1 : 2)
                || info.memberCount > 2 || chat.messageAutoDeleteTime != 0
                || (group.usernames != null && group.usernames.activeUsernames.length != 0)) throw unsafe();
    }

    private static IOException unsafe() {
        return new IOException("Use a private supergroup owned by your secondary account, with only your accounts and auto-delete off.");
    }

    static void sync(Context context, Telegram telegram, BackupStore store, BackupStore.Folder folder,
            Check check) throws Exception {
        long target = target(context, folder.owner(), folder.chat());
        if (target == 0) return;
        status(context, folder.owner(), folder.chat(), "Secondary backup pending");
        try {
            validate(telegram, target, false);
            var present = index(BackupReview.messages(telegram, target, folder.owner()));
            for (var source : BackupReview.messages(telegram, folder.chat(), folder.owner())) {
                check.run();
                if (target != target(context, folder.owner(), folder.chat())) return;
                String marker = BackupStore.markerOf(source);
                var saved = present.get(marker);
                if (saved == null) {
                    var document = (TdApi.MessageDocument) source.content;
                    saved = copy(telegram, store, target, marker,
                        document.caption.text + "\n" + PREFIX + folder.chat(), document.document.document);
                    present.put(marker, saved);
                }
                AlbumFiles.verifyFile(saved, ((TdApi.MessageDocument) source.content).document.document);
            }
            status(context, folder.owner(), folder.chat(), "Secondary backup confirmed");
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            status(context, folder.owner(), folder.chat(), "Secondary backup pending · " + MainActivity.error(e));
            throw e;
        }
    }

    private static TdApi.Message copy(Telegram telegram, BackupStore store, long target, String marker,
            String caption, TdApi.File file) throws Exception {
        var receipt = store.receipt(target, marker);
        long pending = receipt != null && !receipt.sent() ? receipt.id() : 0;
        var sent = telegram.sendDocument(target, marker, caption, new TdApi.InputFileId(file.id), null,
            pending, id -> store.remember(target, marker, id, false));
        if (sent.sendingState != null || !marker.equals(BackupStore.markerOf(sent))) {
            throw new IOException("Telegram did not confirm a backup copy.");
        }
        AlbumFiles.verifyFile(sent, file);
        store.remember(target, marker, sent.id, true);
        return sent;
    }

    static HashMap<String, TdApi.Message> index(Iterable<TdApi.Message> messages) {
        var indexed = new HashMap<String, TdApi.Message>();
        for (var message : messages) indexed.putIfAbsent(BackupStore.markerOf(message), message);
        return indexed;
    }

    static boolean hasCopy(TdApi.Message backup, AlbumFiles.Media primary, long sourceChat) {
        if (backup == null || !(backup.content instanceof TdApi.MessageDocument document)
                || !document.caption.text.endsWith("\n" + PREFIX + sourceChat)) return false;
        var first = primary.document().document;
        var second = document.document.document;
        return first.remote != null && second.remote != null && first.remote.isUploadingCompleted
            && second.remote.isUploadingCompleted && first.remote.uniqueId != null
            && !first.remote.uniqueId.isEmpty() && first.remote.uniqueId.equals(second.remote.uniqueId)
            && first.size > 0 && first.size == second.size;
    }

    static int recover(Context context, Telegram telegram, long owner, long secondary, long destination)
            throws Exception {
        validate(telegram, secondary, true);
        SyncWorker.validateGroup(telegram, destination);
        var existing = index(BackupReview.messages(telegram, destination, owner));
        int restored = 0;
        long from = 0;
        try (BackupStore store = new BackupStore(context)) {
            do {
                var page = telegram.request(new TdApi.GetChatHistory(secondary, from, 0, 100, false), 45);
                long next = 0;
                for (var message : page.messages) {
                    if (message.id <= 0 || (from != 0 && message.id >= from)) continue;
                    if (next == 0 || next > message.id) next = message.id;
                    String marker = BackupStore.markerOf(message);
                    if (marker == null || existing.containsKey(marker) || message.sendingState != null) continue;
                    var doc = (TdApi.MessageDocument) message.content;
                    String caption = doc.caption.text;
                    int suffix = caption.lastIndexOf("\n" + PREFIX);
                    if (suffix < 0) continue;
                    var copy = copy(telegram, store, destination, marker, caption.substring(0, suffix), doc.document.document);
                    existing.put(marker, copy);
                    restored++;
                }
                from = next;
            } while (from != 0);
        }
        return restored;
    }
}
