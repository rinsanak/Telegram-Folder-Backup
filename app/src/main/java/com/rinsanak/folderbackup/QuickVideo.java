package com.rinsanak.folderbackup;

import android.app.AlertDialog;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;
import java.util.function.Consumer;
import org.drinkless.tdlib.TdApi;

final class QuickVideo {
    private final MainActivity activity;
    private final Telegram telegram;
    private Session current;

    QuickVideo(MainActivity activity, Telegram telegram) {
        this.activity = activity;
        this.telegram = telegram;
    }

    void show(TdApi.Document document, Runnable openOriginal) {
        close();
        current = new Session(document, openOriginal);
        current.dialog.show();
    }

    void pause() {
        if (current != null) current.pause();
    }

    void close() {
        if (current != null) current.dialog.dismiss();
    }

    private final class Session {
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final HandlerThread thread = new HandlerThread("Quick video");
        private final Handler playback;
        private final AlertDialog dialog;
        private final FrameLayout frame;
        private final SurfaceView surface;
        private final TextView status;
        private final TextView time;
        private final SeekBar seek;
        private final android.widget.Button toggle;
        private final RangeSource source;
        private final TdApi.File original;
        private MediaPlayer player;
        private volatile boolean closed;
        private boolean prepared;
        private boolean requestedPlay = true;
        private boolean waiting;
        private boolean seeking;
        private boolean scrubbing;
        private boolean failed;
        private int duration;
        private int queuedSeek = -1;
        private int videoWidth;
        private int videoHeight;
        private Runnable fallback;

        Session(TdApi.Document document, Runnable openOriginal) {
            original = document.document;
            thread.start();
            playback = new Handler(thread.getLooper());
            source = new RangeSource(telegram, document.document, buffering -> {
                if (buffering) ui.post(this::showBuffering);
                playback.post(() -> {
                    waiting = buffering;
                    if (!closed && player != null) publishState();
                });
            });

            LinearLayout layout = activity.column();
            layout.setPadding(activity.dp(20), activity.dp(12), activity.dp(20), activity.dp(10));
            frame = new FrameLayout(activity);
            frame.setBackgroundColor(Color.BLACK);
            surface = new SurfaceView(activity);
            frame.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            frame.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> fitSurface());
            layout.addView(frame, new LinearLayout.LayoutParams(-1, activity.dp(220)));

