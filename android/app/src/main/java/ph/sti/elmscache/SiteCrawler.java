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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
        boolean coursePages = true;
        boolean files = true;
        boolean otherPages = true;
        boolean images = true;
        boolean styles = true;
        boolean scripts = true;
        boolean docs = true;
        boolean video = true;
        boolean audio = true;
    }

    private static final long DELAY_NORMAL_MS = 750;
    private static final long DELAY_WEAK_MS = 1500;
    private static final int MAX_PAGES_NORMAL = 20000;
    private static final int MAX_PAGES_WEAK = 4000;
    private static final int MAX_SEEN = 100000;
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
    private final int maxPages;
    private final Config config;
    private final boolean requireWifi;
    private final boolean weak;

    private volatile boolean running = true;
    private volatile boolean memoryPaused;

    SiteCrawler(Context context, OfflineStore store, String startUrl,
                 String userAgent, Config config, boolean requireWifi, Listener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.startUrl = startUrl;
        this.userAgent = userAgent;
        this.config = config;
        this.requireWifi = requireWifi;
        this.listener = listener;

        // Weak hardware: be gentle - fewer parallel downloads, longer pauses,
        // fewer pages.
        ActivityManager am = (ActivityManager) this.context.getSystemService(Context.ACTIVITY_SERVICE);
        weak = am != null && (am.isLowRamDevice() || am.getMemoryClass() <= 192);
        delayMs = weak ? DELAY_WEAK_MS : DELAY_NORMAL_MS;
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

    /** Pause while the system reports memory pressure; resumes when cleared. */
    void setMemoryPaused(boolean paused) {
        if (memoryPaused != paused) {
            DebugLog.d(paused ? "crawl paused: memory pressure" : "crawl resumed: memory ok");
        }
        memoryPaused = paused;
    }

    void start() {
        Thread worker = new Thread(this::run, "site-crawler");
        worker.start();
    }

    private void run() {
        // Priority queue: enrolled-course content first, then files/uploads,
        // then the rest of the website.
        final BlockingQueue<String> queue = new PriorityBlockingQueue<>(64,
                Comparator.comparingInt(SiteCrawler::priorityOf)
                        .thenComparing(Comparator.naturalOrder()));
        final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
        final AtomicInteger cached = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicReference<String> stopReason = new AtomicReference<>();

        String first = stripFragment(startUrl);
        seen.add(first);
        queue.add(first);

        // Parallel downloads: 2 workers normally, 1 on weak hardware.
        // The server rate-limits, so we stay deliberately gentle.
        int workers = weak ? 1 : 2;
        DebugLog.d("crawl start seed=" + first + " workers=" + workers
                + (requireWifi ? " wifi-only" : "")
                + " types=" + (config.coursePages ? "course " : "") + (config.files ? "files " : "")
                + (config.otherPages ? "other " : "") + (config.images ? "images " : "")
                + (config.styles ? "styles " : "") + (config.scripts ? "scripts " : "")
                + (config.docs ? "docs " : "") + (config.video ? "video " : "")
                + (config.audio ? "audio" : ""));
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        for (int i = 0; i < workers; i++) {
            pool.execute(() -> worker(queue, seen, cached, inFlight, stopReason));
        }

        while (running && cached.get() < maxPages) {
            if (stopReason.get() != null) {
                break;
            }
            if (queue.isEmpty() && inFlight.get() == 0) {
                break;
            }
            sleep(250);
        }
        running = false;
        pool.shutdownNow();

        String reason = stopReason.get();
        if (reason == null) {
            reason = queue.isEmpty() && inFlight.get() == 0
                    ? "Finished"
                    : (cached.get() >= maxPages ? "Page limit reached" : "Stopped");
        }
        final String finalReason = reason;
        final int total = cached.get();
        DebugLog.d("crawl end: " + reason + " cached=" + total
                + " queue=" + queue.size() + " seen=" + seen.size());
        main.post(() -> listener.onFinished(finalReason, total));
    }

    private void worker(BlockingQueue<String> queue, Set<String> seen,
                        AtomicInteger cached, AtomicInteger inFlight,
                        AtomicReference<String> stopReason) {
        while (running) {
            String url;
            try {
                url = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (url == null) {
                if (inFlight.get() == 0) {
                    return; // nothing queued and nothing running
                }
                continue;
            }
            inFlight.incrementAndGet();
            try {
                if (cached.get() >= maxPages) {
                    return;
                }
                if (memoryPaused) {
                    queue.add(url);
                    report(cached.get(), queue.size(), true, "Paused - low memory");
                    sleep(2000);
                    continue;
                }
                // Already cached: still walk its links so a resumed crawl does
                // not miss pages reachable only through cached pages.
                if (store.has(url)) {
                    String mime = store.mimeOf(url);
                    if (mime != null && (isMarkup(mime) || mime.contains("css"))) {
                        byte[] cachedData = store.read(url);
                        if (cachedData != null) {
                            int before = queue.size();
                            String text = new String(cachedData, StandardCharsets.UTF_8);
                            extract(LINK, text, url, queue, seen);
                            if (mime.contains("css")) {
                                extract(CSS_URL, text, url, queue, seen);
                            }
                            int added = queue.size() - before;
                            if (added > 0) {
                                DebugLog.d("cached page walked: " + url + " +" + added + " links");
                            }
                        }
                    }
                    continue;
                }
                boolean networkOk = requireWifi ? isWifi(context) : hasInternet(context);
                if (!networkOk) {
                    queue.add(url);
                    report(cached.get(), queue.size(), true, requireWifi
                            ? "Paused - waiting for Wi-Fi"
                            : "Paused - waiting for connection");
                    sleep(PAUSE_POLL_MS);
                    continue;
                }
                report(cached.get(), queue.size() + 1, false, null);

                Fetch fetch = fetch(url);
                if (fetch.stopReason != null) {
                    stopReason.compareAndSet(null, fetch.stopReason);
                    running = false;
                    return;
                }
                if (fetch.rateLimited) {
                    queue.add(url);
                    DebugLog.w("backing off 30s after rate limit");
                    sleep(30000);
                    continue;
                }
                if (fetch.data != null && store.put(url, fetch.mime, fetch.data)) {
                    cached.incrementAndGet();
                    String text = new String(fetch.data, StandardCharsets.UTF_8);
                    if (isMarkup(fetch.mime)) {
                        extract(LINK, text, url, queue, seen);
                    } else if (fetch.mime.contains("css")) {
                        extract(CSS_URL, text, url, queue, seen);
                    }
                }
                sleep(delayMs); // politeness delay per worker
            } finally {
                inFlight.decrementAndGet();
            }
        }
    }

    private static final class Fetch {
        String mime;
        byte[] data;
        String stopReason;
        boolean rateLimited;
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

            // Persist refreshed session cookies (WebView's jar is not fed automatically).
            Map<String, List<String>> headers = connection.getHeaderFields();
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("set-cookie")) {
                    for (String value : entry.getValue()) {
                        CookieManager.getInstance().setCookie(url, value);
                    }
                }
            }

            String finalUrl = connection.getURL().toString();
            if (finalUrl.contains("login.microsoftonline") || finalUrl.contains("/log_in")) {
                result.stopReason = "Session expired - log in again";
                DebugLog.w("session expired at " + finalUrl);
                return result;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                if (code == 429 || code == 503) {
                    // Rate limited: back off and retry this URL later.
                    DebugLog.w("rate limited (" + code + ") " + url);
                    result.rateLimited = true;
                    return result;
                }
                DebugLog.d(code + " " + url);
                return result;
            }

            String contentType = connection.getContentType();
            String mime = contentType == null ? ""
                    : contentType.split(";")[0].trim().toLowerCase(Locale.US);
            if (mime.isEmpty()) {
                mime = guessMime(url);
            }
            if (!shouldCache(url, mime)) {
                DebugLog.d("skip type " + mime + " " + url);
                return result;
            }
            try (InputStream in = connection.getInputStream()) {
                byte[] data = readAll(in);
                if (data != null) {
                    result.mime = mime;
                    result.data = data;
                    DebugLog.d("200 " + mime + " " + data.length + "B " + url);
                }
            }
        } catch (IOException e) {
            DebugLog.w("fetch error " + url + ": " + e.getMessage());
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return result;
    }

    private boolean shouldCache(String url, String mime) {
        if (mime.contains("html") || mime.contains("xml") || mime.contains("json")) {
            switch (priorityOf(url)) {
                case 0:
                    return config.coursePages;
                case 1:
                    return config.files;
                default:
                    return config.otherPages;
            }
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
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /**
     * Crawl order: 0 = enrolled course content, 1 = files/uploads,
     * 2 = the rest of the website.
     */
    private static int priorityOf(String url) {
        String lower = url.toLowerCase(Locale.US);
        String path = lower;
        try {
            String parsed = URI.create(lower).getPath();
            if (parsed != null) {
                path = parsed;
            }
        } catch (Exception ignored) {
        }
        if (path.contains("/student_") || path.contains("/course")
                || path.contains("dashboard")) {
            return 0;
        }
        if (path.contains("/files/") || path.contains("/uploads/")
                || path.contains("/download") || path.contains("/documents/")) {
            return 1;
        }
        return 2;
    }

    private void extract(Pattern pattern, String text, String base,
                         BlockingQueue<String> queue, Set<String> seen) {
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

    private void enqueue(String url, BlockingQueue<String> queue, Set<String> seen) {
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
