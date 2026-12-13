package com.rinsanak.folderbackup;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.webkit.MimeTypeMap;
import android.widget.LinearLayout;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class MediaIntake {
    record Album(long chat, String name) {}
    private record Capture(long owner, Album album, String fileName) {}

    static final String PENDING_DIRECTORY = "pending-media";
    private static final int CAPTURE_PHOTO = 104;
    private static final int CAMERA_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION
        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    // A confirmed import can finish while Android recreates the initiating Activity.
    private static final ExecutorService IMPORTS = Executors.newFixedThreadPool(2);
    private final MainActivity activity;
    private final ArrayDeque<Share> shares = new ArrayDeque<>();
    private Capture capture;
    private AlertDialog shareDialog;
    private boolean loadingAlbums;

    private static final class Share {
        final ArrayList<String> uris;
        final String mime;
        long selectedChat;

        Share(ArrayList<String> uris, String mime) {
            this.uris = uris;
            this.mime = mime;
        }
    }

    MediaIntake(MainActivity activity) { this.activity = activity; }

    void chooseSource(long owner, long chat, String album) {
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Add media").create();
        LinearLayout choices = new LinearLayout(activity);
        choices.setGravity(Gravity.CENTER);
        choices.setPadding(activity.dp(24), activity.dp(12), activity.dp(24), activity.dp(24));
        var camera = activity.iconButton(R.drawable.ic_camera, "Camera", () -> {
            dialog.dismiss();
            startCapture(owner, new Album(chat, album));
        });
        var phone = activity.iconButton(R.drawable.ic_phone, "Phone", () -> {
            dialog.dismiss();
            if (owner == activity.currentMediaOwner()) activity.pickMedia(chat, album);
        });
        ((LinearLayout.LayoutParams) camera.getLayoutParams()).rightMargin = activity.dp(16);
        choices.addView(camera);
        choices.addView(phone);
        dialog.setView(choices);
        dialog.show();
    }

    void save(Bundle out) {
        if (capture != null) {
            Bundle camera = new Bundle();
            camera.putLong("owner", capture.owner());
            camera.putLong("chat", capture.album().chat());
            camera.putString("album", capture.album().name());
            camera.putString("file", capture.fileName());
            out.putBundle("mediaIntake.camera", camera);
        }
        ArrayList<Bundle> pending = new ArrayList<>();
        for (Share share : shares) {
            Bundle state = new Bundle();
            state.putStringArrayList("uris", share.uris);
            state.putString("mime", share.mime);
            state.putLong("chat", share.selectedChat);
            pending.add(state);
        }
        out.putParcelableArrayList("mediaIntake.shares", pending);
    }

    @SuppressWarnings("deprecation")
    void restore(Bundle saved) {
        if (saved == null) return;
        Bundle camera = saved.getBundle("mediaIntake.camera");
        if (camera != null) {
            capture = new Capture(camera.getLong("owner"),
                new Album(camera.getLong("chat"), camera.getString("album")), camera.getString("file"));
        }
        ArrayList<Bundle> pending = saved.getParcelableArrayList("mediaIntake.shares");
        if (pending == null) return;
        for (Bundle state : pending) {
            Share share = new Share(state.getStringArrayList("uris"), state.getString("mime"));
            share.selectedChat = state.getLong("chat");
            shares.add(share);
        }
    }

    private void startCapture(long owner, Album album) {
        if (owner == 0 || owner != activity.currentMediaOwner() || capture != null) return;
        File photo = null;
        Uri output = null;
        try {
            photo = File.createTempFile("TeleKeep-", ".jpg", pendingDirectory());
            output = cameraUri(photo);
            capture = new Capture(owner, album, photo.getName());
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, output)
                .addFlags(CAMERA_GRANTS);
            intent.setClipData(ClipData.newRawUri("TeleKeep photo", output));
            activity.startActivityForResult(intent, CAPTURE_PHOTO);
        } catch (IOException | RuntimeException e) {
            capture = null;
            if (output != null) activity.revokeUriPermission(output, CAMERA_GRANTS);
            if (photo != null) photo.delete();
            activity.toast(e instanceof ActivityNotFoundException ? "No camera app is available."
                : "TeleKeep could not open the camera.");
        }
    }

    boolean receiveCapture(int request, int result) {
        if (request != CAPTURE_PHOTO) return false;
        Capture finished = capture;
        capture = null;
        if (finished == null) return true;
        File photo = new File(new File(activity.getFilesDir(), PENDING_DIRECTORY), finished.fileName());
        activity.revokeUriPermission(cameraUri(photo), CAMERA_GRANTS);
        if (result != Activity.RESULT_OK || photo.length() == 0) {
            photo.delete();
            if (result == Activity.RESULT_OK) activity.toast("The camera did not save a photo.");
            return true;
        }
        activity.queuePrivateMedia(finished.owner(), finished.album().chat(), finished.album().name(),
            Collections.singletonList(Uri.fromFile(photo).toString()));
        return true;
    }

    private Uri cameraUri(File photo) {
        return FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", photo);
    }

    @SuppressWarnings("deprecation")
    void receiveShare(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        LinkedHashSet<String> uris = new LinkedHashSet<>();
        try {
            if (Intent.ACTION_SEND.equals(action)) {
                addShareUri(uris, intent.getParcelableExtra(Intent.EXTRA_STREAM));
            } else {
                List<?> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (streams != null) for (Object stream : streams) addShareUri(uris, stream);
            }
            ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) addShareUri(uris, clip.getItemAt(i).getUri());
            }
        } catch (RuntimeException ignored) {
            // A sender with malformed parcel data may still have provided an accessible data URI.
        }
        addShareUri(uris, intent.getData());
        if (uris.isEmpty()) {
            activity.toast("Share a photo or video to add it to TeleKeep.");
            return;
        }
        shares.add(new Share(new ArrayList<>(uris), intent.getType()));
        if (activity.currentMediaOwner() == 0) {
            activity.toast("You can choose an album once TeleKeep connects to Telegram.");
        }
        tryShare();
    }

    private void addShareUri(LinkedHashSet<String> uris, Object input) {
        if (!(input instanceof Uri uri) || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) return;
        // External shares must not make TeleKeep open its own private FileProvider as itself.
        String authority = uri.getAuthority();
        if (authority == null || authority.endsWith("@" + activity.getPackageName() + ".files")
                || authority.equals(activity.getPackageName() + ".files")) return;
        uris.add(uri.toString());
    }

    void tryShare() {
        long owner = activity.currentMediaOwner();
        Share share = shares.peek();
        if (!canShowDialog() || owner == 0 || share == null || loadingAlbums || shareDialog != null) return;
        loadingAlbums = true;
        IMPORTS.execute(() -> {
            List<Album> albums = Collections.emptyList();
            String error = null;
            try { albums = activity.mediaAlbums(owner); }
            catch (Exception e) { error = "TeleKeep could not load your albums. Share the files again to retry."; }
            List<Album> choices = albums;
            String failure = error;
            activity.runOnUiThread(() -> {
                loadingAlbums = false;
                if (!canShowDialog()) return;
                if (owner != activity.currentMediaOwner()) {
                    tryShare();
                    return;
                }
                if (failure != null || choices.isEmpty()) {
                    shares.remove();
                    AlertDialog warning = new AlertDialog.Builder(activity).setTitle("Share to TeleKeep")
                        .setMessage(failure == null ? "There are no TeleKeep albums. Create an album before sharing media." : failure)
                        .setPositiveButton("OK", null).create();
                    showShareDialog(warning);
                    return;
                }
                chooseAlbum(share, owner, choices);
            });
        });
    }

    private void chooseAlbum(Share share, long owner, List<Album> albums) {
        String[] names = new String[albums.size()];
        int checked = -1;
        for (int i = 0; i < albums.size(); i++) {
            Album album = albums.get(i);
            names[i] = album.name();
            if (album.chat() == share.selectedChat) checked = i;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Choose a TeleKeep album")
            .setSingleChoiceItems(names, checked, (view, index) -> {
                share.selectedChat = albums.get(index).chat();
                ((AlertDialog) view).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
            })
            .setNegativeButton("Cancel", (view, button) -> shares.remove())
            .setPositiveButton("Add", (view, button) -> {
                if (owner != activity.currentMediaOwner()) return;
                shares.remove();
                for (Album album : albums) {
                    if (album.chat() == share.selectedChat) {
                        IMPORTS.execute(() -> importShare(share, owner, album));
                        break;
                    }
                }
            }).create();
        dialog.setOnCancelListener(view -> shares.remove());
        showShareDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(checked >= 0);
    }

    private void showShareDialog(AlertDialog dialog) {
        shareDialog = dialog;
        dialog.setOnDismissListener(view -> {
            shareDialog = null;
            tryShare();
        });
        dialog.show();
    }

    private boolean canShowDialog() {
        return !activity.isFinishing() && !activity.isDestroyed() && !activity.isChangingConfigurations();
    }

    private void importShare(Share share, long owner, Album album) {
        List<String> staged = new ArrayList<>();
        ContentResolver resolver = activity.getApplicationContext().getContentResolver();
        for (String input : share.uris) {
            try {
                File file = copySharedFile(resolver, Uri.parse(input), share.mime);
                staged.add(Uri.fromFile(file).toString());
            } catch (IOException | RuntimeException ignored) {
                // Other items in the batch remain eligible for import.
            }
        }
        activity.runOnUiThread(() -> {
            if (staged.isEmpty()) {
                activity.toast("TeleKeep could not open the shared photos or videos.");
                return;
            }
            activity.queuePrivateMedia(owner, album.chat(), album.name(), staged);
            if (staged.size() < share.uris.size()) activity.toast("Some shared files could not be opened.");
        });
    }

    private File copySharedFile(ContentResolver resolver, Uri uri, String shareMime) throws IOException {
        String name = null;
        try (var cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int displayName = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (displayName >= 0) name = cursor.getString(displayName);
            }
        } catch (IllegalArgumentException | UnsupportedOperationException ignored) {
            // Some content providers only support opening a stream.
        }
        if (name == null) name = uri.getLastPathSegment();
        name = name == null ? "Shared media" : Documents.safeName(name);
        String mime = resolver.getType(uri);
        if (Documents.mediaType(mime, name) == null && (mime == null || "application/octet-stream".equals(mime))) {
            mime = shareMime;
        }
        if (Documents.mediaType(mime, name) == null) throw new IOException("Unsupported media");
        name = withMediaExtension(name, mime);
        File directory = Files.createTempDirectory(pendingDirectory().toPath(), "share-").toFile();
        File target = new File(directory, name);
        boolean copied = false;
        try {
            try (var input = resolver.openInputStream(uri)) {
                if (input == null || Files.copy(input, target.toPath()) == 0) throw new IOException("Empty media");
            }
            copied = true;
            return target;
        } finally {
            if (!copied) {
                target.delete();
                directory.delete();
            }
        }
    }

    private static String withMediaExtension(String name, String mime) throws IOException {
        String typeFromName = Documents.mediaType(null, name);
        String typeFromMime = Documents.mediaType(mime, name);
        if (typeFromName != null && typeFromName.equals(typeFromMime)) return name;
        String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (extension == null || Documents.mediaType(null, "file." + extension) == null) {
            throw new IOException("Unrecognized media extension");
        }
        return name + "." + extension.toLowerCase(Locale.ROOT);
    }

    private File pendingDirectory() throws IOException {
        File directory = new File(activity.getFilesDir(), PENDING_DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to create the pending media directory");
        }
        return directory;
    }
}
