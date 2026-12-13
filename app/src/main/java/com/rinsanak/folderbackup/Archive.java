package com.rinsanak.folderbackup;

import android.content.Intent;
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
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.drinkless.tdlib.TdApi;

final class Archive {
    private final MainActivity activity;
    private final Telegram telegram;
    private long chatId;
    private String title;
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);

    Archive(MainActivity activity, Telegram telegram) {
        this.activity = activity;
        this.telegram = telegram;
    }

    void closeAlbum() { chatId = 0; }
    void close() { thumbnails.shutdownNow(); }

    void openAlbum(long chat, String name) {
        chatId = chat;
        title = name;
    }

    void show(LinearLayout body, int token, long owner) {
        if (chatId != 0) {
            long chat = chatId;
            body.addView(activity.button("‹ All folders", MainActivity.TINT, MainActivity.BLUE, () -> {
                closeAlbum();
                activity.redraw();
            }));
            body.addView(activity.text(title, 25, MainActivity.INK, true));
            loadPage(body, token, chat, owner, 0);
            return;
        }
        body.addView(activity.text("Backed-up folders", 25, MainActivity.INK, true));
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
                    card.addView(activity.button("Open album", MainActivity.TINT, MainActivity.BLUE, () -> {
                        openAlbum(folder.getKey(), folder.getValue());
                        activity.redraw();
                    }));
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
                TdApi.FoundChatMessages results = telegram.request(new TdApi.SearchChatMessages(chat,
                    null, "", new TdApi.MessageSenderUser(owner), from, 0, 45,
                    new TdApi.SearchMessagesFilterDocument()), 45);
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
            if (BackupStore.markerOf(message) == null || message.sendingState != null
                    || !(message.content instanceof TdApi.MessageDocument entry)) continue;
            if (index % 2 == 0) {
                row = new LinearLayout(activity);
                body.addView(row);
            }
            LinearLayout tile = tile(entry.document, message.date, token);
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

    private LinearLayout tile(TdApi.Document document, int timestamp, int token) {
        LinearLayout tile = activity.card();
        ImageView image = new ImageView(activity);
        image.setBackground(activity.shape(MainActivity.TINT, 10));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageResource(android.R.drawable.ic_menu_save);
        image.setPadding(0, activity.dp(28), 0, activity.dp(28));
        tile.addView(image, new LinearLayout.LayoutParams(-1, activity.dp(104)));
        var name = activity.text(document.fileName, 14, MainActivity.INK, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tile.addView(name);
        String date = DateTimeFormatter.ofPattern("dd MMM yyyy").format(
            Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault()));
        tile.addView(activity.text(date, 12, MainActivity.MUTED, false));
        tile.setContentDescription("Open " + document.fileName);
        tile.setOnClickListener(view -> open(document));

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

    private void open(TdApi.Document document) {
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
