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
    private static final String RETRY_ONLY = "retry_only";
    private static final String RETRY_PICKS_WORK = "telekeep-retry-pending-picks";
    private static final String RETRY_FAILURES_WORK = "telekeep-retry-failed-files";
    private static final String FOLDER_WORK = "telekeep-folder-work";
    private static final String FOLDER_CHAT = "folder_chat";
    static final String REFRESH = "telekeep-refresh-counts";
    private enum Outcome { SENT, CONFIRMED, SKIPPED, WAITING }
    private record Directory(String id, String path) {}
    private static final ReentrantLock BACKUP_LOCK = new ReentrantLock();
    static final String DESCRIPTION = "Created by Telegram Folder Backup.";

    public SyncWorker(Context context, WorkerParameters parameters) { super(context, parameters); }

    static void enqueue(Context context) {
        DebugLog.event(context, DebugLog.Event.BACKUP_ENQUEUED);
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.KEEP,
            new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network).build());
    }

    static void enqueuePicks(Context context) { enqueueSpecific(context, PICKS_ONLY); }

    static void enqueueRetry(Context context) {
        enqueueImmediateRetry(context, RETRY_FAILURES_WORK, RETRY_ONLY);
    }

    static void enqueueFolderRetry(Context context, long chat) {
        DebugLog.event(context, DebugLog.Event.FOLDER_RETRY_QUEUED);
        enqueueFolder(context, chat, true);
    }

    static void cancelFolder(Context context, long chat) {
        WorkManager.getInstance(context).cancelUniqueWork(FOLDER_WORK + "/" + chat);
    }

    static void enqueueFolder(Context context, long chat, boolean retry) {
        var request = new OneTimeWorkRequest.Builder(SyncWorker.class)
            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .setInputData(new Data.Builder().putBoolean(RETRY_ONLY, retry).putLong(FOLDER_CHAT, chat).build())
            .addTag(FOLDER_WORK);
        if (retry) request.addTag(Dashboard.RETRY_TAG);
        WorkManager.getInstance(context).enqueueUniqueWork(FOLDER_WORK + "/" + chat,
            ExistingWorkPolicy.KEEP, request.build());
    }

    static void refreshCounts(Context context, long owner) {
        var request = new OneTimeWorkRequest.Builder(SyncWorker.class).addTag(REFRESH)
            .setInputData(new Data.Builder().putBoolean(REFRESH, true).putLong("count_owner", owner).build()).build();
        WorkManager.getInstance(context).enqueueUniqueWork(REFRESH, ExistingWorkPolicy.KEEP, request);
    }

    static void retryPending(Context context) {
        enqueueImmediateRetry(context, RETRY_PICKS_WORK, PICKS_ONLY);
    }

    private static void enqueueImmediateRetry(Context context, String uniqueName, String mode) {
        DebugLog.event(context, DebugLog.Event.BACKUP_ENQUEUED);
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        var request = new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network)
            .setInputData(new Data.Builder().putBoolean(mode, true).build());
        if (RETRY_ONLY.equals(mode)) request.addTag(Dashboard.RETRY_TAG);
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, request.build());
    }

    static void enqueueDecisions(Context context) { enqueueSpecific(context, "decisions"); }

    private static void enqueueSpecific(Context context, String mode) {
        DebugLog.event(context, DebugLog.Event.BACKUP_ENQUEUED);
        Constraints network = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        var request = new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(network)
            .setInputData(new Data.Builder().putBoolean(mode, true).build());
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.APPEND_OR_REPLACE,
            request.build());
    }

    static void schedule(Context context, boolean enabled) {
        var manager = WorkManager.getInstance(context);
        if (enabled) {
            DebugLog.event(context, DebugLog.Event.BACKUP_SCHEDULED);
            var constraints = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresStorageNotLow(true);
            if (Build.VERSION.SDK_INT >= 28 && !NetworkPolicy.mobileAllowed(context)) {
                NetworkRequest wifi = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
                constraints.setRequiredNetworkRequest(wifi, NetworkType.CONNECTED);
            }
            manager.enqueueUniquePeriodicWork(SCHEDULE, ExistingPeriodicWorkPolicy.UPDATE,
                new PeriodicWorkRequest.Builder(SyncWorker.class, 6, TimeUnit.HOURS)
                    .addTag(Dashboard.AUTOMATIC_TAG)
                    .setInputData(new Data.Builder().putBoolean(AUTOMATIC, true).build())
                    .setConstraints(constraints.build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build());
        } else {
            manager.cancelUniqueWork(SCHEDULE);
        }
    }

    static void stop(Context context) {
        WorkManager manager = WorkManager.getInstance(context);
        manager.cancelUniqueWork(SYNC);
        manager.cancelUniqueWork(RETRY_PICKS_WORK);
        manager.cancelUniqueWork(RETRY_FAILURES_WORK);
        manager.cancelAllWorkByTag(Dashboard.RETRY_TAG);
        manager.cancelAllWorkByTag(FOLDER_WORK);
        manager.cancelUniqueWork(REFRESH);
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
        if (getInputData().getBoolean(REFRESH, false)) return countFolders(context);
        if (NetworkPolicy.select(context) == null) {
            DebugLog.event(context, DebugLog.Event.BACKUP_WAITING_FOR_NETWORK);
            return Result.retry();
        }
        if (Telegram.waitSeconds(context) > 0) {
            DebugLog.event(context, DebugLog.Event.BACKUP_DEFERRED);
            return Result.retry();
        }
        if (!BACKUP_LOCK.tryLock()) {
            DebugLog.event(context, DebugLog.Event.BACKUP_BUSY);
            return automatic ? Result.success() : Result.retry();
        }
        try {
            DebugLog.event(context, DebugLog.Event.BACKUP_STARTED, getRunAttemptCount());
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
            boolean retryOnly = getInputData().getBoolean(RETRY_ONLY, false);
            boolean picksOnly = getInputData().getBoolean(PICKS_ONLY, false);
            boolean automatic = getInputData().getBoolean(AUTOMATIC, false);
            var failedItems = retryOnly ? Dashboard.failures(context, owner) : java.util.Collections.<Dashboard.Failure>emptyList();
            long retryChat = getInputData().getLong(FOLDER_CHAT, getInputData().getLong("retry_chat", 0));
            if (retryChat != 0) failedItems = failedItems.stream().filter(item -> item.chat() == retryChat)
                .collect(java.util.stream.Collectors.toList());
            if (retryOnly && failedItems.isEmpty()) return Result.success();
            String kind = retryOnly ? "Retry failed" : picksOnly ? "Manual upload" : automatic ? "Automatic" : "Upload all";
            try (BackupStore store = new BackupStore(context);
                 Dashboard.Run run = Dashboard.begin(context, owner, getId(), kind)) {
                var folders = store.folders(owner);
                if (retryChat != 0) folders.removeIf(folder -> folder.chat() != retryChat);
                if (folders.isEmpty()) {
                    run.finish("No linked folders");
                    return Result.success();
                }
                var index = new CloudIndex(telegram, store, owner, store.folders(owner));
                boolean foreground = true;
                try {
                    setForegroundAsync(notification("Preparing backups")).get(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    DebugLog.failure(context, DebugLog.Event.BACKUP_FAILED, e);
                    foreground = false;
                }
                // WorkManager enforces a shorter runtime when Android denies the foreground service.
                long deadline = foreground ? Long.MAX_VALUE
                    : android.os.SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(6);
                boolean retry;
                try {
                    retry = (retryChat == 0 || retryOnly)
                        && syncPicks(telegram, store, owner, index, run, retryOnly, failedItems, deadline);
                } catch (ResumeBackup e) {
                    run.finish(e.getMessage());
                    return Result.retry();
                }
                if (Telegram.waitSeconds(context) > 0) {
                    run.finish(MainActivity.error(new Telegram.RateWaitException(Telegram.waitSeconds(context))));
                    return Result.retry();
                }
                if (!picksOnly) {
                    for (BackupStore.Folder folder : folders) {
                        if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                            run.finish("Backup will continue in the next run");
                            return Result.retry();
                        }
                        if (!folderEnabled(folder.chat()) || (!folder.linked()
                                && SecondaryBackup.target(context, owner, folder.chat()) == 0)) continue;
                        var targets = failedItems.stream().filter(f -> !f.pick() && f.chat() == folder.chat())
                            .collect(java.util.stream.Collectors.toList());
                        if (retryOnly && targets.isEmpty() && SecondaryBackup.target(context, owner, folder.chat()) == 0) continue;
                        run.folder(folder.chat(), folder.name());
                        if (isStopped() || !telegram.ready()) throw new InterruptedException();
                        try {
                            DebugLog.event(context, DebugLog.Event.FOLDER_SCAN_STARTED);
                            validateGroup(telegram, folder.chat());
                            store.status(folder.chat(), "Scanning");
                            // A retry must not depend only on the old failure rows.  Those rows can be
                            // stale (or absent after a refresh), while the folder still has unuploaded
                            // media.  Re-scan the folder and let the normal receipt/marker checks skip
                            // already uploaded files.
                            int count = folder.linked() ? syncFolder(telegram, store, folder, index, run, deadline) : 0;
                            store.status(folder.chat(), count == 0 ? "Scan complete" : "Uploaded " + count + " new files");
                            SecondaryBackup.sync(context, telegram, store, folder, () -> {
                                checkWindow(deadline);
                                if (isStopped() || !folderEnabled(folder.chat()) || !store.configured(owner, folder.chat())) {
                                    throw new InterruptedException();
                                }
                            });
                            DebugLog.event(context, DebugLog.Event.FOLDER_SCAN_FINISHED, count);
                        } catch (InterruptedException e) {
                            throw e;
                        } catch (ResumeBackup e) {
                            run.finish(e.getMessage());
                            return Result.retry();
                        } catch (Exception e) {
                            DebugLog.failure(context, DebugLog.Event.FOLDER_SCAN_FAILED, e);
                            String issue = MainActivity.error(e);
                            run.issue(folder.chat(), issue);
                            store.status(folder.chat(), issue);
                            retry = true;
                            if (TransferLimits.isRateLimited(e) || Telegram.waitSeconds(context) > 0) break;
                        }
                    }
                }
                long delay = Telegram.waitSeconds(context);
                run.finish(delay > 0 ? new Telegram.RateWaitException(delay).getMessage()
                    : NetworkPolicy.select(context) == null ? NetworkPolicy.waitingMessage(context)
                    : retry ? "Finished with failed files" : "Finished");
                boolean willRetry = delay > 0 || (retry && getRunAttemptCount() < 5);
                DebugLog.event(context, willRetry ? DebugLog.Event.BACKUP_DEFERRED : DebugLog.Event.BACKUP_FINISHED);
                return willRetry ? Result.retry() : Result.success();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            DebugLog.event(context, DebugLog.Event.BACKUP_CANCELLED);
            return Result.retry();
        } catch (Exception e) {
            DebugLog.failure(context, DebugLog.Event.BACKUP_FAILED, e);
            return Result.retry();
        }
    }

    private boolean syncPicks(Telegram telegram, BackupStore store, long owner, CloudIndex index,
                              Dashboard.Run run, boolean retryOnly, java.util.List<Dashboard.Failure> failures,
                              long deadline) throws Exception {
        var resolver = getApplicationContext().getContentResolver();
        boolean failed = false;
        long verified = 0;
        var names = new java.util.HashMap<Long, String>();
        for (BackupStore.Folder folder : store.folders(owner)) names.put(folder.chat(), folder.name());
        for (BackupStore.Pick pick : store.queued(owner)) {
            if (!folderEnabled(pick.chat()) || !store.configured(owner, pick.chat())) continue;
            if (retryOnly && failures.stream().noneMatch(f -> f.pick() && f.chat() == pick.chat()
                    && f.uri().equals(pick.uri()))) continue;
            checkWindow(deadline);
            if (isStopped() || !telegram.ready()) throw new InterruptedException();
            Uri uri = Uri.parse(pick.uri());
            File original = null;
            run.folder(pick.chat(), names.getOrDefault(pick.chat(), "Telegram album"));
            run.discovered(pick.chat());
            try {
                if (verified != pick.chat()) {
                    validateGroup(telegram, pick.chat());
                    verified = pick.chat();
                }
                original = privateFile(getApplicationContext(), uri);
                Documents.Entry entry = original == null ? Documents.picked(resolver, uri)
                    : new Documents.Entry(uri, original.getPath(), original.getName(), null, original.length(), original.lastModified());
                run.active(pick.chat(), entry.name());
                Outcome outcome = entry.name().startsWith(".") || Documents.mediaType(entry.mime(), entry.name()) == null ? Outcome.SKIPPED
                    : syncFile(telegram, store, pick.chat(), owner, entry, null, original, index, run);
                record(run, pick.chat(), pick.uri(), outcome);
                if (outcome == Outcome.WAITING) continue;
                synchronized (BackupStore.PICK_LOCK) {
                    if (store.finishPick(owner, pick)) {
                        if (original != null) {
                            original.delete();
                            File parent = original.getParentFile();
                            if (!parent.equals(new File(getApplicationContext().getFilesDir(), "pending-media").getCanonicalFile())) {
                                parent.delete();
                            }
                        } else {
                            try { resolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                            catch (SecurityException ignored) { /* Access was already removed. */ }
                        }
                    }
                }
                store.status(pick.chat(), outcome == Outcome.SENT ? "Media uploaded" : "Selection processed");
                if (outcome != Outcome.SKIPPED && getInputData().getBoolean(PICKS_ONLY, false)
                        && SecondaryBackup.target(getApplicationContext(), owner, pick.chat()) != 0) {
                    enqueueFolder(getApplicationContext(), pick.chat(), false);
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                failed = true;
                DebugLog.failure(getApplicationContext(), DebugLog.Event.UPLOAD_FAILED, e);
                String issue = MainActivity.error(e);
                run.failed(pick.chat(), pick.uri(), uri.getLastPathSegment(), true, issue);
                store.status(pick.chat(), issue);
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof java.util.concurrent.TimeoutException ||
                    TransferLimits.isRateLimited(e) || Telegram.waitSeconds(getApplicationContext()) > 0) break;
            }
        }
        return failed;
    }

    private void checkWindow(long deadline) throws ResumeBackup {
        if (NetworkPolicy.select(getApplicationContext()) == null) {
            throw new ResumeBackup(NetworkPolicy.waitingMessage(getApplicationContext()));
        }
        if (android.os.SystemClock.elapsedRealtime() >= deadline) {
            throw new ResumeBackup("Backup will continue in the next run");
        }
    }

    private static final class ResumeBackup extends IOException {
        ResumeBackup(String message) { super(message); }
    }

    static File privateFile(Context context, Uri uri) throws IOException {
        if (!"file".equals(uri.getScheme())) return null;
        if (uri.getPath() == null) throw new IOException("Pending file path is missing.");
        File root = new File(context.getFilesDir(), "pending-media").getCanonicalFile();
        File file = new File(uri.getPath()).getCanonicalFile();
        if (!file.getPath().startsWith(root.getPath() + File.separator) || !file.isFile()) {
            throw new IOException("The pending photo is unavailable.");
        }
        return file;
    }

    private void record(Dashboard.Run run, long chat, String uri, Outcome outcome) {
        if (outcome == Outcome.SENT) run.sent(chat, uri);
        else if (outcome == Outcome.WAITING) run.waiting(chat, uri);
        else run.skipped(chat, uri);
        DebugLog.event(getApplicationContext(), switch (outcome) {
            case SENT -> DebugLog.Event.UPLOAD_SENT;
            case CONFIRMED -> DebugLog.Event.UPLOAD_CONFIRMED;
            case SKIPPED -> DebugLog.Event.UPLOAD_SKIPPED;
            case WAITING -> DebugLog.Event.UPLOAD_WAITING;
        });
    }

    private static Dashboard.LocalMedia localMedia(Documents.Entry entry) {
        return new Dashboard.LocalMedia(entry.uri().toString(),
            Documents.mediaType(entry.mime(), entry.name()), entry.size(), entry.modified());
    }

    static String marker(Documents.Entry entry) throws Exception {
        return BackupStore.tag(entry.uri().getAuthority() + "/" + entry.id(), entry.size(), entry.modified());
    }

    private Result countFolders(Context context) {
        long owner = getInputData().getLong("count_owner", 0);
        if (owner == 0) return Result.failure();
        Telegram telegram = Telegram.get(context);
        var connectivity = context.getSystemService(android.net.ConnectivityManager.class);
        var network = connectivity == null ? null : connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        boolean online = telegram.ready() && network != null
            && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean failed = false;
        try (BackupStore store = new BackupStore(context)) {
            var folders = store.folders(owner);
            var cloud = new CloudIndex(telegram, store, owner, folders);
            for (BackupStore.Folder folder : folders) {
                if (!folder.linked() || !folderEnabled(folder.chat())) continue;
                try {
                    var entries = scanFolder(folder);
                    store.recordLinkedScan(owner, folder.chat(), folder.uri(), entries.values().stream()
                        .map(SyncWorker::localMedia).collect(java.util.stream.Collectors.toList()));
                    java.util.Set<String> remote = java.util.Collections.emptySet();
                    if (online) {
                        try {
                            remote = cloud.markers(folder.chat());
                        } catch (InterruptedException e) {
                            throw e;
                        } catch (Exception e) {
                            DebugLog.failure(context, DebugLog.Event.COUNTS_REFRESH_FAILED, e);
                        }
                    }
                    for (Documents.Entry entry : entries.values()) {
                        if (isStopped()) return Result.failure();
                        String key = marker(entry);
                        var receipt = store.receipt(folder.chat(), key);
                        if (remote.contains(key) || (receipt != null && receipt.sent())) {
                            store.confirmLinkedMedia(owner, folder.chat(), localMedia(entry));
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Result.failure();
                } catch (Exception e) {
                    failed = true;
                    DebugLog.failure(context, DebugLog.Event.COUNTS_REFRESH_FAILED, e);
                }
            }
        }
        return failed ? Result.failure() : Result.success();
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

    private java.util.Map<String, Documents.Entry> scanFolder(BackupStore.Folder folder)
            throws Exception {
        return scanFolder(getApplicationContext(), folder, this::isStopped);
    }

    static java.util.Map<String, Documents.Entry> scanFolder(Context context, BackupStore.Folder folder,
            java.util.function.BooleanSupplier stopped) throws Exception {
        var resolver = context.getContentResolver();
        Uri tree = Uri.parse(folder.uri());
        if (resolver.getPersistedUriPermissions().stream()
            .noneMatch(permission -> permission.isReadPermission() && permission.getUri().equals(tree))) {
            throw new IOException("Folder access was removed. Select the folder again.");
        }
        var directories = new ArrayDeque<Directory>();
        var seen = new HashSet<String>();
        var entries = new java.util.LinkedHashMap<String, Documents.Entry>();
        directories.add(new Directory(DocumentsContract.getTreeDocumentId(tree), ""));
        while (!directories.isEmpty()) {
            if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            Directory directory = directories.removeFirst();
            if (!seen.add(directory.id())) continue;
            for (Documents.Entry entry : Documents.children(resolver, tree, directory.id())) {
                if (entry.name().startsWith(".")) continue;
                String path = directory.path() + entry.name();
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(entry.mime())) {
                    directories.add(new Directory(entry.id(), path + "/"));
                } else if (Documents.mediaType(entry.mime(), entry.name()) != null) {
                    entries.put(path, entry);
                }
            }
        }
        return entries;
    }

    private int syncFolder(Telegram telegram, BackupStore store, BackupStore.Folder folder,
                           CloudIndex index, Dashboard.Run run, long deadline) throws Exception {
        var entries = scanFolder(folder);
        run.scanned(folder.chat(), folder.uri(), entries.values().stream().map(SyncWorker::localMedia)
            .collect(java.util.stream.Collectors.toList()));
        DebugLog.event(getApplicationContext(), DebugLog.Event.BACKUP_DISCOVERED, entries.size());
        int count = 0;
        int failures = 0;
        for (var item : entries.entrySet()) {
            if (!folderEnabled(folder.chat())) break;
            checkWindow(deadline);
            if (isStopped() || !telegram.ready()) throw new InterruptedException();
            run.discovered(folder.chat());
            Documents.Entry entry = item.getValue();
            String uri = entry.uri().toString();
            try {
                run.active(folder.chat(), item.getKey());
                Outcome outcome = syncFile(telegram, store, folder.chat(), folder.owner(), entry,
                    item.getKey(), null, index, run);
                record(run, folder.chat(), uri, outcome);
                if (outcome == Outcome.SENT || outcome == Outcome.CONFIRMED) run.confirmed(folder.chat(), localMedia(entry));
                if (outcome == Outcome.SENT) count++;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                DebugLog.failure(getApplicationContext(), DebugLog.Event.UPLOAD_FAILED, e);
                run.failed(folder.chat(), uri, item.getKey(), false, MainActivity.error(e));
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (TransferLimits.isRateLimited(e) || Telegram.waitSeconds(getApplicationContext()) > 0) throw e;
                if (cause instanceof java.util.concurrent.TimeoutException) throw e;
                failures++;
            }
        }
        if (failures > 0) throw new IOException(failures + " files failed");
        return count;
    }

    private boolean folderEnabled(long chat) {
        return Telegram.preferences(getApplicationContext()).getBoolean("folder_enabled_" + chat, true);
    }

    private int retryFiles(Telegram telegram, BackupStore store, BackupStore.Folder folder,
                           CloudIndex index, Dashboard.Run run, java.util.List<Dashboard.Failure> failures, long deadline)
            throws Exception {
        int count = 0;
        int errors = 0;
        var entries = scanFolder(folder);
        DebugLog.event(getApplicationContext(), DebugLog.Event.RETRY_SOURCE_SCAN, entries.size());
        run.scanned(folder.chat(), folder.uri(), entries.values().stream().map(SyncWorker::localMedia)
            .collect(java.util.stream.Collectors.toList()));
        for (Dashboard.Failure failure : failures) {
            checkWindow(deadline);
            if (isStopped() || !telegram.ready()) throw new InterruptedException();
            run.discovered(folder.chat());
            run.active(folder.chat(), failure.path());
            try {
                Documents.Entry entry = entries.get(failure.path());
                if (entry == null) {
                    throw new IOException("File is missing from the linked folder. Check that it still exists.");
                }
                Outcome outcome = Documents.mediaType(entry.mime(), entry.name()) == null ? Outcome.SKIPPED
                    : syncFile(telegram, store, folder.chat(), folder.owner(), entry, failure.path(), null, index, run);
                record(run, folder.chat(), failure.uri(), outcome);
                if (outcome == Outcome.SENT || outcome == Outcome.CONFIRMED) run.confirmed(folder.chat(), localMedia(entry));
                if (outcome == Outcome.SENT) count++;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                errors++;
                DebugLog.failure(getApplicationContext(), DebugLog.Event.UPLOAD_FAILED, e);
                run.failed(folder.chat(), failure.uri(), failure.path(), false, MainActivity.error(e));
                if (TransferLimits.isRateLimited(e) || Telegram.waitSeconds(getApplicationContext()) > 0) throw e;
            }
        }
        if (errors > 0) throw new IOException(errors + " files still failed");
        return count;
    }

    private Outcome syncFile(Telegram telegram, BackupStore store, long chat, long owner, Documents.Entry entry,
                             String relativePath, File original, CloudIndex index, Dashboard.Run run) throws Exception {
        String marker = marker(entry);
        BackupStore.Receipt receipt = store.receipt(chat, marker);
        if (receipt != null && receipt.sent()) return Outcome.CONFIRMED;

        if (receipt != null) {
            TdApi.Message existing = AlbumFiles.findMarker(telegram, chat, owner, marker, null);
            if (existing != null) {
                store.remember(chat, marker, existing.id, true);
                eraseStaging(chat, marker, entry.name());
                return Outcome.CONFIRMED;
            }
        }

        int decision = store.copyChoice(owner, chat, marker);
        if (receipt == null && decision == 0) return Outcome.WAITING;

        File directory = staging(chat, marker);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Unable to stage upload.");
        File source = original == null ? new File(directory, Documents.safeName(entry.name())) : original;
        File cover = new File(directory, ".cover.jpg");
        if (source.equals(cover)) cover = new File(directory, ".cover-alt.jpg");
        var resolver = getApplicationContext().getContentResolver();
        String digest = source.isFile() ? Documents.digest(source) : Documents.copy(resolver, entry, source);
        long previous = receipt == null ? 0 : receipt.id();
        if (previous == 0) {
            long same = index.find(chat, digest, source.length(), true);
            if (same != 0) {
                store.remember(chat, marker, same, true);
                eraseStaging(chat, marker, entry.name());
                return Outcome.CONFIRMED;
            }
            if (decision != 1) {
                String existing = index.otherAlbum(chat, digest, source.length());
                if (existing != null) {
                    if (decision == 2) {
                        eraseStaging(chat, marker, entry.name());
                        return Outcome.SKIPPED;
                    }
                    store.addCopyChoice(owner, chat, marker, entry.uri().toString(), existing);
                    eraseStaging(chat, marker, entry.name());
                    return Outcome.WAITING;
                }
            }
        }
        TdApi.InputThumbnail thumbnail = original == null ? Documents.thumbnail(resolver, entry, cover) : null;
        store.remember(chat, marker, previous, false);
        validateGroup(telegram, chat);
        String type = Documents.mediaType(entry.mime(), entry.name());
        long captured = MediaCaption.captureDate(source, type);
        if (captured <= 0 && original != null && "Photo".equals(type) && original.getName().startsWith("TeleKeep-")
                && original.getParentFile().equals(new File(getApplicationContext().getFilesDir(), "pending-media").getCanonicalFile())) {
            captured = original.lastModified();
        }
        String caption = MediaCaption.encode(marker, digest, type, relativePath, captured);
        long totalBytes = source.length();
        DebugLog.event(getApplicationContext(), DebugLog.Event.UPLOAD_STARTED);
        if (!folderEnabled(chat) || !store.configured(owner, chat)) return Outcome.WAITING;
        TdApi.Message sent = telegram.sendDocument(chat, marker, caption,
            new TdApi.InputFileLocal(source.getAbsolutePath()), thumbnail, previous,
            pending -> store.remember(chat, marker, pending, false),
            uploaded -> run.transfer(chat, uploaded, totalBytes));
        store.remember(chat, marker, sent.id, true);
        index.sent(chat, digest, sent.id);
        eraseStaging(chat, marker, entry.name());
        return Outcome.SENT;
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
