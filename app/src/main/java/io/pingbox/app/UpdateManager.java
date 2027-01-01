package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Secure, in-app updater for official PingBox release APKs.
 *
 * The APK is downloaded into private app storage, checked against the
 * GitHub release SHA-256 digest, and parsed to verify package, version,
 * and signing certificate before it is copied into an Android installer
 * session. Android still requires the user to confirm the installation.
 */
public final class UpdateManager {
    private static final String TAG = "PingBox-Updater";
    private static final String RELEASE_API =
            "https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private static final String RELEASE_DOWNLOAD_BASE =
            "https://github.com/DEVcedced/PingBox/releases/download/";
    private static final String OFFICIAL_SIGNER_SHA256 =
            "bd6c8a2acd6ddc8147ca7c7ef911890f46ac17235693f66e2e8ad8efc74ea7e4";
    private static final String APP_PACKAGE = "io.pingbox.app";
    private static final int MAX_RELEASE_RESPONSE_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean checking = false;
    private volatile boolean downloading = false;
    private volatile boolean installing = false;
    private volatile boolean cancelDownload = false;
    private volatile HttpURLConnection activeDownloadConnection;
    private volatile VerifiedApk verifiedApk;
    private volatile boolean waitingForInstallSettings = false;

    private AlertDialog downloadDialog;
    private ProgressBar downloadProgress;
    private TextView downloadProgressText;

    public UpdateManager(Activity activity) {
        this.activity = activity;
    }

    public void onHostResume() {
        if (waitingForInstallSettings && verifiedApk != null) {
            waitingForInstallSettings = false;
            if (canInstallPackages()) {
                installVerifiedApk();
            } else {
                showInstallPermissionStillMissing();
            }
        }
    }

    public void close() {
        cancelDownload = true;
        HttpURLConnection connection = activeDownloadConnection;
        if (connection != null) connection.disconnect();
        worker.shutdownNow();
        main.post(() -> {
            if (downloadDialog != null) {
                downloadDialog.dismiss();
                downloadDialog = null;
            }
        });
    }

