package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Checks the official PingBox release metadata.
 *
 * This class intentionally does not download, install, or launch APK
 * installation flows. Updates are user-downloaded from the canonical
 * GitHub release page and installed by Android's system installer.
 */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API =
            "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private static final String RELEASE_PAGE_BASE =
            "https://github.com/DEVcedced/PingBox/releases/tag/";
    private static final String APP_PACKAGE = "io.pingbox.app";
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean checking = false;
    private volatile boolean closed = false;

    public UpdateManager(Activity activity) {
        this.activity = activity;
    }

    public void close() {
        closed = true;
        worker.shutdownNow();
    }

    public void check(boolean userInitiated) {
        if (checking || closed || isActivityUnavailable()) return;
        checking = true;

        try {
            worker.execute(() -> performCheck(userInitiated));
        } catch (RuntimeException error) {
            checking = false;
            Log.w(TAG, "Unable to schedule official release check", error);
            main.post(() -> showCheckError(userInitiated));
        }
    }

    private void performCheck(boolean userInitiated) {
        HttpURLConnection connection = null;
        try {
            PackageInfo installed = activity.getPackageManager()
                    .getPackageInfo(APP_PACKAGE, 0);
            long localVersionCode = Build.VERSION.SDK_INT >= 28
                    ? installed.getLongVersionCode() : installed.versionCode;

            connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            connection.setRequestProperty("User-Agent", "PingBox-Android-Release-Checker");

            int response = connection.getResponseCode();
            if (response != HttpURLConnection.HTTP_OK) {
                throw new IOException("Release service returned HTTP " + response);
            }

            byte[] responseBytes;
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                int total = 0;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_RESPONSE_BYTES) {
                        throw new IOException("Release metadata exceeded the allowed size");
                    }
                    bytes.write(buffer, 0, count);
                }
                responseBytes = bytes.toByteArray();
            }

            JSONObject release = new JSONObject(
                    new String(responseBytes, StandardCharsets.UTF_8));
            if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) {
                throw new IOException("The latest release is not a published stable release");
            }

            String tag = release.optString("tag_name", "");
            if (!tag.matches("pingbox-build-[1-9][0-9]{0,8}")) {
                throw new IOException("The official release tag is invalid");
            }

            long buildNumber = Long.parseLong(tag.substring("pingbox-build-".length()));
            long remoteVersionCode = Long.parseLong(
                    requiredReleaseLine(release.optString("body", ""), "versionCode="));
            String remoteVersionName = requiredReleaseLine(
                    release.optString("body", ""), "versionName=");

            long expectedVersionCode = 100L + buildNumber;
            String expectedVersionName = "1.0." + buildNumber + "-release";
            if (remoteVersionCode != expectedVersionCode
                    || !expectedVersionName.equals(remoteVersionName)) {
                throw new IOException("Release version metadata does not match its tag");
            }

            String releasePage = RELEASE_PAGE_BASE + tag;
            if (!releasePage.equals(release.optString("html_url", ""))
                    || !isTrustedReleasePage(releasePage, tag)) {
                throw new IOException("The official release page URL is invalid");
            }
            verifyVersionedApkAsset(release, tag, remoteVersionName);

            boolean updateAvailable = remoteVersionCode > localVersionCode;
            main.post(() -> {
                checking = false;
                if (isActivityUnavailable()) return;

                if (updateAvailable) {
                    if (userInitiated) {
                        showAvailable(remoteVersionName, releasePage, tag);
                    } else {
                        Toast.makeText(activity,
                                "A PingBox update is available. Open Menu > Check for updates.",
                                Toast.LENGTH_LONG).show();
                    }
                } else if (userInitiated) {
                    new AlertDialog.Builder(activity)
                            .setTitle("PingBox is up to date")
                            .setMessage("You already have the latest official release installed.")
                            .setPositiveButton("OK", null)
                            .show();
                }
            });
        } catch (Exception error) {
            Log.w(TAG, "Official release check failed", error);
            main.post(() -> {
                checking = false;
                showCheckError(userInitiated);
            });
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void showAvailable(String versionName, String releasePage, String tag) {
        if (isActivityUnavailable() || !isTrustedReleasePage(releasePage, tag)) return;

        new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage("PingBox " + versionName
                        + " is available. Open the official GitHub release page to review and download it. "
                        + "Android's system installer will handle the installation; PingBox does not install APKs itself.")
                .setNegativeButton("Later", null)
                .setPositiveButton("Open release page", (dialog, which) ->
                        openReleasePage(releasePage, tag))
                .show();
    }

    private void openReleasePage(String releasePage, String tag) {
        if (isActivityUnavailable() || !isTrustedReleasePage(releasePage, tag)) return;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(releasePage)));
        } catch (Exception error) {
            Log.w(TAG, "Unable to open the official release page", error);
            Toast.makeText(activity,
                    "Android could not open the official PingBox release page.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void showCheckError(boolean userInitiated) {
        if (!userInitiated || isActivityUnavailable()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Can't verify the latest update")
                .setMessage("PingBox could not verify the official release information. Please try again later.")
                .setPositiveButton("OK", null)
                .show();
    }

    private boolean isActivityUnavailable() {
        return closed || activity == null || activity.isFinishing() || activity.isDestroyed();
    }

    private static String requiredReleaseLine(String source, String key) throws IOException {
        String found = null;
        for (String line : source.split("\\r?\\n")) {
            if (!line.startsWith(key)) continue;
            if (found != null) throw new IOException("Release metadata contains duplicate " + key);
            found = line.substring(key.length()).trim();
        }
        if (found == null || found.isEmpty()) {
            throw new IOException("Release metadata is missing " + key);
        }
        return found;
    }

    private static void verifyVersionedApkAsset(
            JSONObject release, String tag, String versionName) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("The release has no asset list");

        String expectedName = "PingBox-" + versionName + ".apk";
        String expectedUrl = "https://github.com/DEVcedced/PingBox/releases/download/"
                + tag + "/" + expectedName;
        boolean found = false;

        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !expectedName.equals(asset.optString("name", ""))) continue;
            if (found) throw new IOException("The release contains duplicate versioned APK assets");

            long size = asset.optLong("size", -1L);
            if (size <= 0L || size > MAX_APK_BYTES
                    || !expectedUrl.equals(asset.optString("browser_download_url", ""))) {
                throw new IOException("The versioned APK asset metadata is invalid");
            }
            found = true;
        }

        if (!found) throw new IOException("The latest release has no versioned APK asset");
    }

    private static boolean isTrustedReleasePage(String value, String tag) {
        if (value == null || tag == null || !tag.matches("pingbox-build-[1-9][0-9]{0,8}")) {
            return false;
        }
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getUserInfo() == null
                    && "github.com".equalsIgnoreCase(uri.getHost())
                    && uri.getPort() == -1
                    && uri.getQuery() == null
                    && uri.getFragment() == null
                    && (RELEASE_PAGE_BASE + tag).equals(uri.toString());
        } catch (Exception error) {
            return false;
        }
    }
}
