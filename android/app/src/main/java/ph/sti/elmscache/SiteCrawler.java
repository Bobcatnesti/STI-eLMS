package ph.sti.elmscache;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Breadth-first crawler that fills {@link OfflineStore} using the logged-in
 * WebView cookies. Gentle on the server, weak hardware and the user's data.
 */
class SiteCrawler {

    interface Listener {
        void onProgress(int cached, int queued, boolean paused, String note);
        void onFinished(String reason, int cached);
    }

    /** Which kinds of content the crawler is allowed to store. */
    static final class Config {
        boolean enrolled = defaultFor("cache_enrolled");
        boolean finished = defaultFor("cache_finished");
        boolean messages = defaultFor("cache_messages");
        boolean notifications = defaultFor("cache_notifications");
        boolean todo = defaultFor("cache_todo");
        boolean calendar = defaultFor("cache_calendar");
        boolean files = defaultFor("cache_files");
        boolean otherPages = defaultFor("cache_other_pages");
        boolean images = defaultFor("cache_images");
        boolean styles = defaultFor("cache_styles");
        boolean scripts = defaultFor("cache_scripts");
        boolean docs = defaultFor("cache_docs");
        boolean pdf = defaultFor("cache_pdf");
        boolean video = defaultFor("cache_video");
        boolean audio = defaultFor("cache_audio");
        boolean largeFiles = defaultFor("cache_large_files");
    }

    /**
     * The one place cache-type defaults live: everything on except Video and
     * Finished course. Used by Config, fromPrefs and the menu.
     */
    private static final Map<String, Boolean> CACHE_DEFAULTS;

    static {
        Map<String, Boolean> defaults = new java.util.HashMap<>();
        defaults.put("cache_enrolled", true);
        defaults.put("cache_finished", false);
        defaults.put("cache_messages", true);
        defaults.put("cache_notifications", true);
        defaults.put("cache_todo", true);
        defaults.put("cache_calendar", true);
        defaults.put("cache_files", true);
        defaults.put("cache_other_pages", true);
        defaults.put("cache_images", true);
        defaults.put("cache_styles", true);
        defaults.put("cache_scripts", true);
        defaults.put("cache_docs", true);
        defaults.put("cache_pdf", true);
        defaults.put("cache_video", false);
        defaults.put("cache_audio", true);
        defaults.put("cache_large_files", true);
        // Auto-crawl is opt-in: a fresh install must not start caching by itself.
        defaults.put("auto_crawl", false);
        CACHE_DEFAULTS = Collections.unmodifiableMap(defaults);
    }

    static boolean defaultFor(String key) {
        Boolean value = CACHE_DEFAULTS.get(key);
        return value == null || value;
    }

    /** Reads the "What to cache" selections from preferences. */
    static Config fromPrefs(SharedPreferences prefs) {
        Config config = new Config();
        config.enrolled = prefs.getBoolean("cache_enrolled", defaultFor("cache_enrolled"));
        config.finished = prefs.getBoolean("cache_finished", defaultFor("cache_finished"));
        config.messages = prefs.getBoolean("cache_messages", defaultFor("cache_messages"));
        config.notifications = prefs.getBoolean("cache_notifications", defaultFor("cache_notifications"));
        config.todo = prefs.getBoolean("cache_todo", defaultFor("cache_todo"));
        config.calendar = prefs.getBoolean("cache_calendar", defaultFor("cache_calendar"));
        config.files = prefs.getBoolean("cache_files", defaultFor("cache_files"));
        config.otherPages = prefs.getBoolean("cache_other_pages", defaultFor("cache_other_pages"));
        config.images = prefs.getBoolean("cache_images", defaultFor("cache_images"));
        config.styles = prefs.getBoolean("cache_styles", defaultFor("cache_styles"));
        config.scripts = prefs.getBoolean("cache_scripts", defaultFor("cache_scripts"));
        config.docs = prefs.getBoolean("cache_docs", defaultFor("cache_docs"));
        config.pdf = prefs.getBoolean("cache_pdf", defaultFor("cache_pdf"));
        config.video = prefs.getBoolean("cache_video", defaultFor("cache_video"));
        config.audio = prefs.getBoolean("cache_audio", defaultFor("cache_audio"));
        config.largeFiles = prefs.getBoolean("cache_large_files", defaultFor("cache_large_files"));
        return config;
    }