            status = activity.text("Preparing video…", 14, MainActivity.MUTED, false);
            layout.addView(status);
            time = activity.text("", 14, MainActivity.MUTED, false);
            layout.addView(time);
            seek = new SeekBar(activity);
            seek.setContentDescription("Video position");
            seek.setEnabled(false);
            layout.addView(seek);
            toggle = activity.button("Play", MainActivity.TINT, MainActivity.BLUE, () ->
                playback.post(() -> setPlaying(!requestedPlay)));
            toggle.setEnabled(false);
            layout.addView(toggle);
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onStartTrackingTouch(SeekBar bar) { scrubbing = true; }
                @Override public void onStopTrackingTouch(SeekBar bar) {
                    scrubbing = false;
                    seekTo(bar.getProgress());
                }
                @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                    if (scrubbing) time.setText(clock(progress) + " / " + clock(bar.getMax()));
                    if (fromUser && !scrubbing) seekTo(progress);
                }
            });

            var builder = new AlertDialog.Builder(activity).setTitle(document.fileName)
                .setView(layout)
                .setPositiveButton("Close", null);
            if (openOriginal != null) {
                builder.setNeutralButton("Download to phone", (d, which) -> fallback = openOriginal);
            }
            dialog = builder.create();
            dialog.setOnDismissListener(d -> stop());
            surface.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder holder) {
                    playback.post(() -> open(holder));
                }
                @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
                @Override public void surfaceDestroyed(SurfaceHolder holder) {
                    playback.post(() -> {
                        if (player == null) return;
                        setPlaying(false);
                        if (player != null) {
                            try { player.setSurface(null); }
                            catch (IllegalStateException e) { unavailable(); }
                        }
                    });
                }
            });
            ui.postDelayed(openTimeout, 25_000);
        }

        private final Runnable openTimeout = this::openingExpired;

        private void showBuffering() {
            if (!closed && toggle.isEnabled()) status.setText("Buffering…");
        }

        private void openingExpired() {
            if (closed || toggle.isEnabled()) return;
            source.abort();
            playback.post(this::unavailable);
        }

        private void open(SurfaceHolder holder) {
            if (closed || failed || !holder.getSurface().isValid()) return;
            try {
                if (player != null) {
                    player.setSurface(holder.getSurface());
                    return;
                }
                MediaPlayer created = new MediaPlayer();
                player = created;
                created.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
                created.setSurface(holder.getSurface());
                created.setOnVideoSizeChangedListener((media, width, height) -> ui.post(() -> {
                    if (closed) return;
                    videoWidth = width;
                    videoHeight = height;
                    fitSurface();
                }));
                created.setOnPreparedListener(media -> {
                    if (closed || failed || source.aborted()) return;
                    prepared = true;
                    duration = Math.max(0, media.getDuration());
                    if (requestedPlay) media.start();
                    ui.post(() -> {
                        if (closed) return;
                        ui.removeCallbacks(openTimeout);
                        seek.setMax(duration);
                        seek.setEnabled(duration > 0);
                        toggle.setEnabled(true);
                    });
                    tick.run();
                });
                created.setOnCompletionListener(media -> {
                    requestedPlay = false;
                    publishState();
                });
                created.setOnSeekCompleteListener(media -> {
                    seeking = false;
                    if (queuedSeek >= 0) {
                        int next = queuedSeek;
                        queuedSeek = -1;
                        performSeek(next);
                    }
                    publishState();
                });
                created.setOnErrorListener((media, what, extra) -> {
                    unavailable();
                    return true;
                });
                created.setDataSource(source);
                created.prepareAsync();
            } catch (RuntimeException e) {
                unavailable();
            }
        }

        private void seekTo(int position) {
            playback.post(() -> {
                if (!prepared || closed) return;
                if (seeking) queuedSeek = position;
                else performSeek(position);
                publishState();
            });
        }

        private void performSeek(int position) {
            seeking = true;
            try { player.seekTo(position, MediaPlayer.SEEK_CLOSEST_SYNC); }
            catch (IllegalStateException e) { unavailable(); }
        }

        private void pause() {
            playback.post(() -> setPlaying(false));
        }

        private void setPlaying(boolean play) {
            requestedPlay = play;
            if (!prepared || closed) return;
            try {
                if (play) player.start();
                else if (player.isPlaying()) player.pause();
                publishState();
            } catch (IllegalStateException e) {
                unavailable();
            }
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (closed || !prepared) return;
                publishState();
                playback.postDelayed(this, 400);
            }
        };

        private void publishState() {
            if (closed || failed) return;
            int position;
            try {
                position = prepared && !seeking ? player.getCurrentPosition() : 0;
            } catch (IllegalStateException e) {
                unavailable();
                return;
            }
            boolean playing = requestedPlay && prepared;
            boolean updatePosition = prepared && !seeking;
            String label = waiting ? "Buffering…" : !prepared ? "Preparing video…"
                : seeking ? "Seeking…" : "";
            ui.post(() -> {
                if (closed) return;
                status.setText(label);
                toggle.setText(playing ? "Pause" : "Play");
                surface.setKeepScreenOn(playing);
                if (updatePosition && !scrubbing) {
                    seek.setProgress(position);
                    time.setText(clock(position) + " / " + clock(seek.getMax()));
                }
            });
        }

        private void fitSurface() {
            if (videoWidth == 0 || videoHeight == 0 || frame.getWidth() == 0 || frame.getHeight() == 0) return;
            float scale = Math.min((float) frame.getWidth() / videoWidth,
                (float) frame.getHeight() / videoHeight);
            FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) surface.getLayoutParams();
            int width = Math.round(scale * videoWidth);
            int height = Math.round(scale * videoHeight);
            if (layout.width == width && layout.height == height) return;
            layout.width = width;
            layout.height = height;
            surface.setLayoutParams(layout);
        }

        private void unavailable() {
            if (closed || failed) return;
            failed = true;
            source.abort();
            releasePlayer();
            ui.post(() -> {
                if (closed) return;
                ui.removeCallbacks(openTimeout);
                status.setText("This video could not be previewed.");
                toggle.setEnabled(false);
                seek.setEnabled(false);
                surface.setKeepScreenOn(false);
            });
        }

        private void releasePlayer() {
            prepared = false;
            if (player != null) {
                player.release();
                player = null;
            }
            source.close();
        }

        private void stop() {
            if (closed) return;
            closed = true;
            if (current == this) current = null;
            source.abort();
            ui.removeCallbacksAndMessages(null);
            playback.post(() -> {
                releasePlayer();
                if (!original.local.isDownloadingCompleted && !original.local.isDownloadingActive
                        && current == null) {
                    try {
                        telegram.request(new TdApi.CancelDownloadFile(original.id, false), 15);
                        telegram.request(new TdApi.DeleteFile(original.id), 15);
                    } catch (Exception e) {
                        DebugLog.failure(activity, DebugLog.Event.PREVIEW_CACHE_CLEANUP_FAILED, e);
                    }
                }
                thread.quitSafely();
                if (fallback != null) ui.post(() -> {
                    if (!activity.isDestroyed() && !activity.isFinishing()) fallback.run();
                });
            });
        }
    }

    private static String clock(int milliseconds) {
        int seconds = milliseconds / 1000;
        if (seconds >= 3600) return String.format(Locale.ROOT, "%d:%02d:%02d",
            seconds / 3600, seconds / 60 % 60, seconds % 60);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private static final class RangeSource extends MediaDataSource {
        private static final long READ_AHEAD = 1024 * 1024;
        private final Telegram telegram;
        private final int id;
        private final Consumer<Boolean> buffering;
        private volatile boolean aborted;
        private long size;
        private long rangeStart;
        private long rangeEnd;
        private long downloadStart;
        private long downloadEnd;
        private String path;
        private RandomAccessFile input;
        private boolean complete;

        RangeSource(Telegram telegram, TdApi.File file, Consumer<Boolean> buffering) {
            this.telegram = telegram;
            this.buffering = buffering;
            id = file.id;
            size = file.size;
            updateFile(file);
        }

        void abort() { aborted = true; }
        boolean aborted() { return aborted; }

        @Override public synchronized long getSize() throws IOException {
            if (size > 0) return size;
            try {
                updateFile(telegram.request(new TdApi.GetFile(id), 3));
                if (size > 0) return size;
                throw new IOException("File size unavailable");
            } catch (Exception e) {
                throw new IOException("Unable to read the file size", e);
            }
        }

        @Override public synchronized int readAt(long position, byte[] buffer, int start, int count)
                throws IOException {
            if (count == 0) return 0;
            if (aborted || position >= getSize()) return -1;
            if (position < 0) throw new IOException("Invalid video position");
            int length = (int) Math.min(size - position, count);
            boolean waiting = false;
            long deadline = SystemClock.elapsedRealtime() + 12_000;
            try {
                int read = 0;
                while (read < length && !aborted) {
                    long offset = position + read;
                    int chunk = (int) Math.min(length - read, READ_AHEAD);
                    if (!contains(offset, chunk)) {
                        if (!refreshRange(offset, chunk)) {
                            if (!waiting) buffering.accept(true);
                            waiting = true;
                            awaitRange(offset, chunk, deadline);
                        }
                    }
                    if (aborted) return -1;
                    try {
                        readLocal(offset, buffer, start + read, chunk);
                    } catch (IOException e) {
                        // TDLib may have renamed the temporary path after completing the file.
                        closeInput();
                        if (!refreshRange(offset, chunk)) throw e;
                        readLocal(offset, buffer, start + read, chunk);
                    }
                    read += chunk;
                }
                return aborted ? -1 : read;
            } catch (Exception e) {
                if (aborted) return -1;
                throw new IOException("Unable to buffer the video", e);
            } finally {
                if (waiting) buffering.accept(false);
            }
        }

        private void readLocal(long offset, byte[] buffer, int start, int count) throws IOException {
            if (input == null) input = new RandomAccessFile(path, "r");
            input.seek(offset);
            input.readFully(buffer, start, count);
        }

        private boolean contains(long position, int count) {
            return path != null && position >= rangeStart && position + count <= rangeEnd;
        }

        private boolean refreshRange(long position, int count) throws Exception {
            TdApi.File latest = telegram.request(new TdApi.GetFile(id), 3);
            updateFile(latest);
            if (complete) return contains(position, count);
            if (path == null) return false;
            long prefix = telegram.request(new TdApi.GetFileDownloadedPrefixSize(id, position), 3).size;
            rangeStart = position;
            rangeEnd = position + Math.min(prefix, size - position);
            return contains(position, count);
        }

        private void awaitRange(long position, int count, long deadline) throws Exception {
            if (aborted) return;
            if (position < downloadStart || position + count > downloadEnd) {
                startRange(position);
            }
            while (!aborted && SystemClock.elapsedRealtime() < deadline) {
                if (refreshRange(position, count)) return;
                Thread.sleep(160);
            }
            if (!aborted) throw new IOException("Video bytes unavailable");
        }

        private void startRange(long position) throws Exception {
            long limit = Math.min(READ_AHEAD, size - position);
            updateFile(telegram.request(new TdApi.DownloadFile(id, 24, position, limit, false), 3));
            if (!complete) {
                rangeStart = position;
                rangeEnd = position;
            }
            downloadStart = position;
            downloadEnd = position + limit;
        }

        private void updateFile(TdApi.File file) {
            if (file.size > 0) size = file.size;
            if (file.local == null) return;
            complete = file.local.isDownloadingCompleted;
            String updated = file.local.path == null || file.local.path.isEmpty() ? null : file.local.path;
            if (!java.util.Objects.equals(path, updated)) {
                closeInput();
                path = updated;
            }
            if (complete) {
                rangeStart = 0;
                rangeEnd = size;
            }
        }

        private void closeInput() {
            if (input == null) return;
            try { input.close(); } catch (IOException ignored) {}
            input = null;
        }

        @Override public synchronized void close() {
            abort();
            closeInput();
        }
    }
}