    public void check(boolean userInitiated) {
        if (checking || downloading || installing || isActivityUnavailable()) return;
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
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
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

            ReleaseAsset asset = null;
            if (remoteVersionCode > localVersionCode) {
                asset = findOfficialReleaseAsset(release, tag, remoteVersionName);
                if (asset == null) {
                    throw new IOException("The newer official release has no verified APK asset");
                }
            }

            final long checkedVersion = remoteVersionCode;
            final String checkedName = remoteVersionName;
            final ReleaseAsset checkedAsset = asset;
            main.post(() -> {
                checking = false;
                if (isActivityUnavailable()) return;

                if (checkedVersion > localVersionCode && checkedAsset != null) {
                    showAvailable(checkedName, checkedVersion, checkedAsset);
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

    private void showAvailable(String version, long versionCode, ReleaseAsset asset) {
        if (isActivityUnavailable() || !isTrustedReleaseUrl(asset.url)) return;
        new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage("PingBox " + version + " is available (" + formatBytes(asset.size)
                        + "). PingBox will download it here, verify its checksum and signing certificate, then ask Android to install it.")
                .setNegativeButton("Later", null)
                .setPositiveButton("Download & verify", (dialog, which) ->
                        startDownload(asset, version, versionCode))
                .show();
    }

    private void startDownload(ReleaseAsset asset, String versionName, long versionCode) {
        if (downloading || isActivityUnavailable()) return;
        downloading = true;
        cancelDownload = false;
        showDownloadProgress(asset.size);

        try {
            worker.execute(() -> performDownload(asset, versionName, versionCode));
        } catch (RuntimeException error) {
            downloading = false;
            dismissDownloadProgress();
            showDownloadError("The download could not be started. Please try again.");
            Log.w(TAG, "Unable to schedule APK download", error);
        }
    }

    private void showDownloadProgress(long totalBytes) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        downloadProgressText = new TextView(activity);
        downloadProgressText.setText("Preparing secure download…");
        downloadProgressText.setTextSize(14);
        layout.addView(downloadProgressText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        downloadProgress = new ProgressBar(activity, null,
                android.R.attr.progressBarStyleHorizontal);
        downloadProgress.setMax(1000);
        downloadProgress.setProgress(0);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progressParams.topMargin = (int) (14 * activity.getResources().getDisplayMetrics().density);
        layout.addView(downloadProgress, progressParams);

        downloadDialog = new AlertDialog.Builder(activity)
                .setTitle("Downloading PingBox update")
                .setView(layout)
                .setNegativeButton("Pause", (dialog, which) -> cancelActiveDownload())
                .create();
        downloadDialog.setCanceledOnTouchOutside(false);
        downloadDialog.setOnCancelListener(dialog -> cancelActiveDownload());
        downloadDialog.show();
    }

    private void publishDownloadProgress(long downloaded, long total) {
        final int progress = total > 0
                ? (int) Math.min(1000L, (downloaded * 1000L) / total) : 0;
        final String message = formatBytes(downloaded) + " of " + formatBytes(total);
        main.post(() -> {
            if (downloadDialog == null || !downloadDialog.isShowing()) return;
            if (downloadProgress != null) downloadProgress.setProgress(progress);
            if (downloadProgressText != null) downloadProgressText.setText(message);
        });
    }

    private void cancelActiveDownload() {
        cancelDownload = true;
        HttpURLConnection connection = activeDownloadConnection;
        if (connection != null) connection.disconnect();
    }

    private void performDownload(ReleaseAsset asset, String versionName, long versionCode) {
        File updateDirectory = new File(activity.getNoBackupFilesDir(), "updates");
        File partial = new File(updateDirectory,
                "pingbox-update-" + versionCode + ".apk.part");
        File completed = new File(updateDirectory,
                "pingbox-update-" + versionCode + ".apk");
        File resumeMetadata = getResumeMetadataFile(partial);
        File verifiedMetadata = getVerifiedMetadataFile(completed);
        HttpURLConnection connection = null;
        boolean preservePartialOnFailure = true;

        try {
            if (asset.size <= 0L || asset.size > MAX_APK_BYTES) {
                throw new IOException("The official APK size is outside the allowed limit");
            }
            if (!updateDirectory.isDirectory() && !updateDirectory.mkdirs()) {
                throw new IOException("Could not prepare private update storage");
            }

            VerifiedApk stored = restoreVerifiedApk(
                    completed, verifiedMetadata, asset, versionName, versionCode);
            if (stored != null) {
                verifiedApk = stored;
                preservePartialOnFailure = false;
                postVerifiedDownloadReady();
                return;
            }

            ResumeState resume = readResumeState(partial, resumeMetadata, asset);
            long offset = resume == null ? 0L : resume.durableLength;
            if (resume == null) {
                discardPartial(partial, resumeMetadata);
            }

            // A previous attempt may have received every byte before the connection
            // failed. Verify that complete file locally before making another request.
            if (resume != null && offset == asset.size) {
                preservePartialOnFailure = false;
                verifyApkFile(partial, versionName, versionCode, asset.sha256);
                VerifiedApk verified = promoteVerifiedPartial(
                        partial, completed, resumeMetadata, verifiedMetadata,
                        asset, versionName, versionCode);
                verifiedApk = verified;
                postVerifiedDownloadReady();
                return;
            }

            if (offset < 0L || offset >= asset.size) {
                discardPartial(partial, resumeMetadata);
                resume = null;
                offset = 0L;
            }

            boolean append = false;
            boolean responseReady = false;
            for (int attempt = 0; attempt < 2; attempt++) {
                URL url = new URL(asset.url);
                connection = (HttpURLConnection) url.openConnection();
                activeDownloadConnection = connection;
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("Accept", "application/octet-stream");
                connection.setRequestProperty("User-Agent", "PingBox-Android-Updater");

                if (offset > 0L && resume != null) {
                    connection.setRequestProperty("Range", "bytes=" + offset + "-");
                    connection.setRequestProperty("If-Range", resume.etag);
                }

                int response = connection.getResponseCode();
                if (!isTrustedFinalDownloadUrl(connection.getURL())) {
                    throw new IOException("The official download redirected to an untrusted host");
                }

                if (offset > 0L && response == 416) {
                    connection.disconnect();
                    activeDownloadConnection = null;
                    connection = null;
                    discardPartial(partial, resumeMetadata);
                    offset = 0L;
                    resume = null;
                    if (attempt == 0) continue;
                    preservePartialOnFailure = false;
                    throw new IOException("The saved download range was rejected by the release server");
                }

                if (response == HttpURLConnection.HTTP_PARTIAL && offset > 0L) {
                    String responseEtag = getStrongEtag(connection);
                    boolean validRange = isValidContentRange(
                            connection.getHeaderField("Content-Range"), offset, asset.size);
                    if (resume == null || !resume.etag.equals(responseEtag) || !validRange) {
                        connection.disconnect();
                        activeDownloadConnection = null;
                        connection = null;
                        discardPartial(partial, resumeMetadata);
                        offset = 0L;
                        resume = null;
                        if (attempt == 0) continue;
                        preservePartialOnFailure = false;
                        throw new IOException("The release server could not validate the saved download range");
                    }
                    append = true;
                } else if (response == HttpURLConnection.HTTP_OK) {
                    // A server may ignore Range or reject If-Range by returning the
                    // complete representation. Never append that full response.
                    if (offset > 0L) {
                        discardPartial(partial, resumeMetadata);
                        offset = 0L;
                        resume = null;
                    }
                    append = false;
                    String etag = getStrongEtag(connection);
                    if (etag != null) {
                        saveResumeState(resumeMetadata, asset, etag, 0L);
                    } else {
                        resumeMetadata.delete();
                    }
                } else {
                    throw new IOException("The official download returned HTTP " + response);
                }

                long expectedResponseLength = asset.size - offset;
                long responseLength = connection.getContentLength();
                if (responseLength > 0L && responseLength != expectedResponseLength) {
                    preservePartialOnFailure = false;
                    throw new IOException("The official download length does not match release metadata");
                }
                if (append && partial.length() != offset) {
                    preservePartialOnFailure = false;
                    throw new IOException("The saved partial APK changed before it could be resumed");
                }

                responseReady = true;
                break;
            }

            if (!responseReady || connection == null) {
                throw new IOException("The official download could not be started safely");
            }

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (append) {
                try (InputStream existing = new FileInputStream(partial)) {
                    byte[] prefixBuffer = new byte[32 * 1024];
                    int count;
                    long hashed = 0L;
                    while ((count = existing.read(prefixBuffer)) != -1) {
                        hashed += count;
                        if (hashed > offset) {
                            preservePartialOnFailure = false;
                            throw new IOException("The saved partial APK changed while resuming");
                        }
                        digest.update(prefixBuffer, 0, count);
                    }
                    if (hashed != offset) {
                        preservePartialOnFailure = false;
                        throw new IOException("The saved partial APK is incomplete or unavailable");
                    }
                }
            }

            long downloaded = offset;
            publishDownloadProgress(downloaded, asset.size);
            long lastSynced = downloaded;

            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(partial, append)) {
                byte[] buffer = new byte[32 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (cancelDownload || Thread.currentThread().isInterrupted()) {
                        throw new DownloadCancelledException();
                    }
                    downloaded += count;
                    if (downloaded > asset.size || downloaded > MAX_APK_BYTES) {
                        preservePartialOnFailure = false;
                        throw new IOException("The downloaded APK exceeded its declared size");
                    }
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);

                    // Make progress durable periodically so a process death can
                    // resume from the last safely flushed prefix.
                    if (downloaded - lastSynced >= 1024L * 1024L) {
                        output.getFD().sync();
                        lastSynced = downloaded;
                        saveResumeState(resumeMetadata, asset,
                                getStrongEtag(connection), lastSynced);
                    }

                    publishDownloadProgress(downloaded, asset.size);
                }
                output.getFD().sync();
                String finalEtag = getStrongEtag(connection);
                if (finalEtag != null) {
                    saveResumeState(resumeMetadata, asset, finalEtag, downloaded);
                } else {
                    resumeMetadata.delete();
                }
            }

            if (cancelDownload) throw new DownloadCancelledException();
            if (downloaded != asset.size) {
                throw new IOException("The downloaded APK is incomplete; retry to resume it");
            }

            String actualDigest = toLowerHex(digest.digest());
            if (!actualDigest.equals(asset.sha256)) {
                preservePartialOnFailure = false;
                throw new IOException("APK checksum verification failed; the partial download was discarded");
            }

            preservePartialOnFailure = false;
            verifyApkFile(partial, versionName, versionCode, asset.sha256);
            VerifiedApk verified = promoteVerifiedPartial(
                    partial, completed, resumeMetadata, verifiedMetadata,
                    asset, versionName, versionCode);
            verifiedApk = verified;
            postVerifiedDownloadReady();
        } catch (Exception error) {
            if (!preservePartialOnFailure
                    || readResumeState(partial, resumeMetadata, asset) == null) {
                discardPartial(partial, resumeMetadata);
            }
            Log.w(TAG, "Verified update download failed", error);
            boolean paused = cancelDownload || error instanceof DownloadCancelledException
                    || Thread.currentThread().isInterrupted();
            main.post(() -> {
                downloading = false;
                dismissDownloadProgress();
                if (isActivityUnavailable()) return;
                if (paused) {
                    Toast.makeText(activity,
                            "Update download paused. Check for updates again to resume.",
                            Toast.LENGTH_LONG).show();
                } else {
                    showDownloadError(error.getMessage() == null
                            ? "The update was interrupted. Check for updates again to retry or resume."
                            : error.getMessage() + "\n\nCheck for updates again to resume, or restart safely if the release changed.");
                }
            });
        } finally {
            if (connection != null) connection.disconnect();
            activeDownloadConnection = null;
        }
    }

    private void postVerifiedDownloadReady() {
        main.post(() -> {
            downloading = false;
            dismissDownloadProgress();
            if (isActivityUnavailable()) return;
            Toast.makeText(activity, "Update downloaded and verified.", Toast.LENGTH_SHORT).show();
            promptForInstallPermissionOrInstall();
        });
    }

    private static File getResumeMetadataFile(File partial) {
        return new File(partial.getAbsolutePath() + ".meta");
    }

    private static File getVerifiedMetadataFile(File completed) {
        return new File(completed.getAbsolutePath() + ".verified");
    }

    private VerifiedApk restoreVerifiedApk(
            File completed, File metadata, ReleaseAsset asset,
            String versionName, long versionCode) {
        if (!completed.isFile() || completed.length() != asset.size
                || !metadata.isFile() || metadata.length() <= 0L || metadata.length() > 4096L) {
            return null;
        }

        Properties properties = new Properties();
        try (InputStream input = new FileInputStream(metadata)) {
            properties.load(input);
            if (!asset.url.equals(properties.getProperty("url", ""))
                    || !asset.sha256.equals(properties.getProperty("sha256", ""))
                    || !Long.toString(asset.size).equals(properties.getProperty("size", ""))
                    || !versionName.equals(properties.getProperty("versionName", ""))
                    || !Long.toString(versionCode).equals(properties.getProperty("versionCode", ""))) {
                discardVerifiedApk(completed, metadata);
                return null;
            }

            verifyApkFile(completed, versionName, versionCode, asset.sha256);
            return new VerifiedApk(completed, asset.sha256, asset.size, versionName, versionCode);
        } catch (Exception error) {
            Log.w(TAG, "Previously verified update did not pass recovery checks", error);
            discardVerifiedApk(completed, metadata);
            return null;
        }
    }

    private static void discardVerifiedApk(File completed, File metadata) {
        if (completed.exists()) completed.delete();
        if (metadata.exists()) metadata.delete();
        File temporary = new File(metadata.getAbsolutePath() + ".tmp");
        if (temporary.exists()) temporary.delete();
    }

    private static void saveVerifiedState(
            File metadata, ReleaseAsset asset, String versionName, long versionCode)
            throws IOException {
        Properties properties = new Properties();
        properties.setProperty("url", asset.url);
        properties.setProperty("sha256", asset.sha256);
        properties.setProperty("size", Long.toString(asset.size));
        properties.setProperty("versionName", versionName);
        properties.setProperty("versionCode", Long.toString(versionCode));

        File temporary = new File(metadata.getAbsolutePath() + ".tmp");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Could not prepare verified update recovery metadata");
        }
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            properties.store(output, "PingBox verified update state");
            output.getFD().sync();
        }
        if (metadata.exists() && !metadata.delete()) {
            temporary.delete();
            throw new IOException("Could not replace verified update recovery metadata");
        }
        if (!temporary.renameTo(metadata)) {
            temporary.delete();
            throw new IOException("Could not save verified update recovery metadata");
        }
    }

