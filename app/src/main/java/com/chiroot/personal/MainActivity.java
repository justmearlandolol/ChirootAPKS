package com.chiroot.personal;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.SslErrorHandler;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Minimal native shell around the Chiroot website.
 *
 * <p>Responsibilities: WebView setup (JS, DOM storage, persistent cookies),
 * trusted-origin navigation, loading/error/auth states, file uploads, WebView
 * state preservation, media-state reporting to {@link PlaybackService}, and
 * exit handling. The website itself owns all UI and the music player.
 */
public class MainActivity extends Activity implements PlaybackService.CommandHandler {

    static final String HOME_URL = "https://www.chiroot.my.id/Main.html";

    private static final int RC_FILE_CHOOSER = 100;
    private static final int RC_POST_NOTIFICATIONS = 101;
    private static final long BACK_EXIT_WINDOW_MS = 2000L;
    private static final String PREFS = "chiroot_prefs";
    private static final String PREF_ASKED_NOTIFICATIONS = "asked_notifications";

    private BackgroundAudioWebView webView;
    private View splash;
    private View errorPanel;
    private TextView errorMessage;
    private ProgressBar progress;
    private View rootContainer;

    private ValueCallback<Uri[]> filePathCallback;
    private boolean mediaBridgeInjected;
    private boolean splashHidden;
    private boolean appInBackground;

    // Latest media state, used to (re)push state when the service binds.
    private boolean lastPlaying;
    private String lastTitle = "";
    private String lastArtist = "";
    private long lastPositionMs;
    private long lastDurationMs;

    private PlaybackService playbackService;
    private boolean serviceBound;
    private long lastBackPressAt;

    private String mediaBridgeScript;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            playbackService = ((PlaybackService.LocalBinder) service).getService();
            serviceBound = true;
            playbackService.setCommandHandler(MainActivity.this);
            playbackService.updateState(lastPlaying, lastTitle, lastArtist,
                    lastPositionMs, lastDurationMs);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
            playbackService = null;
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        rootContainer = findViewById(R.id.root_container);
        webView = findViewById(R.id.webview);
        splash = findViewById(R.id.splash);
        errorPanel = findViewById(R.id.error_panel);
        errorMessage = findViewById(R.id.error_message);
        progress = findViewById(R.id.progress);

        applySystemBarInsets();
        maybeRequestNotificationPermission();
        setupWebView();

        findViewById(R.id.btn_retry).setOnClickListener(v -> retryLoad());

        bindService(new Intent(this, PlaybackService.class), serviceConnection, Context.BIND_AUTO_CREATE);

