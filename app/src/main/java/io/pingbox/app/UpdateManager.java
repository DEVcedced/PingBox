package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Checks official PingBox releases, downloads and verifies the exact release APK,
 * then delegates installation to Android's system package installer.
 * This class never installs an APK silently or bypasses Android's confirmation UI.
 */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API = "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private static final String RELEASE_DOWNLOAD_BASE = "https://github.com/DEVcedced/PingBox/releases/download/";
    private static final String APP_PACKAGE = "io.pingbox.app";
    private static final String FILE_PROVIDER_AUTHORITY = APP_PACKAGE + ".fileprovider";
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;
    private static final long AUTO_CHECK_INTERVAL_MS = 10L * 60L * 1000L;

    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile AtomicBoolean activeDownloadCancellation;

    private volatile boolean checking;
    private volatile boolean pendingUserInitiated;
    private volatile long lastSuccessfulCheckAt;
    private volatile boolean closed;
    private volatile boolean downloadInProgress;
    private volatile HttpURLConnection activeDownloadConnection;
    private volatile File verifiedApk;
    private volatile boolean waitingForInstallPermission;

    private AlertDialog downloadDialog;
    private ProgressBar downloadProgress;
    private TextView downloadStatus;
    private TextView downloadDetail;

    public UpdateManager(Activity activity) { this.activity = activity; }

    public void close() {
        closed = true;
        AtomicBoolean cancellation = activeDownloadCancellation;
        if (cancellation != null) cancellation.set(true);
        HttpURLConnection connection = activeDownloadConnection;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
        dismissDownloadDialog();
    }

    /** Called by MainActivity after returning from Android's per-app install-source settings. */
    public void onResume() {
        if (!waitingForInstallPermission || unavailable()) return;
        waitingForInstallPermission = false;
        File apk = verifiedApk;
        if (apk == null || !apk.isFile()) {
            showInstallError("The verified update file is no longer available. Check for updates and download it again.");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.getPackageManager().canRequestPackageInstalls()) {
            launchSystemInstaller(apk);
        } else {
            new AlertDialog.Builder(activity)
                .setTitle("Install permission not enabled")
                .setMessage("Android did not enable installation permission for PingBox. You can enable it in Settings and then retry the update.")
                .setPositiveButton("Open settings", (dialog, which) -> openInstallPermissionSettings())
                .setNegativeButton("Not now", null)
                .show();
        }
    }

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
            try (InputStream in = connection.getInputStream()) {
                body = readBounded(in, MAX_RESPONSE_BYTES);
            }
            JSONObject release = new JSONObject(new String(body, StandardCharsets.UTF_8));
            if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)) throw new IOException("Latest release is not stable");
            String tag = release.optString("tag_name", "");
            if (!tag.matches("pingbox-build-[1-9][0-9]{0,8}")) throw new IOException("Invalid official release tag");
            long build = Long.parseLong(tag.substring("pingbox-build-".length()));
            long remoteCode = Long.parseLong(requiredLine(release.optString("body", ""), "versionCode="));
            String remoteName = requiredLine(release.optString("body", ""), "versionName=");
            if (remoteCode != 100L + build || !remoteName.equals("1.0." + build + "-release")) {
                throw new IOException("Release version metadata mismatch");
            }
            ReleaseAsset asset = findVerifiedAsset(release, tag, remoteName);
            boolean available = remoteCode > localCode;
            lastSuccessfulCheckAt = System.currentTimeMillis();
            main.post(() -> {
                boolean showResult = finishCheck();
                if (unavailable()) return;
                if (available) showAvailable(remoteName, remoteCode, asset);
                else if (showResult) showUpToDate();
            });
        } catch (Exception error) {
            Log.w(TAG, "Official release check failed", error);
            main.post(() -> {
                boolean showResult = finishCheck();
                if (showResult) showError(true);
            });
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void showUpToDate() {
        if (unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("PingBox is up to date")
            .setMessage("You already have the latest official release installed.")
            .setPositiveButton("OK", null).show();
    }

    private void showAvailable(String version, long versionCode, ReleaseAsset asset) {
        if (unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("Update available")
            .setMessage("PingBox " + version + " is ready. Download the official APK directly inside PingBox. The file will be checked against the release SHA-256 and the installed signing certificate before Android's system installer opens.")
            .setNegativeButton("Later", null)
            .setPositiveButton("Download & install", (dialog, which) -> startDownload(version, versionCode, asset))
            .show();
    }

    private void startDownload(String version, long versionCode, ReleaseAsset asset) {
        if (unavailable() || downloadInProgress) return;
        final AtomicBoolean cancellation = new AtomicBoolean(false);
        activeDownloadCancellation = cancellation;
        downloadInProgress = true;
        showDownloadProgress(version);
        try {
            worker.execute(() -> performDownload(version, versionCode, asset, cancellation));
        } catch (RuntimeException error) {
            if (activeDownloadCancellation == cancellation) activeDownloadCancellation = null;
            downloadInProgress = false;
            dismissDownloadDialog();
            showDownloadError("PingBox could not start the update download. Please try again.");
        }
    }

    private void showDownloadProgress(String version) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        layout.setPadding(pad, dp(8), pad, dp(8));

        downloadStatus = new TextView(activity);
        downloadStatus.setText("Connecting to the official PingBox release…");
        downloadStatus.setTextSize(14);
        downloadStatus.setTextColor(0xff263326);
        layout.addView(downloadStatus, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        downloadProgress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        downloadProgress.setMax(100);
        downloadProgress.setIndeterminate(true);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12));
        progressParams.topMargin = dp(16);
        layout.addView(downloadProgress, progressParams);

        downloadDetail = new TextView(activity);
        downloadDetail.setText("Preparing secure download…");
        downloadDetail.setTextSize(12);
        downloadDetail.setTextColor(0xff607060);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.topMargin = dp(10);
        layout.addView(downloadDetail, detailParams);

        downloadDialog = new AlertDialog.Builder(activity)
            .setTitle("Downloading PingBox " + version)
            .setView(layout)
            .setNegativeButton("Cancel", (dialog, which) -> cancelActiveDownload())
            .create();
        downloadDialog.setCancelable(false);
        downloadDialog.show();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private void updateProgress(long downloaded, long total) {
        final int percent = total > 0 ? (int) Math.min(100L, (downloaded * 100L) / total) : 0;
        final String detail = formatBytes(downloaded) + " of " + formatBytes(total);
        main.post(() -> {
            if (unavailable() || downloadDialog == null || !downloadDialog.isShowing()) return;
            if (downloadProgress != null) {
                downloadProgress.setIndeterminate(false);
                downloadProgress.setProgress(percent);
            }
            if (downloadStatus != null) downloadStatus.setText("Downloading official APK… " + percent + "%");
            if (downloadDetail != null) downloadDetail.setText(detail);
        });
    }

    private static String formatBytes(long value) {
        if (value < 1024L) return value + " B";
        if (value < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", value / 1024.0);
        return String.format(Locale.US, "%.2f MB", value / (1024.0 * 1024.0));
    }

    private void performDownload(String version, long versionCode, ReleaseAsset asset, AtomicBoolean cancellation) {
        File partial = null;
        try {
            File directory = new File(activity.getFilesDir(), "updates");
            if (!directory.exists() && !directory.mkdirs()) throw new IOException("Unable to create the private update directory");
            partial = new File(directory, "pingbox-update.apk.part");
            if (partial.exists() && !partial.delete()) throw new IOException("Unable to clear the previous partial update");

            HttpURLConnection connection = openTrustedDownload(asset.url);
            activeDownloadConnection = connection;
            long responseLength = connection.getContentLengthLong();
            if (responseLength > 0 && responseLength != asset.size) throw new IOException("APK response size did not match release metadata");

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long downloaded = 0L;
            long lastUiUpdate = 0L;
            try (InputStream in = new BufferedInputStream(connection.getInputStream());
                 FileOutputStream out = new FileOutputStream(partial)) {
                byte[] buffer = new byte[16 * 1024];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (cancellation.get() || closed) throw new IOException("Download cancelled");
                    downloaded += count;
                    if (downloaded > asset.size || downloaded > MAX_APK_BYTES) throw new IOException("Downloaded APK exceeded the expected size");
                    out.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                    long now = System.currentTimeMillis();
                    if (now - lastUiUpdate >= 120L || downloaded == asset.size) {
                        updateProgress(downloaded, asset.size);
                        lastUiUpdate = now;
                    }
                }
                out.getFD().sync();
            } finally {
                connection.disconnect();
                activeDownloadConnection = null;
            }

            if (cancellation.get() || closed) throw new IOException("Download cancelled");
            if (downloaded != asset.size) throw new IOException("Downloaded APK size did not match the official release");
            String actualHash = toHex(digest.digest());
            if (!actualHash.equals(asset.sha256)) throw new IOException("Downloaded APK SHA-256 did not match the official release");
            verifyDownloadedApk(partial, version, versionCode);

            File ready = new File(directory, "PingBox-" + version + ".apk");
            if (ready.exists() && !ready.delete()) throw new IOException("Unable to replace the previous update file");
            if (!partial.renameTo(ready)) throw new IOException("Unable to finalize the verified update file");
            partial = null;
            verifiedApk = ready;
            main.post(() -> showDownloadComplete(version, ready));
        } catch (Exception error) {
            if (partial != null && partial.exists()) partial.delete();
            Log.w(TAG, "Official APK download or verification failed", error);
            if (!cancellation.get() && !closed) {
                main.post(() -> showDownloadError("PingBox could not verify the downloaded update. No installer was opened. Please retry from the official update check."));
            }
        } finally {
            HttpURLConnection connection = activeDownloadConnection;
            if (connection != null) connection.disconnect();
            activeDownloadConnection = null;
            if (activeDownloadCancellation == cancellation) {
                activeDownloadCancellation = null;
                downloadInProgress = false;
            }
        }
    }

    private HttpURLConnection openTrustedDownload(String initialUrl) throws IOException {
        String currentUrl = initialUrl;
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (!isTrustedDownloadUrl(currentUrl)) throw new IOException("Release download redirected to an untrusted host");
            HttpURLConnection connection = (HttpURLConnection) new URL(currentUrl).openConnection();
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(45000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("User-Agent", "PingBox-Android-Updater");
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) return connection;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || redirects == 5) throw new IOException("Official release download redirect was invalid");
                currentUrl = new URL(new URL(currentUrl), location).toString();
                continue;
            }
            connection.disconnect();
            throw new IOException("Official release download returned HTTP " + code);
        }
        throw new IOException("Too many release download redirects");
    }

    private static boolean isTrustedDownloadUrl(String value) {
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getUserInfo() != null || uri.getPort() != -1
                    || uri.getFragment() != null || host == null) return false;
            // GitHub signs its CDN redirects with a query string. Permit that only
            // on the two exact GitHub-owned asset CDN hosts, never on github.com.
            if ("github.com".equalsIgnoreCase(host)) return uri.getQuery() == null;
            return "release-assets.githubusercontent.com".equalsIgnoreCase(host)
                || "objects.githubusercontent.com".equalsIgnoreCase(host);
        } catch (Exception error) { return false; }
    }

    private void verifyDownloadedApk(File apk, String expectedVersion, long expectedCode) throws Exception {
        PackageManager manager = activity.getPackageManager();
        PackageInfo archive;
        PackageInfo installed;
        if (Build.VERSION.SDK_INT >= 33) {
            PackageManager.PackageInfoFlags flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES);
            archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            installed = manager.getPackageInfo(APP_PACKAGE, flags);
        } else if (Build.VERSION.SDK_INT >= 28) {
            archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
            installed = manager.getPackageInfo(APP_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
        } else {
            archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            installed = manager.getPackageInfo(APP_PACKAGE, PackageManager.GET_SIGNATURES);
        }

        if (archive == null || !APP_PACKAGE.equals(archive.packageName)) throw new IOException("Downloaded APK is not the PingBox Android package");
        long actualCode = Build.VERSION.SDK_INT >= 28 ? archive.getLongVersionCode() : archive.versionCode;
        if (actualCode != expectedCode || !expectedVersion.equals(archive.versionName)) {
            throw new IOException("Downloaded APK version does not match the verified release");
        }
        String[] downloadedSigners = signerDigests(archive);
        String[] installedSigners = signerDigests(installed);
        Arrays.sort(downloadedSigners);
        Arrays.sort(installedSigners);
        if (downloadedSigners.length == 0 || !Arrays.equals(downloadedSigners, installedSigners)) {
            throw new IOException("Downloaded APK signing certificate does not match the installed PingBox app");
        }
    }

    private static String[] signerDigests(PackageInfo info) throws Exception {
        Signature[] signatures;
        if (Build.VERSION.SDK_INT >= 28) {
            if (info.signingInfo == null) return new String[0];
            signatures = info.signingInfo.getApkContentsSigners();
        } else {
            signatures = info.signatures;
        }
        if (signatures == null || signatures.length == 0) return new String[0];
        String[] digests = new String[signatures.length];
        for (int i = 0; i < signatures.length; i++) {
            digests[i] = toHex(MessageDigest.getInstance("SHA-256").digest(signatures[i].toByteArray()));
        }
        return digests;
    }

    private void showDownloadComplete(String version, File apk) {
        if (unavailable()) return;
        dismissDownloadDialog();
        new AlertDialog.Builder(activity)
            .setTitle("Update downloaded and verified")
            .setMessage("PingBox " + version + " is ready. The SHA-256, package, version, and signing certificate all match the official release. Android will show its own confirmation before installing.")
            .setNegativeButton("Later", null)
            .setPositiveButton("Continue to install", (dialog, which) -> requestSystemInstall(apk))
            .show();
    }

    private void requestSystemInstall(File apk) {
        if (unavailable() || apk == null || !apk.isFile()) {
            showInstallError("The verified update file is missing. Please download the update again.");
            return;
        }
        verifiedApk = apk;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                .setTitle("Allow PingBox updates")
                .setMessage("Android requires a one-time permission for PingBox to hand the verified APK to the system installer. Android will still ask you to confirm the installation.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open Android settings", (dialog, which) -> openInstallPermissionSettings())
                .show();
            return;
        }
        launchSystemInstaller(apk);
    }

    private void openInstallPermissionSettings() {
        if (unavailable()) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            File apk = verifiedApk;
            if (apk != null) launchSystemInstaller(apk);
            return;
        }
        waitingForInstallPermission = true;
        try {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(settings);
        } catch (Exception error) {
            waitingForInstallPermission = false;
            Log.w(TAG, "Unable to open Android install-source settings", error);
            showInstallError("Android settings could not be opened. You can enable PingBox under Settings > Install unknown apps.");
        }
    }

    private void launchSystemInstaller(File apk) {
        if (unavailable() || apk == null || !apk.isFile()) return;
        try {
            Uri contentUri = FileProvider.getUriForFile(activity, FILE_PROVIDER_AUTHORITY, apk);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(contentUri, "application/vnd.android.package-archive");
            install.setClipData(ClipData.newRawUri("PingBox official update", contentUri));
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(install);
        } catch (Exception error) {
            Log.e(TAG, "Unable to hand verified APK to Android's installer", error);
            showInstallError("Android could not open the system installer. Please try again.");
        }
    }

    private void cancelActiveDownload() {
        AtomicBoolean cancellation = activeDownloadCancellation;
        if (cancellation != null) cancellation.set(true);
        HttpURLConnection connection = activeDownloadConnection;
        if (connection != null) connection.disconnect();
        downloadDialog = null;
        downloadProgress = null;
        downloadStatus = null;
        downloadDetail = null;
    }

    private void dismissDownloadDialog() {
        if (downloadDialog != null) {
            try { if (downloadDialog.isShowing()) downloadDialog.dismiss(); }
            catch (Exception ignored) { }
        }
        downloadDialog = null;
        downloadProgress = null;
        downloadStatus = null;
        downloadDetail = null;
    }

    private void showDownloadError(String message) {
        if (unavailable()) return;
        dismissDownloadDialog();
        new AlertDialog.Builder(activity).setTitle("Update download failed")
            .setMessage(message).setPositiveButton("OK", null).show();
    }

    private void showInstallError(String message) {
        if (unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("Can't install update")
            .setMessage(message).setPositiveButton("OK", null).show();
    }

    private void showError(boolean userInitiated) {
        if (!userInitiated || unavailable()) return;
        new AlertDialog.Builder(activity).setTitle("Can't verify the latest update")
            .setMessage("PingBox could not verify official release information. Please try again later.")
            .setPositiveButton("OK", null).show();
    }

    private boolean unavailable() {
        return closed || activity == null || activity.isFinishing() || activity.isDestroyed();
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        int total = 0;
        while ((count = in.read(buffer)) != -1) {
            total += count;
            if (total > maxBytes) throw new IOException("Release metadata too large");
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    private static String requiredLine(String source, String key) throws IOException {
        String value = null;
        for (String line : source.split("\\r?\\n")) if (line.startsWith(key)) {
            if (value != null) throw new IOException("Duplicate release metadata");
            value = line.substring(key.length()).trim();
        }
        if (value == null || value.isEmpty()) throw new IOException("Missing release metadata");
        return value;
    }

    private static ReleaseAsset findVerifiedAsset(JSONObject release, String tag, String version) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("Release assets missing");
        String name = "PingBox-" + version + ".apk";
        String expectedUrl = RELEASE_DOWNLOAD_BASE + tag + "/" + name;
        ReleaseAsset found = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !name.equals(asset.optString("name", ""))) continue;
            String digest = asset.optString("digest", "");
            if (found != null || !expectedUrl.equals(asset.optString("browser_download_url", ""))
                    || !digest.matches("sha256:[0-9a-f]{64}")
                    || asset.optLong("size", -1) <= 0 || asset.optLong("size", -1) > MAX_APK_BYTES) {
                throw new IOException("Official release APK metadata is invalid");
            }
            found = new ReleaseAsset(expectedUrl, asset.optLong("size"), digest.substring("sha256:".length()));
        }
        if (found == null) throw new IOException("Versioned official APK or SHA-256 digest is missing");
        return found;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) value.append(String.format(Locale.US, "%02x", b & 0xff));
        return value.toString();
    }

    private static final class ReleaseAsset {
        final String url;
        final long size;
        final String sha256;
        ReleaseAsset(String url, long size, String sha256) {
            this.url = url;
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