    private static ResumeState readResumeState(
            File partial, File metadata, ReleaseAsset asset) {
        if (!partial.isFile() || partial.length() <= 0L || partial.length() > asset.size
                || !metadata.isFile() || metadata.length() <= 0L || metadata.length() > 4096L) {
            return null;
        }

        Properties properties = new Properties();
        try (InputStream input = new FileInputStream(metadata)) {
            properties.load(input);
            String savedUrl = properties.getProperty("url", "");
            String savedDigest = properties.getProperty("sha256", "");
            String savedSize = properties.getProperty("size", "");
            String savedOffset = properties.getProperty("durableLength", "");
            String etag = properties.getProperty("etag", "");
            if (!asset.url.equals(savedUrl)
                    || !asset.sha256.equals(savedDigest)
                    || !Long.toString(asset.size).equals(savedSize)
                    || !isStrongEtag(etag)) {
                return null;
            }
            long durableLength = Long.parseLong(savedOffset);
            if (durableLength < 0L || durableLength > asset.size
                    || partial.length() < durableLength) {
                return null;
            }
            if (partial.length() > durableLength) {
                try (RandomAccessFile file = new RandomAccessFile(partial, "rw")) {
                    file.setLength(durableLength);
                    file.getFD().sync();
                }
            }
            return new ResumeState(etag, durableLength);
        } catch (Exception error) {
            return null;
        }
    }

