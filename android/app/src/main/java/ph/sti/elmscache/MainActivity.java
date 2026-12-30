package ph.sti.elmscache;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SubMenu;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Thin WebView wrapper around https://elms.sti.edu/ that keeps the HTTP cache
 * (and the login session) so repeat visits download as little as possible.
 */
public class MainActivity extends Activity {

    private static final String HOME_URL = "https://elms.sti.edu/";
    private static final int REQ_WRITE = 42;
    /** Offline store default limit, shared with the store and the limit dialog. */
    private static final int DEFAULT_LIMIT_MB =
            (int) (OfflineStore.DEFAULT_LIMIT_BYTES / (1024 * 1024));

    /** Hosts that stay inside the app (login redirects included). */
    private static final String[] INTERNAL_HOST_SUFFIXES = {
            "sti.edu", "neolms.com",
            "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
            "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net"
    };

    private WebView webView;
    private ProgressBar progress;
    private View offlineView;
    private SharedPreferences prefs;
    private OfflineStore offlineStore;
    private boolean autoCrawlStarted;
    private long lastFlushMs;
    private TextView menuButton;
    private View edgeHandle;
    private Runnable fadeMenuButton;
    /** URL of the last main-frame navigation, for the legacy error callback. */
    private String mainFrameUrl;

    private String pendingDownloadUrl;
    private String pendingDownloadDisposition;
    private String pendingDownloadMime;

    /** eLMS hosts whose page background drives the system bar colors. */
    private static final String[] ELMS_HOST_SUFFIXES = {"sti.edu", "neolms.com"};
    /** Near-black and white system bars: the page background picks one. */
    private static final int CHROME_DARK = 0xFF121212;
    private static final int CHROME_LIGHT = 0xFFFFFFFF;
    /** Last applied page theme, so pages repeating it skip the system calls. */
    private String chromeTheme;
    /** Set before the WebView is destroyed: the JS bridge may still have queued calls. */
    private boolean webViewDestroyed;
    /** Sign-in popup WebViews, destroyed with the activity if still open. */
    private final Set<WebView> authPopups = new HashSet<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        DebugLog.setEnabled(prefs.getBoolean("debug_log", false));

        FrameLayout root = new FrameLayout(this);

