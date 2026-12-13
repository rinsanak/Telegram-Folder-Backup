package com.rinsanak.folderbackup;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Base64;
import java.util.Locale;

final class MediaCaption {
    static org.drinkless.tdlib.TdApi.FormattedText forTelegram(String caption) {
        int metadataEnd = caption.lastIndexOf("\nCaptured ");
        if (metadataEnd < 0) metadataEnd = caption.length();
        var entities = metadataEnd == 0 ? new org.drinkless.tdlib.TdApi.TextEntity[0]
            : new org.drinkless.tdlib.TdApi.TextEntity[]{new org.drinkless.tdlib.TdApi.TextEntity(
                0, metadataEnd, new org.drinkless.tdlib.TdApi.TextEntityTypeSpoiler())};
        return new org.drinkless.tdlib.TdApi.FormattedText(caption, entities);
    }

    private static final String PREFIX = "tk1:";
    private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter.ofPattern(
        "uuuu:MM:dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter[] VIDEO_DATES = {
        DateTimeFormatter.ISO_OFFSET_DATE_TIME,
        DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss.SSSX", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
        DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssX", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    };

    static String encode(String marker, String digest, String type, String path, long capturedAt) {
        if (path == null) path = "";
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(path.getBytes(StandardCharsets.UTF_8));
        if (encoded.length() > 640) encoded = "";
        String caption = marker + "\n" + digest + "\n" + type + "\n" + PREFIX + capturedAt + ":" + encoded;
        if (capturedAt <= 0) return caption;
        return caption + "\nCaptured " + Instant.ofEpochMilli(capturedAt).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    static String copy(String caption, String marker) {
        int newline = caption.indexOf('\n');
        return newline < 0 ? marker : marker + caption.substring(newline);
    }

    static String path(String caption) {
        String[] data = fields(caption);
        if (data == null || data[1].isEmpty()) return null;
        try {
            return new String(Base64.getUrlDecoder().decode(data[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static long capturedAt(String caption) {
        String[] data = fields(caption);
        try { return data == null ? 0 : Math.max(0, Long.parseLong(data[0])); }
        catch (NumberFormatException e) { return 0; }
    }

    private static String[] fields(String caption) {
        if (caption == null) return null;
        String[] lines = caption.split("\n", 5);
        if (lines.length < 4 || !lines[3].startsWith(PREFIX)) return null;
        String[] parts = lines[3].substring(PREFIX.length()).split(":", -1);
        return parts.length == 2 ? parts : null;
    }

    static long captureDate(File file, String type) {
        try {
            if ("Photo".equals(type)) {
                var exif = new android.media.ExifInterface(file.getAbsolutePath());
                String raw = exif.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL);
                if (raw == null) return 0;
                LocalDateTime date = LocalDateTime.parse(raw.trim(), EXIF_DATE);
                String offset = exif.getAttribute("OffsetTimeOriginal");
                if (offset != null) {
                    try {
                        return Math.max(0, date.toInstant(ZoneOffset.of(offset.trim())).toEpochMilli());
                    } catch (DateTimeException ignored) {
                        // Some cameras write an invalid or blank offset alongside a valid date.
                    }
                }
                return Math.max(0, date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
            }
            if (!"Video".equals(type)) return 0;
            var metadata = new android.media.MediaMetadataRetriever();
            try {
                metadata.setDataSource(file.getAbsolutePath());
                String raw = metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE);
                if (raw == null) return 0;
                for (DateTimeFormatter format : VIDEO_DATES) {
                    try {
                        return Math.max(0, OffsetDateTime.parse(raw.trim(), format).toInstant().toEpochMilli());
                    } catch (java.time.format.DateTimeParseException ignored) {
                        // Containers can include milliseconds or whole seconds.
                    }
                }
            } finally {
                metadata.release();
            }
        } catch (Exception ignored) {
            // The date is optional and the gallery can show upload time.
        }
        return 0;
    }
}
