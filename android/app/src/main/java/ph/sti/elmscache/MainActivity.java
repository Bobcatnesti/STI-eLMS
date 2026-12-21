package ph.sti.elmscache;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Thin WebView wrapper around https://elms.sti.edu/ that keeps the HTTP cache
 * (and the login session) so repeat visits download as little as possible.
 */
public class MainActivity extends Activity {

    private static final String HOME_URL = "https://elms.sti.edu/";
    private static final int REQ_WRITE = 42;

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
    private SiteCrawler crawler;
    private boolean autoCrawlStarted;
    private TextView statusView;

    private String pendingDownloadUrl;
    private String pendingDownloadDisposition;
    private String pendingDownloadMime;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        offlineStore = new OfflineStore(this);

        FrameLayout root = new FrameLayout(this);

        webView = new WebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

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

        // Crawler status chip (hidden unless a crawl is running).
        statusView = new TextView(this);
        statusView.setTextSize(12);
        statusView.setTextColor(0xFFFFFFFF);
        statusView.setBackgroundColor(0xCC263238);
        int chipPad = dp(8);
        statusView.setPadding(chipPad, chipPad / 2, chipPad, chipPad / 2);
        statusView.setVisibility(View.GONE);
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.TOP;
        root.addView(statusView, statusLp);

        // Small floating menu button instead of a full action bar.
        TextView menuButton = new TextView(this);
        menuButton.setText("\u22ee");
        menuButton.setTextSize(22);
        menuButton.setTextColor(0xFFFFFFFF);
        menuButton.setGravity(Gravity.CENTER);
        menuButton.setBackgroundColor(0xCC263238);
        int buttonSize = dp(44);
        FrameLayout.LayoutParams menuLp = new FrameLayout.LayoutParams(buttonSize, buttonSize);
        menuLp.gravity = Gravity.BOTTOM | Gravity.END;
        menuLp.setMargins(0, 0, dp(16), dp(16));
        menuButton.setOnClickListener(v -> openOptionsMenu());
        root.addView(menuButton, menuLp);

        setContentView(root);
        configureWebView();

        if (savedInstanceState == null) {
            webView.loadUrl(HOME_URL);
        } else {
            webView.restoreState(savedInstanceState);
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
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        // Lean + secure: no file/content access, no geolocation, no form saving.
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);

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
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                CookieManager.getInstance().flush();
                if (!autoCrawlStarted && url != null && url.contains("user_dashboard")
                        && prefs.getBoolean("auto_crawl", true)
                        && SiteCrawler.isWifi(MainActivity.this)
                        && SiteCrawler.isBatteryOk(MainActivity.this)) {
                    autoCrawlStarted = true;
                    startCrawl();
                }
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
                if (Build.VERSION.SDK_INT < 23) {
                    showOffline();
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
                final WebView popup = new WebView(MainActivity.this);
                WebSettings ps = popup.getSettings();
                ps.setJavaScriptEnabled(true);
                ps.setDomStorageEnabled(true);
                ps.setUserAgentString(webView.getSettings().getUserAgentString());
                CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true);

