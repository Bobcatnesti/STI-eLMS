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
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Disk store for crawled pages/assets plus a small TSV index.
 * Thread-safe: the crawler writes from its worker thread while the WebView
 * reads from its IO threads.
 */
class OfflineStore {

    static final long MAX_TOTAL_BYTES = 500L * 1024 * 1024;

    static final class Entry {
        final String file;
        final String mime;
        final long time;
        final long size;

        Entry(String file, String mime, long time, long size) {
            this.file = file;
            this.mime = mime;
            this.time = time;
            this.size = size;
        }
    }

    private final File dir;
    private final File indexPath;
    private final Map<String, Entry> index = new ConcurrentHashMap<>();
    private long totalSize;

    OfflineStore(Context context) {
        dir = new File(context.getFilesDir(), "offline-cache");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        indexPath = new File(dir, "index.tsv");
        load();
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
                        Entry entry = new Entry(parts[1], parts[2],
                                Long.parseLong(parts[3]), Long.parseLong(parts[4]));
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
    }

    boolean has(String url) {
        Entry entry = index.get(url);
        return entry != null && new File(dir, entry.file).isFile();
    }

    int count() {
        return index.size();
    }

    long bytes() {
        return totalSize;
    }

    WebResourceResponse open(String url) {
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
        Entry entry = index.get(url);
        return entry == null ? null : entry.mime;
    }

    byte[] read(String url) {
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
    synchronized boolean put(String url, String mime, byte[] data) {
        if (data.length > MAX_TOTAL_BYTES) {
            return false;
        }
        String name = sha1(url);
        File file = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        } catch (IOException e) {
            return false;
        }
        Entry old = index.put(url, new Entry(name, mime, System.currentTimeMillis(), data.length));
        if (old != null) {
            totalSize -= old.size;
        }
        totalSize += data.length;
        boolean evicted = evictIfNeeded();
        appendIndex(url);
        if (evicted) {
            compactIndex();
        }
        return true;
    }

    private boolean evictIfNeeded() {
        boolean evicted = false;
        while (totalSize > MAX_TOTAL_BYTES && !index.isEmpty()) {
            String oldestUrl = null;
            Entry oldest = null;
            Iterator<Map.Entry<String, Entry>> it = index.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Entry> candidate = it.next();
                if (oldest == null || candidate.getValue().time < oldest.time) {
                    oldest = candidate.getValue();
                    oldestUrl = candidate.getKey();
                }
            }
            if (oldestUrl == null) {
                break;
            }
            index.remove(oldestUrl);
            //noinspection ResultOfMethodCallIgnored
            new File(dir, oldest.file).delete();
            totalSize -= oldest.size;
            evicted = true;
        }
        return evicted;
    }

    private void appendIndex(String url) {
        Entry entry = index.get(url);
        if (entry == null) {
            return;
        }
        try (PrintWriter writer = new PrintWriter(new FileOutputStream(indexPath, true))) {
            writer.println(url + "\t" + entry.file + "\t" + entry.mime + "\t"
                    + entry.time + "\t" + entry.size);
        } catch (IOException ignored) {
        }
    }

    private synchronized void compactIndex() {
        try (PrintWriter writer = new PrintWriter(indexPath)) {
            for (Map.Entry<String, Entry> item : index.entrySet()) {
                Entry entry = item.getValue();
                writer.println(item.getKey() + "\t" + entry.file + "\t" + entry.mime + "\t"
                        + entry.time + "\t" + entry.size);
            }
        } catch (IOException ignored) {
        }
    }

    synchronized void clear() {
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
