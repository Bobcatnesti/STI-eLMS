package ph.sti.elmscache;

import android.app.ActivityManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Breadth-first crawler that fills {@link OfflineStore} using the logged-in
 * WebView cookies. Runs only on Wi-Fi and backs off on weak hardware.
 */
class SiteCrawler {

    interface Listener {
        void onProgress(int cached, int queued, boolean paused, String note);
        void onFinished(String reason, int cached);
    }

    /** Which kinds of content the crawler is allowed to store. */
    static final class Config {
        boolean pages = true;
        boolean images = true;
        boolean styles = true;
        boolean scripts = true;
        boolean docs = true;
        boolean video = true;
        boolean audio = true;
    }

    private static final long DELAY_NORMAL_MS = 250;
    private static final long DELAY_WEAK_MS = 750;
    private static final long MAX_BYTES_NORMAL = 15L * 1024 * 1024;
    private static final long MAX_BYTES_WEAK = 5L * 1024 * 1024;
    private static final int MAX_PAGES_NORMAL = 2000;
    private static final int MAX_PAGES_WEAK = 800;
    private static final int MAX_SEEN = 20000;
    private static final long PAUSE_POLL_MS = 5000;
    private static final int MIN_BATTERY = 15;

    private static final Pattern LINK = Pattern.compile(
            "(?:href|src|action|data-src)\\s*=\\s*[\"']([^\"'#][^\"']*)[\"']",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CSS_URL = Pattern.compile(
            "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)", Pattern.CASE_INSENSITIVE);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final OfflineStore store;
    private final String userAgent;
    private final String startUrl;
    private final Listener listener;

    private final long delayMs;
    private final long maxBytes;
    private final int maxPages;
    private final Config config;
    private final boolean requireWifi;

    private volatile boolean running = true;

    SiteCrawler(Context context, OfflineStore store, String startUrl,
                 String userAgent, Config config, boolean requireWifi, Listener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.startUrl = startUrl;
        this.userAgent = userAgent;
        this.config = config;
        this.requireWifi = requireWifi;
        this.listener = listener;

        // Weak hardware: be gentle - one request at a time, longer pauses,
        // smaller files, fewer pages.
        ActivityManager am = (ActivityManager) this.context.getSystemService(Context.ACTIVITY_SERVICE);
        boolean weak = am != null && (am.isLowRamDevice() || am.getMemoryClass() <= 192);
        delayMs = weak ? DELAY_WEAK_MS : DELAY_NORMAL_MS;
        maxBytes = weak ? MAX_BYTES_WEAK : MAX_BYTES_NORMAL;
        maxPages = weak ? MAX_PAGES_WEAK : MAX_PAGES_NORMAL;
    }

    /** True when any network with internet is active (Wi-Fi or mobile data). */
    static boolean hasInternet(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
        @SuppressWarnings("deprecation")
        NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    /** True when the active network is Wi-Fi with internet. */
    static boolean isWifi(Context context) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return caps != null
                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
        @SuppressWarnings("deprecation")
        NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected()
                && info.getType() == ConnectivityManager.TYPE_WIFI;
    }

    static boolean isBatteryOk(Context context) {
        BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
        if (bm == null) {
            return true;
        }
        try {
            int level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            boolean charging = Build.VERSION.SDK_INT >= 23 && bm.isCharging();
            return charging || level <= 0 || level >= MIN_BATTERY;
        } catch (Exception e) {
            return true;
        }
    }

    boolean isRunning() {
        return running;
    }

    void stop() {
        running = false;
    }

    void start() {
        Thread worker = new Thread(this::run, "site-crawler");
        worker.start();
    }

    private void run() {
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        String first = stripFragment(startUrl);
        queue.add(first);
        seen.add(first);

        int cached = 0;
        String stopReason = null;

        while (running && !queue.isEmpty() && cached < maxPages) {
            boolean networkOk = requireWifi ? isWifi(context) : hasInternet(context);
            if (!networkOk) {
                report(cached, queue.size(), true, requireWifi
                        ? "Paused - waiting for Wi-Fi"
                        : "Paused - waiting for connection");
                sleep(PAUSE_POLL_MS);
                continue;
            }
            String url = queue.poll();
            report(cached, queue.size() + 1, false, null);

            Fetch fetch = fetch(url);
            if (fetch.stopReason != null) {
                stopReason = fetch.stopReason;
                break;
            }
            if (fetch.data != null && store.put(url, fetch.mime, fetch.data)) {
                cached++;
                String text = new String(fetch.data, StandardCharsets.UTF_8);
                if (isMarkup(fetch.mime)) {
                    extract(LINK, text, url, queue, seen);
                } else if (fetch.mime.contains("css")) {
                    extract(CSS_URL, text, url, queue, seen);
                }
            }
            sleep(delayMs);
        }

        running = false;
        String reason = stopReason;
        if (reason == null) {
            reason = queue.isEmpty() ? "Finished"
                    : (cached >= maxPages ? "Page limit reached" : "Stopped");
        }
        final String finalReason = reason;
        final int total = cached;
        main.post(() -> listener.onFinished(finalReason, total));
    }

    private static final class Fetch {
        String mime;
        byte[] data;
        String stopReason;
    }

    private Fetch fetch(String url) {
        Fetch result = new Fetch();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", userAgent);
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null) {
                connection.setRequestProperty("Cookie", cookie);
            }

            int code = connection.getResponseCode();
            String finalUrl = connection.getURL().toString();
            if (finalUrl.contains("login.microsoftonline") || finalUrl.contains("/log_in")) {
                result.stopReason = "Session expired - log in again";
                return result;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return result;
            }

            String contentType = connection.getContentType();
            String mime = contentType == null ? ""
                    : contentType.split(";")[0].trim().toLowerCase(Locale.US);
            if (mime.isEmpty()) {
                mime = guessMime(url);
            }
            long length = connection.getContentLength();
            if (length > maxBytes || !shouldCache(mime)) {
                return result;
            }
            try (InputStream in = connection.getInputStream()) {
                byte[] data = readAll(in);
                if (data != null) {
                    result.mime = mime;
                    result.data = data;
                }
            }
        } catch (IOException ignored) {
            // Network hiccup or malformed URL: skip it and continue.
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return result;
    }

