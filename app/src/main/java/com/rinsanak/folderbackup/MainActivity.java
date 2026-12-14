package com.rinsanak.folderbackup;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.drinkless.tdlib.TdApi;

public final class MainActivity extends Activity {
    static final int BG = 0xfff4f7fc;
    static final int INK = 0xff142339;
    static final int MUTED = 0xff51637b;
    static final int BLUE = 0xff145fdb;
    static final int TINT = 0xffe8f0ff;
    private static final int PICK_FOLDER = 101;
    private static final int PICK_MEDIA = 103;
    private static final int LINK_FOLDER = 104;
    private long linkChat;
    private long linkOwner;
    private String linkAlbum;
    final MediaIntake mediaIntake = new MediaIntake(this);
    Recovery recovery;
    private boolean showingDashboard;
    private List<androidx.work.WorkInfo> latestWork;
    private long mediaChat;
    private long mediaOwner;
    private String mediaAlbum;
    final ExecutorService io = Executors.newFixedThreadPool(4);
    private Telegram telegram;
    private LinearLayout body;
    private ScrollView scroll;
    private long owner;
    private int tab;
    private int page;
    private boolean adding;
    private String authState = "";
    private Archive archive;
    private androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>> syncProgress;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        DebugLog.event(this, DebugLog.Event.APP_OPENED);
        if (saved != null) {
            mediaChat = saved.getLong("mediaChat");
            mediaOwner = saved.getLong("mediaOwner");
            mediaAlbum = saved.getString("mediaAlbum");
            linkChat = saved.getLong("linkChat");
            linkOwner = saved.getLong("linkOwner");
            linkAlbum = saved.getString("linkAlbum");
        }
        telegram = Telegram.get(this);
        telegram.stateListener = () -> runOnUiThread(this::stateChanged);
        recovery = new Recovery(this, telegram, saved);
        mediaIntake.restore(saved);
        archive = new Archive(this, telegram);
        if (saved == null) mediaIntake.receiveShare(getIntent());
        render();
        stateChanged();
        syncProgress = androidx.work.WorkManager.getInstance(this).getWorkInfosByTagLiveData(SyncWorker.class.getName());
        syncProgress.observeForever(workObserver);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong("mediaChat", mediaChat);
        out.putLong("mediaOwner", mediaOwner);
        out.putString("mediaAlbum", mediaAlbum);
        out.putLong("linkChat", linkChat);
        out.putLong("linkOwner", linkOwner);
        out.putString("linkAlbum", linkAlbum);
        recovery.save(out);
        mediaIntake.save(out);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        mediaIntake.receiveShare(intent);
        mediaIntake.tryShare();
    }

    @Override protected void onResume() {
        super.onResume();
        DebugLog.event(this, DebugLog.Event.APP_RESUMED);
    }

    @Override protected void onPause() {
        DebugLog.event(this, DebugLog.Event.APP_PAUSED);
        if (archive != null) archive.pauseVideo();
        super.onPause();
    }

    private final androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> workObserver = jobs -> {
        var previous = latestWork;
        latestWork = jobs;
        if (telegram == null || !telegram.ready() || jobs == null) return;
        var completed = jobs.stream().filter(job -> job.getState().isFinished()
            && (previous == null || previous.stream().noneMatch(old ->
                old.getId().equals(job.getId()) && old.getState() == job.getState())))
            .collect(java.util.stream.Collectors.toList());
        if (previous != null && completed.stream().anyMatch(job -> job.getTags().contains(SyncWorker.REFRESH)
                && job.getState() == androidx.work.WorkInfo.State.FAILED)) {
            toast("Some folders could not be scanned. Check folder access.");
        }
        if (!completed.isEmpty() && (tab == 0 && !showingDashboard || tab == 1 && archive.canRefresh())) render();
    };

    @Override protected void onDestroy() {
        syncProgress.removeObserver(workObserver);
        archive.close();
        recovery.close();
        telegram.stateListener = () -> {};
        io.shutdownNow();
        super.onDestroy();
    }

    private void stateChanged() {
        if (isFinishing() || isDestroyed()) return;
        if (!telegram.error.isEmpty()) toast(telegram.error);
        if (telegram.ready()) {
            if (owner == 0) background(() -> {
                owner = telegram.request(new TdApi.GetMe(), 45).id;
                try (BackupStore store = new BackupStore(this)) {
                    if (store.folders(owner).stream().anyMatch(BackupStore.Folder::linked)) {
                        SyncWorker.schedule(this, !telegram.settings().getBoolean("paused", false));
                    }
                }
                runOnUiThread(() -> {
                    render();
                    mediaIntake.tryShare();
                });
            });
            else if (!authState.equals("ready")) render();
            authState = "ready";
        } else {
            owner = 0;
            String next = telegram.state == null ? "" : telegram.state.getClass().getSimpleName();
            if (!authState.equals(next) || (telegram.state instanceof TdApi.AuthorizationStateWaitTdlibParameters
                    && !telegram.error.isEmpty())) render();
            authState = next;
        }
    }

    private void render() {
        if (isFinishing() || isDestroyed()) return;
        int token = ++page;
        LinearLayout root = column();
        root.setBackgroundColor(BG);
        setContentView(root);
        androidx.core.view.WindowCompat.getInsetsController(getWindow(), root)
            .setAppearanceLightNavigationBars(true);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                if (Build.VERSION.SDK_INT >= 35) view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
            root.requestApplyInsets();
        }

        LinearLayout masthead = new LinearLayout(this);
        masthead.setGravity(Gravity.CENTER_VERTICAL);
        masthead.setPadding(dp(22), dp(12), dp(18), dp(8));
        masthead.addView(text("TeleKeep", 27, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        boolean recording = DebugLog.isRecording(this);
        ImageButton diagnostics = iconButton(recording ? R.drawable.ic_debug_stop : R.drawable.ic_debug_start,
            recording ? "Stop recording and share diagnostic log" : "Record diagnostic log", this::toggleDiagnosticLog);
        if (recording) diagnostics.setBackground(shape(0xfffde8e8, 14));
        masthead.addView(diagnostics);
        if (tab == 0) {
            ImageButton update = iconButton(R.drawable.ic_update, "Check for app update", () -> Updates.check(this));
            ((LinearLayout.LayoutParams) update.getLayoutParams()).leftMargin = dp(8);
            masthead.addView(update);
        }
        root.addView(masthead);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        body = column();
        body.setPadding(dp(18), dp(8), dp(18), dp(22));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout navigation = new LinearLayout(this);
        navigation.setBackgroundColor(Color.WHITE);
        navigation.setPadding(dp(8), dp(7), dp(8), dp(7));
        String[] labels = {"Home", "Gallery", "Duplicates", "Settings"};
        int[] icons = {R.drawable.ic_nav_home, R.drawable.ic_nav_gallery, R.drawable.ic_nav_duplicates, R.drawable.ic_nav_settings};
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            ImageButton item = iconButton(icons[i], labels[i], () -> {
                tab = index;
                showingDashboard = false;
                archive.closeAlbum();
                render();
            });
            item.setSelected(tab == i);
            item.setImageTintList(ColorStateList.valueOf(tab == i ? BLUE : MUTED));
            item.setBackground(shape(tab == i ? TINT : Color.WHITE, 14));
            navigation.addView(item, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        root.addView(navigation);
        if (tab == 3) settings();
        else if (!telegram.ready()) signIn();
        else if (owner == 0) body.addView(text("Loading your Telegram account…", 16, MUTED, false));
        else if (tab == 0 && showingDashboard) {
            body.addView(iconButton(R.drawable.ic_back, "Back to Home", () -> {
                showingDashboard = false;
                render();
            }));
            Dashboard.show(this, body, token, owner, () -> latestWork == null ? null : latestWork.stream()
                .filter(job -> !job.getTags().contains(SyncWorker.REFRESH))
                .collect(java.util.stream.Collectors.toList()));
        } else if (tab == 0) backup();
        else if (tab == 1) archive.show(body, token, owner);
        else archive.showDuplicates(body, token, owner);
    }

    private void backup() {
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(text("Folders", 24, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        Button more = button("More", BG, BLUE, () ->
            new AlertDialog.Builder(this).setItems(
                new String[]{"Backup activity", "Create empty folder", "Reconnect existing backup"},
                (dialog, choice) -> {
                    if (choice == 0) openDashboard();
                    else if (choice == 1) folderName("Create Telegram folder", "", name -> addFolder(null, name, owner));
                    else chooseReconnectAlbum();
                }).show());
        heading.addView(more, new LinearLayout.LayoutParams(-2, -2));
        boolean refreshing = latestWork != null && latestWork.stream()
            .anyMatch(job -> job.getTags().contains(SyncWorker.REFRESH) && !job.getState().isFinished());
        Button refresh = button(refreshing ? "Scanning…" : "Refresh", TINT, BLUE, () -> {});
        refresh.setEnabled(!refreshing);
        refresh.setOnClickListener(view -> {
            refresh.setText("Scanning…");
            refresh.setEnabled(false);
            SyncWorker.refreshCounts(this, owner);
        });
        heading.addView(refresh, new LinearLayout.LayoutParams(-2, -2));
        body.addView(heading);
        LinearLayout actions = new LinearLayout(this);
        Button backup = button("Back up now", BLUE, Color.WHITE, () -> {
            requestNotifications();
            SyncWorker.enqueue(this);
            openDashboard();
        });
        Button add = button("Add folder", TINT, BLUE, this::chooseFolder);
        var primary = new LinearLayout.LayoutParams(0, -2, 1);
        primary.rightMargin = dp(8);
        actions.addView(backup, primary);
        actions.addView(add, new LinearLayout.LayoutParams(0, -2, 1));
        actions.setPadding(0, dp(8), 0, dp(14));
        body.addView(actions);
        long delay = Telegram.waitSeconds(this);
        if (delay > 0) body.addView(text(new Telegram.RateWaitException(delay).getMessage(), 14, MUTED, false));
        List<BackupStore.Folder> folders;
        java.util.Map<Long, Dashboard.LocalCounts> counts;
        try (BackupStore store = new BackupStore(this)) {
            folders = store.folders(owner);
            counts = store.localCounts(owner);
            copyDecisions(store.copyChoices(owner), folders);
        }
        var failures = new java.util.HashMap<Long, Integer>();
        for (Dashboard.Failure item : Dashboard.failures(this, owner)) {
            failures.merge(item.chat(), 1, Integer::sum);
        }
        if (folders.isEmpty()) {
            body.addView(text("Select a folder to start your first backup.", 15, MUTED, false));
        }
        for (BackupStore.Folder folder : folders) {
            LinearLayout row = card();
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout description = column();
            line.addView(description, new LinearLayout.LayoutParams(0, -2, 1));
            description.addView(text(folder.name(), 17, INK, true));
            Dashboard.LocalCounts totals = counts.get(folder.chat());
            if (totals != null) description.addView(text(totals.summary(), 13, MUTED, false));
            else if (folder.linked()) description.addView(text("Tap Refresh to count files", 13, MUTED, false));
            int failed = failures.getOrDefault(folder.chat(), 0);
            description.addView(text(failed > 0 ? failed + " failed" : folder.status(),
                13, failed > 0 ? 0xffa42839 : MUTED, false));
            long mirror = SecondaryBackup.target(this, owner, folder.chat());
            if (mirror != 0) description.addView(text(SecondaryBackup.status(this, owner, folder.chat()),
                13, MUTED, false));
            var enabled = new android.widget.Switch(this);
            enabled.setChecked(folderEnabled(folder.chat()));
            enabled.setContentDescription((enabled.isChecked() ? "Disable " : "Enable ") + folder.name());
            enabled.setOnCheckedChangeListener((button, checked) -> {
                telegram.settings().edit().putBoolean(folderPreference(folder.chat()), checked).apply();
                button.setContentDescription((checked ? "Disable " : "Enable ") + folder.name());
                if (!checked) SyncWorker.cancelFolder(this, folder.chat());
                else {
                    SyncWorker.enqueueFolder(this, folder.chat(), false);
                    if (!telegram.settings().getBoolean("paused", false)) SyncWorker.schedule(this, true);
                }
                toast(checked ? "Folder backup enabled" : "Folder backup disabled");
            });
            line.addView(enabled, new LinearLayout.LayoutParams(-2, -2));
            if (failed > 0) {
                Button retry = button("Retry", TINT, BLUE, () -> {
                    requestNotifications();
                    SyncWorker.enqueueFolderRetry(this, folder.chat());
                    toast("Retry requested for " + folder.name());
                    openDashboard();
                });
                line.addView(retry, new LinearLayout.LayoutParams(-2, -2));
            }
            row.addView(line);
            row.setContentDescription("Open " + folder.name());
            row.setOnClickListener(view -> {
                tab = 1;
                archive.openAlbum(folder.chat(), folder.name());
                render();
            });
            row.setOnLongClickListener(view -> {
                showFolderOptions(folder, failed);
                return true;
            });
            description.getChildAt(0).setOnLongClickListener(view -> {
                showFolderOptions(folder, failed);
                return true;
            });
            body.addView(row);
        }
    }

    private static String folderPreference(long chat) { return "folder_enabled_" + chat; }
    private boolean folderEnabled(long chat) {
        return telegram.settings().getBoolean(folderPreference(chat), true);
    }

    private void showFolderOptions(BackupStore.Folder folder, int failed) {
        var dialog = new AlertDialog.Builder(this).setTitle(folder.name());
        var labels = new ArrayList<String>();
        var actions = new ArrayList<Runnable>();
        labels.add("Rename");
        actions.add(() -> renameAlbum(folder.owner(), folder.chat(), folder.name()));
        if (failed > 0) {
            labels.add("View failed files");
            actions.add(this::openDashboard);
        }
        labels.add("Choose phone folder");
        actions.add(() -> pickFolderForAlbum(folder.chat(), folder.owner(), folder.name()));
        if (folder.linked()) {
            labels.add("Verify backup");
            actions.add(() -> verifyFolder(folder));
        }
        labels.add("Free up phone storage");
        actions.add(() -> recovery.chooseCleanup(folder.owner(), folder.chat(), folder.name()));
        labels.add("Secondary backup");
        actions.add(() -> secondarySetup(folder));
        labels.add("Delete folder");
        actions.add(() -> new AlertDialog.Builder(this).setTitle("Remove this folder from TeleKeep?")
            .setMessage("Phone files and Telegram uploads will remain available.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove from Home", (d, w) -> {
                telegram.settings().edit().putBoolean(folderPreference(folder.chat()), false).apply();
                SyncWorker.cancelFolder(this, folder.chat());
                try (BackupStore store = new BackupStore(this)) { store.unlink(folder.owner(), folder.chat()); }
                render();
            }).show());
        dialog.setItems(labels.toArray(new String[0]), (ignored, choice) -> actions.get(choice).run()).show();
    }

    private void verifyFolder(BackupStore.Folder folder) {
        toast("Checking Telegram backup…");
        background(() -> {
            String report = BackupReview.verify(this, telegram, folder);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) new AlertDialog.Builder(this).setTitle(folder.name())
                    .setMessage(report).setPositiveButton("Done", null).show();
            });
        });
    }

    private void secondarySetup(BackupStore.Folder folder) {
        String state = SecondaryBackup.target(this, folder.owner(), folder.chat()) == 0 ?
            "Secondary backup is not linked" : SecondaryBackup.status(this, folder.owner(), folder.chat());
        new AlertDialog.Builder(this).setTitle(folder.name()).setMessage(state)
            .setNegativeButton("Close", null)
            .setNeutralButton("Sync now", (dialog, which) -> {
                SyncWorker.enqueueFolder(this, folder.chat(), false);
                toast("Backup queued");
            })
            .setPositiveButton("Link group", (dialog, which) -> inviteDialog("Link secondary group", invite -> {
                var target = SecondaryBackup.join(telegram, invite);
                SecondaryBackup.link(this, telegram, folder.owner(), folder.chat(), target.id);
                SyncWorker.enqueueFolder(this, folder.chat(), false);
                toast("Secondary backup queued");
                runOnUiThread(this::render);
            })).show();
    }

    private interface InviteAction { void run(String invite) throws Exception; }

    private void inviteDialog(String title, InviteAction action) {
        EditText input = input("Private Telegram invite link", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        new AlertDialog.Builder(this).setTitle(title)
            .setMessage("Use a dedicated private supergroup owned by your second account. Allow the main account to send files and turn off auto-delete.")
            .setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Continue", (dialog, which) -> background(() -> action.run(input.getText().toString().trim())))
            .show();
    }

    private void secondaryRestore() {
        long account = owner;
        inviteDialog("Restore from secondary group", invite -> {
            var source = SecondaryBackup.join(telegram, invite);
            SecondaryBackup.validate(telegram, source.id, true);
            var albums = archive.albums(account);
            var ids = new ArrayList<>(albums.keySet());
            var names = new ArrayList<>(albums.values());
            names.add("Create a replacement album");
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                new AlertDialog.Builder(this).setTitle("Restore into a private TeleKeep album")
                    .setItems(names.toArray(new String[0]), (dialog, position) -> {
                        if (position < ids.size()) {
                            restoreSecondary(account, source.id, ids.get(position), names.get(position));
                        } else folderName("Replacement album name", source.title,
                            name -> restoreSecondary(account, source.id, 0, name));
                    }).setNegativeButton("Cancel", null).show();
            });
        });
    }

    private void restoreSecondary(long account, long source, long destination, String name) {
        toast("Restoring Telegram copies…");
        background(() -> {
            if (telegram.request(new TdApi.GetMe(), 30).id != account) return;
            long target = destination;
            if (target == 0) {
                var created = telegram.request(new TdApi.CreateNewSupergroupChat(groupTitle(name), false, false,
                    SyncWorker.DESCRIPTION, null, 0, false), 60);
                target = created.id;
                try (BackupStore store = new BackupStore(this)) { store.ensureAlbum(account, target, name); }
            }
            int restored = SecondaryBackup.recover(this, telegram, account, source, target);
            toast("Restored " + restored + " files to " + name);
            runOnUiThread(this::render);
        });
    }

    void failureActions(LinearLayout card, BackupStore.Folder folder, Dashboard.Failure failure) {
        card.addView(button("Retry", TINT, BLUE, () -> {
            if (failure.pick()) SyncWorker.retryPending(this);
            else SyncWorker.enqueueFolderRetry(this, folder.chat());
            toast("Retry queued");
        }));
        if (folder.linked()) {
            card.addView(button("Reconnect folder", TINT, BLUE,
                () -> pickFolderForAlbum(folder.chat(), folder.owner(), folder.name())));
        }
        card.addView(button("Locate file", TINT, BLUE, () -> {
            Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(failure.uri())).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                if (!"content".equals(open.getData().getScheme())) throw new IllegalArgumentException();
                startActivity(open);
            } catch (Exception e) {
                new AlertDialog.Builder(this).setTitle("Last known location").setMessage(failure.path())
                    .setPositiveButton("Done", null).show();
            }
        }));
    }

    private void openDashboard() {
        tab = 0;
        showingDashboard = true;
        render();
    }

    private void toggleDiagnosticLog() {
        try {
            if (DebugLog.isRecording(this)) {
                File exported = DebugLog.stop(this);
                render();
                DebugLog.share(this, exported);
            } else {
                DebugLog.start(this);
                long account = owner;
                io.execute(() -> DebugLog.snapshot(getApplicationContext(), account));
                render();
                toast("Recording TeleKeep diagnostics. Tap the stop icon to share.");
            }
        } catch (Exception e) {
            toast(error(e));
        }
    }

    private void copyDecisions(List<BackupStore.CopyChoice> choices, List<BackupStore.Folder> folders) {
        if (choices.isEmpty()) return;
        var section = card();
        section.addView(text("Copies awaiting your choice", 19, INK, true));
        for (BackupStore.CopyChoice choice : choices) {
            String target = folders.stream().filter(f -> f.chat() == choice.chat())
                .map(BackupStore.Folder::name).findFirst().orElse("selected album");
            LinearLayout row = column();
            row.addView(mediaPreview(Uri.parse(choice.uri()), null, "New copy"));
            row.addView(button("Review matching media", TINT, BLUE, () -> reviewCopy(choice, target, folders)));
            section.addView(row);
        }
        body.addView(section);
    }

    private LinearLayout mediaPreview(Uri uri, TdApi.Document document, String label) {
        LinearLayout tile = column();
        var image = new android.widget.ImageView(this);
        image.setImageResource(R.drawable.ic_archive_preview);
        image.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription(label);
        tile.addView(image, new LinearLayout.LayoutParams(dp(112), dp(82)));
        tile.addView(text(label, 13, MUTED, false));
        io.execute(() -> {
            try {
                android.graphics.Bitmap bitmap;
                if (uri != null) {
                    if (android.os.Build.VERSION.SDK_INT < 29 || !"content".equals(uri.getScheme())) return;
                    bitmap = getContentResolver().loadThumbnail(uri, new android.util.Size(240, 180), null);
                } else {
                    if (document == null || document.thumbnail == null) return;
                    var file = telegram.request(new TdApi.DownloadFile(document.thumbnail.file.id, 1, 0, 0, true), 20);
                    if (!file.local.isDownloadingCompleted) return;
                    bitmap = android.graphics.BitmapFactory.decodeFile(file.local.path);
                }
                if (bitmap != null) runOnUiThread(() -> image.setImageBitmap(bitmap));
            } catch (Exception ignored) { }
        });
        return tile;
    }

    private void reviewCopy(BackupStore.CopyChoice choice, String target, List<BackupStore.Folder> folders) {
        long account = owner;
        background(() -> {
            var uri = Uri.parse(choice.uri());
            String digest = BackupReview.digest(this, uri);
            var matches = BackupReview.matches(telegram, account, choice.chat(), folders, digest);
            String mime = getContentResolver().getType(uri);
            String kind = mime != null && mime.startsWith("video/") ? "videos" : "photos";
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || account != owner) return;
                var previews = column();
                previews.addView(mediaPreview(uri, null, "For “" + target + "”"));
                for (var match : matches) previews.addView(mediaPreview(null, match.document(), match.album()));
                var scroll = new android.widget.ScrollView(this);
                scroll.addView(previews);
                new AlertDialog.Builder(this).setTitle(matches.isEmpty() ? "Review pending copy"
                        : (matches.size() + 1) + " matching " + kind)
                    .setView(scroll).setNeutralButton("Later", null)
                    .setNegativeButton("Keep existing only", (d, w) -> chooseCopy(choice, false))
                    .setPositiveButton("Upload here", (d, w) -> chooseCopy(choice, true)).show();
            });
        });
    }

    private void chooseCopy(BackupStore.CopyChoice choice, boolean upload) {
        try (BackupStore store = new BackupStore(this)) { store.decide(owner, choice, upload); }
        SyncWorker.enqueueDecisions(this);
        render();
    }

    private void chooseReconnectAlbum() {
        long account = owner;
        background(() -> {
            var albums = archive.albums(account);
            var ids = new ArrayList<>(albums.keySet());
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (ids.isEmpty()) {
                    toast("No existing TeleKeep albums found on this Telegram account.");
                    return;
                }
                new AlertDialog.Builder(this).setTitle("Restore or reconnect Telegram albums")
                    .setItems(albums.values().toArray(new String[0]), (dialog, index) -> {
                        long chat = ids.get(index);
                        String album = albums.get(chat);
                        new AlertDialog.Builder(this).setTitle(album)
                            .setItems(new String[]{"Open album", "Link phone folder", "Restore files to phone"}, (d, action) -> {
                                if (action == 0) { tab = 1; archive.openAlbum(chat, album); render(); }
                                else if (action == 1) pickFolderForAlbum(chat, account, album);
                                else recovery.chooseRestore(account, chat, album, java.util.Collections.emptyList());
                            }).show();
                    }).setNegativeButton("Cancel", null).show();
            });
        });
    }

    private void pickFolderForAlbum(long chat, long account, String album) {
        linkChat = chat;
        linkOwner = account;
        linkAlbum = album;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(picker, LINK_FOLDER); }
        catch (Exception e) { toast("This device has no Android folder picker."); }
    }

    private void receiveLink(int result, Intent data) {
        if (result != RESULT_OK || data == null || data.getData() == null || linkChat == 0) return;
        Uri tree = data.getData();
        long chat = linkChat;
        long account = linkOwner;
        String album = linkAlbum == null ? "Telegram album" : linkAlbum;
        new AlertDialog.Builder(this).setTitle("Link phone folder to “" + album + "”?")
            .setMessage("Backups from this phone folder will continue in the existing Telegram album.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Link folder", (dialog, which) -> background(() -> {
                if (telegram.request(new TdApi.GetMe(), 30).id != account) return;
                SyncWorker.validateGroup(telegram, chat);
                getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try (BackupStore store = new BackupStore(this)) {
                    if (store.folders(account).stream().anyMatch(f -> f.chat() != chat && f.uri().equals(tree.toString()))) {
                        throw new java.io.IOException("This phone folder is linked to another album.");
                    }
                    store.link(account, chat, album, tree.toString());
                }
                telegram.settings().edit().putBoolean(folderPreference(chat), true).apply();
                if (!telegram.settings().getBoolean("paused", false)) SyncWorker.schedule(this, true);
                if (Dashboard.failures(this, account).stream().anyMatch(failure -> failure.chat() == chat)) {
                    SyncWorker.enqueueFolderRetry(this, chat);
                } else {
                    SyncWorker.enqueue(this);
                }
                toast("Folder linked. Backup queued.");
                runOnUiThread(this::openDashboard);
            })).show();
    }

    long currentMediaOwner() { return owner; }

    List<MediaIntake.Album> mediaAlbums(long account) throws Exception {
        var albums = new ArrayList<MediaIntake.Album>();
        for (var item : archive.albums(account).entrySet()) {
            albums.add(new MediaIntake.Album(item.getKey(), item.getValue()));
        }
        return albums;
    }

    void queuePrivateMedia(long account, long chat, String album, List<String> uris) {
        android.content.Context app = getApplicationContext();
        synchronized (BackupStore.PICK_LOCK) {
            try (BackupStore store = new BackupStore(app)) {
                store.ensureAlbum(account, chat, album);
                store.queue(account, chat, uris);
            }
        }
        SyncWorker.enqueuePicks(app);
        if (!isDestroyed() && !isFinishing()) {
            requestNotifications();
            render();
            toast("Queued for “" + album + "”");
        }
    }

    private void settings() {
        LinearLayout card = card();
        card.addView(text("Backup settings", 22, INK, true));
        Switch automatic = new Switch(this);
        automatic.setText("Automatic upload");
        automatic.setMinHeight(dp(54));
        automatic.setChecked(!telegram.settings().getBoolean("paused", false));
        automatic.setOnCheckedChangeListener((view, enabled) -> {
            telegram.settings().edit().putBoolean("paused", !enabled).apply();
            if (!enabled) {
                SyncWorker.schedule(this, false);
            } else if (owner != 0) {
                try (BackupStore store = new BackupStore(this)) {
                    if (store.folders(owner).stream().anyMatch(BackupStore.Folder::linked)) SyncWorker.schedule(this, true);
                }
            }
        });
        card.addView(automatic);
        var mobile = new android.widget.Switch(this);
        mobile.setText("Upload using mobile data");
        mobile.setTextColor(INK);
        mobile.setMinHeight(dp(48));
        mobile.setChecked(NetworkPolicy.mobileAllowed(this));
        mobile.setOnCheckedChangeListener((view, enabled) -> {
            telegram.settings().edit().putBoolean(NetworkPolicy.MOBILE_DATA, enabled).apply();
            telegram.networkPreferenceChanged();
            if (!telegram.settings().getBoolean("paused", false)) SyncWorker.schedule(this, true);
        });
        card.addView(mobile);
        card.addView(text("Wi-Fi is used first. This switch also allows Telegram previews and app updates to use mobile data.",
            14, MUTED, false));
        if (telegram.ready()) card.addView(button("Sign out of Telegram", TINT, BLUE, () ->
            new AlertDialog.Builder(this).setTitle("Sign out of Telegram?")
                .setMessage("Scheduled uploads stop. Your existing Telegram groups and files stay in your account.")
                .setNegativeButton("Cancel", null).setPositiveButton("Sign out", (dialog, which) -> {
                    if (NetworkPolicy.select(this) == null) {
                        toast(NetworkPolicy.waitingMessage(this));
                        return;
                    }
                    SyncWorker.stop(this);
                    telegram.logOut();
                }).show()));
        if (owner != 0) {
            card.addView(button("Secondary backup", TINT, BLUE, () -> {
                List<BackupStore.Folder> folders;
                try (BackupStore store = new BackupStore(this)) { folders = store.folders(owner); }
                new AlertDialog.Builder(this).setTitle("Choose a TeleKeep album")
                    .setItems(folders.stream().map(BackupStore.Folder::name).toArray(String[]::new),
                        (dialog, position) -> secondarySetup(folders.get(position))).show();
            }));
            card.addView(button("Restore from secondary group", TINT, BLUE, this::secondaryRestore));
        }
        body.addView(card);
        LinearLayout update = card();
        update.addView(text("App updates", 22, INK, true));
        update.addView(text("Version " + BuildConfig.VERSION_NAME, 14, MUTED, false));
        body.addView(update);
    }

    private void signIn() {
        LinearLayout card = card();
        card.addView(text("Connect Telegram", 23, INK, true));
        body.addView(card);
        TdApi.AuthorizationState state = telegram.state;
        if (state instanceof TdApi.AuthorizationStateWaitTdlibParameters) {
            if (telegram.settings().getInt("id", 0) == 0 || !telegram.error.isEmpty()) {
                card.addView(text("Create Telegram API credentials for this app, then enter them here.", 15, MUTED, false));
                card.addView(button("Open my.telegram.org", TINT, BLUE, () ->
                    background(() -> {
                        NetworkPolicy.require(this);
                        runOnUiThread(() ->
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps"))));
                    })));
                EditText id = input("API ID", InputType.TYPE_CLASS_NUMBER);
                EditText hash = input("API hash", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                card.addView(id);
                card.addView(hash);
                card.addView(button("Continue", BLUE, Color.WHITE, () -> {
                    try {
                        int api = Integer.parseInt(id.getText().toString().trim());
                        String value = hash.getText().toString().trim();
                        if (api <= 0 || !value.matches("[0-9a-fA-F]{32}")) throw new NumberFormatException();
                        telegram.setCredentials(api, value);
                    } catch (NumberFormatException e) {
                        toast("Enter a valid API ID and API hash.");
                    }
                }));
            } else card.addView(text("Opening your Telegram session…", 15, MUTED, false));
        } else if (state instanceof TdApi.AuthorizationStateWaitPhoneNumber) {
            prompt(card, "Phone number with country code", InputType.TYPE_CLASS_PHONE,
                value -> new TdApi.SetAuthenticationPhoneNumber(value, null));
        } else if (state instanceof TdApi.AuthorizationStateWaitCode) {
            prompt(card, "Telegram verification code", InputType.TYPE_CLASS_NUMBER, TdApi.CheckAuthenticationCode::new);
        } else if (state instanceof TdApi.AuthorizationStateWaitPassword) {
            prompt(card, "Telegram two-step password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                TdApi.CheckAuthenticationPassword::new);
        } else if (state instanceof TdApi.AuthorizationStateWaitEmailAddress) {
            prompt(card, "Email address", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                TdApi.SetAuthenticationEmailAddress::new);
        } else if (state instanceof TdApi.AuthorizationStateWaitEmailCode) {
            prompt(card, "Email verification code", InputType.TYPE_CLASS_NUMBER,
                value -> new TdApi.CheckAuthenticationEmailCode(new TdApi.EmailAddressAuthenticationCode(value)));
        } else if (state instanceof TdApi.AuthorizationStateClosed) {
            card.addView(text("You are signed out of Telegram.", 15, MUTED, false));
            card.addView(button("Reconnect", TINT, BLUE, telegram::restart));
        } else if (state instanceof TdApi.AuthorizationStateWaitRegistration) {
            card.addView(text("Set up this Telegram account in the official app first.", 15, MUTED, false));
        } else {
            card.addView(text("Waiting for Telegram…", 15, MUTED, false));
        }
    }

    private void prompt(LinearLayout target, String label, int type,
                        java.util.function.Function<String, TdApi.Function<?>> command) {
        EditText field = input(label, type);
        target.addView(field);
        target.addView(button("Continue", BLUE, Color.WHITE, () -> {
            String value = field.getText().toString();
            if (value.trim().isEmpty()) toast("Enter " + label.toLowerCase(java.util.Locale.ROOT));
            else telegram.authorize(command.apply(value));
        }));
    }

    private EditText input(String label, int type) {
        EditText input = new EditText(this);
        input.setHint(label);
        input.setInputType(type);
        input.setSingleLine();
        return input;
    }

    private void chooseFolder() {
        if (adding) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(picker, PICK_FOLDER); }
        catch (Exception e) { toast("This device has no Android folder picker."); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (mediaIntake.receiveCapture(request, result) || recovery.receive(request, result, data)) return;
        if (request == LINK_FOLDER) {
            receiveLink(result, data);
            return;
        }
        if (request == PICK_MEDIA) {
            receiveMedia(result, data);
            return;
        }
        if (request != PICK_FOLDER || result != RESULT_OK || data == null || data.getData() == null
            || adding || !telegram.ready() || owner == 0) return;
        Uri tree = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            String name = Documents.rootName(getContentResolver(), tree);
            long account = owner;
            new AlertDialog.Builder(this).setTitle("Back up " + name + "?")
                .setMessage("Photos and videos in this folder and all its subfolders will upload to a private Telegram group under your account.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add folder", (dialog, which) -> addFolder(tree, name, account)).show();
        } catch (Exception e) {
            toast("Android could not grant access to this folder.");
        }
    }

    private void addFolder(Uri tree, String name, long account) {
        if (adding) return;
        adding = true;
        io.execute(() -> {
            try (BackupStore store = new BackupStore(this)) {
                for (BackupStore.Folder folder : store.folders(account)) {
                    if (tree != null && folder.uri().equals(tree.toString())) {
                        toast("This folder is already configured.");
                        return;
                    }
                }
                if (telegram.request(new TdApi.GetMe(), 30).id != account) return;
                TdApi.Chat group = telegram.request(new TdApi.CreateNewSupergroupChat(groupTitle(name), false, false,
                    SyncWorker.DESCRIPTION, null, 0, false), 60);
                if (tree == null) store.ensureAlbum(account, group.id, name);
                else store.add(new BackupStore.Folder(tree.toString(), name, group.id, account, "Waiting to upload"));
                runOnUiThread(() -> {
                    if (tree != null) {
                        requestNotifications();
                        SyncWorker.enqueueFolder(this, group.id, false);
                        if (!telegram.settings().getBoolean("paused", false)) SyncWorker.schedule(this, true);
                        toast("First backup queued for " + name);
                    }
                    render();
                });
            } catch (Exception e) {
                toast(error(e));
            } finally {
                runOnUiThread(() -> adding = false);
            }
        });
    }

    private static String groupTitle(String name) {
        String title = BackupStore.GROUP_PREFIX + name;
        return title.codePointCount(0, title.length()) <= 110
            ? title : title.substring(0, title.offsetByCodePoints(0, 110));
    }

    private void folderName(String title, String current, java.util.function.Consumer<String> action) {
        EditText name = input("Folder name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(95)});
        name.setText(current);
        name.setSelectAllOnFocus(true);
        LinearLayout content = column();
        content.setPadding(dp(24), dp(8), dp(24), 0);
        content.addView(name);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(content)
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) {
                name.setError("Enter a folder name");
                return;
            }
            dialog.dismiss();
            action.accept(value);
        }));
        dialog.show();
    }

    void renameAlbum(long account, long chat, String name) {
        folderName("Rename folder", name, updated -> background(() -> {
            if (telegram.request(new TdApi.GetMe(), 30).id != account) return;
            SyncWorker.validateGroup(telegram, chat);
            telegram.request(new TdApi.SetChatTitle(chat, groupTitle(updated)), 30);
            try (BackupStore store = new BackupStore(this)) {
                store.ensureAlbum(account, chat, updated);
                store.rename(account, chat, updated);
            }
            runOnUiThread(() -> {
                archive.renamed(chat, updated);
                render();
            });
        }));
    }

    void pickMedia(long chat, String album) {
        mediaChat = chat;
        mediaOwner = owner;
        mediaAlbum = album;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(picker, PICK_MEDIA); }
        catch (android.content.ActivityNotFoundException e) { toast("No photo or video picker is available."); }
    }

    private void receiveMedia(int result, Intent data) {
        if (result != RESULT_OK || data == null || mediaChat == 0 || mediaOwner == 0) return;
        long chat = mediaChat;
        long account = mediaOwner;
        String album = mediaAlbum == null ? "Telegram folder" : mediaAlbum;
        var picked = new java.util.LinkedHashSet<Uri>();
        if (data.getData() != null) picked.add(data.getData());
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) picked.add(uri);
            }
        }
        List<String> granted = new ArrayList<>();
        synchronized (BackupStore.PICK_LOCK) {
            for (Uri uri : picked) {
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    granted.add(uri.toString());
                } catch (SecurityException ignored) { /* Some providers do not grant persistent access. */ }
            }
            if (granted.isEmpty()) {
                toast("Android could not grant access to the selected files.");
                return;
            }
            try (BackupStore store = new BackupStore(this)) {
                store.ensureAlbum(account, chat, album);
                store.queue(account, chat, granted);
            }
        }
        requestNotifications();
        SyncWorker.enqueuePicks(this);
        toast(granted.size() + " media files queued" +
            (granted.size() == picked.size() ? "" : ". Some files could not be opened."));
    }

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 102);
        }
    }

    boolean visible(int token) { return !isFinishing() && !isDestroyed() && token == page; }
    void redraw() { render(); }
    void toast(String message) { runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show()); }
    int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout card() {
        LinearLayout card = column();
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        card.setBackground(shape(Color.WHITE, 20));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(12);
        card.setLayoutParams(params);
        return card;
    }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(5), 0, dp(6));
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    ImageButton iconButton(int icon, String description, Runnable action) {
        ImageButton button = new ImageButton(this);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        button.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        button.setImageResource(icon);
        button.setBackground(shape(TINT, 14));
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    Button button(String label, int background, int foreground, Runnable run) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(foreground);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setBackground(shape(background, 12));
        button.setBackgroundTintList(ColorStateList.valueOf(background));
        button.setMinHeight(dp(48));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        button.setLayoutParams(params);
        button.setOnClickListener(view -> run.run());
        return button;
    }

    interface Operation { void run() throws Exception; }
    void background(Operation task) {
        io.execute(() -> {
            try { task.run(); }
            catch (Exception e) {
                DebugLog.failure(getApplicationContext(), DebugLog.Event.APP_OPERATION_FAILED, e);
                toast(error(e));
            }
        });
    }

    static String error(Exception e) {
        return TransferLimits.explain(e);
    }
}
