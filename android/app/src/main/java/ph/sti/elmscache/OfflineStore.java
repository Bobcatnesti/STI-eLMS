package ph.sti.elmscache;

import android.content.Context;
import android.webkit.WebResourceResponse;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Disk store for crawled pages/assets plus a small TSV index.
 * Thread-safe: the crawler writes from its worker thread while the WebView
 * reads from its IO threads.
 */
class OfflineStore {

    static final long DEFAULT_LIMIT_BYTES = 500L * 1024 * 1024;

    static final class Entry {
        final String file;
        final String mime;
        final long time;
        final long size;
        /** Higher = kept longer when the store is full. */
        final int keepClass;

        Entry(String file, String mime, long time, long size, int keepClass) {
            this.file = file;
            this.mime = mime;
            this.time = time;
            this.size = size;
            this.keepClass = keepClass;
        }
    }

    private final File dir;
    private final File indexPath;
    private final Map<String, Entry> index = new ConcurrentHashMap<>();
    // Read outside the lock (bytes(), limitBytes()), written under it.
    private volatile long totalSize;
    private volatile long maxTotalBytes;
    private boolean loaded;

    private static OfflineStore instance;

    /** One instance per process: the UI and the crawl service share it. */
    static synchronized OfflineStore getInstance(Context context) {
        if (instance == null) {
            instance = new OfflineStore(context.getApplicationContext());
        }
        return instance;
    }

    private OfflineStore(Context context) {
        dir = new File(context.getFilesDir(), "offline-cache");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        indexPath = new File(dir, "index.tsv");
        int limitMb = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getInt("cache_limit_mb", (int) (DEFAULT_LIMIT_BYTES / (1024 * 1024)));
        maxTotalBytes = limitMb * 1024L * 1024L;
    }

    /** Parses the index on first use instead of on the main thread at startup. */
    private synchronized void ensureLoaded() {
        if (!loaded) {
            load();
            loaded = true;
        }
    }

    long limitBytes() {
        return maxTotalBytes;
    }

    /** Applies a new limit immediately: evicts the oldest entries if needed. */
    synchronized void setLimitMb(int mb) {
        maxTotalBytes = mb * 1024L * 1024L;
        if (evictIfNeeded()) {
            compactIndex();
        }
    }

