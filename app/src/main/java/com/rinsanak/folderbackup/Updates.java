package com.rinsanak.folderbackup;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.JSONObject;

final class Updates {
    private static final String REPO = "rinsanak/Telegram-Folder-Backup";
    private static final String ASSET = "FolderBackup.apk";
    private static final int MAX_APK = 150 * 1024 * 1024;

    static void check(MainActivity activity) {
        activity.toast("Checking GitHub Releases…");
        activity.background(() -> {
            HttpURLConnection metadata = connect("https://api.github.com/repos/" + REPO + "/releases/latest");
            JSONObject release;
            try (var stream = metadata.getInputStream()) {
                release = new JSONObject(new String(readLimited(stream, 1_000_000), StandardCharsets.UTF_8));
            } finally { metadata.disconnect(); }
            String tag = release.getString("tag_name");
            if (compare(tag, BuildConfig.VERSION_NAME) <= 0) {
                activity.toast("You're on the latest version.");
                return;
            }
            var assets = release.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                if (!ASSET.equals(asset.optString("name"))) continue;
                String url = "https://github.com/" + REPO + "/releases/download/" + tag + "/" + ASSET;
                if (!url.equals(asset.getString("browser_download_url"))) throw new IOException("Invalid update URL.");
                String hash = asset.optString("digest");
                if (!hash.matches("sha256:[a-f0-9]{64}")) throw new IOException("GitHub has not published an APK checksum.");
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    new AlertDialog.Builder(activity).setTitle("Update to " + tag)
                        .setMessage("Download the signed APK from GitHub and open Android's installer.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Download", (dialog, which) -> download(activity, url, hash.substring(7))).show();
                });
                return;
            }
            throw new IOException("This release has no compatible APK.");
        });
    }

    private static void download(MainActivity activity, String url, String hash) {
        activity.toast("Downloading update…");
        activity.background(() -> {
            File directory = new File(activity.getCacheDir(), "update");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Unable to store the update.");
            File apk = File.createTempFile("update-", ".apk", directory);
            HttpURLConnection connection = connect(url);
            boolean verified = false;
            try (var stream = connection.getInputStream(); var output = new FileOutputStream(apk)) {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                int total = 0;
                byte[] buffer = new byte[128 * 1024];
                int n;
                while ((n = stream.read(buffer)) != -1) {
                    total += n;
                    if (total > MAX_APK) throw new IOException("Update APK is too large.");
                    sha.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                }
                output.flush();
                byte[] expected = new byte[32];
                for (int i = 0; i < 32; i++) expected[i] = (byte) Integer.parseInt(hash.substring(i * 2, i * 2 + 2), 16);
                if (!MessageDigest.isEqual(sha.digest(), expected)) throw new IOException("The update checksum does not match.");
                verifyIdentity(activity, apk);
                verified = true;
            } finally {
                connection.disconnect();
                if (!verified) apk.delete();
            }
            activity.runOnUiThread(() -> install(activity, apk));
        });
    }

    @SuppressWarnings("deprecation")
    private static void verifyIdentity(MainActivity activity, File apk) throws Exception {
        PackageManager manager = activity.getPackageManager();
        var installed = manager.getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_SIGNATURES);
        var update = manager.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (update == null || !BuildConfig.APPLICATION_ID.equals(update.packageName)
                || update.versionCode <= installed.versionCode || update.signatures == null
                || !Arrays.equals(installed.signatures, update.signatures)) {
            throw new IOException("The APK signing certificate or version does not match this app.");
        }
    }

    private static void install(MainActivity activity, File apk) {
        if (activity.isDestroyed()) return;
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity).setTitle("Allow APK installation")
                .setMessage("Enable Allow from this source for Folder Backup. Then return here and tap Install.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open settings", (dialog, which) -> {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + BuildConfig.APPLICATION_ID)));
                    new AlertDialog.Builder(activity).setTitle("Install downloaded update?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Install", (next, action) -> install(activity, apk)).show();
                }).show();
            return;
        }
        Uri uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".files", apk);
        activity.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private static HttpURLConnection connect(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(30_000);
        connection.setRequestProperty("User-Agent", "Telegram-Folder-Backup-Android");
        return connection;
    }

    private static byte[] readLimited(java.io.InputStream in, int max) throws IOException {
        var output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (output.size() + n > max) throw new IOException("Invalid release metadata.");
            output.write(buffer, 0, n);
        }
        return output.toByteArray();
    }

    private static int compare(String left, String right) throws IOException {
        if (!left.matches("v[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")) {
            throw new IOException("Unsupported release tag.");
        }
        String[] a = left.substring(1).split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < 3; i++) {
            int difference = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (difference != 0) return difference;
        }
        return 0;
    }
}
