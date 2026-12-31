package io.pingbox.app;

import android.graphics.Color;
import android.app.DownloadManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.ConsoleMessage;
import android.webkit.WebResourceError;
import android.webkit.WebResourceResponse;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.util.Log;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends ComponentActivity {
    private static final String APP_ORIGIN = "https://appassets.androidplatform.net";
    private WebView web;
    private ValueCallback<Uri[]> pendingFileCallback;
    private ActivityResultLauncher<Intent> filePickerLauncher;
    private WebViewAssetLoader assetLoader;
    private String pendingShareToken;
    private boolean pageReady = false;
    private boolean forceFreshLoad = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        filePickerLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::handleFilePickerResult);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (web != null && web.canGoBack()) web.goBack();
                else { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
            }
        });
        captureShareIntent(getIntent());
        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        // Keep the native WebView surface light during the first frame and page transitions.
        web.setBackgroundColor(Color.rgb(16, 23, 19));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                Log.i("PingBox-WebView", "Page loaded: " + url);
                dispatchPendingShare();
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request.isForMainFrame()) {
                    Log.e("PingBox-WebView", "Main-frame load failed: code=" + error.getErrorCode()
                            + " description=" + error.getDescription() + " url=" + request.getUrl());
                } else {
                    Log.w("PingBox-WebView", "Resource load failed: code=" + error.getErrorCode()
                            + " url=" + request.getUrl());
                }
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                super.onReceivedHttpError(view, request, response);
                if (response.getStatusCode() >= 400) {
                    Log.e("PingBox-WebView", "HTTP " + response.getStatusCode() + " for " + request.getUrl());
                }
            }
            @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                Log.e("PingBox-WebView", "Renderer process gone; crashed=" + detail.didCrash()
                        + " priority=" + detail.rendererPriorityAtExit());
                if (web == view) {
                    web = null;
                    pageReady = false;
                    forceFreshLoad = true;
                    view.stopLoading();
                    view.setWebChromeClient(null);
                    view.setWebViewClient(null);
                    view.destroy();
                    // A renderer crash must not strand the user on a blank screen.
                    // Recreate the Activity and load the bundled app from a clean WebView.
                    recreate();
                }
                return true;
            }
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (APP_ORIGIN.equals(uri.getScheme() + "://" + uri.getAuthority())) return false;
                try {
                    if ("pingbox".equals(uri.getScheme()) && "share".equals(uri.getHost())) {
                        Intent appIntent = new Intent(MainActivity.this, MainActivity.class);
                        appIntent.setAction(Intent.ACTION_VIEW);
                        appIntent.setData(uri);
                        appIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        startActivity(appIntent);
                    } else if ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    }
                } catch (Exception ignored) { }
                return true;
            }
        });

        web.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                Uri downloadUri = Uri.parse(url);
                if (!"https".equalsIgnoreCase(downloadUri.getScheme())) {
                    Toast.makeText(MainActivity.this, "Only secure HTTPS downloads are allowed", Toast.LENGTH_LONG).show();
                    return;
                }
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                DownloadManager.Request request = new DownloadManager.Request(downloadUri);
                request.setMimeType(mimeType);
                String cookies = CookieManager.getInstance().getCookie(url);
                if (cookies != null) request.addRequestHeader("Cookie", cookies);
                if (userAgent != null) request.addRequestHeader("User-Agent", userAgent);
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
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                Log.d("PingBox-WebView", message.message() + " (" + message.sourceId() + ":" + message.lineNumber() + ")");
                return true;
            }
            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams) {
                if (pendingFileCallback != null) pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    filePickerLauncher.launch(Intent.createChooser(intent, "Choose media"));
                    return true;
                } catch (Exception error) {
                    Log.e("PingBox", "Unable to open media picker", error);
                    pendingFileCallback = null;
                    filePathCallback.onReceiveValue(null);
                    return false;
                }
            }
        });

        setContentView(web);
        // Never restore a serialized WebView page after Activity recreation.
        // Android can restore a stale/partially rendered WebView surface while the
        // fixed mobile navigation remains visible, leaving the workspace black.
        // Reload the bundled entry point every time; the authenticated session is
        // already persisted in DOM storage and is restored by the web app itself.
        forceFreshLoad = false;
        web.loadUrl(APP_ORIGIN + "/assets/index.html");
    }

    private void captureShareIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        if ("pingbox".equals(data.getScheme()) && "share".equals(data.getHost())) {
            String token = data.getQueryParameter("token");
            if (token != null && token.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) pendingShareToken = token;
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
        Uri[] results = null;
        Intent data = result.getData();
        if (result.getResultCode() == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        pendingFileCallback.onReceiveValue(results);
        pendingFileCallback = null;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (web != null) web.saveState(outState);
        super.onSaveInstanceState(outState);
    }

    @Override protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
    @Override protected void onResume() { super.onResume(); if (web != null) web.onResume(); }

    @Override
    protected void onDestroy() {
        if (pendingFileCallback != null) { pendingFileCallback.onReceiveValue(null); pendingFileCallback = null; }
        if (web != null) {
            web.stopLoading();
            web.setWebChromeClient(null);
            web.setWebViewClient(null);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
