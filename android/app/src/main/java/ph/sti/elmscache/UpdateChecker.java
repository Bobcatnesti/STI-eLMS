package ph.sti.elmscache;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.Manifest;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Checks the repository's latest published release and reports newer builds. */
public final class UpdateChecker {
    private static final String API_URL =
            "https://api.github.com/repos/" + BuildConfig.UPDATE_REPOSITORY + "/releases/latest";
    private static final String RELEASES_URL =
            "https://github.com/" + BuildConfig.UPDATE_REPOSITORY + "/releases";
    private static final String CHANNEL_ID = "app_updates";
    private static final int NOTIFICATION_ID = 7301;
    private static final int JOB_ID = 7301;
    private static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UpdateChecker() {}

    // Persisted periodic JobScheduler job (API 21+); survives reboot.
    public static void scheduleDaily(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return;
        JobScheduler scheduler =
                (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        JobInfo.Builder builder = new JobInfo.Builder(JOB_ID,
                new ComponentName(context, UpdateCheckJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setPeriodic(CHECK_INTERVAL_MS, 2L * 60L * 60L * 1000L);
        } else {
            builder.setPeriodic(CHECK_INTERVAL_MS);
        }
        scheduler.schedule(builder.build());
    }

    public static void checkNow(Context context, boolean userInitiated) {
        check(context.getApplicationContext(), userInitiated, null);
    }

    // Async GitHub latest-release query; one notification per tag, toast only if user-initiated.
    static void check(Context context, boolean userInitiated, Runnable completion) {
        Thread worker = new Thread(() -> {
            boolean connected = false;
            boolean updateAvailable = false;
            String latestTag = null;
            String releaseUrl = RELEASES_URL;
            String releaseName = null;
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(API_URL).openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(7000);
                connection.setReadTimeout(7000);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                connection.setRequestProperty("User-Agent", "STI-eLMS-UpdateChecker");
                int status = connection.getResponseCode();
                if (status != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("GitHub API returned HTTP " + status);
                }
                StringBuilder body = new StringBuilder();
                try (InputStream stream = connection.getInputStream();
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null && body.length() < 1_000_000) {
                        body.append(line);
                    }
                }
                JSONObject release = new JSONObject(body.toString());
                latestTag = release.optString("tag_name", "");
                releaseUrl = release.optString("html_url", RELEASES_URL);
                releaseName = release.optString("name", latestTag);
                connected = !latestTag.isEmpty();
                String currentTag = BuildConfig.VERSION_NAME;
                updateAvailable = connected && compareVersions(latestTag, currentTag) > 0;
                if (updateAvailable) {
                    String lastNotified = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                            .getString("last_update_notified", "");
                    if (!latestTag.equals(lastNotified)) {
                        if (postUpdateNotification(context, latestTag, releaseName, releaseUrl)) {
                            context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                                    .edit().putString("last_update_notified", latestTag).apply();
                        }
                    }
                }
            } catch (Exception e) {
                DebugLog.d("update check unavailable: " + e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }

            final boolean ok = connected;
            final boolean available = updateAvailable;
            final String tag = latestTag;
            MAIN.post(() -> {
                if (userInitiated) {
                    String message = !ok
                            ? "Couldn't check GitHub for updates. Try again later."
                            : available
                                ? "Update available: " + tag
                                : "You're using the latest version.";
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                }
                if (completion != null) completion.run();
            });
        }, "github-update-check");
        worker.setDaemon(true);
        worker.start();
    }

    // False when not posted (no permission), so the tag stays un-notified.
    private static boolean postUpdateNotification(Context context, String tag,
                                                  String releaseName, String releaseUrl) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "App updates", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("Notifications when a new STI eLMS version is published.");
            manager.createNotificationChannel(channel);
        }
        Intent openRelease = new Intent(Intent.ACTION_VIEW,
                Uri.parse(releaseUrl == null || releaseUrl.isEmpty() ? RELEASES_URL : releaseUrl));
        PendingIntent pending = PendingIntent.getActivity(context, 7301, openRelease,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
        String displayName = releaseName == null || releaseName.isEmpty() ? tag : releaseName;
        builder.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("STI eLMS update available")
                .setContentText(displayName + " is ready. Tap to view the release and downloads.")
                .setStyle(new Notification.BigTextStyle().bigText(
                        displayName + " is available on GitHub. Tap to see what's changed and download the right build."))
                .setContentIntent(pending)
                .setAutoCancel(true);
        try {
            manager.notify(NOTIFICATION_ID, builder.build());
            return true;
        } catch (SecurityException e) {
            DebugLog.d("update notification permission unavailable: " + e.getMessage());
            return false;
        }
    }

    /** Numeric comparison for tags such as v0.1.42 and app versions such as 0.1.42. */
    static int compareVersions(String left, String right) {
        List<Long> a = numbers(left);
        List<Long> b = numbers(right);
        int size = Math.max(a.size(), b.size());
        for (int i = 0; i < size; i++) {
            long av = i < a.size() ? a.get(i) : 0L;
            long bv = i < b.size() ? b.get(i) : 0L;
            if (av != bv) return Long.compare(av, bv);
        }
        return 0;
    }

    private static List<Long> numbers(String value) {
        List<Long> result = new ArrayList<>();
        Matcher matcher = Pattern.compile("\\d+").matcher(value == null ? "" : value);
        while (matcher.find()) {
            try {
                result.add(Long.parseLong(matcher.group()));
            } catch (NumberFormatException ignored) {
                result.add(Long.MAX_VALUE);
            }
        }
        return result;
    }
}
