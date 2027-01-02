package ph.sti.elmscache;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.webkit.WebSettings;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Keeps the offline crawl alive in the background (foreground service), so
 * closing the app no longer abandons a run. The notification shows progress,
 * ETA and storage, and offers a Stop action.
 */
public class CrawlService extends Service {

    private static final String CHANNEL_ID = "crawl";
    private static final int NOTIF_ID = 1001;
    private static final String ACTION_START = "ph.sti.elmscache.CRAWL_START";
    private static final String ACTION_STOP = "ph.sti.elmscache.CRAWL_STOP";
    private static final String EXTRA_URL = "url";
    private static final String EXTRA_REQUIRE_WIFI = "require_wifi";

    // Volatile: the menu and the queue-prune thread read it while the service's
    // main thread assigns it.
    private static volatile SiteCrawler crawler;

    private NotificationManager notificationManager;
    private SharedPreferences prefs;
    private long crawlStartMs;
    private long lastNotifMs;
    private String lastNotifText;
    /** Set when the crawl is over: late progress posts must not resurrect the notification. */
    private boolean finished;

    static boolean isRunning() {
        // One read: the main thread can clear the field between two reads.
        SiteCrawler current = crawler;
        return current != null && current.isRunning();
    }

    /** @return false when the system refused to start the service. */
    static boolean start(Context context, String startUrl, boolean requireWifi) {
        Intent intent = new Intent(context, CrawlService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URL, startUrl)
                .putExtra(EXTRA_REQUIRE_WIFI, requireWifi);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            return true;
        } catch (RuntimeException e) {
            // Android 12+ refuses foreground-service starts from the background.
            DebugLog.w("crawl service start failed: " + e);
            Toast.makeText(context, "Could not start caching in the background",
                    Toast.LENGTH_LONG).show();
            return false;
        }
    }

    static void stop() {
        SiteCrawler current = crawler;
        if (current != null) {
            current.stop();
        }
    }

    /** Re-filters the crawl queue after a "What to cache" toggle changed. */
    static void pruneQueue() {
        // Runs on a worker thread while the main thread may clear the field.
        SiteCrawler current = crawler;
        if (current != null) {
            current.pruneQueue();
        }
    }

    /** Crawl slower while the app is not on screen (battery). */
    static void setAppVisible(boolean visible) {
        SiteCrawler current = crawler;
        if (current != null) {
            current.setBackground(!visible);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        DebugLog.setEnabled(prefs.getBoolean("debug_log", false));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // STOP action handler; else foregrounds and launches a singleton crawler.
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stop();
            // No crawl to finish (e.g. the process was restarted): the service
            // itself must go, or it lingers in the foreground forever.
            if (!isRunning()) {
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } else {
                    stopForeground(true);
                }
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (isRunning()) {
            return START_NOT_STICKY;
        }

        finished = false;
        ensureChannel();
        startForeground(NOTIF_ID, buildNotification("Starting...", storageLine(0), true, false, 0, 0));

        crawlStartMs = System.currentTimeMillis();
        String startUrl = intent != null && intent.getStringExtra(EXTRA_URL) != null
                ? intent.getStringExtra(EXTRA_URL) : "https://elms.sti.edu/";
        boolean requireWifi = intent == null
                || intent.getBooleanExtra(EXTRA_REQUIRE_WIFI, prefs.getBoolean("wifi_only", true));

        String userAgent = WebSettings.getDefaultUserAgent(this).replace("; wv", "");
        // R-03: callbacks run on the main thread after the crawl may already have
        // been replaced. Comparing against the current crawler keeps a late
        // onFinished from a stopped crawl from tearing down a newly started one.
        final SiteCrawler[] self = new SiteCrawler[1];
        SiteCrawler started = new SiteCrawler(this, OfflineStore.getInstance(this), startUrl, userAgent,
                requireWifi, prefs, new SiteCrawler.Listener() {
                    @Override
                    public void onProgress(int cached, int queued, boolean paused, String note) {
                        if (crawler == self[0]) {
                            updateNotification(cached, queued, paused, note);
                        }
                    }

                    @Override
                    public void onFinished(String reason, int cached) {
                        if (crawler == self[0]) {
                            finishNotification(reason, cached);
                        }
                    }
                });
        self[0] = started;
        crawler = started;
        started.start();
        // TODO F-38: no wake lock; the crawl can stall while the device deep-sleeps.
        return START_NOT_STICKY;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        SiteCrawler current = crawler;
        if (current == null || !current.isRunning()) {
            return;
        }
        // "UI hidden" (leaving the app) is not memory pressure: the whole
        // point of the foreground service is to keep crawling in background.
        if (level == TRIM_MEMORY_UI_HIDDEN) {
            return;
        }
        current.setMemoryPaused(level >= TRIM_MEMORY_RUNNING_LOW);
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                        "Offline caching", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("Progress of the offline site crawler");
                notificationManager.createNotificationChannel(channel);
            }
        }
    }

    private String storageLine(int queued) {
        OfflineStore store = OfflineStore.getInstance(this);
        long used = store.bytes();
        long usedMb = used / (1024 * 1024);
        long limitMb = Math.max(1, store.limitBytes() / (1024 * 1024));
        long entries = Math.max(1, store.count());
        long avgBytes = used / entries;
        long estMb = Math.min(limitMb, (used + queued * avgBytes) / (1024 * 1024));
        return "Storage " + usedMb + " / " + limitMb + " MB \u00b7 est. " + estMb + " MB";
    }

    // Progress notification: Stop action; Android 16 Live Update, else storage-usage bar.
    private Notification buildNotification(String text, String storage,
                                           boolean ongoing, boolean paused,
                                           int cached, int queued) {
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setSmallIcon(ongoing
                        ? android.R.drawable.stat_sys_download
                        : android.R.drawable.stat_sys_download_done)
                .setContentTitle(paused ? "Caching paused"
                        : (ongoing ? "Caching STI eLMS" : "Caching finished"))
                .setContentText(text)
                .setSubText(storage)
                .setStyle(new Notification.BigTextStyle().bigText(text + "\n" + storage))
                .setContentIntent(contentIntent)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true);

        if (ongoing) {
            Intent stopIntent = new Intent(this, CrawlService.class).setAction(ACTION_STOP);
            int stopFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                stopFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent stopPending = PendingIntent.getService(this, 1, stopIntent, stopFlags);
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending);
        }

        // Android 16+ promotes the ongoing notification into the status-bar
        // chip when it carries a ProgressStyle; older releases get the plain
        // progress bar instead.
        if (!ongoing || !applyLiveUpdate(builder, cached, queued, paused)) {
            OfflineStore store = OfflineStore.getInstance(this);
            long usedMb = store.bytes() / (1024 * 1024);
            long limitMb = Math.max(1, store.limitBytes() / (1024 * 1024));
            builder.setProgress((int) limitMb, (int) Math.min(usedMb, limitMb), false);
        }
        return builder.build();
    }

    /**
     * Android 16+ Live Updates: an ongoing notification with a ProgressStyle
     * is promoted into the status-bar chip (the "island" around the camera).
     * ProgressStyle and the promotion APIs are API 36, newer than this
     * project's compileSdk 35, so they are built reflectively and skipped
     * silently on releases without them.
     *
     * @return true when the live-update style was applied.
     */
    private boolean applyLiveUpdate(Notification.Builder builder, int cached,
                                    int queued, boolean paused) {
        if (Build.VERSION.SDK_INT < 36) {
            return false;
        }
        try {
            Class<?> styleClass = Class.forName("android.app.Notification$ProgressStyle");
            Class<?> segmentClass = Class.forName("android.app.Notification$ProgressStyle$Segment");
            Object style = styleClass.getConstructor().newInstance();

            // Real crawl progress: cached pages as the done segment, the current
            // queue as the remaining one, so the max is cached + queued.
            Object done = segmentClass.getConstructor(int.class).newInstance(Math.max(1, cached));
            segmentClass.getMethod("setColor", int.class).invoke(done, 0xFF4FC3F7);
            List<Object> segments = new ArrayList<>(2);
            segments.add(done);
            if (queued > 0) {
                Object remaining = segmentClass.getConstructor(int.class).newInstance(queued);
                segmentClass.getMethod("setColor", int.class).invoke(remaining, 0xFF455A64);
                segments.add(remaining);
            }
            styleClass.getMethod("setProgressSegments", List.class).invoke(style, segments);
            styleClass.getMethod("setProgress", int.class).invoke(style, cached);
            styleClass.getMethod("setStyledByProgress", boolean.class).invoke(style, true);

            builder.getClass().getMethod("setStyle",
                    Class.forName("android.app.Notification$Style")).invoke(builder, style);
            builder.getClass().getMethod("setRequestPromotedOngoing", boolean.class)
                    .invoke(builder, true);
            // The chip shows [icon] [cutout] [short text]: keep the text a
            // grouped number ("1,234") so larger counts stay readable.
            builder.getClass().getMethod("setShortCriticalText", String.class)
                    .invoke(builder, paused ? "Paused"
                            : String.format(Locale.US, "%,d", cached));
            return true;
        } catch (Throwable t) {
            // OEM without the API, reflection blocked: the plain notification stays.
            DebugLog.w("live update style unavailable: " + t);
            return false;
        }
    }

    // ETA from mean throughput; deduped + throttled (1.5s).
    private void updateNotification(int cached, int queued, boolean paused, String note) {
        if (finished) {
            return; // a late onProgress after onFinished must not re-post
        }
        // ETA from the observed rate (pages per ms since this crawl started).
        String eta = "";
        if (!paused && cached > 0 && queued > 0 && crawlStartMs > 0) {
            long elapsed = Math.max(1, System.currentTimeMillis() - crawlStartMs);
            double pagesPerMs = (double) cached / elapsed;
            long etaMin = (long) (queued / pagesPerMs / 60000);
            eta = etaMin >= 60 ? (etaMin / 60) + "h " + (etaMin % 60) + "m" : etaMin + "m";
        }
        String text = paused ? note
                : cached + " cached, " + queued + " queued"
                        + (eta.isEmpty() ? "" : " \u00b7 ETA " + eta);
        long now = System.currentTimeMillis();
        if (text.equals(lastNotifText) || now - lastNotifMs < 1500) {
            return;
        }
        lastNotifMs = now;
        lastNotifText = text;
        notificationManager.notify(NOTIF_ID,
                buildNotification(text, storageLine(queued), true, paused, cached, queued));
    }

    private void finishNotification(String reason, int cached) {
        finished = true;
        // The crawler is done: don't keep the Service reachable from a static.
        crawler = null;
        String pages = cached + (cached == 1 ? " page cached" : " pages cached");
        notificationManager.notify(NOTIF_ID, buildNotification(
                reason + " - " + pages, storageLine(0), false, false, cached, 0));
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_DETACH);
        } else {
            stopForeground(false);
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (crawler != null) {
            crawler.stop();
            crawler = null;
        }
        super.onDestroy();
    }
}
