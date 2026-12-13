package com.rinsanak.folderbackup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.ForegroundInfo;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.drinkless.tdlib.TdApi;

public final class SyncWorker extends Worker {
    private static final String SYNC = "folder-backup-sync";
    private static final String SCHEDULE = "folder-backup-schedule";
    private static final String AUTOMATIC = "automatic";
    private static final String PICKS_ONLY = "picks_only";
    private static final ReentrantLock BACKUP_LOCK = new ReentrantLock();
    static final String DESCRIPTION = "Created by Telegram Folder Backup.";

    public SyncWorker(Context context, WorkerParameters parameters) { super(context, parameters); }

    static void enqueue(Context context) {
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.KEEP,
            new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network).build());
    }

    static void enqueuePicks(Context context) {
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.APPEND_OR_REPLACE,
            new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network)
                .setInputData(new Data.Builder().putBoolean(PICKS_ONLY, true).build()).build());
    }

    static void schedule(Context context, boolean enabled) {
        var manager = WorkManager.getInstance(context);
        if (enabled) {
            NetworkRequest wifi = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                .build();
            Constraints conditions = new Constraints.Builder()
                .setRequiredNetworkRequest(wifi, NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresStorageNotLow(true)
                .build();
            manager.enqueueUniquePeriodicWork(SCHEDULE, ExistingPeriodicWorkPolicy.UPDATE,
                new PeriodicWorkRequest.Builder(SyncWorker.class, 6, TimeUnit.HOURS)
                    .setInputData(new Data.Builder().putBoolean(AUTOMATIC, true).build())
                    .setConstraints(conditions)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build());
        } else {
            manager.cancelUniqueWork(SCHEDULE);
        }
    }

    static void stop(Context context) {
        WorkManager.getInstance(context).cancelUniqueWork(SYNC);
        schedule(context, false);
    }

    // WorkManager may still have a v1.0.0 schedule referencing this class.
    public static final class Tick extends Worker {
        public Tick(Context context, WorkerParameters parameters) { super(context, parameters); }

        @Override public Result doWork() {
            Context context = getApplicationContext();
            schedule(context, !Telegram.preferences(context).getBoolean("paused", false));
            return Result.success();
        }
    }

    @Override public Result doWork() {
        Context context = getApplicationContext();
        boolean automatic = getInputData().getBoolean(AUTOMATIC, false);
        var preferences = Telegram.preferences(context);
        if (preferences.getInt("id", 0) == 0 || (automatic && preferences.getBoolean("paused", false))) {
            return Result.success();
        }
        if (!BACKUP_LOCK.tryLock()) return automatic ? Result.success() : Result.retry();
        try {
            return runBackup(context);
        } finally {
            BACKUP_LOCK.unlock();
        }
    }

    private Result runBackup(Context context) {
        Telegram telegram = Telegram.get(context);
        try {
            for (int i = 0; i < 30 && !telegram.ready() && !isStopped(); i++) {
                if (telegram.state instanceof TdApi.AuthorizationStateWaitPhoneNumber) return Result.success();
                Thread.sleep(1000);
            }
            if (!telegram.ready() || isStopped()) return Result.retry();

            long owner = telegram.request(new TdApi.GetMe(), 30).id;
            boolean retry = false;
            try (BackupStore store = new BackupStore(context)) {
                var folders = store.folders(owner);
                if (folders.isEmpty()) return Result.success();
                setForegroundAsync(notification("Preparing backups")).get(20, TimeUnit.SECONDS);
                retry = syncPicks(telegram, store, owner);
                if (getInputData().getBoolean(PICKS_ONLY, false)) {
                    return retry && getRunAttemptCount() < 5 ? Result.retry() : Result.success();
                }
                for (BackupStore.Folder folder : folders) {
                    if (!folder.linked()) continue;
                    if (isStopped() || !telegram.ready()) return Result.retry();
                    try {
                        validateGroup(telegram, folder.chat());
                        store.status(folder.chat(), "Scanning");
                        setForegroundAsync(notification(folder.name())).get(20, TimeUnit.SECONDS);
                        int count = syncFolder(telegram, store, folder);
                        store.status(folder.chat(), count == 0 ? "Up to date" : "Uploaded " + count + " new files");
                    } catch (Exception e) {
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        String message = cause.getMessage() == null ? "Upload interrupted" : cause.getMessage();
                        store.status(folder.chat(), message);
                        retry = true;
                        if (cause instanceof Telegram.ApiException api && api.code == 429) break;
                    }
                }
            }
            return retry && getRunAttemptCount() < 5 ? Result.retry() : Result.success();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (Exception e) {
            return Result.retry();
        }
    }

    private boolean syncPicks(Telegram telegram, BackupStore store, long owner) throws Exception {
        var resolver = getApplicationContext().getContentResolver();
        boolean failed = false;
        long verified = 0;
        for (BackupStore.Pick pick : store.queued(owner)) {
            if (isStopped() || !telegram.ready()) throw new InterruptedException();
            Uri uri = Uri.parse(pick.uri());
            try {
                if (verified != pick.chat()) {
                    validateGroup(telegram, pick.chat());
                    verified = pick.chat();
                }
                Documents.Entry entry = Documents.picked(resolver, uri);
                if (Documents.mediaType(entry.mime(), entry.name()) != null) {
                    syncFile(telegram, store, pick.chat(), owner, entry);
                }
                synchronized (BackupStore.PICK_LOCK) {
                    if (store.finishPick(owner, pick)) {
                        try { resolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                        catch (SecurityException ignored) { /* Access was already removed. */ }
                    }
                }
                store.status(pick.chat(), "Media uploaded");
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                failed = true;
                store.status(pick.chat(), MainActivity.error(e));
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof java.util.concurrent.TimeoutException ||
                    (cause instanceof Telegram.ApiException api && api.code == 429)) break;
            }
        }
        return failed;
    }

    static void validateGroup(Telegram telegram, long chatId) throws Exception {
        TdApi.Chat chat = telegram.request(new TdApi.GetChat(chatId), 30);
        if (!(chat.type instanceof TdApi.ChatTypeSupergroup type)) throw new IOException("Invalid backup group.");
        TdApi.Supergroup group = telegram.request(new TdApi.GetSupergroup(type.supergroupId), 30);
        TdApi.SupergroupFullInfo info = telegram.request(new TdApi.GetSupergroupFullInfo(group.id), 30);
        if (group.isChannel || !(group.status instanceof TdApi.ChatMemberStatusCreator creator)
            || !creator.isMember || (group.usernames != null && group.usernames.activeUsernames.length > 0)
            || info.memberCount != 1 || !DESCRIPTION.equals(info.description)
            || chat.messageAutoDeleteTime != 0) {
            throw new IOException("Upload paused. The Telegram group must be private, have only you and keep messages.");
        }
    }

    private int syncFolder(Telegram telegram, BackupStore store, BackupStore.Folder folder) throws Exception {
        var resolver = getApplicationContext().getContentResolver();
        Uri tree = Uri.parse(folder.uri());
        if (resolver.getPersistedUriPermissions().stream()
            .noneMatch(permission -> permission.isReadPermission() && permission.getUri().equals(tree))) {
            throw new IOException("Folder access was removed. Select the folder again.");
        }
        ArrayDeque<String> directories = new ArrayDeque<>();
        HashSet<String> seen = new HashSet<>();
        directories.add(DocumentsContract.getTreeDocumentId(tree));
        int count = 0;
        int failures = 0;
        String issue = "";
        while (!directories.isEmpty()) {
            if (isStopped() || !telegram.ready()) throw new InterruptedException();
            String directory = directories.removeFirst();
            if (!seen.add(directory)) continue;
            for (Documents.Entry entry : Documents.children(resolver, tree, directory)) {
                if (isStopped() || !telegram.ready()) throw new InterruptedException();
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(entry.mime())) {
                    directories.add(entry.id());
                } else if (Documents.mediaType(entry.mime(), entry.name()) != null) {
                    try {
                        if (syncFile(telegram, store, folder.chat(), folder.owner(), entry)) count++;
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        if (cause instanceof Telegram.ApiException api && api.code == 429) throw e;
                        if (cause instanceof java.util.concurrent.TimeoutException) throw e;
                        failures++;
                        issue = entry.name() + " · " + (cause.getMessage() == null ? "Upload failed" : cause.getMessage());
                    }
                }
            }
        }
        if (failures > 0) throw new IOException(failures + " failed · " + issue);
        return count;
    }

    private boolean syncFile(Telegram telegram, BackupStore store, long chat, long owner,
                             Documents.Entry entry) throws Exception {
        String marker = BackupStore.tag(entry.uri().getAuthority() + "/" + entry.id(),
            entry.size(), entry.modified());
        BackupStore.Receipt receipt = store.receipt(chat, marker);
        if (receipt != null && receipt.sent()) return false;

        if (receipt != null) {
            TdApi.FoundChatMessages existing = telegram.request(new TdApi.SearchChatMessages(
                chat, null, marker, new TdApi.MessageSenderUser(owner), 0, 0, 20, null), 45);
            for (TdApi.Message message : existing.messages) {
                if (message.sendingState == null && marker.equals(BackupStore.markerOf(message))) {
                    store.remember(chat, marker, message.id, true);
                    eraseStaging(chat, marker, entry.name());
                    return false;
                }
            }
        }

        File directory = staging(chat, marker);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Unable to stage upload.");
        File source = new File(directory, Documents.safeName(entry.name()));
        File cover = new File(directory, ".cover.jpg");
        if (source.equals(cover)) cover = new File(directory, ".cover-alt.jpg");
        var resolver = getApplicationContext().getContentResolver();
        String digest = source.isFile() ? Documents.digest(source) : Documents.copy(resolver, entry, source);
        TdApi.InputThumbnail thumbnail = Documents.thumbnail(resolver, entry, cover);
        long previous = receipt == null ? 0 : receipt.id();
        store.remember(chat, marker, previous, false);
        validateGroup(telegram, chat);
        String caption = marker + "\n" + digest + "\n"
            + Documents.mediaType(entry.mime(), entry.name());
        TdApi.Message sent = telegram.sendDocument(chat, marker, caption,
            new TdApi.InputFileLocal(source.getAbsolutePath()), thumbnail, previous,
            pending -> store.remember(chat, marker, pending, false));
        store.remember(chat, marker, sent.id, true);
        eraseStaging(chat, marker, entry.name());
        return true;
    }

    private File staging(long chat, String marker) {
        return new File(getApplicationContext().getCacheDir(), "staging/" + chat + "/" + marker);
    }

    private void eraseStaging(long chat, String marker, String name) {
        File directory = staging(chat, marker);
        new File(directory, Documents.safeName(name)).delete();
        new File(directory, ".cover.jpg").delete();
        new File(directory, ".cover-alt.jpg").delete();
        directory.delete();
    }

    private ForegroundInfo notification(String text) {
        Context context = getApplicationContext();
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("backup", "Telegram backup",
            NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(context, "backup")
            .setContentTitle("TeleKeep").setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOnlyAlertOnce(true)
            .setOngoing(true).build();
        return new ForegroundInfo(41, notification, Build.VERSION.SDK_INT >= 29
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
    }
}
