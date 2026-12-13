package com.rinsanak.folderbackup;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import org.drinkless.tdlib.TdApi;

final class DebugLog {
    enum Event {
        APP_OPENED, APP_RESUMED, APP_PAUSED, APP_OPERATION_FAILED,
        BACKUP_SCHEDULED, BACKUP_ENQUEUED, BACKUP_STARTED, BACKUP_DISCOVERED,
        BACKUP_FINISHED, BACKUP_DEFERRED, BACKUP_FAILED, BACKUP_CANCELLED,
        FOLDER_SCAN_STARTED, FOLDER_SCAN_FINISHED, FOLDER_SCAN_FAILED,
        UPLOAD_STARTED, UPLOAD_SENT, UPLOAD_CONFIRMED, UPLOAD_SKIPPED, UPLOAD_WAITING, UPLOAD_FAILED,
        TELEGRAM_AUTH_STATE, TELEGRAM_AUTH_REQUEST, TELEGRAM_AUTH_FAILED,
        TELEGRAM_REQUEST_STARTED, TELEGRAM_REQUEST_FINISHED, TELEGRAM_REQUEST_FAILED,
        TELEGRAM_UPLOAD_SENT, TELEGRAM_UPLOAD_FAILED, TELEGRAM_RATE_LIMIT,
        EXISTING_FAILURE_SNAPSHOT_UNAVAILABLE, RETRY_SOURCE_SCAN, PREVIEW_CACHE_CLEANUP_FAILED,
        FOLDER_RETRY_QUEUED, BACKUP_BUSY, COUNTS_REFRESH_FAILED, BACKUP_WAITING_FOR_NETWORK
    }

    private enum Reason {
        FOLDER_ACCESS_REMOVED, BACKUP_GROUP_INVALID, BACKUP_GROUP_REQUIREMENTS,
        SOURCE_MISSING, SOURCE_UNAVAILABLE, SOURCE_CHANGED, STAGING_FAILED,
        PERMISSION_DENIED, OFFLINE, TIMED_OUT, INTERRUPTED,
        TELEGRAM_RATE_LIMIT, TELEGRAM_STORAGE_LIMIT, TELEGRAM_FILE_TOO_LARGE,
        TELEGRAM_MESSAGE_MISSING, TELEGRAM_UNAUTHORIZED, TELEGRAM_POSTING_DENIED,
        TELEGRAM_RETRY_UNAVAILABLE, TELEGRAM_ERROR,
        IO_ERROR, OTHER_ERROR
    }

    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_REPORTS = 3;
    private static final String REPORT_PREFIX = "telekeep-diagnostics-";
    private static File active;
    private static boolean recording;
    private static long session;

    private DebugLog() {}

    static synchronized boolean isRecording(Context context) {
        if (active == null) {
            active = new File(context.getNoBackupFilesDir(), "telekeep-diagnostics.txt");
            recording = active.isFile();
        }
        return recording;
    }

    static synchronized void start(Context context) throws IOException {
        if (isRecording(context)) return;
        File temp = File.createTempFile(REPORT_PREFIX, ".tmp", active.getParentFile());
        try {
            byte[] beginning = (header() + line("RECORDING_STARTED android_api="
                + android.os.Build.VERSION.SDK_INT)).getBytes(StandardCharsets.UTF_8);
            Files.write(temp.toPath(), beginning);
            Files.move(temp.toPath(), active.toPath(), StandardCopyOption.ATOMIC_MOVE);
            recording = true;
            session++;
        } finally {
            temp.delete();
        }
    }

