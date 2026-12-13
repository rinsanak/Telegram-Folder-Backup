package com.rinsanak.folderbackup;

import java.util.Locale;
import java.util.regex.Pattern;

final class TransferLimits {
    private static final Pattern RETRY = Pattern.compile(
        "(?:FLOOD_(?:PREMIUM_)?WAIT_?|SLOWMODE_WAIT_?|RETRY AFTER\\s*|FLOOD CONTROL EXCEEDED\\. RETRY IN\\s*)([0-9]{1,10})");

    static long delaySeconds(int code, String reason) {
        String detail = reason == null ? "" : reason.toUpperCase(Locale.ROOT);
        var match = RETRY.matcher(detail);
        if (match.find()) return Math.max(1, Long.parseLong(match.group(1)));
        if (detail.contains("PEER_FLOOD") || detail.contains("USER_RESTRICTED")) return 86_400;
        if (code == 420 || code == 429 || detail.contains("FLOOD_WAIT") || detail.contains("FLOOD_PREMIUM_WAIT")
                || detail.contains("SLOWMODE_WAIT")) return 120;
        return 0;
    }

    static boolean isRateLimited(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof Telegram.RateWaitException) return true;
            if (cause instanceof Telegram.ApiException api && delaySeconds(api.code, api.getMessage()) > 0) return true;
        }
        return false;
    }

    static String explain(Throwable failure) {
        Throwable detail = failure;
        while (detail.getCause() != null) detail = detail.getCause();
        if (detail instanceof java.util.concurrent.TimeoutException) return "Timed out waiting for Telegram. Retry when your connection is stable.";
        if (detail instanceof java.io.FileNotFoundException || detail instanceof SecurityException) {
            return "Android could not read this file. Check that it still exists and that TeleKeep has folder access.";
        }
        if (detail instanceof InterruptedException) return "The operation was interrupted.";
        String raw = detail.getMessage();
        if (raw == null || raw.trim().isEmpty()) return "The operation failed without an error message.";
        if (raw.startsWith("Failed to determine if ")) {
            return "Android could not verify access to this file. Check the linked folder and retry.";
        }
        if (detail instanceof Telegram.RateWaitException) return raw;
        if (detail instanceof Telegram.ApiException api) {
            String key = raw.toUpperCase(Locale.ROOT);
            if (key.contains("PEER_FLOOD") || key.contains("USER_RESTRICTED")) {
                return "Telegram restricted sending (" + raw + "). TeleKeep paused uploads.";
            }
            if (delaySeconds(api.code, raw) > 0) return "Telegram asked TeleKeep to wait (" + raw + "). Uploads are paused.";
            if (key.contains("CHAT_WRITE_FORBIDDEN") || key.contains("CHANNEL_PRIVATE")
                    || key.contains("CHAT_ADMIN_REQUIRED")) {
                return "Telegram will not allow posting to this album (" + raw + "). Check album access.";
            }
            if (key.contains("FILE_PARTS_INVALID") || key.contains("FILE_TOO_BIG")) {
                return "Telegram rejected the file size or upload parts (" + raw + ").";
            }
            return "Telegram error " + api.code + ": " + raw;
        }
        return raw;
    }
}
