package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Checks the official GitHub release feed.
 *
 * The updater validates the release identity and asset metadata before opening
 * the official APK URL. Downloading and installation remain browser/system
 * installer operations; Android enforces the installed package's signing
 * identity when applying an update.
 */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API =
            "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private static final String OFFICIAL_SIGNER_SHA256 =
            "bd6c8a2acd6ddc8147ca7c7ef911890f46ac17235693f66e2e8ad8efc74ea7e4";
    private static final String RELEASE_DOWNLOAD_BASE =
            "https://github.com/DEVcedced/PingBox/releases/download/";
    private static final int MAX_RELEASE_RESPONSE_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;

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

    public void close() {
        checking = false;
        worker.shutdownNow();
    }

    public void check(boolean userInitiated) {
        if (checking || isActivityUnavailable()) return;
        checking = true;

        try {
            worker.execute(() -> performCheck(userInitiated));
        } catch (RuntimeException error) {
            checking = false;
            Log.w(TAG, "Unable to schedule update check", error);
            showCheckError(userInitiated);
        }
    }

    private void performCheck(boolean userInitiated) {
        HttpURLConnection connection = null;
        try {
            int packageFlags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
            PackageInfo installed = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), packageFlags);
            if (!hasOfficialSigner(installed)) {
                main.post(() -> {
                    checking = false;
                    if (!userInitiated || isActivityUnavailable()) return;
                    new AlertDialog.Builder(activity)
                            .setTitle("Official updater unavailable")
                            .setMessage("This installation does not use PingBox's official release signing certificate. For safety, automatic updates are disabled for this build.")
                            .setPositiveButton("OK", null)
                            .show();
                });
                return;
            }

            connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            connection.setRequestProperty("User-Agent", "PingBox-Android-Updater");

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
                    if (total > MAX_RELEASE_RESPONSE_BYTES) {
                        throw new IOException("Release metadata exceeded the allowed response size");
                    }
                    bytes.write(buffer, 0, count);
                }
                responseBytes = bytes.toByteArray();
            }

            JSONObject release = new JSONObject(new String(responseBytes, "UTF-8"));
            if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) {
                throw new IOException("The latest release is not a published stable release");
            }

            String tag = release.optString("tag_name", "");
            if (!tag.matches("pingbox-build-[1-9][0-9]{0,8}")) {
                throw new IOException("The latest release tag is invalid");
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

            long localVersionCode = Build.VERSION.SDK_INT >= 28
                    ? installed.getLongVersionCode() : installed.versionCode;

            String downloadUrl = null;
            if (remoteVersionCode > localVersionCode) {
                downloadUrl = findOfficialReleaseAsset(release, tag, remoteVersionName);
                if (downloadUrl == null) {
                    throw new IOException("The newer official release has no verified APK asset");
                }
            }

            final long checkedVersion = remoteVersionCode;
            final String checkedName = remoteVersionName;
            final String checkedUrl = downloadUrl;
            main.post(() -> {
                checking = false;
                if (isActivityUnavailable()) return;

                if (checkedVersion > localVersionCode) {
                    showAvailable(checkedName, checkedUrl);
                } else if (userInitiated) {
                    new AlertDialog.Builder(activity)
                            .setTitle("PingBox is up to date")
                            .setMessage("You already have the latest official release installed.")
                            .setPositiveButton("OK", null)
                            .show();
                }
            });
        } catch (Exception error) {
            Log.w(TAG, "Update check failed", error);
            main.post(() -> {
                checking = false;
                showCheckError(userInitiated);
            });
        } finally {
            if (connection != null) connection.disconnect();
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

    private void showAvailable(String version, String downloadUrl) {
        if (isActivityUnavailable() || !isTrustedReleaseUrl(downloadUrl)) return;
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
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(value)));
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

    private static boolean hasOfficialSigner(PackageInfo packageInfo) throws Exception {
        if (!"io.pingbox.app".equals(packageInfo.packageName)) return false;

        Signature[] signers;
        if (Build.VERSION.SDK_INT >= 28) {
            if (packageInfo.signingInfo == null) return false;
            signers = packageInfo.signingInfo.getApkContentsSigners();
        } else {
            signers = packageInfo.signatures;
        }

        // PingBox release builds use one stable signer. Refuse unknown or
        // multi-signer identities rather than offering an update Android rejects.
        if (signers == null || signers.length != 1) return false;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
        return OFFICIAL_SIGNER_SHA256.equals(toLowerHex(digest));
    }

    private static String toLowerHex(byte[] bytes) {
        final char[] hex = "0123456789abcdef".toCharArray();
        char[] output = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            output[i * 2] = hex[value >>> 4];
            output[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(output);
    }

    private static String findOfficialReleaseAsset(
            JSONObject release, String tag, String versionName) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("The release has no APK asset list");

        String expectedName = "PingBox-" + versionName + ".apk";
        String expectedUrl = RELEASE_DOWNLOAD_BASE + tag + "/" + expectedName;
        String foundUrl = null;

        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !expectedName.equals(asset.optString("name", ""))) continue;

            if (foundUrl != null) {
                throw new IOException("The release contains duplicate versioned APK assets");
            }

            String contentType = asset.optString("content_type", "");
            String digest = asset.optString("digest", "");
            long size = asset.optLong("size", -1L);
            String candidate = asset.optString("browser_download_url", "");

            if (!"application/vnd.android.package-archive".equals(contentType)
                    || !digest.matches("sha256:[0-9a-fA-F]{64}")
                    || size <= 0L || size > MAX_APK_BYTES
                    || !expectedUrl.equals(candidate)
                    || !isTrustedReleaseUrl(candidate)) {
                throw new IOException("The versioned APK asset metadata is invalid");
            }

            // GitHub supplies this SHA-256 digest as release metadata. This
            // browser-based flow does not download the APK bytes to compare it.
            // The Android package installer still enforces signer continuity
            // when the package is installed over an existing PingBox app.
            foundUrl = candidate;
        }
        return foundUrl;
    }

    private static String requiredReleaseLine(String source, String key) throws IOException {
        String found = null;
        String[] lines = source.split("\\r?\\n");
        for (String line : lines) {
            if (!line.startsWith(key)) continue;
            if (found != null) throw new IOException("Duplicate release metadata key: " + key);
            found = line.substring(key.length()).trim();
        }
        if (found == null || found.isEmpty()) {
            throw new IOException("Missing release metadata key: " + key);
        }
        return found;
    }

    private static boolean isTrustedReleaseUrl(String value) {
        if (value == null || value.isEmpty()) return false;
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getUserInfo() == null
                    && "github.com".equalsIgnoreCase(uri.getHost())
                    && uri.getPort() == -1
                    && uri.getQuery() == null
                    && uri.getFragment() == null
                    && uri.getPath() != null
                    && uri.getPath().matches(
                            "/DEVcedced/PingBox/releases/download/pingbox-build-[1-9][0-9]{0,8}/PingBox-1\\.0\\.[1-9][0-9]{0,8}-release\\.apk");
        } catch (Exception error) {
            return false;
        }
    }

    private boolean isActivityUnavailable() {
        return activity.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed());
    }
}
