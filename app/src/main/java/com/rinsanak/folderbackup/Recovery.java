package com.rinsanak.folderbackup;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.ProgressDialog;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.format.Formatter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import org.drinkless.tdlib.TdApi;

final class Recovery {
    private static final int PICK_DESTINATION = 110;
    private static final int PICK_ORIGINALS = 111;
    private static final int CONFIRM_TRASH = 112;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final String RESTORE_PREFS = "verified_restores";

    private record Scope(long owner, long chat, String album) {}
    private record Original(Uri selected, Uri media, String name, long size, String digest) {}
    private record Digest(String sha256, long size) {}
    private record Directory(String parent, String name) {}
    private record Match(long message, String marker, int file) {}

    private final MainActivity activity;
    private final Telegram telegram;
    private final AlbumFiles files;
    private final ContentResolver resolver;
    private Scope pending;
    private int pendingRequest;
    private long[] pendingSelection = new long[0];
    private Job running;

    Recovery(MainActivity activity, Telegram telegram, Bundle saved) {
        this.activity = activity;
        this.telegram = telegram;
        files = new AlbumFiles(activity, telegram);
        resolver = activity.getContentResolver();
        if (saved == null) return;
        pendingRequest = saved.getInt("recoveryRequest");
        if (pendingRequest == PICK_DESTINATION || pendingRequest == PICK_ORIGINALS) {
            pending = new Scope(saved.getLong("recoveryOwner"), saved.getLong("recoveryChat"),
                saved.getString("recoveryAlbum", ""));
            long[] selection = saved.getLongArray("recoverySelection");
            if (selection != null) pendingSelection = selection;
        }
    }

    void save(Bundle out) {
        out.putInt("recoveryRequest", pendingRequest);
        if (pending == null) return;
        out.putLong("recoveryOwner", pending.owner());
        out.putLong("recoveryChat", pending.chat());
        out.putString("recoveryAlbum", pending.album());
        out.putLongArray("recoverySelection", pendingSelection);
    }

    void close() {
        if (running == null) return;
        running.cancel();
        running.dialog.dismiss();
    }