    private boolean shouldCache(String mime) {
        if (mime.contains("html") || mime.contains("xml") || mime.contains("json")) {
            return config.pages;
        }
        if (mime.startsWith("image/")) {
            return config.images;
        }
        if (mime.contains("css") || mime.contains("font") || mime.contains("woff")) {
            return config.styles;
        }
        if (mime.contains("javascript")) {
            return config.scripts;
        }
        if (mime.startsWith("video/")) {
            return config.video;
        }
        if (mime.startsWith("audio/")) {
            return config.audio;
        }
        return config.docs;
    }

    private byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private void extract(Pattern pattern, String text, String base,
                         ArrayDeque<String> queue, Set<String> seen) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            enqueue(resolve(base, matcher.group(1)), queue, seen);
        }
    }

    private static String resolve(String base, String reference) {
        try {
            return new URI(base).resolve(reference.trim()).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private void enqueue(String url, ArrayDeque<String> queue, Set<String> seen) {
        if (url == null) {
            return;
        }
        url = stripFragment(url);
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return;
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (Exception e) {
            return;
        }
        String host = uri.getHost();
        if (host == null) {
            return;
        }
        host = host.toLowerCase(Locale.US);
        if (!host.equals("elms.sti.edu") && !host.endsWith(".sti.edu")) {
            return;
        }
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.US);
        if (path.contains("log_out") || path.contains("logout") || path.contains("sign_out")
                || path.contains("/delete") || path.contains("/auth/")) {
            return;
        }
        if (store.has(url)) {
            return; // incremental: already cached
        }
        if (seen.size() >= MAX_SEEN) {
            return;
        }
        if (seen.add(url)) {
            queue.add(url);
        }
    }

    private static boolean isMarkup(String mime) {
        return mime.contains("html") || mime.contains("xml");
    }

    private static String guessMime(String url) {
        String path = URI.create(url).getPath();
        if (path == null) {
            return "application/octet-stream";
        }
        int dot = path.lastIndexOf('.');
        if (dot >= 0) {
            String mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(path.substring(dot + 1).toLowerCase(Locale.US));
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    private static String stripFragment(String url) {
        int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(0, hash) : url;
    }

    private void report(int cached, int queued, boolean paused, String note) {
        main.post(() -> listener.onProgress(cached, queued, paused, note));
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            running = false;
            Thread.currentThread().interrupt();
        }
    }
}
