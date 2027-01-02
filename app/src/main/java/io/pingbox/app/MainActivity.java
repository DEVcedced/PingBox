package io.pingbox.app;

import android.Manifest;
import android.content.pm.PackageManager;
import android.webkit.PermissionRequest;
import androidx.core.content.ContextCompat;
import android.graphics.Color;
import android.app.DownloadManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Environment;
import android.webkit.ConsoleMessage;
import android.webkit.WebResourceError;
import android.webkit.WebResourceResponse;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.util.Log;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.view.View;
import android.view.ViewGroup;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;
import com.google.android.gms.ads.AdError;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.util.Collections;

public class MainActivity extends ComponentActivity {
    private static final String APP_ORIGIN = "https://appassets.androidplatform.net";
    private static final String SHARE_HOST = "pingbox-official-website.onrender.com";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WebView web;
    private ValueCallback<Uri[]> pendingFileCallback;
    private ActivityResultLauncher<Intent> filePickerLauncher;
    private ActivityResultLauncher<String[]> mediaPermissionLauncher;
    private PermissionRequest pendingMediaPermissionRequest;
    private WebViewAssetLoader assetLoader;
    private String pendingShareToken;
    private boolean pageReady = false;
    private boolean startupUpdateCheckStarted = false;
    private boolean forceFreshLoad = false;
    private UpdateManager updateManager;
    private AdView bannerAd;
    private InterstitialAd interstitialAd;
    private boolean adsInitialized = false;
    private ConsentInformation consentInformation;
    private boolean consentUpdateStarted = false;
    private boolean adRequestsStarted = false;
    private boolean mayRequestAds = false;
    private long lastInterstitialShownAt = 0L;
    private boolean interstitialLoadInProgress = false;
    private boolean pendingInterstitialRequest = false;
    private long pendingInterstitialRequestedAt = 0L;
    private int interstitialLoadFailures = 0;
    private Runnable interstitialRetryRunnable;
    private static final long INTERSTITIAL_COOLDOWN_MS = 120000L;
    private static final long PENDING_INTERSTITIAL_MAX_AGE_MS = 30000L;
    private static final String BANNER_AD_UNIT_ID = "ca-app-pub-4497851143738030/9314615053";
    private static final String INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-4497851143738030/7363239132";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        filePickerLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::handleFilePickerResult);
        mediaPermissionLauncher = registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
            PermissionRequest pending = pendingMediaPermissionRequest;
            pendingMediaPermissionRequest = null;
            if (pending == null) return;
            if (hasRequestedMediaPermissions(pending) && !isFinishing() && !isDestroyed()) {
                Log.i("PingBox-WebView", "Android permission result verified; granting pending WebView media request");
                pending.grant(pending.getResources());
            } else {
                Log.w("PingBox-WebView", "WebView media permission denied: Android permission result missing or activity unavailable");
                pending.deny();
            }
        });
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (web != null && web.canGoBack()) web.goBack();
                else { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
            }
        });
        captureShareIntent(getIntent());
        updateManager = new UpdateManager(this);
        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(16, 23, 19));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        // WebView must not be able to read arbitrary content:// providers.
        // User-selected media is still delivered through the system file chooser callback.
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) settings.setSafeBrowsingEnabled(true);

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "PingBoxUpdates",
                    Collections.singleton(APP_ORIGIN),
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        if (!isMainFrame || !isTrustedAppOrigin(sourceOrigin)) return;
                        runOnUiThread(() -> handleWebBridgeMessage(message.getData()));
                    });
        } else {
            // Keep the native bridge origin-scoped. Do not fall back to an unrestricted
            // JavaScript interface; secure bridge actions require WebMessageListener support.
            Log.e("PingBox-WebView", "WEB_MESSAGE_LISTENER is unavailable; secure native bridge actions are disabled on this WebView provider. Update Android System WebView to restore them.");
        }

        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                syncAdPrivacyOptionsVisibility();
                Log.i("PingBox-WebView", "Page loaded: " + safeUrlForLog(Uri.parse(url)));
                dispatchPendingShare();
                if (!startupUpdateCheckStarted && (APP_ORIGIN + "/assets/index.html").equals(url)) {
                    startupUpdateCheckStarted = true;
                    mainHandler.postDelayed(() -> {
                        if (updateManager != null && !isFinishing() && !isDestroyed()) {
                            Log.i("PingBox-Updater", "Starting automatic launch update check");
                            updateManager.check(false);
                        }
                    }, 1200L);
                }
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) Log.e("PingBox-WebView", "Main-frame load failed: code=" + error.getErrorCode()
                        + " description=" + error.getDescription() + " url=" + safeUrlForLog(request.getUrl()));
                else Log.w("PingBox-WebView", "Resource load failed: code=" + error.getErrorCode() + " url=" + safeUrlForLog(request.getUrl()));
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                super.onReceivedHttpError(view, request, response);
                if (response.getStatusCode() >= 400) Log.e("PingBox-WebView", "HTTP " + response.getStatusCode() + " for " + safeUrlForLog(request.getUrl()));
            }
            @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                Log.e("PingBox-WebView", "Renderer process gone; crashed=" + detail.didCrash()
                        + " priority=" + detail.rendererPriorityAtExit());
                if (web == view) {
                    web = null; pageReady = false; forceFreshLoad = true;
                    view.stopLoading(); view.setWebChromeClient(null); view.setWebViewClient(null); view.destroy(); recreate();
                }
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl());
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(Uri.parse(url));
            }
        });

        web.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                Uri downloadUri = Uri.parse(url);
                // Only download user media from PingBox's private Supabase project.
                // Never forward WebView cookies or arbitrary request headers to a download host.
                if (!"https".equalsIgnoreCase(downloadUri.getScheme())
                        || !"eikxuedspthefwjadagd.supabase.co".equalsIgnoreCase(downloadUri.getHost())
                        || downloadUri.getPort() != -1
                        || downloadUri.getUserInfo() != null
                        || downloadUri.getPath() == null
                        || !downloadUri.getPath().startsWith("/storage/v1/object/")) {
                    Toast.makeText(MainActivity.this, "This download source is not trusted", Toast.LENGTH_LONG).show(); return;
                }
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                fileName = fileName.replaceAll("[^A-Za-z0-9._ -]", "_");
                if (fileName.isEmpty() || ".".equals(fileName) || "..".equals(fileName)) fileName = "PingBox-download";
                DownloadManager.Request request = new DownloadManager.Request(downloadUri);
                request.setMimeType(mimeType);
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setTitle(fileName);
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
                DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                if (manager == null) throw new IllegalStateException("Download service unavailable");
                manager.enqueue(request);
                Toast.makeText(MainActivity.this, "Download started", Toast.LENGTH_SHORT).show();
            } catch (Exception error) {
                Log.e("PingBox", "Unable to start media download", error);
                Toast.makeText(MainActivity.this, "Download failed to start", Toast.LENGTH_LONG).show();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (request == null || !isTrustedAppOrigin(request.getOrigin())) {
                        if (request != null) request.deny();
                        return;
                    }
                    String[] resources = request.getResources();
                    if (resources == null || resources.length == 0) {
                        Log.w("PingBox-WebView", "Denied empty WebView media permission request");
                        request.deny();
                        return;
                    }
                    boolean needsCamera = false;
                    boolean needsAudio = false;
                    for (String resource : resources) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) needsCamera = true;
                        else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) needsAudio = true;
                        else {
                            Log.w("PingBox-WebView", "Denied unsupported WebView media resource");
                            request.deny();
                            return;
                        }
                    }
                    boolean cameraGrantedNow = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
                    boolean audioGrantedNow = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                    Log.i("PingBox-WebView", "Media request received: origin=" + safeUrlForLog(request.getOrigin())
                            + ", audio=" + needsAudio + ", camera=" + needsCamera
                            + ", AndroidAudioPermission=" + audioGrantedNow
                            + ", AndroidCameraPermission=" + cameraGrantedNow);
                    if (hasRequestedMediaPermissions(request)) {
                        Log.i("PingBox-WebView", "Granting WebView media request from existing Android permissions");
                        request.grant(resources);
                        return;
                    }
                    if (pendingMediaPermissionRequest != null) pendingMediaPermissionRequest.deny();
                    pendingMediaPermissionRequest = request;
                    boolean cameraGranted = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
                    boolean audioGranted = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                    String[] missingPermissions;
                    if (needsCamera && !cameraGranted && needsAudio && !audioGranted) {
                        missingPermissions = new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO};
                    } else if (needsCamera && !cameraGranted) {
                        missingPermissions = new String[]{Manifest.permission.CAMERA};
                    } else if (needsAudio && !audioGranted) {
                        missingPermissions = new String[]{Manifest.permission.RECORD_AUDIO};
                    } else {
                        pendingMediaPermissionRequest = null;
                        request.deny();
                        return;
                    }
                    Log.i("PingBox-WebView", "Requesting missing Android media permissions: " + java.util.Arrays.toString(missingPermissions));
                    mediaPermissionLauncher.launch(missingPermissions);
                });
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingMediaPermissionRequest == request) pendingMediaPermissionRequest = null;
            }
            @Override public boolean onConsoleMessage(ConsoleMessage message) {
                // Console text and source URLs can contain user content or sensitive query data.
                Log.d("PingBox-WebView", "Console message (" + message.messageLevel() + ") at line " + message.lineNumber());
                return true;
            }
            @Override public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (pendingFileCallback != null) pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE); intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    filePickerLauncher.launch(Intent.createChooser(intent, "Choose media")); return true;
                } catch (Exception error) {
                    Log.e("PingBox", "Unable to open media picker", error);
                    pendingFileCallback = null; filePathCallback.onReceiveValue(null); return false;
                }
            }
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        bannerAd = new AdView(this);
        bannerAd.setAdUnitId(BANNER_AD_UNIT_ID);
        bannerAd.setAdSize(AdSize.BANNER);
        bannerAd.setVisibility(View.GONE);
        root.addView(bannerAd, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        initializeAdsWithConsent();
        forceFreshLoad = false;
        web.loadUrl(APP_ORIGIN + "/assets/index.html");
    }

    private boolean hasRequestedMediaPermissions(PermissionRequest request) {
        if (request == null || isFinishing() || isDestroyed()) return false;
        boolean needsCamera = false;
        boolean needsAudio = false;
        String[] resources = request.getResources();
        if (resources == null || resources.length == 0) return false;
        for (String resource : resources) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) needsCamera = true;
            else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) needsAudio = true;
            else return false;
        }
        boolean cameraGranted = !needsCamera || ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean audioGranted = !needsAudio || ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        return cameraGranted && audioGranted;
    }

    private void initializeAdsWithConsent() {
        if (consentUpdateStarted || isFinishing() || isDestroyed()) return;
        consentUpdateStarted = true;
        try {
            consentInformation = UserMessagingPlatform.getConsentInformation(this);
            ConsentRequestParameters parameters = new ConsentRequestParameters.Builder().build();
            // Refresh consent on every launch. Do not request ads until any required
            // privacy form has been completed or UMP confirms a valid prior choice.
            consentInformation.requestConsentInfoUpdate(
                    this,
                    parameters,
                    () -> {
                        if (isFinishing() || isDestroyed()) return;
                        syncAdPrivacyOptionsVisibility();
                        UserMessagingPlatform.loadAndShowConsentFormIfRequired(this, formError -> {
                            if (formError != null) {
                                Log.w("PingBox-Ads", "Consent form unavailable: code="
                                        + formError.getErrorCode() + ", message=" + formError.getMessage());
                            }
                            syncAdPrivacyOptionsVisibility();
                            refreshAdsAfterConsentChange();
                        });
                    },
                    requestError -> {
                        Log.w("PingBox-Ads", "Consent information update failed: code="
                                + requestError.getErrorCode() + ", message=" + requestError.getMessage());
                        syncAdPrivacyOptionsVisibility();
                        // UMP may allow a previously stored choice after a network error.
                        refreshAdsAfterConsentChange();
                    });
        } catch (RuntimeException error) {
            consentUpdateStarted = false;
            Log.e("PingBox-Ads", "Unable to start the UMP consent flow", error);
            mainHandler.postDelayed(this::initializeAdsWithConsent, 30000L);
        }
    }

    private void refreshAdsAfterConsentChange() {
        mayRequestAds = consentInformation != null && consentInformation.canRequestAds();
        if (!mayRequestAds) {
            Log.i("PingBox-Ads", "Ad requests blocked by current UMP consent state");
            if (bannerAd != null) {
                bannerAd.setVisibility(View.GONE);
                bannerAd.pause();
            }
            interstitialAd = null;
            pendingInterstitialRequest = false;
            if (interstitialRetryRunnable != null) {
                mainHandler.removeCallbacks(interstitialRetryRunnable);
                interstitialRetryRunnable = null;
            }
            return;
        }

        if (!adRequestsStarted) {
            adRequestsStarted = true;
            initializeAds();
            return;
        }

        if (bannerAd != null && !isFinishing() && !isDestroyed()) {
            bannerAd.setVisibility(View.VISIBLE);
            bannerAd.resume();
            bannerAd.loadAd(new AdRequest.Builder().build());
        }
        if (interstitialAd == null && !interstitialLoadInProgress) loadInterstitial();
    }

    private void initializeAds() {
        if (adsInitialized || !mayRequestAds) return;
        adsInitialized = true;
        try {
            MobileAds.initialize(this, status -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !mayRequestAds) return;
                Log.i("PingBox-Ads", "Google Mobile Ads SDK initialized after UMP consent check");
                if (bannerAd != null) {
                    bannerAd.setVisibility(View.VISIBLE);
                    bannerAd.setAdListener(new AdListener() {
                        @Override public void onAdLoaded() {
                            Log.i("PingBox-Ads", "Production banner ad loaded");
                        }
                        @Override public void onAdFailedToLoad(LoadAdError error) {
                            Log.w("PingBox-Ads", "Banner ad unavailable: code=" + error.getCode());
                            mainHandler.postDelayed(() -> {
                                if (bannerAd != null && mayRequestAds && !isFinishing() && !isDestroyed()) {
                                    bannerAd.loadAd(new AdRequest.Builder().build());
                                }
                            }, 60000L);
                        }
                    });
                    bannerAd.loadAd(new AdRequest.Builder().build());
                }
                loadInterstitial();
            }));
        } catch (RuntimeException error) {
            adsInitialized = false;
            adRequestsStarted = false;
            Log.e("PingBox-Ads", "Mobile Ads SDK initialization failed", error);
            mainHandler.postDelayed(this::refreshAdsAfterConsentChange, 30000L);
        }
    }

    private void showAdPrivacyOptions() {
        if (consentInformation == null
                || consentInformation.getPrivacyOptionsRequirementStatus()
                != ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED) {
            syncAdPrivacyOptionsVisibility();
            Toast.makeText(this, "Google privacy options are not required right now.", Toast.LENGTH_SHORT).show();
            return;
        }
        UserMessagingPlatform.showPrivacyOptionsForm(this, formError -> {
            if (formError != null) {
                Log.w("PingBox-Ads", "Privacy options form unavailable: code="
                        + formError.getErrorCode() + ", message=" + formError.getMessage());
                Toast.makeText(this, "Privacy options could not be opened. Please try again.", Toast.LENGTH_LONG).show();
            }
            syncAdPrivacyOptionsVisibility();
            refreshAdsAfterConsentChange();
        });
    }

    private void syncAdPrivacyOptionsVisibility() {
        if (web == null || !pageReady || isFinishing() || isDestroyed()) return;
        boolean required = consentInformation != null
                && consentInformation.getPrivacyOptionsRequirementStatus()
                == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
        String script = "if(typeof window.setPingBoxAdPrivacyOptionsRequired==='function'){"
                + "window.setPingBoxAdPrivacyOptionsRequired(" + required + ");}";
        web.evaluateJavascript(script, null);
    }

    private void handleWebBridgeMessage(String message) {
        if ("checkForUpdates".equals(message)) {
            if (updateManager != null) updateManager.check(true);
        } else if ("showInterstitial".equals(message)) {
            showCappedInterstitial();
        } else if ("showPrivacyOptions".equals(message)) {
            showAdPrivacyOptions();
        }
    }

    private void loadInterstitial() {
        if (!adsInitialized || !mayRequestAds || isFinishing() || isDestroyed()
                || interstitialAd != null || interstitialLoadInProgress) return;
        if (interstitialRetryRunnable != null) {
            mainHandler.removeCallbacks(interstitialRetryRunnable);
            interstitialRetryRunnable = null;
        }
        interstitialLoadInProgress = true;
        InterstitialAd.load(this, INTERSTITIAL_AD_UNIT_ID, new AdRequest.Builder().build(), new InterstitialAdLoadCallback() {
            @Override public void onAdLoaded(InterstitialAd ad) {
                interstitialLoadInProgress = false;
                if (!mayRequestAds || isFinishing() || isDestroyed()) return;
                interstitialLoadFailures = 0;
                interstitialAd = ad;
                Log.i("PingBox-Ads", "Production interstitial ad loaded");
                ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                    @Override public void onAdShowedFullScreenContent() {
                        lastInterstitialShownAt = System.currentTimeMillis();
                        Log.i("PingBox-Ads", "Interstitial ad displayed");
                    }
                    @Override public void onAdDismissedFullScreenContent() {
                        interstitialAd = null;
                        Log.i("PingBox-Ads", "Interstitial ad dismissed; preloading next ad");
                        loadInterstitial();
                    }
                    @Override public void onAdFailedToShowFullScreenContent(AdError error) {
                        interstitialAd = null;
                        Log.w("PingBox-Ads", "Interstitial failed to display: " + error);
                        loadInterstitial();
                    }
                });
                if (pendingInterstitialRequest) {
                    boolean recentRequest = System.currentTimeMillis() - pendingInterstitialRequestedAt <= PENDING_INTERSTITIAL_MAX_AGE_MS;
                    pendingInterstitialRequest = false;
                    if (recentRequest) mainHandler.postDelayed(() -> showCappedInterstitial(), 250L);
                }
            }
            @Override public void onAdFailedToLoad(LoadAdError error) {
                interstitialLoadInProgress = false;
                interstitialAd = null;
                Log.w("PingBox-Ads", "Interstitial ad unavailable; code=" + error.getCode()
                        + ", domain=" + error.getDomain() + ", message=" + error.getMessage());
                scheduleInterstitialRetry();
            }
        });
    }

    private void scheduleInterstitialRetry() {
        if (isFinishing() || isDestroyed()) return;
        interstitialLoadFailures = Math.min(interstitialLoadFailures + 1, 6);
        long delayMs = Math.min(300000L, 15000L * (1L << Math.min(interstitialLoadFailures - 1, 4)));
        if (interstitialRetryRunnable != null) mainHandler.removeCallbacks(interstitialRetryRunnable);
        interstitialRetryRunnable = () -> {
            interstitialRetryRunnable = null;
            loadInterstitial();
        };
        Log.i("PingBox-Ads", "Retrying interstitial load in " + delayMs + " ms");
        mainHandler.postDelayed(interstitialRetryRunnable, delayMs);
    }

    private void showCappedInterstitial() {
        if (!mayRequestAds || isFinishing() || isDestroyed()) return;
        long now = System.currentTimeMillis();
        if (now - lastInterstitialShownAt < INTERSTITIAL_COOLDOWN_MS) {
            Log.d("PingBox-Ads", "Interstitial request skipped by frequency cap");
            return;
        }
        if (interstitialAd == null) {
            pendingInterstitialRequest = true;
            pendingInterstitialRequestedAt = now;
            Log.i("PingBox-Ads", "Interstitial requested while preload is unavailable");
            if (!interstitialLoadInProgress) loadInterstitial();
            return;
        }
        InterstitialAd ad = interstitialAd;
        interstitialAd = null;
        try {
            ad.show(this);
        } catch (RuntimeException error) {
            Log.e("PingBox-Ads", "Unable to display preloaded interstitial", error);
            loadInterstitial();
        }
    }

    private boolean handleNavigation(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme();
        boolean localAppOrigin = "https".equalsIgnoreCase(scheme)
                && "appassets.androidplatform.net".equalsIgnoreCase(uri.getHost())
                && uri.getPort() == -1 && uri.getUserInfo() == null;
        if (localAppOrigin) return false;
        try {
            if ("pingbox".equalsIgnoreCase(scheme) && "share".equalsIgnoreCase(uri.getHost())) {
                Intent appIntent = new Intent(MainActivity.this, MainActivity.class);
                appIntent.setAction(Intent.ACTION_VIEW);
                appIntent.setData(uri);
                appIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(appIntent);
            } else if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            }
        } catch (Exception error) {
            Log.w("PingBox", "Unable to open external URL: " + safeUrlForLog(uri), error);
        }
        return true;
    }

    private static boolean isTrustedAppOrigin(Uri origin) {
        if (origin == null) return false;
        String scheme = origin.getScheme();
        String host = origin.getHost();
        int port = origin.getPort();
        return "https".equalsIgnoreCase(scheme)
                && "appassets.androidplatform.net".equalsIgnoreCase(host)
                && (port == -1 || port == 443)
                && origin.getUserInfo() == null
                && (origin.getPath() == null || origin.getPath().isEmpty() || "/".equals(origin.getPath()))
                && origin.getQuery() == null && origin.getFragment() == null;
    }

    private static String safeUrlForLog(Uri uri) {
        if (uri == null) return "";
        return uri.buildUpon().clearQuery().fragment(null).build().toString();
    }

    private void captureShareIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        boolean customShare = "pingbox".equals(data.getScheme()) && "share".equals(data.getHost());
        boolean verifiedWebShare = "https".equals(data.getScheme()) && SHARE_HOST.equalsIgnoreCase(data.getHost())
                && "/share.html".equals(data.getPath()) && data.getPort() == -1 && data.getUserInfo() == null;
        if (!customShare && !verifiedWebShare) return;
        String token = data.getQueryParameter("token");
        if (token == null) token = Uri.parse("https://placeholder/?" + (data.getEncodedFragment() == null ? "" : data.getEncodedFragment())).getQueryParameter("token");
        if (token != null && token.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
            pendingShareToken = token;
            Log.i("PingBox", "Captured shared-vault App Link");
        }
    }
    private void dispatchPendingShare() {
        if (web == null || !pageReady || pendingShareToken == null) return;
        String token = pendingShareToken; pendingShareToken = null;
        String js = "localStorage.setItem('pb_pending_share_token','" + token + "');window.dispatchEvent(new CustomEvent('pingbox:pending-share',{detail:{token:'" + token + "'}}));";
        web.evaluateJavascript(js, null);
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent); captureShareIntent(intent); dispatchPendingShare();
    }
    private void handleFilePickerResult(ActivityResult result) {
        if (pendingFileCallback == null) return;
        Uri[] results = null; Intent data = result.getData();
        if (result.getResultCode() == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount(); results = new Uri[count];
                for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
            } else if (data.getData() != null) results = new Uri[]{data.getData()};
        }
        pendingFileCallback.onReceiveValue(results); pendingFileCallback = null;
    }
    @Override protected void onSaveInstanceState(Bundle outState) { if (web != null) web.saveState(outState); super.onSaveInstanceState(outState); }
    @Override protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
    @Override protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
        if (updateManager != null) updateManager.onResume();
        if (pageReady && startupUpdateCheckStarted && updateManager != null) updateManager.check(false);
    }
    @Override protected void onDestroy() {
        if (updateManager != null) { updateManager.close(); updateManager = null; }
        if (pendingFileCallback != null) { pendingFileCallback.onReceiveValue(null); pendingFileCallback = null; }
        if (pendingMediaPermissionRequest != null) { pendingMediaPermissionRequest.deny(); pendingMediaPermissionRequest = null; }
        if (interstitialRetryRunnable != null) {
            mainHandler.removeCallbacks(interstitialRetryRunnable);
            interstitialRetryRunnable = null;
        }
        if (bannerAd != null) { bannerAd.destroy(); bannerAd = null; }
        interstitialAd = null;
        interstitialLoadInProgress = false;
        pendingInterstitialRequest = false;
        if (web != null) { web.stopLoading(); web.setWebChromeClient(null); web.setWebViewClient(null); web.destroy(); web = null; }
        super.onDestroy();
    }
}