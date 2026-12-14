package com.rinsanak.folderbackup;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.CheckBox;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.drinkless.tdlib.TdApi;

final class Archive {
    private static final int PAGE_SIZE = 30;
    private final MainActivity activity;
    private final Telegram telegram;
    private final AlbumFiles files;
    private final QuickVideo quickVideo;
    private final PhotoStacks photoStacks;
    private ImageButton restore;
    private ImageButton trash;
    private ImageButton move;
    private ImageButton clear;
    private TextView selectionCount;
    private Future<?> readDates;
    private boolean searching;
    private boolean showingTrash;
    private final LinkedHashMap<Long, AlbumFiles.Media> selected = new LinkedHashMap<>();
    private final LinkedHashMap<Long, LinearLayout> tiles = new LinkedHashMap<>();
    private record DuplicateSelection(AlbumFiles.Media copy, AlbumFiles.Media keep) {}
    private final LinkedHashMap<CheckBox, DuplicateSelection> duplicateRows = new LinkedHashMap<>();
    private final ArrayList<CheckBox> duplicateChecks = new ArrayList<>();
    private boolean changing;
    private long chatId;
    private String title;
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);

    Archive(MainActivity activity, Telegram telegram) {
        this.activity = activity;
        this.telegram = telegram;
        files = new AlbumFiles(activity, telegram);
        quickVideo = new QuickVideo(activity, telegram);
        photoStacks = new PhotoStacks(activity, telegram, files);
    }

    void closeAlbum() {
        if (readDates != null) readDates.cancel(true);
        chatId = 0;
        searching = false;
        showingTrash = false;
        selected.clear();
        tiles.clear();
    }
    void close() {
        if (readDates != null) readDates.cancel(true);
        thumbnails.shutdownNow();
        quickVideo.close();
        photoStacks.close();
    }

    void pauseVideo() { quickVideo.pause(); }

    boolean canRefresh() {
        return selected.isEmpty() && !changing && !searching && (readDates == null || readDates.isDone());
    }

    void openAlbum(long chat, String name) {
        if (chatId != chat) closeAlbum();
        chatId = chat;
        title = name;
    }

    void show(LinearLayout body, int token, long owner) {
        if (searching) {
            showSearch(body, token, owner);
            return;
        }
        if (chatId != 0) {
            long chat = chatId;
            LinearLayout header = new LinearLayout(activity);
            header.setGravity(android.view.Gravity.CENTER_VERTICAL);
            header.addView(activity.iconButton(R.drawable.ic_archive_back, "All folders", () -> {
                closeAlbum();
                activity.redraw();
            }));
            var heading = activity.text(title, 25, MainActivity.INK, true);
            heading.setPadding(activity.dp(10), heading.getPaddingTop(), activity.dp(6), heading.getPaddingBottom());
            heading.setOnLongClickListener(view -> {
                activity.renameAlbum(owner, chat, title);
                return true;
            });
            header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
            header.addView(activity.iconButton(R.drawable.ic_add, "Add photos and videos",
                () -> activity.mediaIntake.chooseSource(owner, chat, title)));
            body.addView(header);
            tiles.clear();
            LinearLayout actions = toolbar();
            move = archiveAction(actions, R.drawable.ic_archive_move, "Move selected", () -> chooseDestination(owner, token));
            trash = archiveAction(actions, R.drawable.ic_archive_trash, "Move to Cloud Trash", () ->
                trashSelected(owner, token));
            clear = archiveAction(actions, R.drawable.ic_archive_clear, "Clear selection", () -> {
                selected.clear();
                updateSelection();
            });
            restore = archiveAction(actions, R.drawable.ic_archive_restore, "Restore album", () ->
                activity.recovery.chooseRestore(owner, chat, title, new ArrayList<>(selected.values())));
            if (activity.recovery.canCleanup(owner, chat)) {
                archiveAction(actions, R.drawable.ic_archive_cleanup, "Free up phone space", () ->
                    activity.recovery.chooseCleanup(owner, chat, title));
            }
            body.addView(actions);
            selectionCount = activity.text("", 14, MainActivity.MUTED, false);
            selectionCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            body.addView(selectionCount);
            updateSelection();
            var counts = activity.text("", 14, MainActivity.MUTED, false);
            counts.setVisibility(View.GONE);
            body.addView(counts);
            int pending = addPending(body, token, owner, chat);
            loadAlbum(body, token, chat, owner, title, counts, pending);
            return;
        }
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        header.addView(activity.text("Backed-up folders", 25, MainActivity.INK, true),
            new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(activity.iconButton(R.drawable.ic_archive_search, "Search all albums", () -> {
            searching = true;
            activity.redraw();
        }));
        body.addView(header);
        var status = activity.text("Loading Telegram groups…", 14, MainActivity.MUTED, false);
        body.addView(status);
        activity.io.execute(() -> {
            LinkedHashMap<Long, String> folders = new LinkedHashMap<>();
            try (BackupStore store = new BackupStore(activity)) {
                for (BackupStore.Folder folder : store.folders(owner)) folders.put(folder.chat(), folder.name());
            }
            String issue = "";
            try {
                loadGroups(folders, new TdApi.ChatListMain());
                loadGroups(folders, new TdApi.ChatListArchive());
            } catch (Exception e) {
                issue = "Some Telegram groups could not be loaded. " + MainActivity.error(e);
            }
            String failure = issue;
            activity.runOnUiThread(() -> {
                if (!activity.visible(token)) return;
                status.setText(failure.isEmpty() ? (folders.isEmpty()
                    ? "Add a folder in Backup to create your first album." : "") : failure);
                if (status.getText().length() == 0) status.setVisibility(View.GONE);
                for (var folder : folders.entrySet()) {
                    LinearLayout card = activity.card();
                    card.addView(activity.text(folder.getValue(), 20, MainActivity.INK, true));
                    card.setContentDescription("Open " + folder.getValue());
                    card.setOnClickListener(v -> {
                        openAlbum(folder.getKey(), folder.getValue());
                        activity.redraw();
                    });
                    card.setOnLongClickListener(v -> {
                        activity.renameAlbum(owner, folder.getKey(), folder.getValue());
                        return true;
                    });
                    body.addView(card);
                }
            });
        });
    }

    private void loadGroups(LinkedHashMap<Long, String> albums, TdApi.ChatList list) throws Exception {
        // TDLib exposes the loaded prefix of each chat list.
        for (int pass = 0; pass < 20; pass++) {
            try {
                telegram.request(new TdApi.LoadChats(list, 100), 15);
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof Telegram.ApiException api && api.code == 404) break;
                throw e;
            }
        }
        for (long id : telegram.request(new TdApi.GetChats(list, 2000), 30).chatIds) {
            if (albums.containsKey(id)) continue;
            TdApi.Chat chat = telegram.request(new TdApi.GetChat(id), 15);
            if (!chat.title.startsWith(BackupStore.GROUP_PREFIX)
                    || !(chat.type instanceof TdApi.ChatTypeSupergroup type)) continue;
            TdApi.SupergroupFullInfo group = telegram.request(new TdApi.GetSupergroupFullInfo(type.supergroupId), 15);
            if (SyncWorker.DESCRIPTION.equals(group.description)) {
                albums.put(id, chat.title.substring(BackupStore.GROUP_PREFIX.length()));
            }
        }
    }

    private void loadAlbum(LinearLayout body, int token, long chat, long owner, String album,
                           TextView counts, int pending) {
        var status = activity.text("Loading album history…", 14, MainActivity.MUTED, false);
        body.addView(status);
        Future<?> task = activity.io.submit(() -> {
            List<ArchiveMedia> media = new ArrayList<>();
            try (ArchiveMedia.Dates dates = new ArchiveMedia.Dates(activity, owner)) {
                ArchiveMedia.scan(files, chat, owner, album, dates, media::add);
                media.sort(ArchiveMedia.BY_CAPTURE_DATE);
                int photos = 0;
                int videos = 0;
                for (ArchiveMedia entry : media) {
                    if ("Photo".equals(entry.media().type())) photos++;
                    if ("Video".equals(entry.media().type())) videos++;
                }
                int other = media.size() - photos - videos;
                String summary = photos + (photos == 1 ? " photo" : " photos")
                    + " · " + videos + (videos == 1 ? " video" : " videos")
                    + (other == 0 ? "" : " · " + other + (other == 1 ? " other file" : " other files"))
                    + (pending == 0 ? "" : " · " + pending + " pending");
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    body.removeView(status);
                    counts.setText(summary);
                    counts.setVisibility(View.VISIBLE);
                    if (media.isEmpty()) {
                        body.addView(activity.text("This folder has no uploaded files yet.", 15, MainActivity.MUTED, false));
                        return;
                    }
                    List<ArchiveMedia> undated = media.stream().filter(ArchiveMedia::canReadDate)
                        .collect(Collectors.toList());
                    if (!undated.isEmpty()) addDateReader(body, token, owner, undated);
                    renderPage(body, token, owner, media, 0);
                });
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    status.setText(MainActivity.error(e));
                    var retry = activity.iconButton(R.drawable.ic_archive_retry, "Retry loading album", () -> {});
                    retry.setOnClickListener(view -> {
                        body.removeView(status);
                        body.removeView(view);
                        loadAlbum(body, token, chat, owner, album, counts, pending);
                    });
                    body.addView(retry);
                });
            }
        });
        cancelOnExit(token, task);
    }

    private void cancelOnExit(int token, Future<?> task) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (task.isDone()) return;
            if (!activity.visible(token)) task.cancel(true);
            else cancelOnExit(token, task);
        }, 500);
    }

    private void addDateReader(LinearLayout body, int token, long owner, List<ArchiveMedia> undated) {
        LinearLayout actions = toolbar();
        var status = activity.text(undated.size() + (undated.size() == 1 ? " file may have a capture date"
            : " files may have capture dates"), 14, MainActivity.MUTED, false);
        actions.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        var read = archiveAction(actions, R.drawable.ic_archive_calendar, "Read original capture dates", () -> {});
        read.setOnClickListener(view ->
            new AlertDialog.Builder(activity).setTitle("Read original capture dates?")
                .setMessage("TeleKeep downloads the original files from Telegram to read their photo or video dates.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Read dates", (dialog, which) -> {
                    actions.removeView(read);
                    readDates(token, owner, undated, actions, status);
                })
                .show());
        body.addView(actions);
    }

    private void readDates(int token, long owner, List<ArchiveMedia> undated, LinearLayout actions, TextView status) {
        var cancel = archiveAction(actions, R.drawable.ic_archive_clear, "Stop reading dates", () -> {
            if (readDates != null) readDates.cancel(true);
            activity.redraw();
        });
        status.setText("Reading original dates…");
        readDates = activity.io.submit(() -> {
            int found = 0;
            int failed = 0;
            try (ArchiveMedia.Dates dates = new ArchiveMedia.Dates(activity, owner)) {
                for (int i = 0; i < undated.size(); i++) {
                    if (Thread.currentThread().isInterrupted()) return;
                    int position = i + 1;
                    activity.runOnUiThread(() -> {
                        if (activity.visible(token)) status.setText("Reading original dates " + position + " / " + undated.size());
                    });
                    AlbumFiles.Media media = undated.get(i).media();
                    try {
                        Long cached = dates.find(media);
                        long captured;
                        if (cached != null) {
                            captured = cached;
                        } else {
                            TdApi.File file = telegram.request(new TdApi.DownloadFile(
                                media.document().document.id, 8, 0, 0, true), 900);
                            if (!file.local.isDownloadingCompleted) throw new IOException("Download did not finish.");
                            captured = MediaCaption.captureDate(new File(file.local.path), media.type());
                            dates.remember(media, captured);
                        }
                        if (captured > 0) found++;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        failed++;
                    }
                }
            }
            String summary = "Found " + found + (found == 1 ? " capture date" : " capture dates")
                + (failed == 0 ? "" : " · Could not read " + failed);
            activity.runOnUiThread(() -> {
                if (!activity.visible(token)) return;
                cancel.setEnabled(false);
                activity.toast(summary);
                activity.redraw();
            });
        });
        cancelOnExit(token, readDates);
    }

    private void renderPage(LinearLayout body, int token, long owner, List<ArchiveMedia> media, int start) {
        int end = Math.min(start + PAGE_SIZE, media.size());
        for (int index = start; index < end; index += 2) {
            LinearLayout row = new LinearLayout(activity);
            body.addView(row);
            for (int column = index; column < index + 2; column++) {
                var cell = new LinearLayout.LayoutParams(0, -2, 1);
                cell.setMargins(activity.dp(3), activity.dp(5), activity.dp(3), activity.dp(5));
                if (column == end) {
                    row.addView(new View(activity), cell);
                    break;
                }
                ArchiveMedia entry = media.get(column);
                LinearLayout tile = tile(entry, token, owner);
                tiles.put(entry.media().id(), tile);
                row.addView(tile, cell);
            }
        }
        if (end < media.size()) {
            var more = activity.iconButton(R.drawable.ic_archive_more, "Show more files", () -> {});
            more.setOnClickListener(view -> {
                body.removeView(view);
                renderPage(body, token, owner, media, end);
            });
            body.addView(more);
        }
    }

    private LinearLayout tile(ArchiveMedia archiveEntry, int token, long owner) {
        AlbumFiles.Media entry = archiveEntry.media();
        TdApi.Document document = entry.document();
        LinearLayout tile = activity.card();
        ImageView image = new ImageView(activity);
        image.setBackground(activity.shape(MainActivity.TINT, 10));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageResource(android.R.drawable.ic_menu_save);
        image.setPadding(0, activity.dp(28), 0, activity.dp(28));
        tile.addView(image, new LinearLayout.LayoutParams(-1, activity.dp(104)));
        String label = entry.label(activity);
        String date = archiveEntry.dateLabel(activity);
        tile.addView(activity.text(label, 14, MainActivity.INK, true));
        tile.addView(activity.text(date, 13, MainActivity.MUTED, false));
        tile.setContentDescription(document.fileName + " · " + label + " · " + date);
        tile.setOnClickListener(view -> {
            if (selected.isEmpty()) open(document, () -> downloadToPhone(owner, entry));
            else toggle(entry);
        });
        tile.setOnLongClickListener(view -> {
            new AlertDialog.Builder(activity)
                .setItems(new String[]{selected.containsKey(entry.id()) ? "Deselect" : "Select",
                    "Download to phone"}, (dialog, which) -> {
                    if (which == 0) toggle(entry);
                    else downloadToPhone(owner, entry);
                }).show();
            return true;
        });
        styleTile(tile, selected.containsKey(entry.id()));

        if (document.thumbnail != null) thumbnails.execute(() -> {
            if (activity.isDestroyed()) return;
            try {
                TdApi.File cover = telegram.request(new TdApi.DownloadFile(
                    document.thumbnail.file.id, 1, 0, 0, true), 25);
                if (!cover.local.isDownloadingCompleted) return;
                Bitmap bitmap = BitmapFactory.decodeFile(cover.local.path);
                if (bitmap == null) return;
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) { bitmap.recycle(); return; }
                    image.setPadding(0, 0, 0, 0);
                    image.setImageBitmap(bitmap);
                });
            } catch (Exception ignored) {
                // The original remains available even when its thumbnail cannot be downloaded.
            }
        });
        return tile;
    }

    private void toggle(AlbumFiles.Media entry) {
        if (changing) return;
        if (selected.remove(entry.id()) == null) selected.put(entry.id(), entry);
        updateSelection();
    }

    private void styleTile(LinearLayout tile, boolean checked) {
        tile.setBackground(activity.shape(checked ? 0xffd5e5ff : Color.WHITE, 16));
        if (checked) {
            var outline = new android.graphics.drawable.GradientDrawable();
            outline.setColor(Color.TRANSPARENT);
            outline.setCornerRadius(activity.dp(16));
            outline.setStroke(activity.dp(3), MainActivity.BLUE);
            tile.setForeground(outline);
        } else {
            tile.setForeground(null);
        }
        tile.setSelected(checked);
    }

    private void updateSelection() {
        for (var tile : tiles.entrySet()) styleTile(tile.getValue(), selected.containsKey(tile.getKey()));
        int visibility = selected.isEmpty() ? View.GONE : View.VISIBLE;
        selectionCount.setText(selected.size() + " selected");
        selectionCount.setVisibility(visibility);
        move.setVisibility(visibility);
        trash.setVisibility(visibility);
        clear.setVisibility(visibility);
        String restoreLabel = selected.isEmpty() ? "Restore album" : "Restore selected files";
        restore.setContentDescription(restoreLabel);
        restore.setTooltipText(restoreLabel);
    }

    private LinearLayout toolbar() {
        LinearLayout actions = new LinearLayout(activity);
        actions.setGravity(android.view.Gravity.CENTER_VERTICAL);
        actions.setPadding(0, activity.dp(7), 0, activity.dp(7));
        return actions;
    }

    private ImageButton archiveAction(LinearLayout row, int icon, String label, Runnable action) {
        ImageButton button = activity.iconButton(icon, label, action);
        var params = (LinearLayout.LayoutParams) button.getLayoutParams();
        params.setMarginEnd(activity.dp(5));
        row.addView(button);
        return button;
    }

    void renamed(long chat, String name) {
        if (chatId == chat) title = name;
    }

    LinkedHashMap<Long, String> albums(long owner) throws Exception {
        LinkedHashMap<Long, String> albums = new LinkedHashMap<>();
        try (BackupStore store = new BackupStore(activity)) {
            for (BackupStore.Folder folder : store.folders(owner)) albums.put(folder.chat(), folder.name());
        }
        loadGroups(albums, new TdApi.ChatListMain());
        loadGroups(albums, new TdApi.ChatListArchive());
        try (BackupStore store = new BackupStore(activity)) {
            for (var entry : albums.entrySet()) store.ensureAlbum(owner, entry.getKey(), entry.getValue());
        }
        return albums;
    }

    private void chooseDestination(long owner, int token) {
        if (changing || selected.isEmpty()) return;
        changing = true;
        long origin = chatId;
        List<AlbumFiles.Media> selection = new ArrayList<>(selected.values());
        activity.io.execute(() -> {
            try {
                var albums = albums(owner);
                albums.remove(origin);
                activity.runOnUiThread(() -> {
                    changing = false;
                    if (!activity.visible(token)) return;
                    if (albums.isEmpty()) {
                        activity.toast("Create another folder on Home first.");
                        return;
                    }
                    var destinations = new ArrayList<>(albums.keySet());
                    new AlertDialog.Builder(activity).setTitle("Move to folder")
                        .setItems(albums.values().toArray(new String[0]),
                            (dialog, which) -> moveSelected(selection, destinations.get(which), owner, token))
                        .setNegativeButton("Cancel", null).show();
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> changing = false);
                activity.toast(MainActivity.error(e));
            }
        });
    }

    private void moveSelected(List<AlbumFiles.Media> selection, long destination, long owner, int token) {
        changing = true;
        activity.toast("Moving " + selection.size() + " items in Telegram…");
        activity.io.execute(() -> {
            var completed = new ArrayList<AlbumFiles.Move>();
            String issue = "";
            for (AlbumFiles.Media item : selection) {
                try {
                    completed.add(files.move(item, destination, owner));
                } catch (Exception e) {
                    issue = MainActivity.error(e);
                    break;
                }
            }
            String error = issue;
            activity.runOnUiThread(() -> {
                changing = false;
                if (!activity.visible(token)) {
                    activity.toast("Moved " + completed.size() + " items");
                    return;
                }
                selected.clear();
                activity.redraw();
                if (completed.isEmpty()) {
                    activity.toast(error);
                    return;
                }
                new AlertDialog.Builder(activity).setTitle("Moved " + completed.size() + " of " + selection.size())
                    .setMessage(error.isEmpty() ? "Undo returns the items to their original album." : error)
                    .setNegativeButton("Done", null)
                    .setPositiveButton("Undo move", (dialog, which) -> activity.background(() -> {
                        for (AlbumFiles.Move move : completed) files.undoMove(move, owner);
                        activity.toast("Move undone");
                        activity.runOnUiThread(activity::redraw);
                    })).show();
            });
        });
    }

    private int addPending(LinearLayout body, int token, long owner, long chat) {
        try (BackupStore store = new BackupStore(activity)) {
            int pending = 0;
            for (BackupStore.Pick pick : store.queued(owner)) {
                if (pick.chat() != chat) continue;
                pending++;
                Uri uri = Uri.parse(pick.uri());
                if (!"file".equals(uri.getScheme())) continue;
                var card = activity.card();
                var image = new ImageView(activity);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setBackground(activity.shape(MainActivity.TINT, 10));
                card.addView(image, new LinearLayout.LayoutParams(-1, activity.dp(112)));
                card.addView(activity.text("Pending upload", 15, MainActivity.INK, true));
                body.addView(card);
                thumbnails.execute(() -> {
                    try {
                        File file = SyncWorker.privateFile(activity, uri);
                        BitmapFactory.Options options = new BitmapFactory.Options();
                        options.inSampleSize = 8;
                        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
                        if (bitmap == null) return;
                        activity.runOnUiThread(() -> {
                            if (activity.visible(token)) image.setImageBitmap(bitmap);
                            else bitmap.recycle();
                        });
                    } catch (java.io.IOException ignored) { /* A completed upload removed its staged file. */ }
                });
            }
            if (pending > 0) {
                body.addView(activity.iconButton(R.drawable.ic_archive_retry, "Retry pending uploads", () -> {
                    SyncWorker.retryPending(activity);
                    activity.toast("Pending uploads queued for retry");
                }));
            }
            return pending;
        }
    }

    private void showSearch(LinearLayout body, int token, long owner) {
        body.addView(activity.iconButton(R.drawable.ic_archive_back, "Gallery", () -> {
            searching = false;
            activity.redraw();
        }));
        var status = activity.text("Loading albums…", 14, MainActivity.MUTED, false);
        body.addView(status);
        activity.io.execute(() -> {
            try {
                var albums = albums(owner);
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    body.removeView(status);
                    GallerySearch.show(activity, body, token, owner, albums, files, this::open);
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (activity.visible(token)) status.setText(MainActivity.error(e));
                });
            }
        });
    }

    private void trashSelected(long owner, int token) {
        if (changing || selected.isEmpty()) return;
        List<AlbumFiles.Media> items = new ArrayList<>(selected.values());
        new AlertDialog.Builder(activity).setTitle("Move " + items.size() + " items to Cloud Trash?")
            .setMessage("Restore them from Cloud Trash to this album when needed.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Move to Trash", (dialog, which) -> {
                changing = true;
                activity.io.execute(() -> {
                    var completed = new ArrayList<AlbumFiles.TrashEntry>();
                    try {
                        for (AlbumFiles.Media item : items) completed.add(files.trash(item, owner));
                    } catch (Exception e) {
                        activity.toast(MainActivity.error(e));
                    } finally {
                        activity.runOnUiThread(() -> {
                            changing = false;
                            if (!activity.visible(token)) return;
                            selected.clear();
                            activity.redraw();
                            if (!completed.isEmpty()) {
                                new AlertDialog.Builder(activity).setTitle(completed.size() + " moved to Cloud Trash")
                                    .setNegativeButton("Done", null)
                                    .setPositiveButton("Undo", (d, w) -> activity.background(() -> {
                                        for (var entry : completed) files.restore(entry, owner);
                                        activity.toast("Restored to original album");
                                        activity.runOnUiThread(activity::redraw);
                                    })).show();
                            }
                        });
                    }
                });
            }).show();
    }

    private void showCloudTrash(LinearLayout body, int token, long owner) {
        LinearLayout header = toolbar();
        archiveAction(header, R.drawable.ic_archive_back, "Duplicates", () -> {
            showingTrash = false;
            activity.redraw();
        });
        header.addView(activity.text("Cloud Trash", 25, MainActivity.INK, true));
        body.addView(header);
        for (AlbumFiles.Move move : files.recentMoves(owner)) {
            String path = MediaCaption.path(move.origin().caption());
            String label = path == null ? "original album" : path.substring(path.lastIndexOf('/') + 1);
            LinearLayout row = toolbar();
            row.addView(activity.text("Moved · " + label, 14, MainActivity.INK, false),
                new LinearLayout.LayoutParams(0, -2, 1));
            archiveAction(row, R.drawable.ic_archive_undo, "Undo move · " + label,
                () -> activity.background(() -> {
                    files.undoMove(move, owner);
                    activity.toast("Moved back to original album");
                    activity.runOnUiThread(activity::redraw);
                }));
            body.addView(row);
        }
        var status = activity.text("Loading Trash…", 14, MainActivity.MUTED, false);
        body.addView(status);
        activity.io.execute(() -> {
            try {
                var entries = files.trashEntries(owner);
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    status.setText(entries.isEmpty() ? "Cloud Trash is empty." : "");
                    for (var entry : entries) {
                        var card = activity.card();
                        card.addView(activity.text(entry.media().label(activity), 18, MainActivity.INK, true));
                        card.addView(activity.text("From " + entry.originalAlbum(), 14, MainActivity.MUTED, false));
                        LinearLayout actions = toolbar();
                        archiveAction(actions, R.drawable.ic_archive_preview, "Preview", () -> open(entry.media().document()));
                        archiveAction(actions, R.drawable.ic_archive_restore, "Restore to original album",
                            () -> activity.background(() -> {
                                files.restore(entry, owner);
                                activity.toast("Restored to “" + entry.originalAlbum() + "”");
                                activity.runOnUiThread(() -> body.removeView(card));
                            }));
                        card.addView(actions);
                        body.addView(card);
                    }
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (activity.visible(token)) status.setText(MainActivity.error(e));
                });
            }
        });
    }

    void showDuplicates(LinearLayout body, int token, long owner) {
        if (showingTrash) {
            showCloudTrash(body, token, owner);
            return;
        }
        LinearLayout header = toolbar();
        header.addView(activity.text("Duplicate uploads", 25, MainActivity.INK, true),
            new LinearLayout.LayoutParams(0, -2, 1));
        archiveAction(header, R.drawable.ic_archive_trash, "Cloud Trash & Undo", () -> {
            showingTrash = true;
            activity.redraw();
        });
        body.addView(header);
        body.addView(activity.text("Find Telegram copies with exactly the same file contents.", 15, MainActivity.MUTED, false));
        var results = activity.column();
        duplicateRows.clear();
        duplicateChecks.clear();
        var scan = activity.iconButton(R.drawable.ic_archive_search, "Scan for duplicates", () -> {});
        scan.setOnClickListener(view -> {
            scan.setEnabled(false);
            results.removeAllViews();
            duplicateRows.clear();
            duplicateChecks.clear();
            var status = activity.text("Checking uploaded files…", 15, MainActivity.MUTED, false);
            results.addView(status);
            activity.io.execute(() -> {
                try {
                    var duplicates = files.duplicates(albums(owner), owner);
                    activity.runOnUiThread(() -> {
                        if (!activity.visible(token)) return;
                        scan.setEnabled(true);
                        duplicateChecks.clear();
                        status.setText(duplicates.isEmpty() ? "No duplicates found." : "");
                        for (var group : duplicates) renderDuplicates(results, group, owner);
                    });
                } catch (Exception e) {
                    activity.runOnUiThread(() -> {
                        if (!activity.visible(token)) return;
                        scan.setEnabled(true);
                        status.setText(MainActivity.error(e));
                    });
                }
            });
        });
        body.addView(scan);
        LinearLayout duplicateActions = toolbar();
        var selectAll = activity.button("Select all", MainActivity.TINT, MainActivity.BLUE, () -> {});
        var deselect = activity.button("Deselect all", MainActivity.TINT, MainActivity.BLUE, () -> {});
        var moveSelected = activity.button("Move to Cloud Trash", MainActivity.TINT, MainActivity.BLUE, () -> {});
        selectAll.setOnClickListener(view -> duplicateChecks.forEach(check -> check.setChecked(true)));
        deselect.setOnClickListener(view -> duplicateChecks.forEach(check -> check.setChecked(false)));
        moveSelected.setOnClickListener(view -> {
            var selected = new LinkedHashMap<CheckBox, DuplicateSelection>();
            duplicateRows.forEach((check, item) -> { if (check.isChecked()) selected.put(check, item); });
            if (selected.isEmpty()) { activity.toast("Select duplicate copies first"); return; }
            trashDuplicates(selected, owner);
        });
        duplicateActions.addView(selectAll, new LinearLayout.LayoutParams(0, -2, 1));
        duplicateActions.addView(deselect, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(duplicateActions);
        body.addView(moveSelected);
        body.addView(results);
        photoStacks.addTo(body, token, owner, () -> albums(owner), this::open);
    }

    private void renderDuplicates(LinearLayout results, List<AlbumFiles.Media> group, long owner) {
        var card = activity.card();
        var keep = group.stream().sorted(java.util.Comparator.comparingLong(AlbumFiles.Media::size).reversed()
            .thenComparingLong(AlbumFiles.Media::chat).thenComparingLong(AlbumFiles.Media::id)).findFirst().orElseThrow();
        card.addView(activity.text(keep.label(activity), 19, MainActivity.INK, true));
        card.addView(activity.text("Keep in " + keep.album(), 14, MainActivity.MUTED, false));
        for (var copy : group) {
            if (copy == keep) continue;
            LinearLayout row = toolbar();
            var check = new CheckBox(activity);
            check.setText(copy.label(activity) + " in " + copy.album());
            check.setTextColor(MainActivity.INK);
            var item = new DuplicateSelection(copy, keep);
            duplicateRows.put(check, item);
            duplicateChecks.add(check);
            row.addView(check,
                new LinearLayout.LayoutParams(0, -2, 1));
            var delete = archiveAction(row, R.drawable.ic_archive_trash, "Move copy from " + copy.album() + " to Cloud Trash", () -> {});
            delete.setOnClickListener(view -> trashDuplicates(java.util.Collections.singletonMap(check, item), owner));
            card.addView(row);
        }
        results.addView(card);
    }

    private boolean duplicateMoveRunning;

    private void trashDuplicates(java.util.Map<CheckBox, DuplicateSelection> selection, long owner) {
        if (duplicateMoveRunning) { activity.toast("A duplicate move is already running"); return; }
        new AlertDialog.Builder(activity).setTitle("Move " + selection.size() + " copies to Cloud Trash?")
            .setMessage("One copy in each group will stay in its album.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Move to Cloud Trash", (dialog, which) -> {
                if (duplicateMoveRunning) return;
                duplicateMoveRunning = true;
                activity.io.execute(() -> {
                    var moved = new LinkedHashMap<CheckBox, AlbumFiles.TrashEntry>();
                    String lastError = null;
                    for (var item : selection.entrySet()) {
                        try {
                            var copy = item.getValue();
                            moved.put(item.getKey(), files.deleteCopy(copy.copy(), copy.keep(), owner));
                        } catch (Exception error) {
                            lastError = MainActivity.error(error);
                            if (TransferLimits.isRateLimited(error) || error instanceof InterruptedException) break;
                        }
                    }
                    String error = lastError;
                    activity.runOnUiThread(() -> {
                        duplicateMoveRunning = false;
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        for (CheckBox check : moved.keySet()) {
                            duplicateChecks.remove(check);
                            duplicateRows.remove(check);
                            if (check.getParent() instanceof View row && row.getParent() instanceof LinearLayout card) {
                                card.removeView(row);
                            }
                        }
                        var result = new AlertDialog.Builder(activity).setTitle("Moved " + moved.size() + " copies")
                            .setMessage(error == null ? "Copies are in Cloud Trash."
                                : (selection.size() - moved.size()) + " not moved. " + error)
                            .setNegativeButton("Done", null);
                        if (!moved.isEmpty()) result.setPositiveButton("Undo", (d, w) -> activity.background(() -> {
                            int restored = 0;
                            String issue = null;
                            for (var entry : moved.values()) {
                                try { files.restore(entry, owner); restored++; }
                                catch (Exception e) { issue = MainActivity.error(e); }
                            }
                            activity.toast("Restored " + restored + " copies" + (issue == null ? "" : " · " + issue));
                            activity.runOnUiThread(activity::redraw);
                        }));
                        result.show();
                    });
                });
            }).show();
    }

    private void open(TdApi.Document document) {
        open(document, null);
    }

    private void open(TdApi.Document document, Runnable download) {
        if ("Video".equals(Documents.mediaType(document.mimeType, document.fileName))) {
            quickVideo.show(document, download);
        } else previewPhoto(document);
    }

    private void previewPhoto(TdApi.Document document) {
        activity.toast("Loading preview…");
        activity.background(() -> {
            TdApi.File original = telegram.request(new TdApi.GetFile(document.document.id), 15);
            Bitmap bitmap;
            try {
                TdApi.File file = telegram.request(new TdApi.DownloadFile(original.id, 32, 0, 0, true), 900);
                if (!file.local.isDownloadingCompleted) throw new IOException("Preview download did not finish.");
                var options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.local.path, options);
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 1800) {
                    options.inSampleSize *= 2;
                }
                options.inJustDecodeBounds = false;
                bitmap = BitmapFactory.decodeFile(file.local.path, options);
                if (bitmap == null) throw new IOException("Android could not display this photo.");
            } finally {
                if (!original.local.isDownloadingCompleted
                        && !original.local.isDownloadingActive) {
                    try {
                        telegram.request(new TdApi.DeleteFile(original.id), 15);
                    } catch (Exception e) {
                        DebugLog.failure(activity, DebugLog.Event.PREVIEW_CACHE_CLEANUP_FAILED, e);
                    }
                }
            }
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || activity.isFinishing()) {
                    bitmap.recycle();
                    return;
                }
                ImageView image = new ImageView(activity);
                image.setAdjustViewBounds(true);
                image.setMaxHeight(activity.getResources().getDisplayMetrics().heightPixels * 3 / 4);
                image.setImageBitmap(bitmap);
                new AlertDialog.Builder(activity).setView(image)
                    .setPositiveButton("Close", null)
                    .setOnDismissListener(dialog -> {
                        image.setImageDrawable(null);
                        bitmap.recycle();
                    }).show();
            });
        });
    }

    private void downloadToPhone(long owner, AlbumFiles.Media entry) {
        activity.recovery.chooseRestore(owner, entry.chat(), entry.album(), List.of(entry));
    }
}
