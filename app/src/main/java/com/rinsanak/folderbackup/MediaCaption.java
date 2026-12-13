package com.rinsanak.folderbackup;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;

final class MediaCaption {
    private static final String PREFIX = "tk1:";
    private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter.ofPattern(
        "uuuu:MM:dd HH:mm:ss", Locale.ROOT);

    static String encode(String marker, String digest, String type, String path, long capturedAt) {
        if (path == null) path = "";
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(path.getBytes(StandardCharsets.UTF_8));
        if (encoded.length() > 640) encoded = "";
        return marker + "\n" + digest + "\n" + type + "\n" + PREFIX + capturedAt + ":" + encoded;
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
                LocalDateTime date = LocalDateTime.parse(raw, EXIF_DATE);
                String offset = exif.getAttribute("OffsetTimeOriginal");
                return (offset == null ? date.atZone(ZoneId.systemDefault()).toInstant()
                    : date.toInstant(java.time.ZoneOffset.of(offset))).toEpochMilli();
            }
            var metadata = new android.media.MediaMetadataRetriever();
            try {
                metadata.setDataSource(file.getAbsolutePath());
                String raw = metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE);
                if (raw == null) return 0;
                for (String pattern : new String[]{"uuuuMMdd'T'HHmmss.SSSX", "uuuuMMdd'T'HHmmssX"}) {
                    try {
                        return OffsetDateTime.parse(raw, DateTimeFormatter.ofPattern(pattern, Locale.ROOT))
                            .toInstant().toEpochMilli();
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
