package com.rinsanak.folderbackup;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.work.WorkInfo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

final class Dashboard {
    static final String AUTOMATIC_TAG = "telekeep-automatic";
    static final String RETRY_TAG = "telekeep-retry-failed";

    record Failure(long chat, String uri, String path, boolean pick, String reason) {}
    record LocalMedia(String uri, String type, long size, long modified) {}
    record LocalCounts(int photos, int videos, int confirmedPhotos, int confirmedVideos, long scannedAt) {
        String summary() {
            return "Photos · " + confirmedPhotos + " of " + photos + " backed up\n"
                + "Videos · " + confirmedVideos + " of " + videos + " backed up";
        }
    }

    private record Folder(long chat, String name, int total, int queued, int skipped, int sent,
                          int errors, int waiting, String active, String issue, String note, long uploaded, long uploadSize) {}
    private record Snapshot(String work, String kind, long started, long finished, String result,
                            List<Folder> folders, List<Failure> failures,
                            Map<Long, BackupStore.Folder> configured, Map<Long, Integer> pendingPicks,
                            Map<Long, LocalCounts> localCounts) {}

    private static final class Store extends SQLiteOpenHelper {
        Store(Context context) { super(context, "backup_dashboard.db", null, 1); }

        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE runs (owner INTEGER PRIMARY KEY, work TEXT NOT NULL, kind TEXT NOT NULL,"
                + " started INTEGER NOT NULL, finished INTEGER NOT NULL DEFAULT 0, result TEXT)");
            db.execSQL("CREATE TABLE folder_progress (owner INTEGER NOT NULL, chat INTEGER NOT NULL,"
                + " name TEXT NOT NULL, total INTEGER NOT NULL DEFAULT 0, queued INTEGER NOT NULL DEFAULT 0,"
                + " skipped INTEGER NOT NULL DEFAULT 0, sent INTEGER NOT NULL DEFAULT 0,"
                + " errors INTEGER NOT NULL DEFAULT 0, waiting INTEGER NOT NULL DEFAULT 0, active TEXT, issue TEXT, note TEXT,"
                + " uploaded INTEGER NOT NULL DEFAULT 0, upload_size INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY(owner,chat))");
            db.execSQL("CREATE TABLE failed_source (owner INTEGER NOT NULL, chat INTEGER NOT NULL,"
                + " uri TEXT NOT NULL, path TEXT NOT NULL, pick INTEGER NOT NULL, reason TEXT NOT NULL,"
                + " PRIMARY KEY(owner,chat,uri))");
        }

        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}
    }

    static final class Run implements AutoCloseable {
        private final Store store;
        private final SQLiteDatabase db;
        private final BackupStore linkedScans;
        private final long owner;
        private boolean finished;
        private boolean closed;

        private Run(Context context, long owner, UUID workId, String kind) {
            this.owner = owner;
            store = new Store(context);
            db = store.getWritableDatabase();
            db.beginTransaction();
            try {
                db.execSQL("INSERT OR IGNORE INTO runs (owner, work, kind, started) VALUES(?,?,?,?)",
                    new Object[]{owner, workId.toString(), kind, System.currentTimeMillis()});
                db.execSQL("UPDATE runs SET work=?, kind=?, started=MAX(?,finished+1) WHERE owner=?",
                    new Object[]{workId.toString(), kind, System.currentTimeMillis(), owner});
                db.execSQL("DELETE FROM folder_progress WHERE owner=?", new Object[]{owner});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            linkedScans = new BackupStore(context);
        }

        void folder(long chat, String name) {
            db.execSQL("INSERT OR IGNORE INTO folder_progress (owner,chat,name) VALUES(?,?,?)",
                new Object[]{owner, chat, name});
        }

        void discovered(long chat) {
            db.execSQL("UPDATE folder_progress SET total=total+1,queued=queued+1 WHERE owner=? AND chat=?",
                new Object[]{owner, chat});
        }

        void scanned(long chat, String treeUri, List<LocalMedia> media) {
            linkedScans.recordLinkedScan(owner, chat, treeUri, media);
        }

        void confirmed(long chat, LocalMedia media) {
            linkedScans.confirmLinkedMedia(owner, chat, media);
        }

        void active(long chat, String path) {
            db.execSQL("UPDATE folder_progress SET active=?,uploaded=0,upload_size=0 WHERE owner=? AND chat=?",
                new Object[]{path, owner, chat});
        }

        synchronized void transfer(long chat, long uploaded, long total) {
            if (closed || finished) return;
            db.execSQL("UPDATE folder_progress SET uploaded=?,upload_size=?"
                + " WHERE owner=? AND chat=? AND active IS NOT NULL", new Object[]{uploaded, total, owner, chat});
        }

        void sent(long chat, String uri) { resolve(chat, uri, "sent"); }
        void skipped(long chat, String uri) { resolve(chat, uri, "skipped"); }
        void waiting(long chat, String uri) { resolve(chat, uri, "waiting"); }

        private void resolve(long chat, String uri, String counter) {
            db.beginTransaction();
            try {
                db.execSQL("DELETE FROM failed_source WHERE owner=? AND chat=? AND uri=?",
                    new Object[]{owner, chat, uri});
                db.execSQL("UPDATE folder_progress SET " + counter + "=" + counter + "+1,"
                    + " queued=MAX(0,queued-1),active=NULL WHERE owner=? AND chat=?",
                    new Object[]{owner, chat});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }

        void failed(long chat, String uri, String path, boolean pick, String reason) {
            db.beginTransaction();
            try {
                db.execSQL("INSERT OR REPLACE INTO failed_source VALUES (?,?,?,?,?,?)",
                    new Object[]{owner, chat, uri, path == null ? uri : path, pick ? 1 : 0, reason});
                db.execSQL("UPDATE folder_progress SET errors=errors+1,queued=MAX(0,queued-1),"
                    + " active=NULL WHERE owner=? AND chat=?", new Object[]{owner, chat});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }

        void issue(long chat, String reason) {
            db.execSQL("UPDATE folder_progress SET issue=?,active=NULL WHERE owner=? AND chat=?",
                new Object[]{reason, owner, chat});
        }

        void note(long chat, String note) {
            db.execSQL("UPDATE folder_progress SET note=? WHERE owner=? AND chat=?",
                new Object[]{note, owner, chat});
        }

        synchronized void finish(String result) {
            db.beginTransaction();
            try {
                db.execSQL("UPDATE runs SET finished=MAX(?,started),result=? WHERE owner=?",
                    new Object[]{System.currentTimeMillis(), result, owner});
                db.execSQL("UPDATE folder_progress SET active=NULL WHERE owner=?", new Object[]{owner});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            finished = true;
        }

        @Override public synchronized void close() {
            if (closed) return;
            try {
                if (!finished) finish("Backup interrupted");
            } finally {
                closed = true;
                try { linkedScans.close(); } finally { store.close(); }
            }
        }
    }

    static Run begin(Context context, long owner, UUID workId, String kind) {
        return new Run(context, owner, workId, kind);
    }

    static List<Failure> failures(Context context, long owner) {
        try (Store store = new Store(context)) {
            return failures(store.getReadableDatabase(), new String[]{Long.toString(owner)});
        }
    }

    private static List<Failure> failures(SQLiteDatabase db, String[] account) {
        List<Failure> failures = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("SELECT chat,uri,path,pick,reason FROM failed_source"
                + " WHERE owner=? ORDER BY path COLLATE NOCASE", account)) {
            while (cursor.moveToNext()) failures.add(new Failure(cursor.getLong(0), cursor.getString(1),
                cursor.getString(2), cursor.getInt(3) != 0, cursor.getString(4)));
        }
        return failures;
    }

    private static Snapshot snapshot(Context context, long owner) {
        Map<Long, BackupStore.Folder> configured = new LinkedHashMap<>();
        Map<Long, Integer> pendingPicks = new LinkedHashMap<>();
        Map<Long, LocalCounts> localCounts;
        try (BackupStore store = new BackupStore(context)) {
            for (BackupStore.Folder folder : store.folders(owner)) configured.put(folder.chat(), folder);
            for (BackupStore.Pick pick : store.queued(owner)) pendingPicks.merge(pick.chat(), 1, Integer::sum);
            localCounts = store.localCounts(owner);
        }
        String[] account = {Long.toString(owner)};
        try (Store store = new Store(context)) {
            SQLiteDatabase db = store.getReadableDatabase();
            try (Cursor run = db.rawQuery("SELECT work,kind,started,finished,result FROM runs WHERE owner=?", account)) {
                if (!run.moveToFirst()) return new Snapshot(null, null, 0, 0, null,
                    Collections.emptyList(), Collections.emptyList(), configured, pendingPicks, localCounts);
                List<Folder> folders = new ArrayList<>();
                try (Cursor row = db.rawQuery("SELECT chat,name,total,queued,skipped,sent,errors,waiting,active,issue,note,uploaded,upload_size"
                        + " FROM folder_progress WHERE owner=? ORDER BY name COLLATE NOCASE", account)) {
                    while (row.moveToNext()) folders.add(new Folder(row.getLong(0), row.getString(1),
                        row.getInt(2), row.getInt(3), row.getInt(4), row.getInt(5), row.getInt(6),
                        row.getInt(7), row.getString(8), row.getString(9), row.getString(10), row.getLong(11), row.getLong(12)));
                }
                return new Snapshot(run.getString(0), run.getString(1), run.getLong(2), run.getLong(3),
                    run.getString(4), folders, failures(db, account), configured, pendingPicks, localCounts);
            }
        }
    }

    static void show(MainActivity activity, LinearLayout body, int token, long owner,
                     Supplier<List<WorkInfo>> jobs) {
        LinearLayout summary = activity.card();
        body.addView(summary);
        summary.addView(activity.text("Backup dashboard", 23, MainActivity.INK, true));
        TextView state = activity.text("Loading backup status…", 15, MainActivity.INK, true);
        TextView result = activity.text("", 14, MainActivity.MUTED, false);
        summary.addView(state);
        summary.addView(result);
        LinearLayout folders = activity.column();
        body.addView(folders);
        LinearLayout errors = activity.column();
        body.addView(errors);
        new Runnable() {
            private Snapshot previous;
            private boolean wasActive;
            private boolean retryWasPending;

            @Override public void run() {
                if (!activity.visible(token)) return;
                if (summary.getWindowVisibility() != View.VISIBLE) {
                    summary.postDelayed(this, 3000);
                    return;
                }
                activity.io.execute(() -> {
                    try {
                        Snapshot snapshot = snapshot(activity, owner);
                        activity.runOnUiThread(() -> {
                            if (!activity.visible(token)) return;
                            List<WorkInfo> current = jobs.get();
                            List<WorkInfo> work = current == null ? Collections.emptyList() : current;
                            boolean active = isActive(snapshot, work);
                            boolean retryPending = retryPending(work);
                            state.setText(status(activity, snapshot, work));
                            result.setText(snapshot.finished() == 0 ? "No completed backup run yet"
                                : "Last result · " + formatTime(activity, snapshot.finished())
                                    + "\n" + snapshot.result());
                            if (!snapshot.equals(previous) || wasActive != active) {
                                renderFolders(activity, folders, snapshot, active);
                            }
                            if (previous == null || !snapshot.failures().equals(previous.failures())
                                    || retryWasPending != retryPending) {
                                renderErrors(activity, errors, snapshot, retryPending);
                            }
                            previous = snapshot;
                            wasActive = active;
                            retryWasPending = retryPending;
                            summary.postDelayed(this, active ? 1000 : 2500);
                        });
                    } catch (RuntimeException e) {
                        activity.runOnUiThread(() -> {
                            if (activity.visible(token)) state.setText(MainActivity.error(e));
                        });
                    }
                });
            }
        }.run();
    }

    private static void renderFolders(MainActivity activity, LinearLayout target,
                                      Snapshot snapshot, boolean active) {
        target.removeAllViews();
        Map<Long, Folder> folders = new LinkedHashMap<>();
        for (BackupStore.Folder data : snapshot.configured().values()) {
            if (data.linked() || snapshot.pendingPicks().containsKey(data.chat())) {
                folders.put(data.chat(), new Folder(data.chat(), data.name(), 0, 0, 0, 0, 0, 0,
                    null, null, null, 0, 0));
            }
        }
        for (Folder folder : snapshot.folders()) folders.put(folder.chat(), folder);
        for (Folder folder : folders.values()) {
            LinearLayout card = activity.card();
            BackupStore.Folder configured = snapshot.configured().get(folder.chat());
            card.addView(activity.text(configured == null ? folder.name() : configured.name(),
                18, MainActivity.INK, true));
            if (configured != null && configured.linked()) {
                LocalCounts counts = snapshot.localCounts().get(folder.chat());
                card.addView(activity.text(counts == null ? "No completed phone folder scan yet" : counts.summary(),
                    14, MainActivity.INK, false));
                if (counts != null) card.addView(activity.text("Phone folder scanned "
                    + formatTime(activity, counts.scannedAt()), 14, MainActivity.MUTED, false));
            }
            boolean hasRun = snapshot.folders().stream().anyMatch(entry -> entry.chat() == folder.chat());
            int awaitingUpload = snapshot.pendingPicks().getOrDefault(folder.chat(), 0);
            if (hasRun) {
                card.addView(activity.text((active ? "Current run · " : "Last run · ") + folder.total() + " found · "
                    + folder.queued() + (active ? " queued" : " unprocessed")
                    + " · " + folder.skipped() + " skipped · " + folder.sent() + " sent · " + folder.errors() + " errors",
                    14, MainActivity.MUTED, false));
            }
            if (awaitingUpload > 0) card.addView(activity.text(awaitingUpload + " selected for upload",
                14, MainActivity.MUTED, false));
            if (folder.waiting() > 0) card.addView(activity.text(
                folder.waiting() + " awaiting a copy decision", 14, MainActivity.MUTED, false));
            if (active && folder.active() != null) {
                card.addView(activity.text("Processing " + folder.active(), 14, MainActivity.BLUE, true));
                if (folder.uploadSize() > 0) {
                    ProgressBar transfer = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                    transfer.setProgress((int) Math.min(100, 100.0 * folder.uploaded() / folder.uploadSize()));
                    card.addView(transfer);
                    card.addView(activity.text(Formatter.formatShortFileSize(activity, folder.uploaded())
                        + " of " + Formatter.formatShortFileSize(activity, folder.uploadSize()) + " uploaded",
                        14, MainActivity.MUTED, false));
                }
            }
            if (folder.issue() != null) card.addView(activity.text("Backup issue\n" + folder.issue(),
                14, MainActivity.INK, false));
            if (folder.note() != null) card.addView(activity.text(folder.note(), 14, MainActivity.MUTED, false));
            target.addView(card);
        }
    }

    private static void renderErrors(MainActivity activity, LinearLayout target, Snapshot snapshot,
                                     boolean retryPending) {
        target.removeAllViews();
        if (snapshot.failures().isEmpty()) return;
        LinearLayout card = activity.card();
        target.addView(card);
        card.addView(activity.text("Failed items (" + snapshot.failures().size() + ")", 18, MainActivity.INK, true));
        var retry = activity.button(retryPending ? "Retry queued" : "Retry failed items", MainActivity.TINT,
            MainActivity.BLUE, () -> {});
        retry.setEnabled(!retryPending);
        retry.setOnClickListener(view -> {
            retry.setText("Retry queued");
            retry.setEnabled(false);
            SyncWorker.enqueueRetry(activity);
        });
        card.addView(retry);
        appendFailures(activity, card, snapshot, 0);
    }

    private static void appendFailures(MainActivity activity, LinearLayout card, Snapshot snapshot, int start) {
        int end = Math.min(start + 10, snapshot.failures().size());
        for (Failure failure : snapshot.failures().subList(start, end)) {
            BackupStore.Folder folder = snapshot.configured().get(failure.chat());
            String path = failure.path();
            String name = path.substring(path.lastIndexOf('/') + 1);
            card.addView(activity.text(name + (folder == null ? "" : " · " + folder.name()),
                14, MainActivity.INK, true));
            String reason = failure.reason();
            if (reason.startsWith("Failed to determine if ")) {
                reason = "Android could not verify access. Retry, or choose the phone folder again.";
            }
            card.addView(activity.text(reason, 14, MainActivity.MUTED, false));
        }
        if (end < snapshot.failures().size()) {
            var more = activity.button("Show more failed files", MainActivity.TINT, MainActivity.BLUE, () -> {});
            more.setOnClickListener(view -> {
                card.removeView(view);
                appendFailures(activity, card, snapshot, end);
            });
            card.addView(more);
        }
    }

    private static boolean retryPending(List<WorkInfo> jobs) {
        return jobs.stream().anyMatch(job -> job.getTags().contains(RETRY_TAG) && !job.getState().isFinished());
    }

    private static boolean isActive(Snapshot snapshot, List<WorkInfo> jobs) {
        return snapshot.started() > snapshot.finished() && jobs.stream().anyMatch(job ->
            job.getState() == WorkInfo.State.RUNNING && job.getId().toString().equals(snapshot.work()));
    }

    private static String status(Context context, Snapshot snapshot, List<WorkInfo> jobs) {
        if (isActive(snapshot, jobs)) return snapshot.kind() + " in progress";
        if (jobs.stream().anyMatch(job -> job.getState() == WorkInfo.State.RUNNING)) return "Preparing backup";
        boolean manualQueued = jobs.stream().anyMatch(job -> !job.getState().isFinished() && !automatic(job));
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities network = connectivity == null ? null
            : connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        if (manualQueued) {
            if (network == null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return "Waiting for a network connection";
            }
            if (jobs.stream().anyMatch(job -> job.getState() == WorkInfo.State.ENQUEUED && !automatic(job)
                    && job.getRunAttemptCount() > 0 && job.getNextScheduleTimeMillis() > System.currentTimeMillis())) {
                return "Waiting to retry";
            }
            return "Backup queued";
        }
        if (!snapshot.pendingPicks().isEmpty()) return "Selected media waiting to upload";
        if (snapshot.configured().values().stream().noneMatch(BackupStore.Folder::linked)) {
            return "No phone folders linked";
        }
        if (Telegram.preferences(context).getBoolean("paused", false)) return "Automatic backup paused";
        if (snapshot.started() > snapshot.finished() && jobs.stream().anyMatch(job ->
                job.getId().toString().equals(snapshot.work()) && job.getState().isFinished())) {
            return "Backup interrupted";
        }
        if (network == null || !network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            return "Automatic backup requires unmetered Wi-Fi";
        }
        BatteryManager battery = context.getSystemService(BatteryManager.class);
        if (battery != null && !battery.isCharging()) return "Automatic backup requires charging";
        return jobs.stream().anyMatch(job -> !job.getState().isFinished() && automatic(job))
            ? "Waiting for the next automatic backup" : "Ready to back up";
    }

    private static boolean automatic(WorkInfo job) {
        return job.getTags().contains(AUTOMATIC_TAG) || job.getPeriodicityInfo() != null;
    }

    private static String formatTime(Context context, long time) {
        Date date = new Date(time);
        return DateFormat.getMediumDateFormat(context).format(date) + " "
            + DateFormat.getTimeFormat(context).format(date);
    }
}