    private synchronized void load() {
        if (!indexPath.isFile()) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(indexPath))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\t");
                if (parts.length >= 5) {
                    try {
                        int keepClass = parts.length >= 6 ? Integer.parseInt(parts[5]) : 0;
                        Entry entry = new Entry(parts[1], parts[2],
                                Long.parseLong(parts[3]), Long.parseLong(parts[4]), keepClass);
                        Entry old = index.put(parts[0], entry);
                        if (old != null) {
                            totalSize -= old.size;
                        }
                        totalSize += entry.size;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        // Drop files left behind by a crash between writing the data file and
        // its index line (or by an interrupted eviction): the index is truth.
        Set<String> referenced = new HashSet<>();
        for (Entry entry : index.values()) {
            referenced.add(entry.file);
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && !file.getName().equals(indexPath.getName())
                        && !referenced.contains(file.getName())) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
    }

    boolean has(String url) {
        ensureLoaded();
        Entry entry = index.get(url);
        return entry != null && new File(dir, entry.file).isFile();
    }

    int count() {
        ensureLoaded();
        return index.size();
    }

    long bytes() {
        ensureLoaded();
        return totalSize;
    }

    WebResourceResponse open(String url) {
        ensureLoaded();
        Entry entry = index.get(url);
        if (entry == null) {
            return null;
        }
        File file = new File(dir, entry.file);
        if (!file.isFile()) {
            return null;
        }
        try {
            InputStream in = new FileInputStream(file);
            String mime = entry.mime.toLowerCase(Locale.US);
            boolean textual = mime.startsWith("text/") || mime.contains("json")
                    || mime.contains("javascript") || mime.contains("xml");
            return new WebResourceResponse(entry.mime, textual ? "UTF-8" : null, in);
        } catch (IOException e) {
            return null;
        }
    }

    String mimeOf(String url) {
        ensureLoaded();
        Entry entry = index.get(url);
        return entry == null ? null : entry.mime;
    }

    byte[] read(String url) {
        ensureLoaded();
        Entry entry = index.get(url);
        if (entry == null) {
            return null;
        }
        File file = new File(dir, entry.file);
        if (!file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    /** @return true when the response was stored. */
    synchronized boolean put(String url, String mime, byte[] data, int keepClass) {
        ensureLoaded();
        if (data.length > maxTotalBytes) {
            return false;
        }
        String name = sha1(url);
        File file = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        } catch (IOException e) {
            return false;
        }
        Entry old = index.put(url,
                new Entry(name, mime, System.currentTimeMillis(), data.length, keepClass));
        if (old != null) {
            totalSize -= old.size;
        }
        totalSize += data.length;
        boolean evicted = evictIfNeeded();
        appendIndex(url);
        if (evicted) {
            compactIndex();
        } else {
            compactIndexIfBloated();
        }
        return true;
    }

    /**
     * Streams a response body straight to disk instead of buffering it in the
     * heap: safe for multi-hundred-MB PDFs and videos on weak phones.
     * The stream is consumed but not closed: the caller owns it.
     *
     * @param maxBytes cap for this response (e.g. the large-file limit), <= 0 = store limit.
     * @return true when the response was stored.
     */
    boolean putStream(String url, String mime, InputStream in, long maxBytes, int keepClass) {
        ensureLoaded();
        long limit = maxBytes <= 0 ? maxTotalBytes : Math.min(maxBytes, maxTotalBytes);
        String name = sha1(url);
        File file = new File(dir, name);
        long written = 0;
        // Stream to the final file outside the lock: a big download must not
        // stall the notification or a concurrent settings change.
        try (FileOutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                written += read;
                if (written > limit) {
                    out.close();
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                    DebugLog.d("skip oversized stream " + url);
                    return false;
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return false;
        }
        synchronized (this) {
            if (written > maxTotalBytes) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return false;
            }
            Entry old = index.put(url,
                    new Entry(name, mime, System.currentTimeMillis(), written, keepClass));
            if (old != null) {
                totalSize -= old.size;
            }
            totalSize += written;
            boolean evicted = evictIfNeeded();
            appendIndex(url);
            if (evicted) {
                compactIndex();
            } else {
                compactIndexIfBloated();
            }
            return true;
        }
    }

    private boolean evictIfNeeded() {
        if (totalSize <= maxTotalBytes) {
            return false;
        }
        // One sorted pass instead of a full scan per deleted file.
        List<Map.Entry<String, Entry>> candidates = new ArrayList<>(index.entrySet());
        // Collections.sort (API 1) instead of List#sort (API 24).
        Collections.sort(candidates, (a, b) -> {
            int byClass = Integer.compare(a.getValue().keepClass, b.getValue().keepClass);
            return byClass != 0 ? byClass : Long.compare(a.getValue().time, b.getValue().time);
        });
        for (Map.Entry<String, Entry> candidate : candidates) {
            if (totalSize <= maxTotalBytes) {
                break;
            }
            index.remove(candidate.getKey());
            //noinspection ResultOfMethodCallIgnored
            new File(dir, candidate.getValue().file).delete();
            totalSize -= candidate.getValue().size;
        }
        return true;
    }

    private void appendIndex(String url) {
        Entry entry = index.get(url);
        if (entry == null) {
            return;
        }
        try (PrintWriter writer = new PrintWriter(new FileOutputStream(indexPath, true))) {
            writer.println(url + "\t" + entry.file + "\t" + entry.mime + "\t"
                    + entry.time + "\t" + entry.size + "\t" + entry.keepClass);
        } catch (IOException ignored) {
        }
    }

    private synchronized void compactIndex() {
        try (PrintWriter writer = new PrintWriter(indexPath)) {
            for (Map.Entry<String, Entry> item : index.entrySet()) {
                Entry entry = item.getValue();
                writer.println(item.getKey() + "\t" + entry.file + "\t" + entry.mime + "\t"
                        + entry.time + "\t" + entry.size + "\t" + entry.keepClass);
            }
        } catch (IOException ignored) {
        }
    }

    /**
     * The index is append-only between compactions, so it grows with every
     * put. Compact once it holds roughly twice the live entries (or 512 KB),
     * keeping load time bounded.
     */
    private void compactIndexIfBloated() {
        long liveThreshold = Math.max(512 * 1024, index.size() * 256L);
        if (indexPath.length() > 2 * liveThreshold) {
            compactIndex();
        }
    }

    /** Lowers the priority of every entry, e.g. when another account logs in. */
    synchronized void demoteAll(int keepClass) {
        ensureLoaded();
        for (Map.Entry<String, Entry> item : index.entrySet()) {
            Entry old = item.getValue();
            item.setValue(new Entry(old.file, old.mime, old.time, old.size, keepClass));
        }
        compactIndex();
    }

    synchronized void clear() {
        ensureLoaded();
        index.clear();
        totalSize = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String sha1(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(40);
            for (byte b : hash) {
                sb.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
