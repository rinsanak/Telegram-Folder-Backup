package com.rinsanak.folderbackup;

import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Size;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.drinkless.tdlib.TdApi;

final class Documents {
    record Entry(Uri uri, String id, String name, String mime, long size, long modified) {}
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};

    static String rootName(ContentResolver resolver, Uri tree) throws IOException {
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor c = resolver.query(root, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        }
        throw new IOException("Android could not open this folder.");
    }

    static List<Entry> children(ContentResolver resolver, Uri tree, String directory) throws IOException {
        Uri query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory);
        List<Entry> files = new ArrayList<>();
        try (Cursor c = resolver.query(query, COLUMNS, null, null, null)) {
            if (c == null) throw new IOException("Android could not read this folder.");
            while (c.moveToNext()) {
                String id = c.getString(0);
                if (id == null) continue;
                String name = c.getString(1);
                files.add(new Entry(DocumentsContract.buildDocumentUriUsingTree(tree, id), id,
                    name == null || name.trim().isEmpty() ? "file" : name, c.getString(2),
                    c.isNull(3) ? -1 : c.getLong(3), c.getLong(4)));
            }
        }
        return files;
    }

    static String safeName(String name) {
        String cleaned = name.replaceAll("[/\\\\\\p{Cntrl}]", "_");
        if (cleaned.trim().isEmpty() || cleaned.equals(".") || cleaned.equals("..")) return "file";
        if (cleaned.length() <= 80) return cleaned;
        int extension = cleaned.lastIndexOf('.');
        return cleaned.substring(0, 60) + (extension > cleaned.length() - 20
            ? cleaned.substring(extension) : "");
    }

    static void copy(ContentResolver resolver, Entry entry, File target) throws IOException {
        File temporary = new File(target.getParentFile(), "copy-" + target.getName());
        try {
            try (InputStream in = resolver.openInputStream(entry.uri());
                 FileOutputStream out = new FileOutputStream(temporary)) {
                if (in == null) throw new IOException("Android could not open the file.");
                byte[] buffer = new byte[128 * 1024];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Upload was stopped.");
                    out.write(buffer, 0, count);
                }
            }
            if (entry.size() >= 0 && temporary.length() != entry.size()) {
                throw new IOException("File changed during the scan.");
            }
            if (!temporary.renameTo(target)) throw new IOException("Unable to stage this file.");
        } finally {
            temporary.delete();
        }
    }

    static TdApi.InputThumbnail thumbnail(ContentResolver resolver, Entry entry, File file) {
        if (android.os.Build.VERSION.SDK_INT < 29 || entry.mime() == null ||
            !(entry.mime().startsWith("image/") || entry.mime().startsWith("video/"))) return null;
        try {
            Bitmap bitmap = resolver.loadThumbnail(entry.uri(), new Size(260, 260), null);
            try (FileOutputStream out = new FileOutputStream(file)) {
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 65, out) && file.length() < 200_000) {
                    return new TdApi.InputThumbnail(new TdApi.InputFileLocal(file.getAbsolutePath()),
                        bitmap.getWidth(), bitmap.getHeight());
                }
            } finally {
                bitmap.recycle();
            }
        } catch (IOException | RuntimeException ignored) {
            // A source provider may not support thumbnails.
        }
        return null;
    }
}
