package com.rinsanak.folderbackup;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import androidx.core.content.FileProvider;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.drinkless.tdlib.TdApi;

final class Archive {
    private final MainActivity activity;
    private final Telegram telegram;
    private final AlbumFiles files;
    private final QuickVideo quickVideo;
    private final PhotoStacks photoStacks;
    private Button restore;
    private Button trash;
    private boolean searching;
    private boolean showingTrash;
    private final LinkedHashMap<Long, AlbumFiles.Media> selected = new LinkedHashMap<>();
    private final LinkedHashMap<Long, LinearLayout> tiles = new LinkedHashMap<>();
    private Button move;
    private Button clear;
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
        chatId = 0;
        searching = false;
        showingTrash = false;
        selected.clear();
        tiles.clear();
    }
    void close() {
        thumbnails.shutdownNow();
        quickVideo.close();
        photoStacks.close();
    }

    void pauseVideo() { quickVideo.pause(); }

    boolean canRefresh() { return selected.isEmpty() && !changing && !searching; }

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
            body.addView(activity.button("‹ All folders", MainActivity.TINT, MainActivity.BLUE, () -> {
                closeAlbum();
                activity.redraw();
            }));
            var heading = activity.text(title, 25, MainActivity.INK, true);
            heading.setOnLongClickListener(view -> {
                activity.renameAlbum(owner, chat, title);
                return true;
            });
            LinearLayout header = new LinearLayout(activity);
            header.setGravity(android.view.Gravity.CENTER_VERTICAL);
            header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
            header.addView(activity.iconButton(com.rinsanak.folderbackup.R.drawable.ic_add, "Add photos and videos",
                () -> activity.mediaIntake.chooseSource(owner, chat, title)));
            body.addView(header);
            tiles.clear();
            move = activity.button("Move selected", MainActivity.BLUE, Color.WHITE, () -> chooseDestination(owner, token));
            clear = activity.button("Clear selection", MainActivity.TINT, MainActivity.BLUE, () -> {
                selected.clear();
                updateSelection();
            });
            restore = activity.button("Restore album", MainActivity.TINT, MainActivity.BLUE, () ->
                activity.recovery.chooseRestore(owner, chat, title, new ArrayList<>(selected.values())));
            trash = activity.button("Move to Cloud Trash", MainActivity.TINT, MainActivity.BLUE, () ->
                trashSelected(owner, token));
            body.addView(move);
            body.addView(trash);
            body.addView(clear);
            body.addView(restore);
            if (activity.recovery.canCleanup(owner, chat)) {
                body.addView(activity.button("Free up phone space", MainActivity.TINT, MainActivity.BLUE, () ->
                    activity.recovery.chooseCleanup(owner, chat, title)));
            }
            updateSelection();
            addPending(body, token, owner, chat);
            loadPage(body, token, chat, owner, 0);
            return;
        }
        body.addView(activity.text("Backed-up folders", 25, MainActivity.INK, true));
        body.addView(activity.button("Search all albums", MainActivity.TINT, MainActivity.BLUE, () -> {
            searching = true;
            activity.redraw();
        }));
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

    private void loadPage(LinearLayout body, int token, long chat, long owner, long from) {
        var status = activity.text("Loading files…", 14, MainActivity.MUTED, false);
        body.addView(status);
        activity.io.execute(() -> {
            try {
                long cursor = from;
                TdApi.FoundChatMessages page;
                do {
                    page = files.page(chat, owner, cursor);
                    cursor = page.nextFromMessageId;
                } while (page.messages.length == 0 && cursor != 0 && !Thread.currentThread().isInterrupted());
                TdApi.FoundChatMessages results = page;
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    body.removeView(status);
                    renderPage(body, token, chat, owner, from, results);
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (!activity.visible(token)) return;
                    status.setText(MainActivity.error(e));
                    Button retry = activity.button("Retry", MainActivity.TINT, MainActivity.BLUE, () -> {});
                    retry.setOnClickListener(view -> {
                        body.removeView(status);
                        body.removeView(view);
                        loadPage(body, token, chat, owner, from);
                    });
                    body.addView(retry);
                });
            }
        });
    }

    private void renderPage(LinearLayout body, int token, long chat, long owner, long from,
                            TdApi.FoundChatMessages results) {
        LinearLayout row = null;
        int index = 0;
        for (TdApi.Message message : results.messages) {
            AlbumFiles.Media item = AlbumFiles.media(message, title);
            if (item == null) continue;
            if (index % 2 == 0) {
                row = new LinearLayout(activity);
                body.addView(row);
            }
            LinearLayout tile = tile(item, token);
            tiles.put(item.id(), tile);
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, 1);
            cell.setMargins(activity.dp(3), activity.dp(5), activity.dp(3), activity.dp(5));
            row.addView(tile, cell);
            index++;
        }
        if (index % 2 != 0) row.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        if (index == 0 && from == 0 && results.nextFromMessageId == 0) {
            body.addView(activity.text("This folder has no uploaded files yet.", 15, MainActivity.MUTED, false));
        }
        if (results.nextFromMessageId != 0 && results.nextFromMessageId != from) {
            Button more = activity.button("Load more", MainActivity.TINT, MainActivity.BLUE, () -> {});
            more.setOnClickListener(view -> {
                body.removeView(view);
                loadPage(body, token, chat, owner, results.nextFromMessageId);
            });
            body.addView(more);
        }
    }

    private LinearLayout tile(AlbumFiles.Media entry, int token) {
        TdApi.Document document = entry.document();
        LinearLayout tile = activity.card();
        ImageView image = new ImageView(activity);
        image.setBackground(activity.shape(MainActivity.TINT, 10));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageResource(android.R.drawable.ic_menu_save);
        image.setPadding(0, activity.dp(28), 0, activity.dp(28));
        tile.addView(image, new LinearLayout.LayoutParams(-1, activity.dp(104)));
        tile.addView(activity.text(entry.label(activity), 14, MainActivity.INK, true));
        tile.setContentDescription(entry.label(activity));
        tile.setOnClickListener(view -> {
            if (selected.isEmpty()) open(document);
            else toggle(entry);
        });
        tile.setOnLongClickListener(view -> {
            toggle(entry);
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
        tile.setBackground(activity.shape(checked ? MainActivity.TINT : Color.WHITE, 16));
        tile.setSelected(checked);
    }

    private void updateSelection() {
        for (var tile : tiles.entrySet()) styleTile(tile.getValue(), selected.containsKey(tile.getKey()));
        move.setText("Move selected (" + selected.size() + ")");
        move.setVisibility(selected.isEmpty() ? View.GONE : View.VISIBLE);
        trash.setVisibility(selected.isEmpty() ? View.GONE : View.VISIBLE);
        clear.setVisibility(selected.isEmpty() ? View.GONE : View.VISIBLE);
        restore.setText(selected.isEmpty() ? "Restore album" : "Restore selected (" + selected.size() + ")");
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

    private void addPending(LinearLayout body, int token, long owner, long chat) {
        try (BackupStore store = new BackupStore(activity)) {
            boolean hasPending = false;
            for (BackupStore.Pick pick : store.queued(owner)) {
                if (pick.chat() != chat) continue;
                hasPending = true;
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
            if (hasPending) {
                body.addView(activity.button("Retry pending uploads", MainActivity.TINT, MainActivity.BLUE, () -> {
                    SyncWorker.retryPending(activity);
                    activity.toast("Pending uploads queued for retry");
                }));
            }
        }
    }

    private void showSearch(LinearLayout body, int token, long owner) {
        body.addView(activity.button("‹ Gallery", MainActivity.TINT, MainActivity.BLUE, () -> {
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
        body.addView(activity.button("‹ Duplicates", MainActivity.TINT, MainActivity.BLUE, () -> {
            showingTrash = false;
            activity.redraw();
        }));
        body.addView(activity.text("Cloud Trash", 25, MainActivity.INK, true));
        for (AlbumFiles.Move move : files.recentMoves(owner)) {
            String path = MediaCaption.path(move.origin().caption());
            String label = path == null ? "original album" : path.substring(path.lastIndexOf('/') + 1);
            body.addView(activity.button("Undo move · " + label, MainActivity.TINT, MainActivity.BLUE,
                () -> activity.background(() -> {
                    files.undoMove(move, owner);
                    activity.toast("Moved back to original album");
                    activity.runOnUiThread(activity::redraw);
                })));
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
                        card.addView(activity.button("Preview", MainActivity.TINT, MainActivity.BLUE,
                            () -> open(entry.media().document())));
                        card.addView(activity.button("Restore to original album", MainActivity.TINT, MainActivity.BLUE,
                            () -> activity.background(() -> {
                                files.restore(entry, owner);
                                activity.toast("Restored to “" + entry.originalAlbum() + "”");
                                activity.runOnUiThread(() -> body.removeView(card));
                            })));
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
        body.addView(activity.button("Cloud Trash & Undo", MainActivity.TINT, MainActivity.BLUE, () -> {
            showingTrash = true;
            activity.redraw();
        }));
        body.addView(activity.text("Duplicate uploads", 25, MainActivity.INK, true));
        body.addView(activity.text("Find Telegram copies with exactly the same file contents.", 15, MainActivity.MUTED, false));
        var results = activity.column();
        Button scan = activity.button("Scan for duplicates", MainActivity.BLUE, Color.WHITE, () -> {});
        scan.setOnClickListener(view -> {
            scan.setEnabled(false);
            results.removeAllViews();
            var status = activity.text("Checking uploaded files…", 15, MainActivity.MUTED, false);
            results.addView(status);
            activity.io.execute(() -> {
                try {
                    var duplicates = files.duplicates(albums(owner), owner);
                    activity.runOnUiThread(() -> {
                        if (!activity.visible(token)) return;
                        scan.setEnabled(true);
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
        body.addView(results);
        photoStacks.addTo(body, token, owner, () -> albums(owner), this::open);
    }

    private void renderDuplicates(LinearLayout results, List<AlbumFiles.Media> group, long owner) {
        var card = activity.card();
        var keep = group.get(0);
        card.addView(activity.text(keep.label(activity), 19, MainActivity.INK, true));
        card.addView(activity.text("Keep in " + keep.album(), 14, MainActivity.MUTED, false));
        for (int i = 1; i < group.size(); i++) {
            var copy = group.get(i);
            Button delete = activity.button("Delete copy from " + copy.album(), MainActivity.TINT, MainActivity.BLUE, () -> {});
            delete.setOnClickListener(view -> new AlertDialog.Builder(activity).setTitle("Move duplicate to Cloud Trash?")
                .setMessage("Move that copy from “" + copy.album() + "” to Cloud Trash. The copy in “"
                    + keep.album() + "” and phone files stay in place.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Move duplicate", (dialog, which) -> {
                    delete.setEnabled(false);
                    activity.io.execute(() -> {
                        try {
                            var entry = files.deleteCopy(copy, keep, owner);
                            activity.runOnUiThread(() -> {
                                card.removeView(delete);
                                if (activity.isDestroyed() || activity.isFinishing()) return;
                                new AlertDialog.Builder(activity).setTitle("Duplicate moved to Cloud Trash")
                                    .setNegativeButton("Done", null)
                                    .setPositiveButton("Undo", (d, w) -> activity.background(() -> {
                                        files.restore(entry, owner);
                                        activity.toast("Duplicate restored");
                                        activity.runOnUiThread(activity::redraw);
                                    })).show();
                            });
                        } catch (Exception e) {
                            activity.runOnUiThread(() -> delete.setEnabled(true));
                            activity.toast(MainActivity.error(e));
                        }
                    });
                }).show());
            card.addView(delete);
        }
        results.addView(card);
    }

    private void open(TdApi.Document document) {
        if ("Video".equals(Documents.mediaType(document.mimeType, document.fileName))) {
            quickVideo.show(document, () -> openOriginal(document));
        } else openOriginal(document);
    }

    private void openOriginal(TdApi.Document document) {
        activity.toast("Downloading " + document.fileName);
        activity.background(() -> {
            TdApi.File file = telegram.request(new TdApi.DownloadFile(document.document.id, 32, 0, 0, true), 900);
            if (!file.local.isDownloadingCompleted) throw new java.io.IOException("Download did not finish.");
            Uri uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".files",
                new File(file.local.path));
            String mime = document.mimeType;
            if (mime == null || mime.isEmpty() || mime.equals("application/octet-stream")) {
                String extension = MimeTypeMap.getFileExtensionFromUrl(Uri.encode(document.fileName));
                mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.toLowerCase(Locale.ROOT));
            }
            Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime == null ? "*/*" : mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed()) return;
                try { activity.startActivity(view); }
                catch (android.content.ActivityNotFoundException e) { activity.toast("No app is installed to open this file type."); }
            });
        });
    }
}