        if (savedInstanceState != null
                && webView.restoreState(savedInstanceState) != null) {
            // Restored previous page; splash hides on onPageFinished.
        } else {
            webView.loadUrl(HOME_URL);
        }
    }

    /** Edge-to-edge (enforced on targetSdk 35): pad content behind system bars. */
    private void applySystemBarInsets() {
        rootContainer.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            int left = insets.getSystemWindowInsetLeft();
            int right = insets.getSystemWindowInsetRight();
            if (v.getPaddingTop() != top || v.getPaddingBottom() != bottom
                    || v.getPaddingLeft() != left || v.getPaddingRight() != right) {
                v.setPadding(left, top, right, bottom);
            }
            return insets;
        });
        rootContainer.requestApplyInsets();
    }

    private void maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_ASKED_NOTIFICATIONS, false)) {
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                RC_POST_NOTIFICATIONS);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);          // Supabase auth stores its session here
        settings.setDatabaseEnabled(true);
        // Required so lock-screen/notification controls (evaluateJavascript),
        // audio-focus auto-resume, error retries, and background queue
        // auto-advance are never blocked with NotAllowedError.
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setSaveFormData(false);
        settings.setSavePassword(false);

        // Persistent, first-party cookies survive restarts; third-party cookies
        // are required for the Supabase auth iframe/callback flow.
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        // WebView remote debugging: debug builds only.
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        webView.setWebViewClient(new ChirootWebViewClient());
        webView.setWebChromeClient(new ChirootWebChromeClient());

        // Harmless interface: reports media state only. No tokens, no credentials,
        // no arbitrary JS execution bridge. Only reachable from allowlisted pages
        // because navigation itself is restricted to trusted origins.
        webView.addJavascriptInterface(new MediaBridge(), "ChirootNative");
        // Allow renderer priority to follow visibility until audio starts playing.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
    }

    // ---------------------------------------------------------------- WebView

    private class ChirootWebViewClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String url = uri.toString();
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();

            if (scheme.equals("http")) {
                String upgraded = TrustedOrigins.upgradeToHttps(url);
                if (!upgraded.equals(url)) {
                    view.loadUrl(upgraded);
                    return true;
                }
                openExternally(url);
                return true;
            }

            if (scheme.equals("https")) {
                if (TrustedOrigins.isTrustedUrl(url)) {
                    return false; // load inside the WebView
                }
                openExternally(url);
                return true;
            }

            if (scheme.equals("about") || scheme.equals("data") || scheme.equals("blob")) {
                return false;
            }

            if (scheme.equals("intent")) {
                try {
                    startActivity(Intent.parseUri(url, Intent.URI_INTENT_SCHEME));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, R.string.no_browser, Toast.LENGTH_SHORT).show();
                }
                return true;
            }

            // App-specific OAuth callback schemes configured on the Supabase side:
            // handle them in-app by returning to the Chiroot home page.
            if (scheme.equals("chiroot") || scheme.equals("chiroottv")) {
                view.loadUrl(HOME_URL);
                return true;
            }

            openExternally(url);
            return true;
        }

        // Note: subresource loading is intentionally NOT firewalled here — the
        // site may use CDNs/fonts. Navigation (top-level) is restricted to the
        // trusted allowlist above, and cleartext HTTP is disabled app-wide.

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            mediaBridgeInjected = false;
            errorPanel.setVisibility(View.GONE);
            progress.setVisibility(View.VISIBLE);
            logHost("page started", url);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            progress.setVisibility(View.GONE);
            hideSplash();
            CookieManager.getInstance().flush();
            if (TrustedOrigins.isTrustedUrl(url)) {
                injectMediaBridge();
                notifyWebViewBackgroundState(appInBackground);
                queryMediaState();
            }
            logHost("page finished", url);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request,
                                    WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request == null || !request.isForMainFrame()) {
                return;
            }
            int code = error.getErrorCode();
            boolean connectivity = code == WebViewClient.ERROR_HOST_LOOKUP
                    || code == WebViewClient.ERROR_CONNECT
                    || code == WebViewClient.ERROR_TIMEOUT
                    || code == WebViewClient.ERROR_IO;
            showError(connectivity
                    ? getString(R.string.error_offline)
                    : getString(R.string.error_generic));
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                        WebResourceResponse errorResponse) {
            super.onReceivedHttpError(view, request, errorResponse);
            if (request == null || !request.isForMainFrame()) {
                return;
            }
            int status = errorResponse.getStatusCode();
            if (status == 401 || status == 403) {
                showError(getString(R.string.error_auth));
            } else if (status >= 500) {
                showError(getString(R.string.error_generic));
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler,
                                       android.net.http.SslError error) {
            // HTTPS only, never proceed on certificate errors.
            handler.cancel();
            showError(getString(R.string.error_generic));
        }
    }

    private class ChirootWebChromeClient extends WebChromeClient {
        @Override
        public void onProgressChanged(WebView view, int newProgress) {
            progress.setProgress(newProgress);
            progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(null);
            }
            filePathCallback = callback;
            try {
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(intent, RC_FILE_CHOOSER);
            } catch (Exception e) {
                filePathCallback = null;
                callback.onReceiveValue(null);
                Toast.makeText(MainActivity.this, R.string.no_browser, Toast.LENGTH_SHORT).show();
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != RC_FILE_CHOOSER) {
            return;
        }
        ValueCallback<Uri[]> callback = filePathCallback;
        filePathCallback = null;
        if (callback == null) {
            return;
        }
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        callback.onReceiveValue(results);
    }

    // ------------------------------------------------------------- UI states

    private void hideSplash() {
        if (!splashHidden) {
            splashHidden = true;
            splash.setVisibility(View.GONE);
        }
    }

    private void showError(String message) {
        hideSplash();
        progress.setVisibility(View.GONE);
        errorMessage.setText(message);
        errorPanel.setVisibility(View.VISIBLE);
    }

    private void openExternally(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ media bridge

    private class MediaBridge {
        @android.webkit.JavascriptInterface
        public void mediaState(boolean playing, String title, String artist,
                              double positionMs, double durationMs) {
            final long position = sanitizeMillis(positionMs);
            final long duration = sanitizeMillis(durationMs);
            runOnUiThread(() -> {
                // Progress ticks arrive about once a second; only state changes
                // are worth a log line.
                if (playing != lastPlaying || duration != lastDurationMs) {
                    android.util.Log.d("Chiroot", "mediaState playing=" + playing
                            + " position=" + position + " duration=" + duration
                            + " title=" + title + " artist=" + artist);
                }
                lastPlaying = playing;
                lastTitle = title == null ? "" : title;
                lastArtist = artist == null ? "" : artist;
                lastPositionMs = position;
                lastDurationMs = duration;
                if (webView != null) {
                    webView.setKeepAwakeForAudio(playing && !isFinishing());
                    webView.setRendererPriorityPolicy(
                            WebView.RENDERER_PRIORITY_IMPORTANT, !playing);
                }
                if (playing && !isFinishing()
                        && (playbackService == null || !playbackService.isForegroundStarted())) {
                    PlaybackService.ensureStarted(MainActivity.this);
                }
                if (serviceBound && playbackService != null) {
                    playbackService.updateState(lastPlaying, lastTitle, lastArtist,
                            lastPositionMs, lastDurationMs);
                }
            });
        }
    }

    /** JS numbers arrive as doubles; clamp junk (NaN/Infinity/negative) to 0. */
    private static long sanitizeMillis(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value <= 0) {
            return 0L;
        }
        return Math.min((long) value, 24L * 60L * 60L * 1000L);
    }

    private String loadAsset(String name) {
        try (InputStream in = getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            return "";
        }
    }

    private void injectMediaBridge() {
        if (mediaBridgeInjected) {
            return;
        }
        if (mediaBridgeScript == null) {
            mediaBridgeScript = loadAsset("mediabridge.js");
        }
        if (mediaBridgeScript.isEmpty()) {
            // Without this script the app never learns that audio is playing, so
            // no foreground service, wake lock or notification appears.
            android.util.Log.e("Chiroot", "mediabridge.js missing from assets; "
                    + "background playback and media controls are unavailable");
            return;
        }
        mediaBridgeInjected = true;
        webView.evaluateJavascript(mediaBridgeScript, null);
    }

    private void queryMediaState() {
        webView.evaluateJavascript(
                "window.__chirootControl && window.__chirootControl('query');", null);
    }

    private void notifyWebViewBackgroundState(boolean inBackground) {
        webView.evaluateJavascript(
                "window.__chirootSetBackground && window.__chirootSetBackground("
                        + inBackground + ");", null);
    }

    /** Called by {@link PlaybackService} for notification / headset buttons. */
    @Override
    public void onMediaCommand(String command) {
        runOnUiThread(() -> {
            if (webView == null) {
                return;
            }
            String safe = command.replaceAll("[^a-z]", "");
            if (safe.isEmpty()) {
                return;
            }
            android.util.Log.d("Chiroot", "media command from service: " + safe);
            if ("play".equals(safe) || "next".equals(safe) || "prev".equals(safe)) {
                webView.setKeepAwakeForAudio(!isFinishing());
                webView.setRendererPriorityPolicy(
                        WebView.RENDERER_PRIORITY_IMPORTANT, false);
            }
            webView.evaluateJavascript(
                    "window.__chirootControl && window.__chirootControl('" + safe + "');",
                    null);
        });
    }

    // -------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        appInBackground = false;
        if (webView != null) {
            // Never call webView.onPause() or pauseTimers(): they halt page
            // timers/Web Audio and break background/locked-screen playback.
            webView.resumeTimers();
            notifyWebViewBackgroundState(false);
            queryMediaState();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Persist cookies promptly; DOM storage (Supabase session) is written
        // by WebView itself. Nothing is ever cleared here.
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onStop() {
        super.onStop();
        appInBackground = true;
        // Re-sync playback truth right before the app leaves the foreground so
        // the service/wake lock reflect the real media state while the screen
        // is off, and inform the JS bridge of the real background state even
        // while BackgroundAudioWebView keeps Chromium marked VISIBLE.
        if (webView != null) {
            if (isFinishing()) {
                webView.setKeepAwakeForAudio(false);
            } else {
                notifyWebViewBackgroundState(true);
                queryMediaState();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        if (errorPanel.getVisibility() == View.VISIBLE && splashHidden) {
            // Error state with no history: back exits instead of trapping the user.
            super.onBackPressed();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPressAt < BACK_EXIT_WINDOW_MS) {
            super.onBackPressed();
        } else {
            lastBackPressAt = now;
            Toast.makeText(this, R.string.exit_hint, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        if (serviceBound) {
            if (playbackService != null) {
                playbackService.setCommandHandler(null);
            }
            unbindService(serviceConnection);
            serviceBound = false;
        }
        if (webView != null) {
            webView.setKeepAwakeForAudio(false);
            webView.removeJavascriptInterface("ChirootNative");
            webView.stopLoading();
            webView.setWebViewClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // ----------------------------------------------------------------- utils

    private void logHost(String event, String url) {
        String host = "";
        try {
            Uri u = Uri.parse(url);
            host = u.getHost() == null ? "" : u.getHost();
        } catch (Exception ignored) {
            // Never log the full URL: query strings can carry auth tokens.
        }
        android.util.Log.d("Chiroot", event + " host=" + host);
    }

    @SuppressWarnings("deprecation")
    private boolean isOnline() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return true;
        }
        NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    /** Used by the retry button path to explain offline state before reloading. */
    private void retryLoad() {
        errorPanel.setVisibility(View.GONE);
        if (!isOnline()) {
            showError(getString(R.string.error_offline));
            return;
        }
        webView.reload();
    }
}