    private static void saveResumeState(
            File metadata, ReleaseAsset asset, String etag, long durableLength) throws IOException {
        if (!isStrongEtag(etag)) {
            metadata.delete();
            return;
        }
        if (durableLength < 0L || durableLength > asset.size) {
            throw new IOException("Invalid durable download offset");
        }

        Properties properties = new Properties();
        properties.setProperty("url", asset.url);
        properties.setProperty("sha256", asset.sha256);
        properties.setProperty("size", Long.toString(asset.size));
        properties.setProperty("etag", etag);
        properties.setProperty("durableLength", Long.toString(durableLength));

        File temporary = new File(metadata.getAbsolutePath() + ".tmp");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Could not prepare secure download recovery metadata");
        }
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            properties.store(output, "PingBox verified update resume state");
            output.getFD().sync();
        }
        if (metadata.exists() && !metadata.delete()) {
            temporary.delete();
            throw new IOException("Could not replace secure download recovery metadata");
        }
        if (!temporary.renameTo(metadata)) {
            temporary.delete();
            throw new IOException("Could not save secure download recovery metadata");
        }
    }

    private static boolean isStrongEtag(String etag) {
        return etag != null && etag.matches("\"[^\"\\r\\n]{1,510}\"");
    }

    private static String getStrongEtag(HttpURLConnection connection) {
        String etag = connection.getHeaderField("ETag");
        return isStrongEtag(etag) ? etag : null;
    }

    private static boolean isValidContentRange(String value, long expectedStart, long expectedTotal) {
        if (value == null || !value.matches("bytes [0-9]+-[0-9]+/[0-9]+")) return false;
        try {
            int space = value.indexOf(' ');
            int dash = value.indexOf('-', space + 1);
            int slash = value.indexOf('/', dash + 1);
            long start = Long.parseLong(value.substring(space + 1, dash));
            long end = Long.parseLong(value.substring(dash + 1, slash));
            long total = Long.parseLong(value.substring(slash + 1));
            return start == expectedStart && end == expectedTotal - 1L
                    && total == expectedTotal && end >= start;
        } catch (Exception error) {
            return false;
        }
    }

    private static void discardPartial(File partial, File metadata) {
        if (partial.exists()) partial.delete();
        if (metadata.exists()) metadata.delete();
        File temporary = new File(metadata.getAbsolutePath() + ".tmp");
        if (temporary.exists()) temporary.delete();
    }

    private static VerifiedApk promoteVerifiedPartial(
            File partial, File completed, File resumeMetadata, File verifiedMetadata,
            ReleaseAsset asset, String versionName, long versionCode) throws IOException {
        if (completed.exists() && !completed.delete()) {
            throw new IOException("Could not replace an older verified update");
        }
        if (!partial.renameTo(completed)) {
            throw new IOException("Could not finalize the verified update file");
        }
        try {
            saveVerifiedState(verifiedMetadata, asset, versionName, versionCode);
        } catch (IOException error) {
            completed.delete();
            verifiedMetadata.delete();
            throw error;
        }
        resumeMetadata.delete();
        return new VerifiedApk(completed, asset.sha256, asset.size, versionName, versionCode);
    }

    private void dismissDownloadProgress() {
        if (downloadDialog != null) {
            downloadDialog.dismiss();
            downloadDialog = null;
        }
        downloadProgress = null;
        downloadProgressText = null;
    }

    private void showDownloadError(String message) {
        if (isActivityUnavailable()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Update not installed")
                .setMessage(message + "\n\nYour current PingBox installation has not been changed.")
                .setPositiveButton("OK", null)
                .show();
    }

    private void promptForInstallPermissionOrInstall() {
        if (verifiedApk == null || isActivityUnavailable()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canInstallPackages()) {
            new AlertDialog.Builder(activity)
                    .setTitle("Allow PingBox to install its update")
                    .setMessage("The downloaded APK has passed checksum, package, version and signing-certificate checks. Android requires you to allow PingBox to request this installation. You will still confirm the update in Android's installer.")
                    .setNegativeButton("Later", null)
                    .setPositiveButton("Open settings", (dialog, which) -> {
                        waitingForInstallSettings = true;
                        try {
                            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivity(settings);
                        } catch (Exception error) {
                            waitingForInstallSettings = false;
                            showDownloadError("Android could not open the install-permission settings.");
                        }
                    })
                    .show();
            return;
        }
        installVerifiedApk();
    }

    private void showInstallPermissionStillMissing() {
        if (isActivityUnavailable()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Installation permission not enabled")
                .setMessage("The verified update is still stored privately. Enable “Allow from this source” for PingBox, then check for updates again.")
                .setPositiveButton("OK", null)
                .show();
    }

    private boolean canInstallPackages() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || activity.getPackageManager().canRequestPackageInstalls();
    }

    private void installVerifiedApk() {
        VerifiedApk verified = verifiedApk;
        if (installing) return;
        if (verified == null || !verified.file.isFile()) {
            showDownloadError("The verified update file is no longer available. Please check for updates again.");
            return;
        }

        installing = true;
        try {
            worker.execute(() -> createInstallerSession(verified));
        } catch (RuntimeException error) {
            installing = false;
            Log.w(TAG, "Unable to schedule installer session", error);
            showDownloadError("Android's installer could not be started.");
        }
    }

    private void createInstallerSession(VerifiedApk verified) {
        int sessionId = -1;
        try {
            verifyApkFile(verified.file, verified.versionName,
                    verified.versionCode, verified.sha256);

            PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(APP_PACKAGE);
            params.setSize(verified.file.length());
            sessionId = installer.createSession(params);

            try (PackageInstaller.Session session = installer.openSession(sessionId);
                 FileInputStream input = new FileInputStream(verified.file);
                 OutputStream output = session.openWrite("PingBox-update.apk", 0,
                         verified.file.length())) {
                byte[] buffer = new byte[32 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("Installer preparation was interrupted");
                    }
                    output.write(buffer, 0, count);
                }
                session.fsync(output);

                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                Intent callback = new Intent(activity, InstallResultReceiver.class)
                        .setAction(InstallResultReceiver.ACTION_INSTALL_STATUS)
                        .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId);
                PendingIntent statusIntent = PendingIntent.getBroadcast(
                        activity, sessionId, callback, flags);
                session.commit(statusIntent.getIntentSender());
            }

            verified.file.delete();
            discardVerifiedApk(verified.file, getVerifiedMetadataFile(verified.file));
            verifiedApk = null;
            main.post(() -> {
                if (isActivityUnavailable()) return;
                Toast.makeText(activity, "Verified update sent to Android installer.", Toast.LENGTH_LONG).show();
            });
        } catch (Exception error) {
            if (sessionId >= 0) {
                try {
                    activity.getPackageManager().getPackageInstaller().abandonSession(sessionId);
                } catch (Exception ignored) {
                    // Preserve the original installer error.
                }
            }
            Log.e(TAG, "Unable to create verified installer session", error);
            main.post(() -> showDownloadError(
                    "Android could not prepare the verified update: "
                            + (error.getMessage() == null ? "installer error" : error.getMessage())));
        } finally {
            main.post(() -> installing = false);
        }
    }

    private void verifyApkFile(
            File file, String versionName, long versionCode, String expectedSha256) throws Exception {
        if (!file.isFile() || file.length() <= 0L || file.length() > MAX_APK_BYTES) {
            throw new IOException("Verified APK file is missing or outside the allowed size");
        }

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        if (!expectedSha256.equals(toLowerHex(digest.digest()))) {
            throw new IOException("APK checksum changed after download; installation was blocked");
        }

        int flags = Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo archive = activity.getPackageManager()
                .getPackageArchiveInfo(file.getAbsolutePath(), flags);
        if (archive == null || !APP_PACKAGE.equals(archive.packageName)) {
            throw new IOException("Downloaded APK is not the PingBox application");
        }

        long archiveVersionCode = Build.VERSION.SDK_INT >= 28
                ? archive.getLongVersionCode() : archive.versionCode;
        if (archiveVersionCode != versionCode || !versionName.equals(archive.versionName)) {
            throw new IOException("Downloaded APK version does not match official release metadata");
        }
        if (!hasOfficialSigner(archive)) {
            throw new IOException("Downloaded APK does not have PingBox's official signing certificate");
        }
    }

    private static boolean hasOfficialSigner(PackageInfo packageInfo) throws Exception {
        if (!APP_PACKAGE.equals(packageInfo.packageName)) return false;

        Signature[] signers;
        if (Build.VERSION.SDK_INT >= 28) {
            if (packageInfo.signingInfo == null) return false;
            signers = packageInfo.signingInfo.getApkContentsSigners();
        } else {
            signers = packageInfo.signatures;
        }

        if (signers == null || signers.length != 1) return false;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
        return OFFICIAL_SIGNER_SHA256.equals(toLowerHex(digest));
    }

    private static ReleaseAsset findOfficialReleaseAsset(
            JSONObject release, String tag, String versionName) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) throw new IOException("The release has no APK asset list");

        String expectedName = "PingBox-" + versionName + ".apk";
        String expectedUrl = RELEASE_DOWNLOAD_BASE + tag + "/" + expectedName;
        ReleaseAsset found = null;

        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !expectedName.equals(asset.optString("name", ""))) continue;

            if (found != null) {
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

            found = new ReleaseAsset(candidate, digest.substring("sha256:".length())
                    .toLowerCase(Locale.US), size);
        }
        return found;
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

    private static boolean isTrustedFinalDownloadUrl(URL url) {
        if (url == null || !"https".equalsIgnoreCase(url.getProtocol())) return false;
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.US);
        return "release-assets.githubusercontent.com".equals(host)
                || "objects.githubusercontent.com".equals(host)
                || "github.com".equals(host);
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

    private static String formatBytes(long value) {
        if (value < 1024L) return value + " B";
        if (value < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", value / 1024d);
        return String.format(Locale.US, "%.1f MB", value / (1024d * 1024d));
    }

    private boolean isActivityUnavailable() {
        return activity.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed());
    }

    private static final class ReleaseAsset {
        final String url;
        final String sha256;
        final long size;

        ReleaseAsset(String url, String sha256, long size) {
            this.url = url;
            this.sha256 = sha256;
            this.size = size;
        }
    }

    private static final class VerifiedApk {
        final File file;
        final String sha256;
        final long size;
        final String versionName;
        final long versionCode;

        VerifiedApk(File file, String sha256, long size, String versionName, long versionCode) {
            this.file = file;
            this.sha256 = sha256;
            this.size = size;
            this.versionName = versionName;
            this.versionCode = versionCode;
        }
    }

    private static final class ResumeState {
        final String etag;
        final long durableLength;

        ResumeState(String etag, long durableLength) {
            this.etag = etag;
            this.durableLength = durableLength;
        }
    }

    private static final class DownloadCancelledException extends IOException {
        private static final long serialVersionUID = 1L;
    }
}