    void chooseRestore(long owner, long chat, String album, List<AlbumFiles.Media> selection) {
        if (!available()) return;
        pendingSelection = selection.stream().mapToLong(AlbumFiles.Media::id).toArray();
        choose(new Scope(owner, chat, album), PICK_DESTINATION,
            new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
    }

    boolean canCleanup(long owner, long chat) {
        return Build.VERSION.SDK_INT >= 31 && SecondaryBackup.target(activity, owner, chat) != 0;
    }

    void chooseCleanup(long owner, long chat, String album) {
        if (!available()) return;
        if (Build.VERSION.SDK_INT < 31) {
            activity.toast("Free up phone space requires Android 12 or later.");
            return;
        }
        if (!canCleanup(owner, chat)) {
            activity.toast("Link a secondary group before freeing up phone space.");
            return;
        }
        choose(new Scope(owner, chat, album), PICK_ORIGINALS,
            new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
    }

    private boolean available() {
        if (running == null && pendingRequest == 0) return true;
        activity.toast("A file operation is already running.");
        return false;
    }

    private void choose(Scope scope, int request, Intent picker) {
        pending = scope;
        pendingRequest = request;
        try {
            activity.startActivityForResult(picker, request);
        } catch (RuntimeException e) {
            clearPending();
            activity.toast("Android could not open the file picker.");
        }
    }

    private void clearPending() {
        pending = null;
        pendingRequest = 0;
        pendingSelection = new long[0];
    }

    boolean receive(int request, int result, Intent data) {
        if (request != PICK_DESTINATION && request != PICK_ORIGINALS && request != CONFIRM_TRASH) return false;
        if (request != pendingRequest) return true;
        Scope scope = pending;
        long[] selection = pendingSelection;
        clearPending();
        if (request == CONFIRM_TRASH) {
            activity.toast(result == Activity.RESULT_OK
                ? "Verified files moved to Android Trash." : "Trash request canceled.");
        } else if (scope != null && result == Activity.RESULT_OK && data != null) {
            if (request == PICK_DESTINATION && data.getData() != null) {
                Uri tree = data.getData();
                launch("Restoring to phone", job -> restore(job, scope, tree, selection));
            } else if (request == PICK_ORIGINALS) {
                Set<Uri> originals = new LinkedHashSet<>();
                if (data.getData() != null) originals.add(data.getData());
                if (data.getClipData() != null) {
                    for (int index = 0; index < data.getClipData().getItemCount(); index++) {
                        Uri uri = data.getClipData().getItemAt(index).getUri();
                        if (uri != null) originals.add(uri);
                    }
                }
                if (!originals.isEmpty()) {
                    launch("Verifying phone files", job -> verifyCleanup(job, scope, originals));
                }
            }
        }
        return true;
    }

    private interface Work { void run(Job job) throws Exception; }

    private void launch(String title, Work work) {
        Job job = new Job(title);
        running = job;
        activity.io.execute(() -> {
            job.attach();
            try {
                job.check();
                work.run(job);
            } catch (InterruptedException e) {
                activity.toast(job.restored == 0 ? "Operation canceled."
                    : "Restore canceled. " + job.restored + " completed.");
            } catch (Exception e) {
                activity.toast((job.restored == 0 ? "" : job.restored + " restored. ") + MainActivity.error(e));
            } finally {
                job.detach();
                activity.runOnUiThread(() -> {
                    running = null;
                    if (!activity.isDestroyed()) job.dialog.dismiss();
                });
            }
        });
    }

    private final class Job {
        private final ProgressDialog dialog;
        private Thread worker;
        private volatile boolean canceled;
        private int restored;
        private final Map<Directory, String> directories = new LinkedHashMap<>();

        Job(String title) {
            dialog = new ProgressDialog(activity);
            dialog.setTitle(title);
            dialog.setMessage("Preparing…");
            dialog.setIndeterminate(true);
            dialog.setCancelable(false);
            dialog.setButton(ProgressDialog.BUTTON_NEGATIVE, "Cancel", (popup, which) -> cancel());
            dialog.show();
        }

        synchronized void attach() { worker = Thread.currentThread(); }
        synchronized void detach() { worker = null; }

        synchronized void cancel() {
            canceled = true;
            if (worker != null) worker.interrupt();
        }

        void check() throws InterruptedException {
            if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
        }

        void status(String message) {
            activity.runOnUiThread(() -> {
                if (dialog.isShowing()) dialog.setMessage(message);
            });
        }
    }

    private void confirmAccount(Scope scope) throws Exception {
        if (!telegram.ready() || telegram.request(new TdApi.GetMe(), 30).id != scope.owner()) {
            throw new IOException("Sign in to the Telegram account for this album.");
        }
    }

    private void restore(Job job, Scope scope, Uri tree, long[] selection) throws Exception {
        confirmAccount(scope);
        if (!DocumentsContract.isTreeUri(tree)) throw new IOException("Choose an Android folder to restore into.");
        String root = DocumentsContract.getTreeDocumentId(tree);
        if (selection.length > 0) {
            for (long id : selection) {
                job.check();
                TdApi.Message message = telegram.request(new TdApi.GetMessage(scope.chat(), id), 30);
                if (archived(message, scope) == null) throw new IOException("A selected Telegram file is unavailable.");
                restoreOne(job, scope, tree, root, message);
            }
        } else {
            long from = 0;
            Set<Long> pages = new HashSet<>();
            Set<Long> seen = new HashSet<>();
            do {
                job.check();
                TdApi.FoundChatMessages page = files.page(scope.chat(), scope.owner(), from);
                for (TdApi.Message message : page.messages) {
                    if (archived(message, scope) != null && seen.add(message.id)) {
                        restoreOne(job, scope, tree, root, message);
                    }
                }
                from = page.nextFromMessageId;
            } while (from != 0 && pages.add(from));
        }
        job.check();
        if (job.restored == 0) {
            activity.toast("This album has no files to restore.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 31 && !canCleanup(scope.owner(), scope.chat())) {
            activity.getSharedPreferences(RESTORE_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(scope.owner() + "/" + scope.chat(), true).apply();
            activity.runOnUiThread(activity::redraw);
        }
        activity.toast("Restored " + job.restored + (job.restored == 1 ? " file." : " files."));
    }

    private static AlbumFiles.Media archived(TdApi.Message message, Scope scope) {
        if (message == null || message.chatId != scope.chat()
                || !(message.senderId instanceof TdApi.MessageSenderUser sender) || sender.userId != scope.owner()) return null;
        return AlbumFiles.media(message, scope.album());
    }

    private void restoreOne(Job job, Scope scope, Uri tree, String root, TdApi.Message message) throws Exception {
        job.check();
        AlbumFiles.Media media = archived(message, scope);
        String originalName = media.document().fileName;
        String path = MediaCaption.path(((TdApi.MessageDocument) message.content).caption.text);
        String[] parts = safePath(path);
        boolean legacy = parts == null;
        if (legacy) parts = new String[]{Documents.safeName(originalName == null ? "file" : originalName)};
        String name = parts[parts.length - 1];
        job.status("Restoring " + name);
        TdApi.File saved = telegram.request(new TdApi.GetFile(media.document().document.id), 30);
        try {
            File input = download(saved);
            job.check();
            String directory = root;
            if (legacy) {
                directory = restoreDirectory(job, tree, directory, Documents.safeName(scope.album()));
            }
            for (int index = 0; index < parts.length - 1; index++) {
                job.check();
                directory = restoreDirectory(job, tree, directory, parts[index]);
            }
            List<Documents.Entry> siblings = Documents.children(resolver, tree, directory);
            name = unusedName(siblings, name);
            String mime = media.document().mimeType;
            if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";
            Uri target = create(tree, directory, mime, name, siblings);
            boolean complete = false;
            try {
                Digest copied;
                try (InputStream in = new FileInputStream(input);
                     OutputStream out = resolver.openOutputStream(target, "wt")) {
                    if (out == null) throw new IOException("Android could not write the restored file.");
                    copied = transfer(job, in, out);
                }
                if ((media.size() > 0 && copied.size() != media.size())
                        || (media.digest() != null && !media.digest().equals(copied.sha256()))
                        || !copied.equals(digest(job, target))) {
                    throw new IOException("Could not verify the restored file’s contents.");
                }
                job.check();
                complete = true;
                job.restored++;
            } finally {
                if (!complete) removeIncomplete(target);
            }
        } finally {
            releaseDownload(saved);
        }
    }

    static String[] safePath(String relative) {
        if (relative == null || relative.isEmpty()) return null;
        String[] parts = relative.split("/", -1);
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index];
            if (part.trim().isEmpty() || ".".equals(part) || "..".equals(part) || part.indexOf('\\') >= 0) return null;
            parts[index] = Documents.safeName(part);
        }
        return parts;
    }

    private String restoreDirectory(Job job, Uri tree, String parent, String name) throws Exception {
        Directory key = new Directory(parent, name);
        String cached = job.directories.get(key);
        if (cached != null) return cached;
        List<Documents.Entry> siblings = Documents.children(resolver, tree, parent);
        for (Documents.Entry sibling : siblings) {
            if (sibling.name().equals(name) && DocumentsContract.Document.MIME_TYPE_DIR.equals(sibling.mime())) {
                job.directories.put(key, sibling.id());
                return sibling.id();
            }
        }
        Uri created = create(tree, parent, DocumentsContract.Document.MIME_TYPE_DIR, unusedName(siblings, name), siblings);
        String id = DocumentsContract.getDocumentId(created);
        job.directories.put(key, id);
        return id;
    }

    static String unusedName(List<Documents.Entry> siblings, String name) {
        Set<String> taken = new HashSet<>();
        for (Documents.Entry sibling : siblings) taken.add(sibling.name().toLowerCase(java.util.Locale.ROOT));
        if (!taken.contains(name.toLowerCase(java.util.Locale.ROOT))) return name;
        int extensionStart = name.lastIndexOf('.');
        String base = extensionStart > 0 ? name.substring(0, extensionStart) : name;
        String extension = extensionStart > 0 ? name.substring(extensionStart) : "";
        for (int index = 1; ; index++) {
            String candidate = base + " (" + index + ")" + extension;
            if (!taken.contains(candidate.toLowerCase(java.util.Locale.ROOT))) return candidate;
        }
    }

    private Uri create(Uri tree, String parent, String mime, String name, List<Documents.Entry> siblings)
            throws Exception {
        Uri directory = DocumentsContract.buildDocumentUriUsingTree(tree, parent);
        Uri target = DocumentsContract.createDocument(resolver, directory, mime, name);
        if (target == null || !Objects.equals(directory.getAuthority(), target.getAuthority())) {
            throw new IOException("Android could not create " + name + ".");
        }
        String id = DocumentsContract.getDocumentId(target);
        if (id.equals(parent) || siblings.stream().anyMatch(entry -> entry.id().equals(id))) {
            throw new IOException("Android returned an existing file for " + name + ".");
        }
        return target;
    }

    private void removeIncomplete(Uri target) {
        try {
            DocumentsContract.deleteDocument(resolver, target);
        } catch (Exception ignored) {
            // If the provider cannot remove it, the unfinished file is left under its unique name.
        }
    }

    private File download(TdApi.File value) throws Exception {
        TdApi.File full = telegram.request(new TdApi.DownloadFile(value.id, 32, 0, 0, true), 900);
        if (!full.local.isDownloadingCompleted || full.local.path == null || full.local.path.isEmpty()) {
            throw new IOException("Telegram did not finish downloading the original.");
        }
        return new File(full.local.path);
    }

    private void releaseDownload(TdApi.File original) {
        if (Thread.currentThread().isInterrupted() || original.local.isDownloadingCompleted
                || original.local.isDownloadingActive) return;
        try {
            telegram.request(new TdApi.DeleteFile(original.id), 15);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // TDLib still owns the download cache if it cannot release this file.
        }
    }

    private Digest digest(Job job, Uri uri) throws Exception {
        try (InputStream in = resolver.openInputStream(uri)) {
            return transfer(job, in, null);
        }
    }

    private Digest originalDigest(Job job, Uri media) throws Exception {
        if (Build.VERSION.SDK_INT < 31) throw new IOException("Android cannot verify this media file.");
        Bundle options = new Bundle();
        options.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
        try (var descriptor = resolver.openTypedAssetFileDescriptor(MediaStore.setRequireOriginal(media), "*/*", options)) {
            if (descriptor == null) throw new IOException("Android could not read the original media file.");
            try (InputStream in = descriptor.createInputStream()) {
                return transfer(job, in, null);
            }
        }
    }

    private static Digest transfer(Job job, InputStream in, OutputStream out) throws Exception {
        if (in == null) throw new IOException("Android could not read the file.");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[BUFFER_SIZE];
        long size = 0;
        int count;
        while ((count = in.read(buffer)) != -1) {
            job.check();
            hash.update(buffer, 0, count);
            size += count;
            if (out != null) out.write(buffer, 0, count);
        }
        job.check();
        return new Digest(BackupStore.hex(hash.digest()), size);
    }

    private void verifyCleanup(Job job, Scope scope, Set<Uri> selected) throws Exception {
        if (!canCleanup(scope.owner(), scope.chat())) throw new IOException("Link a secondary group first.");
        confirmConnection();
        confirmAccount(scope);
        SyncWorker.validateGroup(telegram, scope.chat());

        Map<Uri, Original> originals = new LinkedHashMap<>();
        for (Uri uri : selected) {
            job.check();
            try {
                Uri media = mediaUri(uri);
                if (media == null || originals.containsKey(media)) continue;
                String mime = resolver.getType(uri);
                if (mime == null || !(mime.startsWith("image/") || mime.startsWith("video/"))) continue;
                String name;
                try (var cursor = resolver.query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor == null || !cursor.moveToFirst()) continue;
                    name = cursor.getString(0);
                }
                job.status("Reading " + (name == null ? "phone file" : name));
                Digest content = originalDigest(job, media);
                originals.put(media, new Original(uri, media, name, content.size(), content.sha256()));
            } catch (InterruptedException e) {
                throw e;
            } catch (IOException | RuntimeException ignored) {
                // Unsupported or unreadable items never enter a Trash request.
            }
        }

        Map<String, List<Original>> hashes = new LinkedHashMap<>();
        for (Original original : originals.values()) {
            hashes.computeIfAbsent(original.digest(), ignored -> new ArrayList<>()).add(original);
        }
        Map<String, Match> matched = findVerified(job, scope, hashes);
        var secondary = secondaryCopies(scope);
        Map<Original, Match> reviewed = new LinkedHashMap<>();
        for (Original original : originals.values()) {
            Match match = matched.get(original.digest());
            if (match != null) {
                var live = current(scope, match.message(), match.marker());
                if (live != null && SecondaryBackup.hasCopy(secondary.get(live.marker()), live, scope.chat())) {
                    reviewed.put(original, match);
                }
            }
        }
        if (reviewed.isEmpty()) throw new IOException("No selected files were confirmed in both Telegram groups.");
        activity.runOnUiThread(() -> {
            if (!job.canceled && !activity.isDestroyed() && !activity.isFinishing()) {
                review(scope, reviewed, selected.size() - reviewed.size());
            }
        });
    }

    private void review(Scope scope, Map<Original, Match> reviewed, int skipped) {
        long bytes = 0;
        StringBuilder list = new StringBuilder();
        for (Original original : reviewed.keySet()) {
            bytes += original.size();
            String name = original.name() == null ? "Phone file" : original.name().replaceAll("\\p{Cntrl}", "_");
            list.append('\n').append(name).append(" · ").append(Formatter.formatShortFileSize(activity, original.size()));
        }
        String details = "Estimated space after Android Trash is emptied · " + Formatter.formatShortFileSize(activity, bytes)
            + (skipped == 0 ? "" : "\nSkipped files · " + skipped) + "\n" + list;
        new AlertDialog.Builder(activity).setTitle("Verified phone files (" + reviewed.size() + ")")
            .setMessage(details).setNegativeButton("Cancel", null)
            .setPositiveButton("Continue to Trash", (dialog, which) -> {
                if (available()) launch("Checking for changes", job -> requestTrash(job, scope, reviewed));
            }).show();
    }

    private void confirmConnection() throws IOException {
        ConnectivityManager manager = activity.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        if (network == null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            throw new IOException("Connect to the internet to verify the Telegram backups.");
        }
    }

    private void requestTrash(Job job, Scope scope, Map<Original, Match> reviewed) throws Exception {
        if (Build.VERSION.SDK_INT < 31) throw new IOException("Free up phone space requires Android 12 or later.");
        confirmConnection();
        confirmAccount(scope);
        SyncWorker.validateGroup(telegram, scope.chat());
        var secondary = secondaryCopies(scope);

        List<Uri> verified = new ArrayList<>();
        Map<Match, Boolean> current = new LinkedHashMap<>();
        for (var entry : reviewed.entrySet()) {
            job.check();
            Original original = entry.getKey();
            Match match = entry.getValue();
            Boolean confirmed = current.get(match);
            if (confirmed == null) {
                AlbumFiles.Media live = current(scope, match.message(), match.marker());
                confirmed = live != null && match.file() == live.document().document.id
                    && hasRemoteCopy(live.document().document)
                    && SecondaryBackup.hasCopy(secondary.get(live.marker()), live, scope.chat())
                    && (live.digest() == null || original.digest().equals(live.digest()));
                current.put(match, confirmed);
            }
            if (!confirmed) continue;
            try {
                if (original.media().equals(mediaUri(original.selected()))
                        && original.digest().equals(originalDigest(job, original.media()).sha256())) verified.add(original.media());
            } catch (InterruptedException e) {
                throw e;
            } catch (IOException | RuntimeException ignored) {
                // A phone file may have changed or been removed during verification.
            }
        }

        if (verified.isEmpty()) throw new IOException("No selected phone files matched a verified Telegram original.");
        job.check();
        PendingIntent request = MediaStore.createTrashRequest(resolver, verified, true);
        activity.runOnUiThread(() -> {
            if (job.canceled || activity.isDestroyed() || activity.isFinishing()) return;
            int skipped = reviewed.size() - verified.size();
            if (skipped > 0) activity.toast(skipped + (skipped == 1 ? " file was skipped." : " files were skipped."));
            pendingRequest = CONFIRM_TRASH;
            try {
                activity.startIntentSenderForResult(request.getIntentSender(), CONFIRM_TRASH, null, 0, 0, 0);
            } catch (Exception e) {
                clearPending();
                activity.toast("Android could not open the Trash confirmation.");
            }
        });
    }

    private java.util.Map<String, TdApi.Message> secondaryCopies(Scope scope) throws Exception {
        long group = SecondaryBackup.target(activity, scope.owner(), scope.chat());
        if (group == 0) throw new IOException("Link a secondary group first.");
        SecondaryBackup.validate(telegram, group, false);
        return SecondaryBackup.index(BackupReview.messages(telegram, group, scope.owner()));
    }

    private Map<String, Match> findVerified(Job job, Scope scope, Map<String, List<Original>> hashes) throws Exception {
        Map<String, Match> matched = new LinkedHashMap<>();
        if (hashes.isEmpty()) return matched;
        Set<Long> pages = new HashSet<>();
        Set<Long> seen = new HashSet<>();
        long from = 0;
        do {
            job.check();
            TdApi.FoundChatMessages page = files.page(scope.chat(), scope.owner(), from);
            for (TdApi.Message message : page.messages) {
                job.check();
                AlbumFiles.Media candidate = archived(message, scope);
                if (candidate == null || !seen.add(candidate.id()) || !couldMatch(candidate, hashes, matched.keySet())) continue;
                AlbumFiles.Media live = current(scope, candidate.id(), candidate.marker());
                if (live == null || !couldMatch(live, hashes, matched.keySet())) continue;
                TdApi.File saved = telegram.request(new TdApi.GetFile(live.document().document.id), 30);
                if (!hasRemoteCopy(saved)) continue;
                job.status("Checking Telegram copy of " + live.document().fileName);
                try {
                    String digest;
                    try (InputStream in = new FileInputStream(download(saved))) {
                        digest = transfer(job, in, null).sha256();
                    }
                    if ((live.digest() == null || live.digest().equals(digest)) && hashes.containsKey(digest)) {
                        matched.putIfAbsent(digest, new Match(live.id(), live.marker(), saved.id));
                    }
                } finally {
                    releaseDownload(saved);
                }
                if (matched.size() == hashes.size()) return matched;
            }
            from = page.nextFromMessageId;
        } while (from != 0 && pages.add(from));
        return matched;
    }

    private static boolean hasRemoteCopy(TdApi.File file) {
        return file.remote.isUploadingCompleted && file.remote.id != null && !file.remote.id.isEmpty();
    }

    private static boolean couldMatch(AlbumFiles.Media file, Map<String, List<Original>> hashes, Set<String> matched) {
        if (file.digest() != null) return hashes.containsKey(file.digest()) && !matched.contains(file.digest());
        for (var entry : hashes.entrySet()) {
            if (matched.contains(entry.getKey())) continue;
            for (Original original : entry.getValue()) {
                if (file.size() > 0 && original.size() >= 0) {
                    if (file.size() == original.size()) return true;
                } else if (Objects.equals(file.document().fileName, original.name())) {
                    return true;
                }
            }
        }
        return false;
    }

    private AlbumFiles.Media current(Scope scope, long id, String marker) throws Exception {
        try {
            AlbumFiles.Media media = archived(telegram.request(new TdApi.GetMessage(scope.chat(), id), 30), scope);
            return media != null && marker.equals(media.marker()) ? media : null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Telegram.ApiException api && api.code == 404) return null;
            throw e;
        }
    }

    private Uri mediaUri(Uri original) {
        if (Build.VERSION.SDK_INT < 31 || !ContentResolver.SCHEME_CONTENT.equals(original.getScheme())) return null;
        Uri media;
        if (MediaStore.AUTHORITY.equals(original.getAuthority())) {
            media = original;
        } else if (DocumentsContract.isDocumentUri(activity, original)) {
            media = MediaStore.getMediaUri(activity, original);
        } else {
            return null;
        }
        if (media == null || !MediaStore.AUTHORITY.equals(media.getAuthority())
                || !ContentResolver.SCHEME_CONTENT.equals(media.getScheme())) return null;
        List<String> path = media.getPathSegments();
        if (!(path.size() == 3 && "file".equals(path.get(1)))
                && !(path.size() == 4 && ("images".equals(path.get(1)) || "video".equals(path.get(1)))
                    && "media".equals(path.get(2)))) return null;
        String volume = MediaStore.getVolumeName(media);
        if (!MediaStore.VOLUME_EXTERNAL.equals(volume) && !MediaStore.getExternalVolumeNames(activity).contains(volume)) {
            return null;
        }
        return ContentUris.parseId(media) > 0 ? media : null;
    }
}