    // Content categories, in crawl order: what the user sees first is fetched
    // first. The value doubles as the queue priority.
    private static final int CAT_ENROLLED = 0;
    private static final int CAT_MESSAGES = 1;
    private static final int CAT_NOTIFICATIONS = 2;
    private static final int CAT_TODO = 3;
    private static final int CAT_CALENDAR = 4;
    private static final int CAT_FILES = 5;
    private static final int CAT_FINISHED = 6;
    private static final int CAT_OTHER = 7;

    private static final long DELAY_NORMAL_MS = 750;
    private static final long DELAY_WEAK_MS = 1500;
    private static final int MAX_PAGES_NORMAL = 20000;
    private static final int MAX_PAGES_WEAK = 4000;
    private static final int MAX_SEEN_NORMAL = 100000;
    private static final int MAX_SEEN_WEAK = 15000;
    private static final long PAUSE_POLL_MS = 5000;
    /** After a minute under memory pressure, resume anyway: the signal may never clear. */
    private static final long MEMORY_PAUSE_TIMEOUT_MS = 60000;
    private static final int MIN_BATTERY = 15;
    private static final long LARGE_FILE_BYTES = 10L * 1024 * 1024;
    /** Redirect hops followed by hand before treating the response as final. */
    private static final int MAX_REDIRECTS = 5;
    /** Markup/CSS is parsed in memory, so it keeps a hard cap even with large files on. */
    private static final long MARKUP_MAX_BYTES = 32L * 1024 * 1024;

