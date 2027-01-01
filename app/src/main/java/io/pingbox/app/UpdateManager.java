package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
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

/** Checks official PingBox release metadata; Android handles APK installation. */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API = "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private static final String RELEASE_PAGE_BASE = "https://github.com/DEVcedced/PingBox/releases/tag/";
    private static final String APP_PACKAGE = "io.pingbox.app";
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean checking;
    private volatile boolean closed;

    public UpdateManager(Activity activity) { this.activity = activity; }

    public void close() { closed = true; worker.shutdownNow(); }

    private static final long AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private volatile boolean checking;
    private volatile boolean pendingUserInitiated;
    private volatile long lastSuccessfulCheckAt;
    private volatile boolean closed;

    public UpdateManager(Activity activity) { this.activity = activity; }

    public void close() { closed = true; worker.shutdownNow(); }

    public synchronized void check(boolean userInitiated) {
        if (closed || unavailable()) return;
        if (!userInitiated && lastSuccessfulCheckAt > 0
                && System.currentTimeMillis() - lastSuccessfulCheckAt < AUTO_CHECK_INTERVAL_MS) return;
        if (checking) {
            if (userInitiated) pendingUserInitiated = true;
            return;
        }
        checking = true;
        pendingUserInitiated = userInitiated;
        try { worker.execute(this::performCheck); }
        catch (RuntimeException error) {
            boolean showResult = pendingUserInitiated;
            checking = false;
            pendingUserInitiated = false;
            Log.w(TAG, "Unable to schedule release check", error);
            main.post(() -> showError(showResult));
        }
    }

    private synchronized boolean finishCheck() {
        boolean showResult = pendingUserInitiated;
        pendingUserInitiated = false;
        checking = false;
        return showResult;
    }

    private void performCheck() {
        HttpURLConnection connection = null;
        try {
            PackageInfo installed = activity.getPackageManager().getPackageInfo(APP_PACKAGE, 0);
            long localCode = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
            connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("Pragma", "no-cache");
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            connection.setRequestProperty("User-Agent", "PingBox-Android-Release-Checker");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IOException("Release API returned an unexpected status");
            byte[] body;
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int n; int total = 0;
                while ((n = in.read(buffer)) != -1) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) throw new IOException("Release metadata too large");
                    out.write(buffer, 0, n);
                }
                body = out.toByteArray();
            }
            JSONObject release = new JSONObject(new String(body, StandardCharsets.UTF_8));
            if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) throw new IOException("Latest release is not stable");
            String tag = release.optString("tag_name", "");
            if (!tag.matches("pingbox-build-[1-9][0-9]{0,8}")) throw new IOException("Invalid official release tag");
            long build = Long.parseLong(tag.substring("pingbox-build-".length()));
            long remoteCode = Long.parseLong(requiredLine(release.optString("body", ""), "versionCode="));
            String remoteName = requiredLine(release.optString("body", ""), "versionName=");
            if (remoteCode != 100L + build || !remoteName.equals("1.0." + build + "-release")) throw new IOException("Release version metadata mismatch");
            String page = RELEASE_PAGE_BASE + tag;
            if (!page.equals(release.optString("html_url", "")) || !trustedPage(page, tag)) throw new IOException("Untrusted release page");
            verifyAsset(release, tag, remoteName);
            boolean available = remoteCode > localCode;
            lastSuccessfulCheckAt = System.currentTimeMillis();
            main.post(() -> {
                boolean showResult = finishCheck();
                if (unavailable()) return;
                if (available) {
                    showAvailable(remoteName, page, tag);
                } else if (showResult) {
                    showUpToDate();
                }
            });
        } catch (Exception error) {
            Log.w(TAG, "Official release check failed", error);
            main.post(() -> {
                boolean showResult = finishCheck();
                if (showResult) showError(true);
            });
        } finally { if (connection != null) connection.disconnect(); }
    }

    private void showUpToDate() {
        if (unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("PingBox is up to date")
            .setMessage("You already have the latest official release installed.")
            .setPositiveButton("OK", null).show();
    }

    private void showAvailable(String version, String page, String tag) {
        if (unavailable() || !trustedPage(page, tag)) return;
        new AlertDialog.Builder(activity).setTitle("Update available")
            .setMessage("PingBox " + version + " is available. Open the official GitHub release page to review and download it. Android's system installer handles installation; PingBox does not install APKs itself.")
            .setNegativeButton("Later", null)
            .setPositiveButton("Open release page", (dialog, which) -> openReleasePage(page, tag)).show();
    }

    private void openReleasePage(String page, String tag) {
        if (unavailable() || !trustedPage(page, tag)) return;
        try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page))); }
        catch (Exception error) {
            Log.w(TAG, "Unable to open release page", error);
            Toast.makeText(activity, "Android could not open the official release page.", Toast.LENGTH_LONG).show();
        }
    }

    private void showError(boolean userInitiated) {
        if (!userInitiated || unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("Can't verify the latest update")
            .setMessage("PingBox could not verify official release information. Please try again later.")
            .setPositiveButton("OK", null).show();
    }

    private boolean unavailable() { return closed || activity == null || activity.isFinishing() || activity.isDestroyed(); }

    private static String requiredLine(String source, String key) throws IOException {
        String value = null;
        for (String line : source.split("\\r?\\n")) if (line.startsWith(key)) {
            if (value != null) throw new IOException("Duplicate release metadata");
            value = line.substring(key.length()).trim();
        }
        if (value == null || value.isEmpty()) throw new IOException("Missing release metadata");
        return value;
    }

    private static void verifyAsset(JSONObject release, String tag, String version) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("Release assets missing");
        String name = "PingBox-" + version + ".apk";
        String url = "https://github.com/DEVcedced/PingBox/releases/download/" + tag + "/" + name;
        boolean found = false;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !name.equals(asset.optString("name", ""))) continue;
            if (found || asset.optLong("size", -1) <= 0 || !url.equals(asset.optString("browser_download_url", ""))) throw new IOException("Invalid release APK asset");
            found = true;
        }
        if (!found) throw new IOException("Versioned official APK is missing");
    }

    private static boolean trustedPage(String value, String tag) {
        if (value == null || tag == null || !tag.matches("pingbox-build-[1-9][0-9]{0,8}")) return false;
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                && "github.com".equalsIgnoreCase(uri.getHost()) && uri.getPort() == -1
                && uri.getQuery() == null && uri.getFragment() == null
                && (RELEASE_PAGE_BASE + tag).equals(uri.toString());
        } catch (Exception error) { return false; }
    }
}