                popup.setWebViewClient(new WebViewClient() {
                    private void take(String url) {
                        if (url == null || url.equals("about:blank")) {
                            return;
                        }
                        webView.loadUrl(url);
                        popup.destroy();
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

    private void applyPrefs() {
        WebSettings s = webView.getSettings();
        s.setCacheMode(prefs.getBoolean("cache_first", false)
                ? WebSettings.LOAD_CACHE_ELSE_NETWORK
                : WebSettings.LOAD_DEFAULT);
        boolean blockImages = prefs.getBoolean("block_images", false);
        s.setLoadsImagesAutomatically(!blockImages);
        s.setBlockNetworkImage(blockImages);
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
                host = host.toLowerCase();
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
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setComponent(null);
                intent.setSelector(null);
                startActivity(intent);
            } catch (Exception ignored) {
            }
            return true;
        }
        if (scheme.equals("mailto") || scheme.equals("tel") || scheme.equals("sms")) {
            openExternal(uri);
            return true;
        }
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception e) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show();
        }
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
            openExternal(Uri.parse(url));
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
        }
    }

    private View buildOfflineView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(0xFFFFFFFF);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean isOnline() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    private void showOffline() {
        progress.setVisibility(View.GONE);
        offlineView.setVisibility(View.VISIBLE);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        MenuItem refresh = menu.add(Menu.NONE, 1, 0, "Refresh");
        refresh.setIcon(android.R.drawable.ic_menu_rotate);
        refresh.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);

        MenuItem open = menu.add(Menu.NONE, 2, 1, "Open in browser");
        open.setIcon(android.R.drawable.ic_menu_view);
        open.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);

        menu.add(Menu.NONE, 3, 2, "Cache-first mode").setCheckable(true);
        menu.add(Menu.NONE, 4, 3, "Data saver (block images)").setCheckable(true);
        menu.add(Menu.NONE, 5, 4, "Clear cache");
        menu.add(Menu.NONE, 6, 5, "Log out");
        menu.add(Menu.NONE, 7, 6, "Cache site (Wi-Fi only)");
        menu.add(Menu.NONE, 8, 7, "Stop caching");
        menu.add(Menu.NONE, 9, 8, "Clear offline cache");
        menu.add(Menu.NONE, 10, 9, "Auto-crawl on Wi-Fi").setCheckable(true);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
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
            autoCrawl.setChecked(prefs.getBoolean("auto_crawl", true));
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
            case 2:
                openExternal(Uri.parse(webView.getUrl() != null ? webView.getUrl() : HOME_URL));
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
                webView.reload();
                return true;
            }
            case 5:
                webView.clearCache(true);
                Toast.makeText(this, "Cache cleared", Toast.LENGTH_SHORT).show();
                return true;
            case 6:
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
                WebStorage.getInstance().deleteAllData();
                webView.clearHistory();
                webView.loadUrl(HOME_URL);
                Toast.makeText(this, "Logged out", Toast.LENGTH_SHORT).show();
                return true;
            case 7:
                startCrawl();
                return true;
            case 8:
                if (crawler != null) {
                    crawler.stop();
                }
                return true;
            case 9:
                offlineStore.clear();
                Toast.makeText(this, "Offline cache cleared", Toast.LENGTH_SHORT).show();
                return true;
            case 10: {
                boolean value = !prefs.getBoolean("auto_crawl", true);
                prefs.edit().putBoolean("auto_crawl", value).apply();
                item.setChecked(value);
                Toast.makeText(this, value ? "Auto-crawl on Wi-Fi enabled" : "Auto-crawl disabled", Toast.LENGTH_SHORT).show();
                return true;
            }
            default:
                return super.onOptionsItemSelected(item);
        }
    }

    private void startCrawl() {
        if (crawler != null && crawler.isRunning()) {
            Toast.makeText(this, "Caching is already running", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!SiteCrawler.isWifi(this)) {
            Toast.makeText(this, "Connect to Wi-Fi first - caching never runs on mobile data or hotspot",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String startUrl = webView.getUrl() != null ? webView.getUrl() : HOME_URL;
        crawler = new SiteCrawler(this, offlineStore, startUrl,
                webView.getSettings().getUserAgentString(), new SiteCrawler.Listener() {
            @Override
            public void onProgress(int cached, int queued, boolean paused, String note) {
                statusView.setVisibility(View.VISIBLE);
                statusView.setText(paused
                        ? note
                        : "Caching: " + cached + " cached, " + queued + " queued");
            }

            @Override
            public void onFinished(String reason, int cached) {
                statusView.setVisibility(View.GONE);
                Toast.makeText(MainActivity.this,
                        reason + " - " + cached + " pages cached", Toast.LENGTH_LONG).show();
            }
        });
        crawler.start();
        Toast.makeText(this, "Caching site - Wi-Fi only", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        if (Build.VERSION.SDK_INT >= 26) {
            // Drop the renderer to low priority while in the background:
            // less memory and battery, the page state stays intact.
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true);
        }
        webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.onResume();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            webView.freeMemory();
            // Weak hardware: give up caching rather than fight the system for RAM.
            if (crawler != null && crawler.isRunning()) {
                crawler.stop();
                Toast.makeText(this, "Caching stopped (low memory)", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        if (crawler != null) {
            crawler.stop();
        }
        webView.destroy();
        super.onDestroy();
    }
}