        try {
            webView = new WebView(this);
        } catch (RuntimeException e) {
            // The WebView engine ships with the OS but is an updatable app:
            // it can be missing, disabled or broken. Nothing here works
            // without it, so show guidance instead of crashing. Never
            // installs anything: that stays the user's decision in the store.
            DebugLog.w("WebView unavailable: " + e);
            root.addView(buildWebViewUnavailableView(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setContentView(root);
            return;
        }
        // After the engine is known to work: this static call also goes
        // through the WebView provider, so it must not run when it is broken.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Only after the engine is known to work: the store loads the zstd
        // dictionary from the APK, which is wasted work when the WebView is
        // missing. Parse the index off the main thread so the first request
        // never janks. Capture the store in a local (not the activity) and
        // swallow failures: this is a warm-up, and an uncaught exception
        // would kill the process.
        offlineStore = OfflineStore.getInstance(this);
        final OfflineStore store = offlineStore;
        new Thread(() -> {
            try {
                store.count();
            } catch (Exception e) {
                DebugLog.w("store preload failed: " + e);
            }
        }, "store-preload").start();

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        FrameLayout.LayoutParams progressLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progressLp.gravity = Gravity.TOP;
        root.addView(progress, progressLp);

        offlineView = buildOfflineView();
        offlineView.setVisibility(View.GONE);
        root.addView(offlineView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Small floating menu button instead of a full action bar:
        // draggable, snaps to the nearest side, fades when idle, hideable.
        menuButton = new TextView(this);
        menuButton.setText("\u22ee");
        menuButton.setTextSize(22);
        menuButton.setTextColor(0xFFFFFFFF);
        menuButton.setGravity(Gravity.CENTER);
        menuButton.setBackgroundColor(0xCC263238);
        final int buttonSize = dp(44);
        final FrameLayout.LayoutParams menuLp = new FrameLayout.LayoutParams(buttonSize, buttonSize);
        menuLp.gravity = Gravity.TOP | Gravity.START;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // A saved position may predate a rotation or a smaller screen: clamp it.
        int menuX = prefs.getInt("menu_x", screenW - buttonSize - dp(16));
        int menuY = prefs.getInt("menu_y", screenH - buttonSize - dp(80));
        menuLp.leftMargin = Math.max(0, Math.min(menuX, screenW - buttonSize));
        menuLp.topMargin = Math.max(0, Math.min(menuY, screenH - buttonSize));
        menuButton.setOnClickListener(v -> showOptionsMenu());
        menuButton.setOnTouchListener(new View.OnTouchListener() {
            float downX;
            float downY;
            int startLeft;
            int startTop;
            boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startLeft = lp.leftMargin;
                        startTop = lp.topMargin;
                        dragging = false;
                        v.setAlpha(1f);
                        if (fadeMenuButton != null) {
                            v.removeCallbacks(fadeMenuButton);
                        }
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (event.getRawX() - downX);
                        int dy = (int) (event.getRawY() - downY);
                        if (!dragging && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) {
                            dragging = true;
                        }
                        if (dragging) {
                            View parent = (View) v.getParent();
                            lp.leftMargin = Math.max(0,
                                    Math.min(startLeft + dx, parent.getWidth() - v.getWidth()));
                            lp.topMargin = Math.max(0,
                                    Math.min(startTop + dy, parent.getHeight() - v.getHeight()));
                            v.setLayoutParams(lp);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!dragging) {
                            v.performClick();
                            // ACTION_DOWN cancelled the pending fade: re-post it.
                            scheduleMenuFade(v);
                        } else {
                            View parent = (View) v.getParent();
                            // Snap to the nearest side edge.
                            lp.leftMargin = lp.leftMargin + v.getWidth() / 2 < parent.getWidth() / 2
                                    ? 0 : parent.getWidth() - v.getWidth();
                            v.setLayoutParams(lp);
                            prefs.edit().putInt("menu_x", lp.leftMargin)
                                    .putInt("menu_y", lp.topMargin).apply();
                            scheduleMenuFade(v);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
        root.addView(menuButton, menuLp);

        fadeMenuButton = () -> menuButton.animate().alpha(0.35f).setDuration(400).start();
        scheduleMenuFade(menuButton);

        // Thin side handle shown while the menu button is hidden.
        edgeHandle = new View(this);
        edgeHandle.setBackgroundColor(0x66263238);
        FrameLayout.LayoutParams edgeLp = new FrameLayout.LayoutParams(dp(8), dp(64));
        edgeLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        edgeHandle.setOnClickListener(v -> {
            edgeHandle.setVisibility(View.GONE);
            menuButton.setVisibility(View.VISIBLE);
            menuButton.setAlpha(1f);
            prefs.edit().putBoolean("menu_hidden", false).apply();
            scheduleMenuFade(menuButton);
        });
        root.addView(edgeHandle, edgeLp);
        if (prefs.getBoolean("menu_hidden", false)) {
            edgeHandle.setVisibility(View.VISIBLE);
            menuButton.setVisibility(View.GONE);
        } else {
            edgeHandle.setVisibility(View.GONE);
        }

        setContentView(root);
        UpdateChecker.scheduleDaily(this);
        if (Build.VERSION.SDK_INT >= 33 && !canPostNotifications()) {
            // Re-check after the permission result, otherwise a fast GitHub
            // response can arrive before Android 13+ lets us post notifications.
            requestNotificationPermissionIfNeeded();
        } else {
            UpdateChecker.checkNow(this, false);
        }
        configureWebView();

        if (savedInstanceState == null) {
            webView.loadUrl(HOME_URL);
        } else if (webView.restoreState(savedInstanceState) == null) {
            // Nothing restorable (e.g. process death without WebView state):
            // show the home page instead of a blank view.
            webView.loadUrl(HOME_URL);
        }
    }

    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        // Cheaper compositing: no overscroll glow, no scrollbars.
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        // Lean + secure: no file/content access, no geolocation, no form saving.
        harden(s);

        // Look like a normal Chrome browser instead of an embedded WebView,
        // otherwise Microsoft Entra ID refuses the sign-in.
        String ua = s.getUserAgentString();
        if (ua != null) {
            s.setUserAgentString(ua.replace("; wv", ""));
        }

        applyPrefs();

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        // The page-side theme watcher pings this object; it exposes nothing
        // else, and the ping is ignored outside eLMS pages.
        webView.addJavascriptInterface(new ThemeBridge(), "STIeLMSTheme");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl().toString());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUrl(url);
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (!"GET".equalsIgnoreCase(request.getMethod())) {
                    return null;
                }
                String scheme = request.getUrl().getScheme();
                if (scheme == null || !(scheme.equals("http") || scheme.equals("https"))) {
                    return null;
                }
                boolean cacheFirst = prefs.getBoolean("cache_first", false);
                if (cacheFirst || !isOnline()) {
                    // Serve the crawled copy when offline or in cache-first mode.
                    return offlineStore.open(request.getUrl().toString());
                }
                return null;
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                // Earliest point with a live document (API 23+): install the
                // theme watcher before the page finishes loading. On older
                // releases onPageFinished below installs it instead.
                if (isElmsPage(url)) {
                    injectThemeWatcher(view);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                flushCookiesIfDue();
                if (isElmsPage(url)) {
                    // Blend the system bars into the page background. The
                    // watcher keeps them in sync when eLMS flips its theme
                    // with JavaScript; this sync stays as the fallback.
                    injectThemeWatcher(view);
                    syncChromeWithPage(view);
                }
                if (url != null && url.contains("user_dashboard")) {
                    // Another account on this install? The old user's entries are
                    // demoted, not wiped (override instead of delete, by choice):
                    // they stay readable until eviction replaces them.
                    view.evaluateJavascript(
                            "(function(){var m=document.documentElement.innerHTML.match(/\\/user\\/(?:show|information|enrolled|completed)\\/(\\d+)/);return m?m[1]:''})()",
                            value -> {
                                String id = value == null ? "" : value.replace("\"", "");
                                if (id.isEmpty()) {
                                    return;
                                }
                                String last = prefs.getString("last_user_id", "");
                                if (!last.isEmpty() && !last.equals(id)) {
                                    // Override instead of delete: demoteAll(-1)
                                    // drops the old user's entries to the lowest
                                    // keep class, so the new user's crawl replaces
                                    // them first. Trade-off: those pages remain on
                                    // disk (and readable) until eviction removes
                                    // them. Disk work (index rewrite): off the UI
                                    // thread, like the other store operations.
                                    new Thread(() -> offlineStore.demoteAll(-1),
                                            "demote-cache").start();
                                    Toast.makeText(MainActivity.this,
                                            "New account - old cached pages will be replaced",
                                            Toast.LENGTH_LONG).show();
                                }
                                prefs.edit().putString("last_user_id", id).apply();
                            });
                }
                // Logged out by the user: the session is gone, so caching makes no sense.
                if (url != null) {
                    String path = Uri.parse(url).getPath();
                    boolean home = path != null && path.equals("/");
                    if (url.contains("/log_in") || home) {
                        view.evaluateJavascript(
                                "document.querySelector('a[href=\"/log_in/form\"]') ? '1' : '0'",
                                value -> {
                                    if ("\"1\"".equals(value)) {
                                        CrawlService.stop();
                                    }
                                });
                    }
                }
                if (!autoCrawlStarted && url != null && url.contains("user_dashboard")
                        && prefs.getBoolean("auto_crawl", false)
                        && SiteCrawler.isBatteryOk(MainActivity.this)) {
                    autoCrawlStarted = true;
                    startCrawl(false);
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                mainFrameUrl = url;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    showOffline();
                }
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                // Legacy callback (< API 23) also fires for subresources: only a
                // failed main frame means the page itself is unavailable.
                if (Build.VERSION.SDK_INT < 23) {
                    String current = view.getUrl();
                    if (failingUrl != null
                            && (failingUrl.equals(mainFrameUrl) || failingUrl.equals(current))) {
                        showOffline();
                    }
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (!isUserGesture || resultMsg == null) {
                    return false;
                }
                // Microsoft sometimes opens the auth flow in a popup. Load it in
                // the main WebView instead so the session lands in one cookie jar.
                final WebView popup;
                try {
                    popup = new WebView(MainActivity.this);
                } catch (RuntimeException e) {
                    // Same broken-engine case as onCreate, but the app is
                    // already running: never crash the sign-in flow.
                    DebugLog.w("WebView popup unavailable: " + e);
                    Toast.makeText(MainActivity.this,
                            "Can't open the sign-in window: WebView is unavailable.\n"
                                    + "Update \"Android System WebView\" or Chrome from the Play Store.",
                            Toast.LENGTH_LONG).show();
                    return false;
                }
                authPopups.add(popup);
                WebSettings ps = popup.getSettings();
                ps.setJavaScriptEnabled(true);
                ps.setDomStorageEnabled(true);
                ps.setSupportMultipleWindows(false);
                ps.setUserAgentString(webView.getSettings().getUserAgentString());
                harden(ps);
                CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true);

                popup.setWebViewClient(new WebViewClient() {
                    private boolean closed;

                    /** Detaches and destroys the popup exactly once. */
                    private void cleanup() {
                        if (closed) {
                            return;
                        }
                        closed = true;
                        popup.stopLoading();
                        // Destroy after the callback returns: never inside it.
                        popup.post(() -> {
                            if (!authPopups.remove(popup)) {
                                return; // already destroyed with the activity
                            }
                            ViewGroup parent = popup.getParent() instanceof ViewGroup
                                    ? (ViewGroup) popup.getParent() : null;
                            if (parent != null) {
                                parent.removeView(popup);
                            }
                            popup.destroy();
                        });
                    }

                    private void take(String url) {
                        if (closed) {
                            return;
                        }
                        // Forward only real web pages: no javascript:, file:,
                        // intent: or other schemes from a popup.
                        if (url != null && !url.equals("about:blank")) {
                            Uri uri = Uri.parse(url);
                            String scheme = uri.getScheme();
                            if ("http".equals(scheme) || "https".equals(scheme)) {
                                webView.loadUrl(url);
                            }
                        }
                        cleanup();
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        take(request.getUrl().toString());
                        return true;
                    }

                    @SuppressWarnings("deprecation")
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, String url) {
                        take(url);
                        return true;
                    }

                    @Override
                    public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                        take(url);
                    }

                    @Override
                    public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
                        if (request.isForMainFrame()) {
                            cleanup();
                        }
                    }
                });

                // The transport only works when the popup WebView is attached.
                addContentView(popup, new ViewGroup.LayoutParams(0, 0));
                ((WebView.WebViewTransport) resultMsg.obj).setWebView(popup);
                resultMsg.sendToTarget();
                return true;
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) ->
                startDownload(url, contentDisposition, mimetype));
    }

    /** True for pages served by eLMS itself, not by the sign-in providers. */
    private static boolean isElmsPage(String url) {
        if (url == null) {
            return false;
        }
        String host = Uri.parse(url).getHost();
        if (host == null) {
            return false;
        }
        // Locale.US: the default locale must not change host matching.
        host = host.toLowerCase(Locale.US);
        for (String suffix : ELMS_HOST_SUFFIXES) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Runs in every eLMS document. eLMS flips its theme with JavaScript (the
     * toggle is a javascript:void(0) link), so no navigation fires; a DOM
     * mutation is the earliest signal. The observer attaches to document (at
     * document-creation time documentElement can still be null), debounces
     * ~150 ms, computes the background luminance and only pings the bridge
     * when the result changed. The bridge then runs the normal chrome probe,
     * so the theme logic stays in one place.
     */
    private static final String THEME_WATCHER_SCRIPT =
            "(function(){if(window.__stielmsThemeWatch)return;window.__stielmsThemeWatch=true;"
                    + "var last=null,pending=false;"
                    + "function check(){pending=false;"
                    + "var el=document.body||document.documentElement;"
                    + "if(!el)return;"
                    + "var m=getComputedStyle(el).backgroundColor.match(/\\d+/g);"
                    + "var theme='light';"
                    + "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
                    + "if(theme!==last){last=theme;"
                    + "try{window.STIeLMSTheme.notifyThemeChanged();}catch(e){}}}"
                    + "function schedule(){if(pending)return;pending=true;setTimeout(check,150);}"
                    + "try{new MutationObserver(schedule).observe(document,"
                    + "{subtree:true,childList:true,attributes:true,characterData:true});}catch(e){}"
                    + "if(document.readyState==='loading'){"
                    + "document.addEventListener('DOMContentLoaded',schedule);}else{schedule();}})()";

    /** Installs the per-document theme watcher (the script allows one per document). */
    private void injectThemeWatcher(WebView view) {
        view.evaluateJavascript(THEME_WATCHER_SCRIPT, null);
    }

    /**
     * The only object exposed to page JavaScript: a no-argument ping carrying
     * no data in either direction. Calls are ignored unless the WebView is on
     * an eLMS page, so the sign-in providers get nothing out of it.
     */
    private final class ThemeBridge {
        @JavascriptInterface
        public void notifyThemeChanged() {
            runOnUiThread(() -> {
                if (webViewDestroyed) {
                    return;
                }
                if (isElmsPage(webView.getUrl())) {
                    syncChromeWithPage(webView);
                }
            });
        }
    }

    /**
     * Reads the page background, matches the system bars to it and keeps the
     * document scrollbars in the matching theme. Runs after every completed
     * navigation, on a watcher ping and as the offline fallback. The scrollbar
     * part is idempotent (it only touches the style element when it is missing
     * or stale), so a new document heals itself on the next run.
     */
    private void syncChromeWithPage(WebView view) {
        view.evaluateJavascript(
                "(function(){"
                        + "var el=document.body||document.documentElement;"
                        + "var c=getComputedStyle(el).backgroundColor;var m=c.match(/\\d+/g);"
                        + "var theme='light';"
                        + "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
                        + "var id='stielms-scrollbar',s=document.getElementById(id);"
                        + "if(theme==='dark'){"
                        + "if(!s){s=document.createElement('style');s.id=id;"
                        + "(document.head||document.documentElement).appendChild(s);}"
                        + "var css='::-webkit-scrollbar{width:12px!important;height:12px!important}'"
                        + "+'::-webkit-scrollbar-track{background:#0f0f11!important}'"
                        + "+'::-webkit-scrollbar-thumb{background:#3c3c42!important;border-radius:6px;"
                        + "border:2px solid #0f0f11!important}'"
                        + "+'::-webkit-scrollbar-thumb:hover{background:#55555c!important}'"
                        + "+'::-webkit-scrollbar-corner{background:#0f0f11!important}';"
                        + "if(s.textContent!==css)s.textContent=css;"
                        + "}else if(s){s.parentNode.removeChild(s);}"
                        + "return theme;})()",
                value -> {
                    // The result arrives as a JSON string: "dark" or "light".
                    String theme = value == null ? "" : value.replace("\"", "");
                    if ("dark".equals(theme) || "light".equals(theme)) {
                        applyChromeTheme(theme);
                    }
                });
    }

    /** Recolors the system bars and their icons; a repeated theme is skipped. */
    private void applyChromeTheme(String theme) {
        if (theme.equals(chromeTheme)) {
            return;
        }
        chromeTheme = theme;
        boolean dark = "dark".equals(theme);
        // Dark icons only exist from API 23 (status bar) and 26 (navigation
        // bar): below that a white bar would hide its icons, so keep it dark.
        boolean lightStatus = !dark && Build.VERSION.SDK_INT >= 23;
        boolean lightNav = !dark && Build.VERSION.SDK_INT >= 26;
        getWindow().setStatusBarColor(lightStatus ? CHROME_LIGHT : CHROME_DARK);
        getWindow().setNavigationBarColor(lightNav ? CHROME_LIGHT : CHROME_DARK);

        int flags = getWindow().getDecorView().getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= 23) {
            flags = lightStatus
                    ? flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    : flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            flags = lightNav
                    ? flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    : flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
        // The floating menu button keeps its dark pill background and white
        // glyph, so it stays readable on both the light and the dark chrome.
    }

    private void applyPrefs() {
        WebSettings s = webView.getSettings();
        s.setCacheMode(prefs.getBoolean("cache_first", false)
                ? WebSettings.LOAD_CACHE_ELSE_NETWORK
                : WebSettings.LOAD_DEFAULT);
        boolean blockImages = prefs.getBoolean("block_images", false);
        s.setLoadsImagesAutomatically(!blockImages);
        s.setBlockNetworkImage(blockImages);
    }

    /** Security-relevant settings shared by the main WebView and popups. */
    private static void harden(WebSettings s) {
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    }

    /** @return true when the URL was handled outside the WebView. */
    private boolean handleUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (scheme == null || scheme.equals("http") || scheme.equals("https")) {
            String host = uri.getHost();
            if (host != null) {
                // Locale.US: the default locale must not change host matching
                // (Turkish "I" lowercases to a dotless i).
                host = host.toLowerCase(Locale.US);
                for (String suffix : INTERNAL_HOST_SUFFIXES) {
                    if (host.equals(suffix) || host.endsWith("." + suffix)) {
                        return false;
                    }
                }
            }
            openExternal(uri);
            return true;
        }
        if (scheme.equals("intent")) {
            try {
                Intent intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                Uri data = intent.getData();
                String dataScheme = data == null ? null : data.getScheme();
                // Only ever open a web/mail link: a crafted intent: URL must not
                // be able to launch arbitrary components.
                if (!Intent.ACTION_VIEW.equals(intent.getAction()) || dataScheme == null
                        || !(dataScheme.equals("http") || dataScheme.equals("https")
                        || dataScheme.equals("mailto"))) {
                    // Refused for safety, but the user still gets the URL.
                    showLinkUnavailableDialog(url);
                    return true;
                }
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setComponent(null);
                intent.setSelector(null);
                startActivity(intent);
            } catch (Exception e) {
                showLinkUnavailableDialog(url);
            }
            return true;
        }
        if (scheme.equals("mailto") || scheme.equals("tel") || scheme.equals("sms")) {
            openExternal(uri);
            return true;
        }
        // Unknown scheme: there is no handler, so show the URL and let the
        // user copy it instead of swallowing the tap.
        showLinkUnavailableDialog(url);
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception e) {
            // No app handles it: hand the URL back to the user, don't dead-end.
            showLinkUnavailableDialog(uri.toString());
        }
    }

    /**
     * No app handled the link: show the URL, offer to copy it, and for web
     * links offer to load it in this WebView. Opening inside is always an
     * explicit choice - an external link is never silently redirected in.
     */
    private void showLinkUnavailableDialog(final String url) {
        Uri uri = url == null ? null : Uri.parse(url);
        String scheme = uri == null ? null : uri.getScheme();
        boolean web = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("Can't open link")
                .setMessage(shortenForDisplay(url))
                .setNegativeButton("Cancel", null);
        if (web && webView != null) {
            builder.setPositiveButton("Open inside the app",
                    (dialog, which) -> webView.loadUrl(url));
            builder.setNeutralButton("Copy link", (dialog, which) -> copyLink(url));
        } else {
            builder.setPositiveButton("Copy link", (dialog, which) -> copyLink(url));
        }
        builder.show();
    }

    /** Caps a URL shown in a dialog: data: URLs can be megabytes long. */
    private static String shortenForDisplay(String url) {
        if (url == null) {
            return "";
        }
        final int max = 300;
        return url.length() <= max ? url : url.substring(0, max) + "\u2026";
    }

    private void copyLink(String url) {
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || url == null) {
            Toast.makeText(this, "Nothing to copy", Toast.LENGTH_SHORT).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("Link", url));
        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show();
    }

    private void startDownload(String url, String contentDisposition, String mimetype) {
        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT < 29
                && checkCallingOrSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDownloadUrl = url;
            pendingDownloadDisposition = contentDisposition;
            pendingDownloadMime = mimetype;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE);
            return;
        }
        // Below API 23 the permission is granted at install time.
        enqueueDownload(url, contentDisposition, mimetype);
    }

    private void enqueueDownload(String url, String contentDisposition, String mimetype) {
        try {
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimetype);
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) {
                request.addRequestHeader("Cookie", cookies);
            }
            request.addRequestHeader("User-Agent", webView.getSettings().getUserAgentString());
            request.setMimeType(mimetype);
            request.setTitle(fileName);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            dm.enqueue(request);
            Toast.makeText(this, "Downloading " + fileName, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            // No cookie-less fallback: the file would just fail in another app.
            Toast.makeText(this, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE && pendingDownloadUrl != null) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                enqueueDownload(pendingDownloadUrl, pendingDownloadDisposition, pendingDownloadMime);
            } else {
                Toast.makeText(this, "Storage permission is needed to save the file", Toast.LENGTH_SHORT).show();
            }
            pendingDownloadUrl = null;
            pendingDownloadDisposition = null;
            pendingDownloadMime = null;
        }
    }

    private View buildOfflineView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(0xFFFFFFFF);
        int pad = dp(24);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("You're offline");
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);
        layout.addView(title);

        TextView message = new TextView(this);
        message.setText("This page isn't in the cache yet. Reconnect to the internet and try again.\nPages you already visited can still be shown from the cache.");
        message.setGravity(Gravity.CENTER);
        message.setPadding(0, pad / 2, 0, pad);
        layout.addView(message);

        Button retry = new Button(this);
        retry.setText("Retry");
        retry.setOnClickListener(v -> {
            offlineView.setVisibility(View.GONE);
            if (isOnline()) {
                webView.reload();
            } else {
                webView.loadUrl(webView.getUrl() != null ? webView.getUrl() : HOME_URL);
            }
        });
        layout.addView(retry);
        return layout;
    }

    /**
     * Shown instead of the WebView when the system engine is missing or
     * disabled: guidance only, no install automation.
     */
    private View buildWebViewUnavailableView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        int pad = dp(24);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("WebView unavailable");
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);
        layout.addView(title);

        TextView message = new TextView(this);
        message.setText("This app needs Android's WebView engine, but it is missing or disabled on this device.\n\n"
                + "Update \"Android System WebView\" and Chrome from the Play Store (or enable the WebView app in system settings), then open this app again.");
        message.setGravity(Gravity.CENTER);
        message.setPadding(0, pad / 2, 0, 0);
        layout.addView(message);
        return layout;
    }

    private void flushCookiesIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastFlushMs >= 30000) {
            lastFlushMs = now;
            CookieManager.getInstance().flush();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void scheduleMenuFade(View button) {
        if (fadeMenuButton == null) {
            return;
        }
        button.removeCallbacks(fadeMenuButton);
        button.postDelayed(fadeMenuButton, 4000);
    }

    @SuppressWarnings("deprecation") // NetworkInfo: the only API on 21-22, kept for minSdk 21.
    private boolean isOnline() {
        // shouldInterceptRequest asks for every resource: memoize briefly.
        long now = System.currentTimeMillis();
        if (now - networkCheckedAt < NETWORK_CHECK_TTL_MS) {
            return networkOnline;
        }
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        NetworkInfo info = cm.getActiveNetworkInfo();
        boolean online = info != null && info.isConnected();
        networkOnline = online;
        networkCheckedAt = now;
        return online;
    }

    /** Last network check, reused for a second (volatile: WebView IO threads share it). */
    private static final long NETWORK_CHECK_TTL_MS = 1000;
    private volatile long networkCheckedAt;
    private volatile boolean networkOnline;

    private void showOffline() {
        progress.setVisibility(View.GONE);
        offlineView.setVisibility(View.VISIBLE);
    }

    /**
     * Opens a compact, bottom-anchored control panel. The floating button stays
     * draggable, while the panel groups related controls into readable cards.
     * MenuItem objects are still created through the existing menu callbacks,
     * keeping the cache settings and action behavior in one place.
     */
    private void showOptionsMenu() {
        PopupMenu menuHost = new PopupMenu(this, menuButton);
        Menu menu = menuHost.getMenu();
        if (!onCreateOptionsMenu(menu) || !onPrepareOptionsMenu(menu)) return;

        cacheUsageViews.clear();
        Dialog dialog = new Dialog(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(10), dp(20), dp(18));
        sheet.setBackground(roundedBackground(0xFFF5F7FA, dp(26)));

        View handle = new View(this);
        handle.setBackground(roundedBackground(0xFFCBD5E1, dp(4)));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(42), dp(5));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(16);
        sheet.addView(handle, handleLp);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.VERTICAL);
        TextView title = menuText("STI eLMS", 21, 0xFF142B3B, true);
        TextView subtitle = menuText("Your learning space, ready offline", 12, 0xFF617487, false);
        heading.addView(title);
        heading.addView(subtitle);
        header.addView(heading, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView network = menuText(isOnline() ? "ONLINE" : "OFFLINE", 10, 0xFFFFFFFF, true);
        network.setGravity(Gravity.CENTER);
        network.setPadding(dp(12), dp(7), dp(12), dp(7));
        network.setBackground(roundedBackground(
                isOnline() ? 0xFF16856B : 0xFFB45309, dp(18)));
        header.addView(network);
        sheet.addView(header);

        TextView hint = menuText("Changes apply immediately. Update checks use GitHub Releases.",
                11, 0xFF718096, false);
        hint.setPadding(0, dp(5), 0, dp(14));
        sheet.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setClipToPadding(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addMenuSectionTitle(content, "QUICK ACTIONS");
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        addMenuActionTile(actions, "↻  Refresh", "Reload eLMS", menu.findItem(1), dialog);
        addMenuActionTile(actions, CrawlService.isRunning() ? "■  Stop caching" : "↓  Cache site",
                CrawlService.isRunning() ? "Stop the current crawl" : "Save pages for offline use",
                menu.findItem(CrawlService.isRunning() ? 8 : 7), dialog);
        content.addView(actions);

        addMenuSectionTitle(content, "BROWSING");
        LinearLayout browsing = menuCard(content);
        addMenuSwitchRow(browsing, "Cache-first mode",
                "Prefer saved pages before using the network.", menu.findItem(3));
        addMenuSwitchRow(browsing, "Data saver",
                "Block images to reduce mobile data usage.", menu.findItem(4));
        addMenuSwitchRow(browsing, "Auto-crawl dashboard",
                "Start caching after the dashboard loads.", menu.findItem(10));
        addMenuSwitchRow(browsing, "Wi-Fi Cache only",
                "Limit automatic background caching to Wi-Fi.", menu.findItem(14));

        addMenuSectionTitle(content, "OFFLINE CONTENT");
        TextView manage = menuText("Manage content types  ·  16 categories     ⌄",
                14, 0xFF163B52, true);
        manage.setPadding(dp(16), dp(15), dp(16), dp(15));
        manage.setBackground(roundedBackground(0xFFFFFFFF, dp(16)));
        LinearLayout.LayoutParams manageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        manageLp.bottomMargin = dp(8);
        content.addView(manage, manageLp);

        LinearLayout categories = new LinearLayout(this);
        categories.setOrientation(LinearLayout.VERTICAL);
        categories.setVisibility(View.GONE);
        LinearLayout categoryCard = menuCard(categories);
        addMenuSubheading(categoryCard, "Courses and activity");
        int[] courseIds = {20, 27, 28, 29, 30, 31, 32, 33};
        for (int id : courseIds) addCacheCategoryRow(categoryCard, menu.findItem(id));
        addMenuSubheading(categoryCard, "Files and web assets");
        int[] assetIds = {21, 22, 25, 23, 35, 24, 26, 34};
        for (int id : assetIds) addCacheCategoryRow(categoryCard, menu.findItem(id));
        content.addView(categories);
        manage.setOnClickListener(v -> {
            boolean show = categories.getVisibility() != View.VISIBLE;
            categories.setVisibility(show ? View.VISIBLE : View.GONE);
            manage.setText(show
                    ? "Hide content types  ·  16 categories     ⌃"
                    : "Manage content types  ·  16 categories     ⌄");
        });

        addMenuSectionTitle(content, "MAINTENANCE");
        LinearLayout maintenance = menuCard(content);
        addMenuActionRow(maintenance, "Cache limit", "Set offline storage size",
                menu.findItem(16), dialog);
        addMenuDivider(maintenance);
        addMenuActionRow(maintenance, "Clear cache", "Remove saved pages and files",
                menu.findItem(5), dialog);
        addMenuDivider(maintenance);
        addMenuActionRow(maintenance, "Debug log", "View diagnostics",
                menu.findItem(15), dialog);
        addMenuDivider(maintenance);
        addMenuActionRow(maintenance, "Check for updates", "Look for a newer GitHub release",
                menu.findItem(17), dialog);
        addMenuDivider(maintenance);
        addMenuActionRow(maintenance, "Hide floating button", "Bring it back with the side handle",
                menu.findItem(11), dialog);

        scroll.addView(new View(this), new ScrollView.LayoutParams(1, dp(4)));
        sheet.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView footer = menuText("STI eLMS  ·  Independent client", 10, 0xFF94A3B8, false);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(12), 0, 0);
        sheet.addView(footer);

        dialog.setContentView(sheet);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(ignored -> {
            if (menuDialog == dialog) menuDialog = null;
        });
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams params = window.getAttributes();
            params.gravity = Gravity.BOTTOM;
            params.width = ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = Math.round(getResources().getDisplayMetrics().heightPixels * 0.86f);
            params.dimAmount = 0.42f;
            window.setAttributes(params);
        }
        menuDialog = dialog;
        loadCacheUsage(menu);
    }

    private GradientDrawable roundedBackground(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private TextView menuText(String value, float size, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return text;
    }

    private void addMenuSectionTitle(LinearLayout parent, String title) {
        TextView label = menuText(title, 10, 0xFF64778A, true);
        label.setLetterSpacing(0.12f);
        label.setPadding(dp(3), dp(18), 0, dp(8));
        parent.addView(label);
    }

    private LinearLayout menuCard(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(4), dp(14), dp(4));
        card.setBackground(roundedBackground(0xFFFFFFFF, dp(16)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(card, lp);
        return card;
    }

    private void addMenuSubheading(LinearLayout parent, String title) {
        TextView label = menuText(title, 12, 0xFF1C526B, true);
        label.setPadding(0, dp(10), 0, dp(7));
        parent.addView(label);
    }

    private void addMenuDivider(LinearLayout parent) {
        View divider = new View(this);
        divider.setBackgroundColor(0xFFE9EEF2);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        parent.addView(divider, lp);
    }

    private void addMenuSwitchRow(LinearLayout parent, String title, String subtitle,
                                  MenuItem item) {
        if (item == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(10), dp(2), dp(10));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(menuText(title, 14, 0xFF1D3344, true));
        TextView description = menuText(subtitle, 11, 0xFF718096, false);
        description.setPadding(0, dp(3), dp(8), 0);
        words.addView(description);
        row.addView(words, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setChecked(item.isChecked());
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (checked != item.isChecked()) onOptionsItemSelected(item);
            button.setChecked(item.isChecked());
        });
        row.addView(toggle);
        parent.addView(row);
    }

    private void addCacheCategoryRow(LinearLayout parent, MenuItem item) {
        if (item == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(7), dp(2), dp(7));
        String label = cacheLabels.get(item.getItemId());
        TextView name = menuText(label == null ? item.getTitle().toString() : label,
                13, 0xFF33485A, false);
        cacheUsageViews.put(item.getItemId(), name);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setChecked(item.isChecked());
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (checked != item.isChecked()) onOptionsItemSelected(item);
            button.setChecked(item.isChecked());
        });
        row.addView(toggle);
        parent.addView(row);
    }

    private void addMenuActionTile(LinearLayout parent, String title, String subtitle,
                                   MenuItem item, Dialog dialog) {
        if (item == null) return;
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(14), dp(13), dp(10), dp(13));
        tile.setBackground(roundedBackground(0xFF173F56, dp(15)));
        TextView heading = menuText(title, 13, 0xFFFFFFFF, true);
        TextView detail = menuText(subtitle, 10, 0xFFD4E2EA, false);
        detail.setPadding(0, dp(4), 0, 0);
        tile.addView(heading);
        tile.addView(detail);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(6);
        parent.addView(tile, lp);
        tile.setOnClickListener(v -> {
            onOptionsItemSelected(item);
            dialog.dismiss();
        });
    }

    private void addMenuActionRow(LinearLayout parent, String title, String subtitle,
                                  MenuItem item, Dialog dialog) {
        if (item == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(12), dp(4), dp(12));
        TextView heading = menuText(title, 14, 0xFF1D3344, true);
        TextView detail = menuText(subtitle, 11, 0xFF718096, false);
        detail.setPadding(0, dp(3), 0, 0);
        row.addView(heading);
        row.addView(detail);
        parent.addView(row);
        row.setOnClickListener(v -> {
            onOptionsItemSelected(item);
            dialog.dismiss();
        });
    }

    /**
     * Fills the "What to cache" titles with the stored size per category. The
     * scan stats every payload file and parses every URL, so it runs off the UI
     * thread: the popup opens immediately and the titles update when it ends (a
     * dismissed popup's menu is simply updated unseen).
     */
    private void loadCacheUsage(Menu menu) {
        new Thread(() -> {
            Map<String, Long> usage = new HashMap<>();
            // Plain get/put (API 1) instead of Map#merge/Long::sum (API 24, minSdk is 21).
            offlineStore.visitEntries((url, mime, size) -> {
                String key = cacheKeyFor(url, mime);
                Long old = usage.get(key);
                usage.put(key, old == null ? size : old + size);
            });
            runOnUiThread(() -> applyCacheUsage(menu, usage));
        }, "cache-usage").start();
    }

    private void applyCacheUsage(Menu menu, Map<String, Long> usage) {
        for (int id : CACHE_IDS) {
            MenuItem item = menu.findItem(id);
            if (item == null) {
                continue;
            }
            String label = cacheLabels.get(id);
            if (label == null) {
                label = String.valueOf(id);
            }
            Long bytes = usage.get(cacheKey(id));
            String display = bytes == null || bytes == 0
                    ? label : label + "  ·  " + formatSize(bytes);
            item.setTitle(display);
            TextView usageLabel = cacheUsageViews.get(id);
            if (usageLabel != null) {
                usageLabel.setText(display);
            }
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        if (webView == null) {
            return false; // engine unavailable: there is nothing to control
        }
        MenuItem refresh = menu.add(Menu.NONE, 1, 0, "Refresh");
        refresh.setIcon(android.R.drawable.ic_menu_rotate);
        refresh.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);

        menu.add(Menu.NONE, 7, 1, "Cache site");
        menu.add(Menu.NONE, 8, 2, "Stop caching");
        menu.add(Menu.NONE, 3, 3, "Cache-first mode").setCheckable(true);
        menu.add(Menu.NONE, 4, 4, "Data saver").setCheckable(true);
        menu.add(Menu.NONE, 10, 5, "Auto-crawl").setCheckable(true);
        menu.add(Menu.NONE, 14, 6, "Wi-Fi Cache only").setCheckable(true);

        SubMenu cacheMenu = menu.addSubMenu(Menu.NONE, 12, 7, "What to cache");
        addCacheItem(cacheMenu, 20, 0, "Enrolled course");
        addCacheItem(cacheMenu, 27, 1, "Finished course");
        addCacheItem(cacheMenu, 28, 2, "Messages");
        addCacheItem(cacheMenu, 29, 3, "Notifications");
        addCacheItem(cacheMenu, 30, 4, "To-do");
        addCacheItem(cacheMenu, 31, 5, "Calendar");
        addCacheItem(cacheMenu, 32, 6, "Files and uploads");
        addCacheItem(cacheMenu, 33, 7, "Other pages");
        addCacheItem(cacheMenu, 21, 8, "Images");
        addCacheItem(cacheMenu, 22, 9, "Styles");
        addCacheItem(cacheMenu, 25, 10, "Scripts");
        addCacheItem(cacheMenu, 23, 11, "Documents");
        addCacheItem(cacheMenu, 35, 12, "PDF");
        addCacheItem(cacheMenu, 24, 13, "Video");
        addCacheItem(cacheMenu, 26, 14, "Audio");
        addCacheItem(cacheMenu, 34, 15, "Large files (over 10 MB)");
        menu.add(Menu.NONE, 16, 8, "Cache limit");
        menu.add(Menu.NONE, 5, 9, "Clear cache");
        menu.add(Menu.NONE, 11, 10, "Hide menu button");
        menu.add(Menu.NONE, 15, 11, "Debug log");
        menu.add(Menu.NONE, 17, 12, "Check for updates");
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        if (webView == null) {
            return false; // engine unavailable: there is nothing to control
        }
        MenuItem cacheFirst = menu.findItem(3);
        if (cacheFirst != null) {
            cacheFirst.setChecked(prefs.getBoolean("cache_first", false));
        }
        MenuItem blockImages = menu.findItem(4);
        if (blockImages != null) {
            blockImages.setChecked(prefs.getBoolean("block_images", false));
        }
        MenuItem autoCrawl = menu.findItem(10);
        if (autoCrawl != null) {
            autoCrawl.setChecked(prefs.getBoolean("auto_crawl", false));
        }
        // Sizes are filled in later by loadCacheUsage: the scan must not block
        // the menu from opening.
        for (int id : CACHE_IDS) {
            MenuItem item = menu.findItem(id);
            if (item != null) {
                String key = cacheKey(id);
                item.setChecked(prefs.getBoolean(key, SiteCrawler.defaultFor(key)));
                String label = cacheLabels.get(id);
                item.setTitle(label == null ? String.valueOf(id) : label);
            }
        }
        MenuItem stopCaching = menu.findItem(8);
        if (stopCaching != null) {
            stopCaching.setVisible(CrawlService.isRunning());
        }
        MenuItem wifiOnly = menu.findItem(14);
        if (wifiOnly != null) {
            wifiOnly.setChecked(prefs.getBoolean("wifi_only", true));
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case 1:
                offlineView.setVisibility(View.GONE);
                webView.reload();
                return true;
            case 3: {
                boolean value = !prefs.getBoolean("cache_first", false);
                prefs.edit().putBoolean("cache_first", value).apply();
                item.setChecked(value);
                applyPrefs();
                Toast.makeText(this, value ? "Cache-first mode" : "Network-first mode", Toast.LENGTH_SHORT).show();
                return true;
            }
            case 4: {
                boolean value = !prefs.getBoolean("block_images", false);
                prefs.edit().putBoolean("block_images", value).apply();
                item.setChecked(value);
                applyPrefs();
                Toast.makeText(this, value ? "Data saver on - images blocked" : "Data saver off",
                        Toast.LENGTH_SHORT).show();
                webView.reload();
                return true;
            }
            case 5:
                webView.clearCache(true);
                // Disk work (index + file deletes) off the main thread.
                new Thread(() -> {
                    offlineStore.clear();
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "Cache cleared", Toast.LENGTH_SHORT).show());
                }, "clear-cache").start();
                return true;
            case 7:
                startCrawl(true);
                return true;
            case 8:
                CrawlService.stop();
                return true;
            case 10: {
                boolean value = !prefs.getBoolean("auto_crawl", false);
                prefs.edit().putBoolean("auto_crawl", value).apply();
                item.setChecked(value);
                Toast.makeText(this, value ? "Auto-crawl enabled" : "Auto-crawl disabled", Toast.LENGTH_SHORT).show();
                if (value && !CrawlService.isRunning()) {
                    // Turning it on means "start caching now", not "next launch".
                    startCrawl(false);
                }
                return true;
            }
            case 11:
                prefs.edit().putBoolean("menu_hidden", true).apply();
                menuButton.setVisibility(View.GONE);
                edgeHandle.setVisibility(View.VISIBLE);
                Toast.makeText(this, "Menu hidden - tap the side handle to bring it back",
                        Toast.LENGTH_SHORT).show();
                return true;
            case 20:
            case 27:
            case 28:
            case 29:
            case 30:
            case 31:
            case 32:
            case 33:
            case 21:
            case 22:
            case 25:
            case 23:
            case 24:
            case 26:
            case 34:
            case 35: {
                int id = item.getItemId();
                String key = cacheKey(id);
                boolean value = !prefs.getBoolean(key, SiteCrawler.defaultFor(key));
                prefs.edit().putBoolean(key, value).apply();
                item.setChecked(value);
                // Prune on a worker: it scans the whole queue under the crawler lock.
                new Thread(CrawlService::pruneQueue, "queue-prune").start();
                String label = cacheLabels.get(id);
                if (label == null) {
                    label = key;
                }
                if (!value) {
                    offerDeleteForDisabledCategory(key, label);
                }
                Toast.makeText(this, label + (value ? ": cached" : ": skipped"),
                        Toast.LENGTH_SHORT).show();
                return true;
            }
            case 14: {
                boolean value = !prefs.getBoolean("wifi_only", true);
                prefs.edit().putBoolean("wifi_only", value).apply();
                item.setChecked(value);
                Toast.makeText(this, value
                        ? "Caching only on Wi-Fi"
                        : "Caching on any connection", Toast.LENGTH_SHORT).show();
                return true;
            }
            case 15:
                showDebugDialog();
                return true;
            case 16:
                showCacheLimitDialog();
                return true;
            case 17:
                UpdateChecker.checkNow(this, true);
                return true;
            default:
                return super.onOptionsItemSelected(item);
        }
    }

    private static final int REQ_NOTIF = 43;

    private void startCrawl(boolean manual) {
        if (CrawlService.isRunning()) {
            Toast.makeText(this, "Caching is already running", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!SiteCrawler.hasInternet(this)) {
            Toast.makeText(this, "No internet connection", Toast.LENGTH_SHORT).show();
            return;
        }
        // Never crawl the anonymous portal: require an eLMS session first.
        webView.evaluateJavascript(
                "document.querySelector('a[href=\"/log_in/form\"]') ? 'loggedout' : 'loggedin'",
                value -> {
                    if (value != null && value.contains("loggedout")) {
                        Toast.makeText(this,
                                "Log in to eLMS first - caching only runs while logged in",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    // Wi-Fi Cache only gates the automatic crawl; a manual start is consent.
                    boolean requireWifi = !manual && prefs.getBoolean("wifi_only", true);
                    requestNotificationPermissionIfNeeded();
                    String startUrl = webView.getUrl() != null ? webView.getUrl() : HOME_URL;
                    DebugLog.d("begin crawl seed=" + startUrl + " requireWifi=" + requireWifi);
                    DebugLog.d("settings: cache-first=" + prefs.getBoolean("cache_first", false)
                            + " data-saver=" + prefs.getBoolean("block_images", false)
                            + " wifi-only=" + prefs.getBoolean("wifi_only", true)
                            + " auto-crawl=" + prefs.getBoolean("auto_crawl", false)
                            + " limit=" + prefs.getInt("cache_limit_mb", DEFAULT_LIMIT_MB) + "MB");
                    if (DebugLog.isEnabled()) {
                        // Reading the store can parse the index: only when logging.
                        DebugLog.d("store before crawl: " + offlineStore.count() + " entries, "
                                + offlineStore.bytes() / (1024 * 1024) + " MB");
                    }
                    if (CrawlService.start(this, startUrl, requireWifi)) {
                        Toast.makeText(this, "Caching site", Toast.LENGTH_SHORT).show();
                    }
                });
    }

    private final Map<Integer, String> cacheLabels = new HashMap<>();
    private final Map<Integer, TextView> cacheUsageViews = new HashMap<>();
    private Dialog menuDialog;

    private void addCacheItem(SubMenu menu, int id, int order, String label) {
        menu.add(Menu.NONE, id, order, label).setCheckable(true);
        cacheLabels.put(id, label);
    }

    private static String cacheKeyFor(String url, String mime) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.US);
        if (m.contains("html") || m.contains("xml") || m.contains("json")) {
            String path = url.toLowerCase(Locale.US);
            try {
                URI uri = URI.create(url);
                if (uri.getPath() != null) {
                    path = uri.getPath().toLowerCase(Locale.US);
                }
            } catch (Exception ignored) {
            }
            if (path.contains("/inbox") || path.contains("/message")) {
                return "cache_messages";
            }
            if (path.contains("/notification")) {
                return "cache_notifications";
            }
            if (path.contains("to_do") || path.contains("todo")) {
                return "cache_todo";
            }
            if (path.contains("calendar")) {
                return "cache_calendar";
            }
            if (path.contains("/files/") || path.contains("/uploads/")
                    || path.contains("/download") || path.contains("/documents/")) {
                return "cache_files";
            }
            if (path.contains("/student_") || path.contains("/course") || path.contains("dashboard")) {
                return "cache_enrolled";
            }
            return "cache_other_pages";
        }
        if (m.startsWith("image/")) {
            return "cache_images";
        }
        if (m.contains("css") || m.contains("font") || m.contains("woff")) {
            return "cache_styles";
        }
        if (m.contains("javascript")) {
            return "cache_scripts";
        }
        if (m.startsWith("video/")) {
            return "cache_video";
        }
        if (m.startsWith("audio/")) {
            return "cache_audio";
        }
        if (m.contains("pdf")) {
            return "cache_pdf";
        }
        return "cache_docs";
    }

    private long storedBytes(String key) {
        long[] total = {0};
        offlineStore.visitEntries((url, mime, size) -> {
            if (key.equals(cacheKeyFor(url, mime))) {
                total[0] += size;
            }
        });
        return total[0];
    }

    /**
     * A "What to cache" item was turned off: scan its stored size off the UI
     * thread (the scan walks the whole index), then offer to delete it.
     */
    private void offerDeleteForDisabledCategory(String key, String label) {
        new Thread(() -> {
            long stored = storedBytes(key);
            if (stored > 0) {
                runOnUiThread(() -> showDeleteCachedDialog(key, label, stored));
            }
        }, "cache-size").start();
    }

    private void showDeleteCachedDialog(String key, String label, long stored) {
        if (isFinishing() || isDestroyed()) {
            return; // the scan outlived the activity: no dialog
        }
        if (prefs.getBoolean(key, SiteCrawler.defaultFor(key))) {
            return; // re-enabled while the scan ran: nothing to delete
        }
        new AlertDialog.Builder(this)
                .setTitle(label)
                .setMessage("Delete the cached " + label + " ("
                        + formatSize(stored) + ") now?")
                .setPositiveButton("Delete", (dialog, which) ->
                        new Thread(() -> {
                            long freed = offlineStore.removeMatching(
                                    (u, m) -> key.equals(cacheKeyFor(u, m)));
                            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                    "Freed " + formatSize(freed),
                                    Toast.LENGTH_SHORT).show());
                        }, "cache-delete").start())
                .setNegativeButton("Keep", null)
                .show();
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) {
            return "0 KB";
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return Math.max(1, bytes / 1024) + " KB";
    }

    private static final int[] CACHE_IDS = {20, 27, 28, 29, 30, 31, 32, 33, 21, 22, 25, 23, 35, 24, 26, 34};

    private static String cacheKey(int id) {
        switch (id) {
            case 20: return "cache_enrolled";
            case 27: return "cache_finished";
            case 28: return "cache_messages";
            case 29: return "cache_notifications";
            case 30: return "cache_todo";
            case 31: return "cache_calendar";
            case 32: return "cache_files";
            case 33: return "cache_other_pages";
            case 21: return "cache_images";
            case 22: return "cache_styles";
            case 25: return "cache_scripts";
            case 23: return "cache_docs";
            case 35: return "cache_pdf";
            case 24: return "cache_video";
            case 26: return "cache_audio";
            case 34: return "cache_large_files";
            default: return null;
        }
    }

    private boolean canPostNotifications() {
        return Build.VERSION.SDK_INT < 33
                || checkCallingOrSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNotificationPermissionIfNeeded() {
        if (!canPostNotifications()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) {
            // Run after the permission dialog closes. The checker itself
            // silently skips notification delivery when permission is denied.
            UpdateChecker.checkNow(this, false);
            return;
        }
        if (requestCode == REQ_WRITE && pendingDownloadUrl != null) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                enqueueDownload(pendingDownloadUrl, pendingDownloadDisposition, pendingDownloadMime);
            } else {
                Toast.makeText(this, "Storage permission is needed to save the file",
                        Toast.LENGTH_SHORT).show();
            }
            pendingDownloadUrl = null;
            pendingDownloadDisposition = null;
            pendingDownloadMime = null;
        }
    }

    private void showCacheLimitDialog() {
        int currentMb = prefs.getInt("cache_limit_mb", DEFAULT_LIMIT_MB);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        layout.setPadding(pad, pad, pad, pad);

        final TextView valueLabel = new TextView(this);
        valueLabel.setText(currentMb + " MB");

        SeekBar bar = new SeekBar(this);
        bar.setMax(79); // 100 MB .. 8 GB in 100 MB steps
        bar.setProgress(Math.max(0, Math.min(79, (currentMb - 100) / 100)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int mb = 100 + progress * 100;
                valueLabel.setText(mb >= 1000
                        ? String.format(Locale.US, "%.1f GB", mb / 1000.0)
                        : mb + " MB");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        layout.addView(valueLabel);
        layout.addView(bar);

        new AlertDialog.Builder(this)
                .setTitle("Cache limit")
                .setView(layout)
                .setPositiveButton("OK", (dialog, which) -> {
                    int mb = 100 + bar.getProgress() * 100;
                    prefs.edit().putInt("cache_limit_mb", mb).apply();
                    // Eviction touches the disk: do it in the background.
                    new Thread(() -> {
                        offlineStore.setLimitMb(mb);
                        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                "Cache limit: " + mb + " MB", Toast.LENGTH_SHORT).show());
                    }, "cache-limit").start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showDebugDialog() {
        // Reading the index and the log touches the disk: gather it off the UI
        // thread, then show the dialog.
        new Thread(() -> {
            final String text = buildDebugText();
            runOnUiThread(() -> showDebugDialogUi(text));
        }, "debug-log").start();
    }

    private String buildDebugText() {
        StringBuilder sb = new StringBuilder(DebugLog.dump());
        if (sb.length() == 0) {
            sb.append("(no log entries yet)\n");
        }
        sb.append("\n--- state ---\n")
                .append("offline entries: ").append(offlineStore.count()).append('\n')
                .append("offline bytes: ").append(offlineStore.bytes()).append('\n')
                .append("offline limit: ").append(offlineStore.limitBytes() / (1024 * 1024)).append(" MB\n")
                .append("crawler running: ").append(CrawlService.isRunning()).append('\n')
                .append("debug logging: ").append(DebugLog.isEnabled()).append('\n');
        sb.append("\n--- settings ---\n")
                .append("cache-first: ").append(prefs.getBoolean("cache_first", false)).append('\n')
                .append("data saver: ").append(prefs.getBoolean("block_images", false)).append('\n')
                .append("wifi only: ").append(prefs.getBoolean("wifi_only", true)).append('\n')
                .append("auto-crawl: ").append(prefs.getBoolean("auto_crawl", false)).append('\n')
                .append("cache limit: ").append(prefs.getInt("cache_limit_mb", DEFAULT_LIMIT_MB)).append(" MB\n")
                .append("what to cache: ");
        for (int id : CACHE_IDS) {
            String key = cacheKey(id);
            sb.append(key.replace("cache_", "")).append('=')
                    .append(prefs.getBoolean(key, SiteCrawler.defaultFor(key))).append(' ');
        }
        return sb.append('\n').toString();
    }

    private void showDebugDialogUi(String text) {
        if (isFinishing() || isDestroyed()) {
            return; // the log was gathered after the activity went away
        }
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(10);
        view.setTypeface(Typeface.MONOSPACE);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);

        CheckBox debugSwitch = new CheckBox(this);
        debugSwitch.setText("Debug logging");
        debugSwitch.setChecked(DebugLog.isEnabled());
        debugSwitch.setPadding(dp(12), dp(8), dp(12), 0);
        debugSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.edit().putBoolean("debug_log", isChecked).apply();
            DebugLog.setEnabled(isChecked);
        });

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.addView(debugSwitch);
        container.addView(scroll);

        new AlertDialog.Builder(this)
                .setTitle("Debug log")
                .setView(container)
                .setPositiveButton("Close", null)
                .setNeutralButton("Share", (dialog, which) -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, view.getText().toString());
                    startActivity(Intent.createChooser(send, "Share debug log"));
                })
                .setNegativeButton("Save", (dialog, which) -> saveDebugLog(view.getText().toString()))
                .show();
    }

    private void saveDebugLog(String text) {
        final File dir = getExternalFilesDir(null);
        if (dir == null) {
            Toast.makeText(this, "No storage available", Toast.LENGTH_SHORT).show();
            return;
        }
        final File file = new File(dir, "debug-log.txt");
        // Writing the log is disk work: keep it off the main thread.
        new Thread(() -> {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(text.getBytes("UTF-8"));
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Saved: " + file.getAbsolutePath(), Toast.LENGTH_LONG).show());
            } catch (IOException e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "save-debug-log").start();
    }

    /**
     * Rotation and screen-size changes are handled in place (the manifest's
     * configChanges keeps the WebView alive), so the floating button's saved
     * pixel position is not re-clamped by onCreate: do it here, or it can end
     * up off-screen after a rotation.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (menuButton == null) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) menuButton.getLayoutParams();
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        lp.leftMargin = Math.max(0, Math.min(lp.leftMargin, screenW - lp.width));
        lp.topMargin = Math.max(0, Math.min(lp.topMargin, screenH - lp.height));
        menuButton.setLayoutParams(lp);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CrawlService.setAppVisible(false);
        if (webView == null) {
            // WebView engine unavailable: CookieManager.getInstance() needs
            // the provider too, so don't touch it either.
            return;
        }
        CookieManager.getInstance().flush();
        if (Build.VERSION.SDK_INT >= 26) {
            // Drop the renderer to low priority while in the background:
            // less memory and battery, the page state stays intact.
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true);
        }
        webView.onPause();
        webView.pauseTimers(); // no JS timers / rendering while hidden
    }

    @Override
    protected void onResume() {
        super.onResume();
        CrawlService.setAppVisible(true);
        if (webView == null) {
            return; // WebView engine unavailable: nothing to resume
        }
        webView.resumeTimers();
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.onResume();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (webView == null) {
            return;
        }
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            webView.freeMemory();
        }
        // "UI hidden" (leaving the app) is not real memory pressure: clearing
        // the back/forward history on every backgrounding would lose the
        // user's navigation for nothing.
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL && level != TRIM_MEMORY_UI_HIDDEN) {
            // Last resort on weak devices: drop the back/forward history.
            webView.clearHistory();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) {
            webView.freeMemory();
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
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
    protected void onDestroy() {
        webViewDestroyed = true;
        if (menuDialog != null) {
            menuDialog.dismiss();
            menuDialog = null;
        }
        // Sign-in popups can outlive the activity (opened, never navigated):
        // destroy them here instead of leaking them and their renderers.
        // Their own cleanup checks this set first, so nothing is destroyed twice.
        for (WebView popup : new ArrayList<>(authPopups)) {
            ViewGroup parent = popup.getParent() instanceof ViewGroup
                    ? (ViewGroup) popup.getParent() : null;
            if (parent != null) {
                parent.removeView(popup);
            }
            popup.destroy();
        }
        authPopups.clear();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
