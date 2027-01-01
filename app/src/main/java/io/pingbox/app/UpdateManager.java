package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import org.json.JSONObject;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Checks the official GitHub release feed.
 *
 * Updates are downloaded and installed by the browser and Android's system
 * package installer. PingBox deliberately does not request permission to
 * install packages itself.
 */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API = "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean checking = false;

    public UpdateManager(Activity activity) {
        this.activity = activity;
    }

    public void onHostResume() {
        // Installation is completed by Android outside the PingBox process.
    }

    public void check(boolean userInitiated) {
        if (checking || activity.isFinishing()) return;
        checking = true;
        worker.execute(() -> {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("User-Agent", "PingBox-Android-Updater");
                try {
                    int response = connection.getResponseCode();
                    if (response != HttpURLConnection.HTTP_OK) {
                        throw new java.io.IOException("Release service returned HTTP " + response);
                    }
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    try (InputStream input = connection.getInputStream()) {
                        byte[] buffer = new byte[8192];
                        int count;
                        while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
                    }
                    JSONObject release = new JSONObject(bytes.toString("UTF-8"));
                    String body = release.optString("body", "");
                    int remoteVersionCode = parseInt(body, "versionCode=", 0);
                    String remoteVersionName = parseString(body, "versionName=", release.optString("tag_name", "latest"));
                    String downloadUrl = null;
                    org.json.JSONArray assets = release.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject asset = assets.optJSONObject(i);
                            if (asset == null) continue;
                            String name = asset.optString("name", "");
                            String digest = asset.optString("digest", "");
                            String candidate = asset.optString("browser_download_url", "");
                            if (name.matches("PingBox-.+-release\\.apk")
                                    && digest.matches("sha256:[0-9a-fA-F]{64}")
                                    && isTrustedReleaseUrl(candidate)) {
                                downloadUrl = candidate;
                                break;
                            }
                        }
                    }
                    PackageInfo installed = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
                    long localVersionCode = Build.VERSION.SDK_INT >= 28
                            ? installed.getLongVersionCode() : installed.versionCode;
                    final int checkedVersion = remoteVersionCode;
                    final String checkedName = remoteVersionName;
                    final String checkedUrl = downloadUrl;
                    main.post(() -> {
                        checking = false;
                        if (activity.isFinishing()) return;
                        if (checkedVersion > localVersionCode && checkedUrl != null) {
                            showAvailable(checkedName, checkedUrl);
                        } else if (userInitiated) {
                            new AlertDialog.Builder(activity)
                                    .setTitle("PingBox is up to date")
                                    .setMessage("You already have the latest official release installed.")
                                    .setPositiveButton("OK", null)
                                    .show();
                        }
                    });
                } finally {
                    connection.disconnect();
                }
            } catch (Exception error) {
                Log.w(TAG, "Update check failed", error);
                main.post(() -> {
                    checking = false;
                    if (!userInitiated || activity.isFinishing()) return;
                    new AlertDialog.Builder(activity)
                            .setTitle("Can't check for updates")
                            .setMessage("Please check your internet connection and try again.")
                            .setPositiveButton("OK", null)
                            .show();
                });
            }
        });
    }

    private void showAvailable(String version, String downloadUrl) {
        if (activity.isFinishing()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage("PingBox " + version + " is available. The official APK will open in your browser. Android will handle the installation and ask you to confirm it.")
                .setNegativeButton("Later", null)
                .setPositiveButton("Download update", (dialog, which) -> openOfficialDownload(downloadUrl))
                .show();
    }

    private void openOfficialDownload(String value) {
        if (!isTrustedReleaseUrl(value)) {
            Log.e(TAG, "Blocked an untrusted release download URL");
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(value));
            activity.startActivity(intent);
        } catch (Exception error) {
            Log.e(TAG, "Unable to open official APK download", error);
            new AlertDialog.Builder(activity)
                    .setTitle("Unable to open download")
                    .setMessage("Open the official PingBox releases page in your browser and download the latest release APK.")
                    .setPositiveButton("Open releases", (dialog, which) ->
                            activity.startActivity(new Intent(Intent.ACTION_VIEW,
                                    Uri.parse("https://github.com/DEVcedced/PingBox/releases/latest"))))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private static boolean isTrustedReleaseUrl(String value) {
        try {
            java.net.URI uri = new java.net.URI(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getUserInfo() == null
                    && "github.com".equalsIgnoreCase(uri.getHost())
                    && uri.getPath() != null
                    && uri.getPath().startsWith("/DEVcedced/PingBox/releases/download/");
        } catch (Exception error) {
            return false;
        }
    }

    private static int parseInt(String source, String key, int fallback) {
        try {
            int start = source.indexOf(key);
            if (start < 0) return fallback;
            start += key.length();
            int end = source.indexOf('\\n', start);
            return Integer.parseInt(source.substring(start, end < 0 ? source.length() : end).trim());
        } catch (Exception error) {
            return fallback;
        }
    }

    private static String parseString(String source, String key, String fallback) {
        int start = source.indexOf(key);
        if (start < 0) return fallback;
        start += key.length();
        int end = source.indexOf('\\n', start);
        String value = source.substring(start, end < 0 ? source.length() : end).trim();
        return value.isEmpty() ? fallback : value;
    }
}