    static synchronized File stop(Context context) throws IOException {
        if (!isRecording(context)) throw new IOException("No diagnostic recording is active.");
        File directory = new File(context.getCacheDir(), "update/diagnostics");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not store the diagnostic log.");
        File report = File.createTempFile(REPORT_PREFIX, ".txt", directory);
        try {
            Files.copy(active.toPath(), report.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.write(report.toPath(), line("RECORDING_STOPPED").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);
            Files.delete(active.toPath());
        } catch (IOException e) {
            report.delete();
            throw e;
        }
        recording = false;
        prune(directory, report);
        return report;
    }

    static void share(Activity activity, File report) {
        try {
            var uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".files", report);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(ClipData.newRawUri("TeleKeep diagnostic log", uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(send, "Share TeleKeep diagnostic log"));
        } catch (ActivityNotFoundException | IllegalArgumentException | SecurityException e) {
            Toast.makeText(activity, "Could not open sharing for the diagnostic log.", Toast.LENGTH_LONG).show();
        }
    }

    static synchronized void event(Context context, Event event) {
        if (isRecording(context)) record(event.name());
    }

    static synchronized void event(Context context, Event event, long count) {
        if (!isRecording(context)) return;
        String key = event == Event.TELEGRAM_RATE_LIMIT ? " retry_after_seconds=" : " count=";
        record(event.name() + key + Math.max(0, count));
    }

    static void failure(Context context, Event event, Throwable error) {
        telegram(context, event, null, error);
    }

    static void telegram(Context context, Event event, Class<?> operation, Throwable error) {
        telegram(context, event, operation, error, -1);
    }

    static synchronized void telegram(Context context, Event event, Class<?> operation, Throwable error,
                                      long elapsedMillis) {
        if (!isRecording(context)) return;
        String detail = event.name();
        if (operation != null && operation.getEnclosingClass() == TdApi.class) {
            detail += " operation=" + operation.getSimpleName();
        }
        if (error != null) detail += describe(error);
        if (elapsedMillis >= 0) detail += " elapsed_ms=" + elapsedMillis;
        record(detail);
    }

    static void snapshot(Context context, long owner) {
        long current;
        synchronized (DebugLog.class) {
            if (owner == 0 || !isRecording(context)) return;
            current = session;
        }
        try {
            int configured;
            int linked;
            int pending;
            try (BackupStore store = new BackupStore(context)) {
                var folders = store.folders(owner);
                configured = folders.size();
                linked = (int) folders.stream().filter(BackupStore.Folder::linked).count();
                pending = store.queued(owner).size();
            }
            var failures = Dashboard.failures(context, owner);
            var folderFailures = new EnumMap<Reason, Integer>(Reason.class);
            var selectedFailures = new EnumMap<Reason, Integer>(Reason.class);
            for (Dashboard.Failure failure : failures) {
                var source = failure.pick() ? selectedFailures : folderFailures;
                source.merge(classify(failure.reason(), Reason.OTHER_ERROR), 1, Integer::sum);
            }
            boolean paused = Telegram.preferences(context).getBoolean("paused", false);
            synchronized (DebugLog.class) {
                if (!recording || session != current) return;
                record("BACKUP_SNAPSHOT albums=" + configured + " linked_folders=" + linked
                    + " pending_selections=" + pending + " existing_failures=" + failures.size()
                    + " automatic_paused=" + paused);
                folderFailures.forEach((reason, count) ->
                    record("EXISTING_FAILURE source=FOLDER reason=" + reason + " count=" + count));
                selectedFailures.forEach((reason, count) ->
                    record("EXISTING_FAILURE source=SELECTION reason=" + reason + " count=" + count));
            }
        } catch (RuntimeException e) {
            synchronized (DebugLog.class) {
                if (recording && session == current) failure(context, Event.EXISTING_FAILURE_SNAPSHOT_UNAVAILABLE, e);
            }
        }
    }

    private static String describe(Throwable error) {
        Reason reason = Reason.OTHER_ERROR;
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            if (error instanceof Telegram.RateWaitException) return " reason=" + Reason.TELEGRAM_RATE_LIMIT;
            if (error instanceof Telegram.ApiException api) {
                Reason fallback = switch (api.code) {
                    case 401 -> Reason.TELEGRAM_UNAUTHORIZED;
                    case 403 -> Reason.TELEGRAM_POSTING_DENIED;
                    default -> Reason.TELEGRAM_ERROR;
                };
                if (TransferLimits.delaySeconds(api.code, api.getMessage()) > 0) fallback = Reason.TELEGRAM_RATE_LIMIT;
                String code = api.code >= 100 && api.code <= 599 ? " telegram_code=" + api.code : "";
                return " reason=" + classify(api.getMessage(), fallback) + code;
            }
            Reason category = classify(error.getMessage(), Reason.OTHER_ERROR);
            if (category != Reason.OTHER_ERROR) return " reason=" + category;
            if (error instanceof InterruptedException || error instanceof CancellationException) reason = Reason.INTERRUPTED;
            else if (error instanceof TimeoutException || error instanceof SocketTimeoutException) reason = Reason.TIMED_OUT;
            else if (error instanceof UnknownHostException) reason = Reason.OFFLINE;
            else if (error instanceof SecurityException) reason = Reason.PERMISSION_DENIED;
            else if (error instanceof FileNotFoundException) reason = Reason.SOURCE_UNAVAILABLE;
            else if (error instanceof IOException && reason == Reason.OTHER_ERROR) reason = Reason.IO_ERROR;
        }
        return " reason=" + reason;
    }