    private static final Pattern LINK = Pattern.compile(
            "(?:href|src|action|data-src)\\s*=\\s*[\"']([^\"'#][^\"']*)[\"']",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CSS_URL = Pattern.compile(
            "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPLETED_COURSE_ID = Pattern.compile(
            "href=\"[^\"]*(?:course|classes|lesson)[^\"]*?(\\d{5,})\"",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_ID = Pattern.compile("(\\d{5,})");

    /** Queue entry ordered by category, then by discovery order. */
    private static final class Task implements Comparable<Task> {
        final String url;
        final int priority;
        final long seq;

        Task(String url, int priority, long seq) {
            this.url = url;
            this.priority = priority;
            this.seq = seq;
        }

        @Override
        public int compareTo(Task other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final OfflineStore store;
    private final String userAgent;
    private final String startUrl;
    private final Listener listener;

    private final long delayMs;
    private final int maxPages;
    private final int maxSeen;
    private final SharedPreferences prefs;
    private final boolean requireWifi;
    private final boolean weak;

    private volatile BlockingQueue<Task> queueRef;
    /** True while the queue is drained for a prune: the crawl is not over then. */
    private volatile boolean pruning;

    /** Course ids seen on the user's "Completed" page; such courses are finished. */
    private final Set<String> completedIds = Collections.synchronizedSet(new HashSet<>());
    private final AtomicLong sequence = new AtomicLong();

    private volatile boolean running = true;
    private volatile boolean memoryPaused;
    private volatile long memoryPausedSince;
    private volatile boolean background;

    void setBackground(boolean value) {
        background = value;
    }

    SiteCrawler(Context context, OfflineStore store, String startUrl,
                 String userAgent, boolean requireWifi, SharedPreferences prefs, Listener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.startUrl = startUrl;
        this.userAgent = userAgent;
        this.prefs = prefs;
        this.requireWifi = requireWifi;
        this.listener = listener;

        // Weak hardware: be gentle - fewer parallel downloads, longer pauses,
        // fewer pages.
        ActivityManager am = (ActivityManager) this.context.getSystemService(Context.ACTIVITY_SERVICE);
        weak = am != null && (am.isLowRamDevice() || am.getMemoryClass() <= 192);
        delayMs = weak ? DELAY_WEAK_MS : DELAY_NORMAL_MS;
        maxPages = weak ? MAX_PAGES_WEAK : MAX_PAGES_NORMAL;
        maxSeen = weak ? MAX_SEEN_WEAK : MAX_SEEN_NORMAL;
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

    /** Live settings: menu toggles take effect immediately, even mid-crawl. */
    private Config config() {
        return fromPrefs(prefs);
    }

    /** Drops queued URLs whose type the user just disabled. */
    synchronized void pruneQueue() {
        BlockingQueue<Task> queue = queueRef;
        if (queue == null) {
            return;
        }
        Config config = config();
        // Drain, filter, refill instead of Iterator.remove: on older Android
        // releases (OpenJDK-8 based libcore) PriorityBlockingQueue's iterator
        // remove() only nulls its own snapshot and leaves the queue unchanged.
        // The pruning flag tells the run loop and idle workers that a
        // momentarily empty queue is not the end of the crawl.
        pruning = true;
        try {
            java.util.List<Task> tasks = new java.util.ArrayList<>();
            queue.drainTo(tasks);
            int before = tasks.size();
            for (java.util.Iterator<Task> it = tasks.iterator(); it.hasNext(); ) {
                Task task = it.next();
                if (!shouldCache(task.url, guessMime(task.url), config)) {
                    it.remove();
                }
            }
            queue.addAll(tasks);
            DebugLog.d("pruned queue: " + (before - tasks.size()) + " dropped, "
                    + tasks.size() + " left");
        } finally {
            pruning = false;
        }
    }

    boolean isRunning() {
        return running;
    }

    void stop() {
        running = false;
    }

    /**
     * Pause while the system reports memory pressure; resumes when cleared or
     * after a minute. Synchronized: the trim-memory caller (service main
     * thread) and the worker's timeout can race otherwise, losing a pause.
     */
    synchronized void setMemoryPaused(boolean paused) {
        if (paused == memoryPaused) {
            return;
        }
        if (paused) {
            memoryPausedSince = System.currentTimeMillis();
        } else {
            memoryPausedSince = 0;
        }
        memoryPaused = paused;
        DebugLog.d(paused ? "crawl paused: memory pressure" : "crawl resumed: memory ok");
    }

    void start() {
        Thread worker = new Thread(this::run, "site-crawler");
        worker.start();
    }

    // Orchestrator: seeds queue, spawns 1-2 workers, blocks until drain/limit/stop; posts onFinished.
    private void run() {
        final BlockingQueue<Task> queue = new PriorityBlockingQueue<>();
        queueRef = queue;
        final Set<Long> seen = Collections.synchronizedSet(new HashSet<>());
        final AtomicInteger cached = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger processed = new AtomicInteger();
        final AtomicReference<String> stopReason = new AtomicReference<>();

        String first = allowedUrl(startUrl);
        if (first == null) {
            // Same rules as every enqueued link: https on an STI host only.
            DebugLog.w("seed rejected, falling back to home: " + startUrl);
            first = "https://elms.sti.edu/";
        }
        // Same path as a discovered link: policy, canonical dedupe key, task.
        enqueue(first, queue, seen);

        // Parallel downloads: 2 workers normally, 1 on weak hardware.
        // The server rate-limits, so we stay deliberately gentle.
        int workers = weak ? 1 : 2;
        Config config = config();
        DebugLog.d("crawl start seed=" + first + " workers=" + workers
                + (requireWifi ? " wifi-only" : "")
                + " types=" + (config.enrolled ? "enrolled " : "")
                + (config.finished ? "finished " : "")
                + (config.messages ? "messages " : "")
                + (config.notifications ? "notifications " : "")
                + (config.todo ? "todo " : "")
                + (config.calendar ? "calendar " : "")
                + (config.files ? "files " : "")
                + (config.otherPages ? "other " : "")
                + (config.images ? "images " : "")
                + (config.styles ? "styles " : "")
                + (config.scripts ? "scripts " : "")
                + (config.docs ? "docs " : "")
                + (config.video ? "video " : "")
                + (config.audio ? "audio" : ""));
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        for (int i = 0; i < workers; i++) {
            pool.execute(() -> worker(queue, seen, cached, inFlight, processed, stopReason));
        }

        while (running && cached.get() < maxPages) {
            // TODO F-39: the limit counts only stored pages; skipped pages don't count.
            if (stopReason.get() != null) {
                break;
            }
            // Queue check last: if it reports empty while a prune is running,
            // the pruning flag is still set (it clears only after the refill).
            if (inFlight.get() == 0 && !pruning && queue.isEmpty()) {
                break;
            }
            sleep(250);
        }
        running = false;
        queueRef = null;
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

    private Task newTask(String url) {
        return new Task(url, categoryOf(url), sequence.incrementAndGet());
    }

    // Consumer loop: priority dequeue -> pause/backoff gates -> fetch -> store -> link extraction.
    private void worker(BlockingQueue<Task> queue, Set<Long> seen,
                        AtomicInteger cached, AtomicInteger inFlight,
                        AtomicInteger processed, AtomicReference<String> stopReason) {
        while (running) {
            Task task;
            try {
                task = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (task == null) {
                // Exit only when nothing is queued or running. Same ordering as
                // the run loop: read the prune flag before the queue, so a
                // drain/refill in progress is never mistaken for the end.
                if (inFlight.get() == 0 && !pruning && queue.isEmpty()) {
                    return; // nothing queued and nothing running
                }
                continue;
            }
            String url = task.url;
            inFlight.incrementAndGet();
            try {
                if (cached.get() >= maxPages) {
                    return;
                }
                if (memoryPaused) {
                    if (memoryPausedSince > 0 && System.currentTimeMillis() - memoryPausedSince
                            > MEMORY_PAUSE_TIMEOUT_MS) {
                        // Android may never send a matching "memory ok" trim level;
                        // don't let the crawl stay paused forever.
                        setMemoryPaused(false);
                    } else {
                        queue.add(task);
                        report(cached.get(), queue.size(), true, "Paused - low memory");
                        sleep(2000);
                        continue;
                    }
                }
                // Already cached: still walk its links so a resumed crawl does
                // not miss pages reachable only through cached pages.
                if (store.has(url)) {
                    String mime = store.mimeOf(url);
                    if (mime != null && (isMarkup(mime) || mime.contains("css"))) {
                        byte[] cachedData = store.read(url);
                        if (cachedData != null) {
                            String text = new String(cachedData, StandardCharsets.UTF_8);
                            if (isMarkup(mime)) {
                                learnCompletedCourses(url, text);
                            }
                            int before = queue.size();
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
                    queue.add(task);
                    report(cached.get(), queue.size(), true, requireWifi
                            ? "Paused - waiting for Wi-Fi"
                            : "Paused - waiting for connection");
                    sleep(PAUSE_POLL_MS);
                    continue;
                }
                report(cached.get(), queue.size() + 1, false, null);

                Fetch fetch = fetch(url, keepClassOf(task.priority));
                if (fetch.stopReason != null) {
                    stopReason.compareAndSet(null, fetch.stopReason);
                    running = false;
                    return;
                }
                if (fetch.rateLimited) {
                    queue.add(task);
                    DebugLog.w("backing off 30s after rate limit");
                    sleep(30000);
                    continue;
                }
                if (fetch.stored) {
                    // Binary responses were streamed straight to disk by fetch().
                    cached.incrementAndGet();
                } else if (fetch.data != null
                        && store.put(url, fetch.mime, fetch.data, keepClassOf(task.priority))) {
                    cached.incrementAndGet();
                    // TODO F-26: decode with the Content-Type charset instead of assuming UTF-8.
                    String text = new String(fetch.data, StandardCharsets.UTF_8);
                    // Links resolve against the final URL after redirects, even
                    // though the copy is stored under the original URL.
                    String base = fetch.baseUrl != null ? fetch.baseUrl : url;
                    if (isMarkup(fetch.mime)) {
                        learnCompletedCourses(url, text);
                        extract(LINK, text, base, queue, seen);
                    } else if (fetch.mime.contains("css")) {
                        extract(CSS_URL, text, base, queue, seen);
                    }
                }
                sleep(background ? delayMs * 3 : delayMs); // politeness delay per worker
            } finally {
                inFlight.decrementAndGet();
                // Periodic snapshot of the frontier: size and next URL.
                if (processed.incrementAndGet() % 25 == 0) {
                    Task next = queue.peek();
                    DebugLog.d("queue " + queue.size()
                            + (next != null ? " next=" + next.url : " (empty)"));
                }
            }
        }
    }

    /** Learns finished-course ids from the user's "Completed" page. */
    // TODO F-42: regex heuristic on the completed page; structured data would be exact.
    private void learnCompletedCourses(String url, String html) {
        if (!pathOf(url).contains("/user/completed/")) {
            return;
        }
        Matcher matcher = COMPLETED_COURSE_ID.matcher(html);
        int before = completedIds.size();
        while (matcher.find()) {
            completedIds.add(matcher.group(1));
        }
        if (completedIds.size() != before) {
            DebugLog.d("learned completed course ids: " + completedIds.size());
        }
    }

    private static final class Fetch {
        String mime;
        byte[] data;
        /** Final URL after redirects: the base for link extraction. */
        String baseUrl;
        /** The body was streamed straight to the store, nothing kept in memory. */
        boolean stored;
        String stopReason;
        boolean rateLimited;
    }

    // Manual-redirect GET: per-hop cookie scoping, no HTTPS downgrade; streams binaries to disk.
    private Fetch fetch(String url, int keepClass) {
        Config config = config();
        Fetch result = new Fetch();
        HttpURLConnection connection = null;
        try {
            String currentUrl = url;
            int code;
            // Follow redirects by hand: HttpURLConnection forwards the Cookie
            // header to every redirect target, and its Set-Cookie headers could
            // only be attributed to the original URL.
            for (int hop = 0; ; hop++) {
                connection = (HttpURLConnection) new URL(currentUrl).openConnection();
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent", userAgent);
                // Transfer compressed: much less data for HTML/CSS/JS.
                connection.setRequestProperty("Accept-Encoding", "gzip");
                // Only hand session cookies to STI hosts: redirects must never
                // carry them to another domain.
                if (isStiHost(hostOf(currentUrl))) {
                    String cookie = CookieManager.getInstance().getCookie(currentUrl);
                    if (cookie != null) {
                        connection.setRequestProperty("Cookie", cookie);
                    }
                }

                code = connection.getResponseCode();

                // Persist refreshed session cookies under the URL that actually
                // answered (WebView's jar is not fed automatically).
                // TODO F-15: HttpURLConnection hides some raw response headers; a socket-level client would expose them all.
                Map<String, List<String>> headers = connection.getHeaderFields();
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("set-cookie")) {
                        for (String value : entry.getValue()) {
                            CookieManager.getInstance().setCookie(currentUrl, value);
                        }
                    }
                }

                String location = isRedirect(code) && hop < MAX_REDIRECTS
                        ? connection.getHeaderField("Location") : null;
                String next = location == null ? null : resolve(currentUrl, location);
                // Never downgrade to cleartext on a redirect.
                if (next == null || !next.toLowerCase(Locale.US).startsWith("https://")) {
                    break;
                }
                connection.disconnect();
                connection = null;
                currentUrl = next;
            }
            result.baseUrl = currentUrl;
            if (currentUrl.contains("login.microsoftonline") || currentUrl.contains("/log_in")) {
                result.stopReason = "Session expired - log in again";
                DebugLog.w("session expired at " + currentUrl);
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
            if (!shouldCache(url, mime, config)) {
                DebugLog.d("skip type " + mime + " " + url);
                return result;
            }
            long length = connection.getContentLength();
            if (!config.largeFiles && length > LARGE_FILE_BYTES) {
                DebugLog.d("skip large (" + length + "B) " + url);
                return result;
            }
            try (InputStream in = openStream(connection)) {
                long maxBytes = config.largeFiles ? Long.MAX_VALUE : LARGE_FILE_BYTES;
                if (isMarkup(mime) || mime.contains("css")) {
                    // Markup and CSS are parsed in memory for link extraction,
                    // so they keep a hard cap even when large files are allowed.
                    long cap = markupCapBytes();
                    int hint = length > 0
                            ? (int) Math.min(length, Math.min(8L * 1024 * 1024, cap)) : 8192;
                    byte[] data = readAll(in, Math.min(maxBytes, cap), hint);
                    if (data != null) {
                        result.mime = mime;
                        result.data = data;
                        DebugLog.d("200 " + mime + " " + data.length + "B " + url);
                    }
                } else if (store.putStream(url, mime, in, maxBytes, keepClass)) {
                    // Everything else (images, PDFs, video, audio, files) is
                    // streamed straight to disk: big responses never sit in
                    // the heap and can't OOM the app.
                    result.mime = mime;
                    result.stored = true;
                    DebugLog.d("200 " + mime + " streamed "
                            + (length > 0 ? length + "B " : "") + url);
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

    // MIME -> user toggle; HTML/XML/JSON gated by URL category.
    private boolean shouldCache(String url, String mime, Config config) {
        if (mime.contains("html") || mime.contains("xml") || mime.contains("json")) {
            switch (categoryOf(url)) {
                case CAT_ENROLLED:
                    return config.enrolled;
                case CAT_FINISHED:
                    return config.finished;
                case CAT_MESSAGES:
                    return config.messages;
                case CAT_NOTIFICATIONS:
                    return config.notifications;
                case CAT_TODO:
                    return config.todo;
                case CAT_CALENDAR:
                    return config.calendar;
                case CAT_FILES:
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
        if (mime.contains("pdf")) {
            return config.pdf;
        }
        if (mime.startsWith("audio/")) {
            return config.audio;
        }
        return config.docs;
    }

    /** Streams the response, decompressing gzip when the server honoured it. */
    private static InputStream openStream(HttpURLConnection connection) throws IOException {
        InputStream raw = connection.getInputStream();
        String encoding = connection.getContentEncoding();
        if (encoding != null && encoding.toLowerCase(Locale.US).contains("gzip")) {
            return new java.util.zip.GZIPInputStream(raw);
        }
        return raw;
    }

    /**
     * Markup is buffered in memory (byte buffer, its copy and the decoded
     * string), so the hard cap is also bounded by the heap: 32 MB on a
     * small-heap phone would peak at several times that per worker.
     */
    private static long markupCapBytes() {
        return Math.min(MARKUP_MAX_BYTES, Runtime.getRuntime().maxMemory() / 8);
    }

    /** One log line per process: a crawl can hit many oversized pages. */
    private static final AtomicBoolean MARKUP_CAP_LOGGED = new AtomicBoolean();

    // Bounded buffered read; null if over cap (OOM guard).
    private byte[] readAll(InputStream in, long limit, int initialCapacity) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(initialCapacity);
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limit) {
                if (MARKUP_CAP_LOGGED.compareAndSet(false, true)) {
                    DebugLog.w("markup over cap, skipped (" + limit + " bytes)");
                }
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String pathOf(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path != null) {
                return path.toLowerCase(Locale.US);
            }
        } catch (Exception ignored) {
        }
        return url.toLowerCase(Locale.US);
    }

    /**
     * What the user sees first is crawled first: course content, then the
     * dashboard widgets, then files, finished courses and the rest.
     */
    private int categoryOf(String url) {
        String path = pathOf(url);
        if (path.contains("/inbox") || path.contains("/message")) {
            return CAT_MESSAGES;
        }
        if (path.contains("/notification")) {
            return CAT_NOTIFICATIONS;
        }
        if (path.contains("to_do") || path.contains("todo")) {
            return CAT_TODO;
        }
        if (path.contains("calendar")) {
            return CAT_CALENDAR;
        }
        if (path.contains("/files/") || path.contains("/uploads/")
                || path.contains("/download") || path.contains("/documents/")) {
            return CAT_FILES;
        }
        if (path.contains("/student_") || path.contains("/course") || path.contains("dashboard")) {
            return isFinishedCourse(url) ? CAT_FINISHED : CAT_ENROLLED;
        }
        return CAT_OTHER;
    }

    private boolean isFinishedCourse(String url) {
        if (completedIds.isEmpty()) {
            return false;
        }
        Matcher ids = URL_ID.matcher(url);
        while (ids.find()) {
            if (completedIds.contains(ids.group(1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Eviction weight: when the store is full, low values are deleted first.
     * Finished courses go before enrolled ones, other pages before files, etc.
     */
    private static int keepClassOf(int category) {
        switch (category) {
            case CAT_ENROLLED: return 7;
            case CAT_MESSAGES: return 6;
            case CAT_NOTIFICATIONS: return 5;
            case CAT_TODO: return 4;
            case CAT_CALENDAR: return 3;
            case CAT_FILES: return 2;
            case CAT_FINISHED: return 0;
            default: return 1;
        }
    }

    private void extract(Pattern pattern, String text, String base,
                         BlockingQueue<Task> queue, Set<Long> seen) {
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

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private void enqueue(String url, BlockingQueue<Task> queue, Set<Long> seen) {
        url = allowedUrl(url);
        if (url == null) {
            return;
        }
        if (seen.size() >= maxSeen) {
            return;
        }
        if (seen.add(hash64(canonicalize(url)))) {
            queue.add(newTask(url));
        }
    }

    /**
     * The one URL policy for seeds and discovered links: https on STI hosts
     * only, no redirect helpers, no destructive/auth paths.
     *
     * @return the cleaned URL when it is safe to crawl, else null.
     */
    private static String allowedUrl(String url) {
        if (url == null) {
            return null;
        }
        url = stripFragment(url);
        if (!url.startsWith("https://")) {
            return null;
        }
        String lower = url.toLowerCase(Locale.US);
        // Redirect helpers: they just bounce to a target that is crawled anyway.
        if (lower.contains("select_language") || lower.contains("/account/configure")) {
            return null;
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (Exception e) {
            return null;
        }
        String host = uri.getHost();
        if (host == null) {
            return null;
        }
        host = host.toLowerCase(Locale.US);
        if (!host.equals("elms.sti.edu") && !host.endsWith(".sti.edu")) {
            return null;
        }
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.US);
        // TODO F-17: GET can still have side effects; this deny-list is best effort.
        if (path.contains("log_out") || path.contains("logout") || path.contains("sign_out")
                || path.contains("/delete") || path.contains("/auth/")) {
            return null;
        }
        return url;
    }

    private static String hostOf(String url) {
        try {
            return new URI(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }

    /** True for sti.edu or any *.sti.edu host. */
    private static boolean isStiHost(String host) {
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.US);
        return host.equals("sti.edu") || host.endsWith(".sti.edu");
    }

    /** 64-bit FNV-1a: URLs cost ~8 bytes instead of a whole string each. */
    // TODO F-33: 64-bit FNV can collide; a Set of URLs would be exact at a memory cost.
    private static long hash64(String value) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    /**
     * Dedup key: same page reached through cosmetic or per-section variants
     * counts once (e.g. student_lesson/show/N?lesson_id=X&section_id=Y).
     */
    private static String canonicalize(String url) {
        if (url.indexOf('?') < 0) {
            return url; // no query: nothing to strip, skip the URI parse
        }
        try {
            URI uri = new URI(url);
            String query = uri.getQuery();
            if (query == null) {
                return url;
            }
            StringBuilder kept = new StringBuilder();
            for (String part : query.split("&")) {
                String name = part.split("=")[0].toLowerCase(Locale.US);
                if (name.equals("excalibur-click") || name.equals("section_id")) {
                    continue;
                }
                if (kept.length() > 0) {
                    kept.append('&');
                }
                kept.append(part);
            }
            return new URI(uri.getScheme(), uri.getAuthority(), uri.getPath(),
                    kept.length() == 0 ? null : kept.toString(), null).toString();
        } catch (Exception e) {
            return url;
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

    private volatile long lastReportMs;
    private volatile int lastReportCached = -1;
    private volatile boolean lastReportPaused;

    private void report(int cached, int queued, boolean paused, String note) {
        long now = System.currentTimeMillis();
        // Throttle main-thread posts: at most 1/s unless something changed a lot.
        if (!paused && !lastReportPaused && now - lastReportMs < 1000
                && cached - lastReportCached < 5) {
            return;
        }
        lastReportMs = now;
        lastReportCached = cached;
        lastReportPaused = paused;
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
