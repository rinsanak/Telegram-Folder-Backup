package com.rinsanak.folderbackup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import androidx.work.Constraints;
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
import org.drinkless.tdlib.TdApi;

public final class SyncWorker extends Worker {
    private static final String SYNC = "folder-backup-sync";
    private static final String SCHEDULE = "folder-backup-schedule";
    static final String DESCRIPTION = "Created by Telegram Folder Backup.";

    public SyncWorker(Context context, WorkerParameters parameters) { super(context, parameters); }

    static void enqueue(Context context) {
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.KEEP,
            new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network).build());
    }

    static void schedule(Context context, boolean enabled) {
        var manager = WorkManager.getInstance(context);
        if (enabled) {
            manager.enqueueUniquePeriodicWork(SCHEDULE, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(Tick.class, 15, TimeUnit.MINUTES)
                    .setInitialDelay(15, TimeUnit.MINUTES).build());
        } else {
            manager.cancelUniqueWork(SCHEDULE);
        }
    }

    static void stop(Context context) {
        WorkManager.getInstance(context).cancelUniqueWork(SYNC);
        schedule(context, false);
    }

    public static final class Tick extends Worker {
        public Tick(Context context, WorkerParameters parameters) { super(context, parameters); }

        @Override public Result doWork() {
            if (!Telegram.get(getApplicationContext()).settings().getBoolean("paused", false)) {
                enqueue(getApplicationContext());
            }
            return Result.success();
        }
    }

    @Override public Result doWork() {
        Context context = getApplicationContext();
        Telegram telegram = Telegram.get(context);
        if (telegram.settings().getInt("id", 0) == 0) {
            return Result.success();
        }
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
                for (BackupStore.Folder folder : folders) {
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
                } else {
                    try {
                        if (syncFile(telegram, store, folder, entry)) count++;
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

    private boolean syncFile(Telegram telegram, BackupStore store, BackupStore.Folder folder,
                             Documents.Entry entry) throws Exception {
        String marker = BackupStore.tag(entry.uri().getAuthority() + "/" + entry.id(),
            entry.size(), entry.modified());
        BackupStore.Receipt receipt = store.receipt(folder.chat(), marker);
        if (receipt != null && receipt.sent()) return false;

        if (receipt != null) {
            TdApi.FoundChatMessages existing = telegram.request(new TdApi.SearchChatMessages(
                folder.chat(), null, marker, new TdApi.MessageSenderUser(folder.owner()), 0, 0, 20, null), 45);
            for (TdApi.Message message : existing.messages) {
                if (message.sendingState == null && marker.equals(BackupStore.markerOf(message))) {
                    store.remember(folder.chat(), marker, message.id, true);
                    eraseStaging(folder.chat(), marker, entry.name());
                    return false;
                }
            }
        }

        File directory = staging(folder.chat(), marker);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Unable to stage upload.");
        File source = new File(directory, Documents.safeName(entry.name()));
        File cover = new File(directory, ".cover.jpg");
        if (source.equals(cover)) cover = new File(directory, ".cover-alt.jpg");
        var resolver = getApplicationContext().getContentResolver();
        if (!source.isFile()) Documents.copy(resolver, entry, source);
        TdApi.InputThumbnail thumbnail = Documents.thumbnail(resolver, entry, cover);
        long previous = receipt == null ? 0 : receipt.id();
        store.remember(folder.chat(), marker, previous, false);
        validateGroup(telegram, folder.chat());
        TdApi.Message sent = telegram.upload(folder.chat(), marker, source, thumbnail, previous,
            pending -> store.remember(folder.chat(), marker, pending, false));
        store.remember(folder.chat(), marker, sent.id, true);
        eraseStaging(folder.chat(), marker, entry.name());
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
            .setContentTitle("Telegram Folder Backup").setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOnlyAlertOnce(true)
            .setOngoing(true).build();
        return new ForegroundInfo(41, notification, Build.VERSION.SDK_INT >= 29
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
    }
}