    // Only fixed categories leave this method. Exception messages and stored reasons may contain private data.
    private static Reason classify(String detail, Reason fallback) {
        if (detail == null) return fallback;
        if (detail.startsWith("Failed to determine if ")) return Reason.SOURCE_UNAVAILABLE;
        if (detail.startsWith("FLOOD_WAIT_") || detail.startsWith("SLOWMODE_WAIT_")
                || detail.startsWith("Too Many Requests") || detail.startsWith("Telegram asked TeleKeep to wait (")
                || detail.startsWith("Telegram paused uploads. Retry after at least ")
                || detail.startsWith("Telegram restricted sending (")) return Reason.TELEGRAM_RATE_LIMIT;
        if (detail.startsWith("Telegram will not allow posting to this album (")) return Reason.TELEGRAM_POSTING_DENIED;
        if (detail.startsWith("Telegram rejected the file size or upload parts (")) return Reason.TELEGRAM_FILE_TOO_LARGE;
        if (detail.startsWith("Telegram error ")) return Reason.TELEGRAM_ERROR;
        return switch (detail) {
            case "Folder access was removed. Select the folder again." -> Reason.FOLDER_ACCESS_REMOVED;
            case "Invalid backup group." -> Reason.BACKUP_GROUP_INVALID;
            case "Upload paused. The Telegram group must be private, have only you and keep messages." -> Reason.BACKUP_GROUP_REQUIREMENTS;
            case "Pending file path is missing." -> Reason.SOURCE_MISSING;
            case "File is missing from the linked folder. Check that it still exists." -> Reason.SOURCE_MISSING;
            case "The pending photo is unavailable.", "This file could not be opened. Pick it again.",
                "Android could not open the file.", "Android could not read this folder.",
                "Android could not open this folder.",
                "Android could not read this file. Check that it still exists and that TeleKeep has folder access."
                -> Reason.SOURCE_UNAVAILABLE;
            case "File changed during the scan." -> Reason.SOURCE_CHANGED;
            case "Unable to stage upload.", "Unable to stage this file." -> Reason.STAGING_FAILED;
            case "The request timed out or was interrupted.",
                "Timed out waiting for Telegram. Retry when your connection is stable." -> Reason.TIMED_OUT;
            case "The operation was interrupted." -> Reason.INTERRUPTED;
            case "STORAGE_QUOTA_EXCEEDED" -> Reason.TELEGRAM_STORAGE_LIMIT;
            case "FILE_TOO_BIG", "FILE_PARTS_INVALID" -> Reason.TELEGRAM_FILE_TOO_LARGE;
            case "MESSAGE_ID_INVALID", "MESSAGE_NOT_FOUND" -> Reason.TELEGRAM_MESSAGE_MISSING;
            case "SESSION_REVOKED", "AUTH_KEY_UNREGISTERED" -> Reason.TELEGRAM_UNAUTHORIZED;
            case "CHAT_WRITE_FORBIDDEN", "CHANNEL_PRIVATE", "CHAT_ADMIN_REQUIRED" -> Reason.TELEGRAM_POSTING_DENIED;
            case "Telegram could not retry this file." -> Reason.TELEGRAM_RETRY_UNAVAILABLE;
            default -> fallback;
        };
    }

    private static void record(String content) {
        try {
            append(content);
        } catch (IOException ignored) {
            // A diagnostics write must never interfere with app or backup operations.
        }
    }

    private static void append(String content) throws IOException {
        byte[] entry = line(content).getBytes(StandardCharsets.UTF_8);
        if (active.length() + entry.length > MAX_BYTES - 64) {
            byte[] history = Files.readAllBytes(active.toPath());
            int start = history.length / 2;
            while (start < history.length && history[start++] != '\n') { }
            File temp = File.createTempFile(REPORT_PREFIX, ".tmp", active.getParentFile());
            try {
                try (var out = Files.newOutputStream(temp.toPath())) {
                    out.write((header() + "Earlier entries were removed to limit report size.\n")
                        .getBytes(StandardCharsets.UTF_8));
                    out.write(history, start, history.length - start);
                    out.write(entry);
                }
                Files.move(temp.toPath(), active.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } finally {
                temp.delete();
            }
        } else {
            Files.write(active.toPath(), entry, StandardOpenOption.APPEND);
        }
    }

    private static String line(String content) { return Instant.now() + " " + content + "\n"; }

    private static String header() {
        return "TeleKeep diagnostic log\nTeleKeep " + BuildConfig.VERSION_NAME
            + " | Android API " + Build.VERSION.SDK_INT + "\n";
    }

    private static void prune(File directory, File report) {
        File[] older = directory.listFiles(file -> !file.equals(report)
            && file.getName().startsWith(REPORT_PREFIX) && file.getName().endsWith(".txt"));
        if (older == null) return;
        Arrays.sort(older, Comparator.comparingLong(File::lastModified).reversed());
        for (int index = MAX_REPORTS - 1; index < older.length; index++) older[index].delete();
    }
}
