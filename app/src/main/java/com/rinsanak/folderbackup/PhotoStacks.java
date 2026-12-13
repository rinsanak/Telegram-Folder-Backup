package com.rinsanak.folderbackup;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.drinkless.tdlib.TdApi;

final class PhotoStacks {
    interface AlbumSource { Map<Long, String> load() throws Exception; }

    private static final int PAGE_SIZE = 10;
    private final MainActivity activity;
    private final Telegram telegram;
    private final AlbumFiles files;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService previews = Executors.newFixedThreadPool(2);
    private Scan active;
    private AlertDialog review;

    PhotoStacks(MainActivity activity, Telegram telegram, AlbumFiles files) {
        this.activity = activity;
        this.telegram = telegram;
        this.files = files;
    }

    void addTo(LinearLayout body, int token, long owner, AlbumSource albums,
               Consumer<TdApi.Document> openOriginal) {
        LinearLayout section = activity.column();
        section.addView(activity.text("Similar photo stacks", 23, MainActivity.INK, true));
        section.addView(activity.text("Compare photo previews across your Telegram folders.", 15, MainActivity.MUTED, false));
        Button scan = activity.button("Scan for similar photos", MainActivity.BLUE, Color.WHITE, () -> {});
        section.addView(scan);
        TextView status = activity.text("", 14, MainActivity.MUTED, false);
        status.setVisibility(View.GONE);
        section.addView(status);
        LinearLayout results = activity.column();
        section.addView(results);
        body.addView(section);

        scan.setOnClickListener(view -> {
            if (active != null) {
                active.cancel();
                return;
            }
            active = new Scan(token, owner, albums, scan, status, results, openOriginal);
            active.start();
        });
        section.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {}
            @Override public void onViewDetachedFromWindow(View view) {
                if (active != null && active.token == token) active.cancel();
                if (review != null) review.dismiss();
            }
        });
    }

    void close() {
        if (active != null) active.cancel();
        if (review != null) review.dismiss();
        worker.shutdownNow();
        previews.shutdownNow();
    }

    private final class Scan {
        private final int token;
        private final long owner;
        private final AlbumSource albums;
        private final Button button;
        private final TextView status;
        private final LinearLayout results;
        private final Consumer<TdApi.Document> openOriginal;
        private Future<?> task;

        Scan(int token, long owner, AlbumSource albums, Button button, TextView status,
             LinearLayout results, Consumer<TdApi.Document> openOriginal) {
            this.token = token;
            this.owner = owner;
            this.albums = albums;
            this.button = button;
            this.status = status;
            this.results = results;
            this.openOriginal = openOriginal;
        }

        void start() {
            results.removeAllViews();
            status.setVisibility(View.VISIBLE);
            status.setText("Finding backed-up photos…");
            button.setText("Cancel scan");
            task = worker.submit(() -> {
                try {
                    ScanResult found = find(owner, albums.load(), checked -> activity.runOnUiThread(() -> {
                        if (active == this && activity.visible(token)) status.setText(checked + " photos checked…");
                    }));
                    activity.runOnUiThread(() -> {
                        if (active != this || !activity.visible(token)) return;
                        finish();
                        status.setText(summary(found));
                        addStacks(results, found.stacks(), 0, openOriginal);
                    });
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    activity.runOnUiThread(() -> {
                        if (active != this || !activity.visible(token)) return;
                        finish();
                        status.setText(MainActivity.error(e));
                    });
                }
            });
        }

        void cancel() {
            if (task != null) task.cancel(true);
            finish();
            status.setText("Scan canceled.");
        }

        private void finish() {
            active = null;
            task = null;
            button.setText("Scan for similar photos");
        }
    }

    private static String summary(ScanResult result) {
        String text;
        if (result.checked() == 0) text = "No backed-up photos found.";
        else if (result.checked() == result.skipped()) text = "No photo preview was available to compare.";
        else if (result.stacks().isEmpty()) text = "No similar photo stacks found.";
        else text = result.stacks().size() == 1 ? "Found 1 stack." : "Found " + result.stacks().size() + " stacks.";
        if (result.skipped() > 0) text += " Skipped " + result.skipped() + (result.skipped() == 1
            ? " photo without a readable preview." : " photos without readable previews.");
        return text;
    }

    private ScanResult find(long owner, Map<Long, String> albums, Consumer<Integer> progress) throws Exception {
        SimilarityIndex groups = new SimilarityIndex();
        int checked = 0;
        int skipped = 0;
        for (var album : albums.entrySet()) {
            Set<Long> seen = new HashSet<>();
            Set<Long> cursors = new HashSet<>();
            long from = 0;
            while (cursors.add(from)) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                TdApi.FoundChatMessages page = files.page(album.getKey(), owner, from);
                for (TdApi.Message message : page.messages) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    AlbumFiles.Media photo = AlbumFiles.media(message, album.getValue());
                    if (photo == null || !"Photo".equals(photo.type()) || !seen.add(photo.id())) continue;
                    Preview preview = preview(photo);
                    if (preview == null) skipped++;
                    else groups.add(preview);
                    checked++;
                    if (checked % 15 == 0) progress.accept(checked);
                }
                if (page.nextFromMessageId == 0) break;
                from = page.nextFromMessageId;
            }
        }
        return new ScanResult(groups.stacks(), checked, skipped);
    }

    private Preview preview(AlbumFiles.Media photo) throws InterruptedException {
        TdApi.Document document = photo.document();
        TdApi.Minithumbnail mini = document.minithumbnail;
        Bitmap bitmap = null;
        String path = null;
        try {
            if (mini != null && mini.data != null && mini.data.length > 0) {
                bitmap = BitmapFactory.decodeByteArray(mini.data, 0, mini.data.length);
            }
            if (bitmap == null) {
                path = thumbnailPath(document.thumbnail);
                bitmap = decodeThumbnail(path);
            }
            if (bitmap == null) return null;
            return new Preview(photo, path, Fingerprint.create(bitmap));
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private String thumbnailPath(TdApi.Thumbnail thumbnail) throws Exception {
        if (thumbnail == null || thumbnail.file == null) return null;
        TdApi.File file = thumbnail.file;
        if (file.local == null || !file.local.isDownloadingCompleted) {
            file = telegram.request(new TdApi.DownloadFile(file.id, 2, 0, 0, true), 15);
        }
        return file.local != null && file.local.isDownloadingCompleted ? file.local.path : null;
    }

    private static Bitmap decodeThumbnail(String path) {
        if (path == null || path.isEmpty()) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, options);
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 320) {
            options.inSampleSize *= 2;
        }
        return BitmapFactory.decodeFile(path, options);
    }

    private void addStacks(LinearLayout results, List<Stack> groups, int start,
                           Consumer<TdApi.Document> openOriginal) {
        int end = Math.min(groups.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Stack stack = groups.get(i);
            LinearLayout card = activity.card();
            card.addView(previewRow(stack.first(), stack.photos.size() + " similar photos", "Review stack", false));
            card.setOnClickListener(view -> review(stack, openOriginal));
            results.addView(card);
        }
        addMore(results, end, groups.size(), () -> addStacks(results, groups, end, openOriginal));
    }

    private void review(Stack stack, Consumer<TdApi.Document> openOriginal) {
        if (review != null) review.dismiss();
        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = activity.column();
        content.setPadding(activity.dp(16), activity.dp(6), activity.dp(16), activity.dp(6));
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(stack.photos.size() + " similar photos")
            .setView(scroll).setPositiveButton("Close", null).create();
        review = dialog;
        dialog.setOnDismissListener(d -> {
            if (review == dialog) review = null;
        });
        addPhotos(content, stack.photos, 0, photo -> {
            dialog.dismiss();
            openOriginal.accept(photo.media().document());
        });
        dialog.show();
    }

    private void addPhotos(LinearLayout content, List<Preview> photos, int start, Consumer<Preview> open) {
        int end = Math.min(start + PAGE_SIZE, photos.size());
        for (int i = start; i < end; i++) {
            Preview photo = photos.get(i);
            LinearLayout card = activity.card();
            card.addView(previewRow(photo, photo.media().document().fileName, photo.media().album(), true));
            card.setOnClickListener(view -> open.accept(photo));
            card.setContentDescription("Open original " + photo.media().document().fileName);
            content.addView(card);
        }
        addMore(content, end, photos.size(), () -> addPhotos(content, photos, end, open));
    }

    private void addMore(LinearLayout content, int end, int size, Runnable more) {
        if (end >= size) return;
        Button button = activity.button("Load more", MainActivity.TINT, MainActivity.BLUE, () -> {});
        button.setOnClickListener(view -> {
            content.removeView(view);
            more.run();
        });
        content.addView(button);
    }

    private LinearLayout previewRow(Preview preview, String title, String subtitle, boolean detail) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageView image = new ImageView(activity);
        image.setBackground(activity.shape(MainActivity.TINT, 8));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int side = activity.dp(detail ? 104 : 74);
        row.addView(image, new LinearLayout.LayoutParams(side, side));
        LinearLayout info = activity.column();
        info.setPadding(activity.dp(12), 0, 0, 0);
        info.addView(activity.text(title, 16, MainActivity.INK, true));
        info.addView(activity.text(subtitle, 14, MainActivity.MUTED, false));
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        image.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private Future<?> load;

            @Override public void onViewAttachedToWindow(View view) {
                load = previews.submit(() -> {
                    String cached = preview.cachedPath();
                    Bitmap bitmap = decodeThumbnail(cached);
                    if (bitmap != null) {
                        applyPreview(image, bitmap);
                        return;
                    }
                    TdApi.Document document = preview.media().document();
                    TdApi.Minithumbnail mini = document.minithumbnail;
                    if (mini != null && mini.data != null) {
                        applyPreview(image, BitmapFactory.decodeByteArray(mini.data, 0, mini.data.length));
                    }
                    if (!detail || Thread.currentThread().isInterrupted()) return;
                    try {
                        applyPreview(image, decodeThumbnail(thumbnailPath(document.thumbnail)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception ignored) {
                        // The minithumbnail and original remain available.
                    }
                });
            }

            @Override public void onViewDetachedFromWindow(View view) {
                if (load != null) load.cancel(true);
            }
        });
        return row;
    }

    private void applyPreview(ImageView image, Bitmap bitmap) {
        if (bitmap == null) return;
        activity.runOnUiThread(() -> {
            if (image.isAttachedToWindow()) image.setImageBitmap(bitmap);
            else bitmap.recycle();
        });
    }

    private record Preview(AlbumFiles.Media media, String path, Fingerprint fingerprint) {
        String cachedPath() {
            if (path != null) return path;
            TdApi.Thumbnail thumbnail = media.document().thumbnail;
            if (thumbnail == null || thumbnail.file == null) return null;
            TdApi.LocalFile local = thumbnail.file.local;
            return local != null && local.isDownloadingCompleted ? local.path : null;
        }
    }

    private record ScanResult(List<Stack> stacks, int checked, int skipped) {}

    private static final class Stack {
        private final List<Preview> photos = new ArrayList<>();
        Stack(Preview first) { photos.add(first); }
        Preview first() { return photos.get(0); }
    }

    private static final class SimilarityIndex {
        private static final int BANDS = 8;
        private final List<Stack> all = new ArrayList<>();
        private final Map<Integer, List<Stack>> byBand = new HashMap<>();

        void add(Preview photo) {
            Fingerprint fingerprint = photo.fingerprint();
            Stack match = null;
            int best = Integer.MAX_VALUE;
            Set<Stack> seen = new HashSet<>();
            // With at most seven differing bits, at least one eight-bit band is shared.
            for (int band = 0; band < BANDS; band++) {
                List<Stack> candidates = byBand.get(bandOf(fingerprint.hash(), band));
                if (candidates == null) continue;
                for (Stack candidate : candidates) {
                    if (!seen.add(candidate)) continue;
                    int distance = fingerprint.distance(candidate.first().fingerprint());
                    if (distance >= best) continue;
                    best = distance;
                    match = candidate;
                }
            }
            if (match != null) {
                match.photos.add(photo);
                return;
            }
            // Compare later photos with the representative to avoid chaining unrelated photos.
            Stack stack = new Stack(photo);
            all.add(stack);
            for (int band = 0; band < BANDS; band++) {
                byBand.computeIfAbsent(bandOf(fingerprint.hash(), band), key -> new ArrayList<>()).add(stack);
            }
        }

        private static int bandOf(long hash, int band) {
            return (band << 8) | (int) ((hash >>> (8 * band)) & 255);
        }

        List<Stack> stacks() {
            List<Stack> matches = new ArrayList<>();
            for (Stack stack : all) if (stack.photos.size() > 1) matches.add(stack);
            matches.sort((left, right) -> Integer.compare(right.photos.size(), left.photos.size()));
            return matches;
        }
    }

    private record Fingerprint(long hash, long horizontal, long vertical, byte[] color, double aspect) {
        private static final int EDGE = 16;
        private static final int FREQUENCIES = 8;
        private static final double[][] COSINES = new double[FREQUENCIES][EDGE];
        static {
            for (int frequency = 0; frequency < FREQUENCIES; frequency++) {
                for (int position = 0; position < EDGE; position++) {
                    COSINES[frequency][position] = Math.cos(Math.PI * (position + 0.5) * frequency / EDGE);
                }
            }
        }

        static Fingerprint create(Bitmap bitmap) {
            Bitmap resized = Bitmap.createScaledBitmap(bitmap, EDGE, EDGE, true);
            int[] pixels = new int[EDGE * EDGE];
            resized.getPixels(pixels, 0, EDGE, 0, 0, EDGE, EDGE);
            if (resized != bitmap) resized.recycle();

            int[] luminance = new int[pixels.length];
            int[] blockColor = new int[48];
            for (int y = 0; y < EDGE; y++) {
                for (int x = 0; x < EDGE; x++) {
                    int offset = y * EDGE + x;
                    int color = pixels[offset];
                    int red = Color.red(color);
                    int green = Color.green(color);
                    int blue = Color.blue(color);
                    luminance[offset] = (77 * red + 150 * green + 29 * blue) >> 8;
                    int block = 3 * (4 * (y / 4) + x / 4);
                    blockColor[block] += red;
                    blockColor[block + 1] += green;
                    blockColor[block + 2] += blue;
                }
            }

            long horizontal = 0;
            long vertical = 0;
            for (int y = 0; y < EDGE; y += 2) {
                for (int x = 0; x < EDGE; x += 2) {
                    int offset = y * EDGE + x;
                    int value = luminance[offset];
                    horizontal = (horizontal << 1) | (value > luminance[offset + 1] ? 1 : 0);
                    vertical = (vertical << 1) | (value > luminance[offset + EDGE] ? 1 : 0);
                }
            }
            byte[] rgb = new byte[blockColor.length];
            for (int i = 0; i < rgb.length; i++) rgb[i] = (byte) (blockColor[i] / 16);
            return new Fingerprint(perceptualHash(luminance), horizontal, vertical, rgb,
                Math.log((double) bitmap.getWidth() / bitmap.getHeight()));
        }

        private static long perceptualHash(int[] luminance) {
            double[][] rows = new double[EDGE][FREQUENCIES];
            for (int y = 0; y < EDGE; y++) {
                for (int u = 0; u < FREQUENCIES; u++) {
                    for (int x = 0; x < EDGE; x++) rows[y][u] += luminance[y * EDGE + x] * COSINES[u][x];
                }
            }
            double[] coefficients = new double[FREQUENCIES * FREQUENCIES - 1];
            for (int v = 0; v < FREQUENCIES; v++) {
                for (int u = 0; u < FREQUENCIES; u++) {
                    int index = v * FREQUENCIES + u - 1;
                    if (index < 0) continue; // The DC coefficient only measures average brightness.
                    for (int y = 0; y < EDGE; y++) coefficients[index] += rows[y][u] * COSINES[v][y];
                }
            }
            double[] ordered = coefficients.clone();
            Arrays.sort(ordered);
            double median = ordered[ordered.length / 2];
            long hash = 0;
            for (double coefficient : coefficients) hash = (hash << 1) | (coefficient > median ? 1 : 0);
            return hash;
        }

        int distance(Fingerprint other) {
            int perceptual = Long.bitCount(hash ^ other.hash);
            if (perceptual > 7 || Math.abs(aspect - other.aspect) > 0.18) return Integer.MAX_VALUE;
            int edges = Long.bitCount(horizontal ^ other.horizontal) + Long.bitCount(vertical ^ other.vertical);
            if (edges > 26) return Integer.MAX_VALUE;
            int colors = 0;
            for (int i = 0; i < color.length; i++) colors += Math.abs((color[i] & 255) - (other.color[i] & 255));
            if (colors > color.length * 31) return Integer.MAX_VALUE;
            return perceptual * 4 + edges + colors / color.length;
        }
    }
}
