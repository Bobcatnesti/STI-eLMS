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
import java.io.OutputStream;
import java.io.PrintWriter;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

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
        /** Stored (post-compression) bytes on disk. */
        final long size;
        /** Higher = kept longer when the store is full. */
        final int keepClass;
        /** The stored file is gzip-compressed (text-like payloads only). */
        final boolean gz;

        Entry(String file, String mime, long time, long size, int keepClass, boolean gz) {
            this.file = file;
            this.mime = mime;
            this.time = time;
            this.size = size;
            this.keepClass = keepClass;
            this.gz = gz;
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
                        // 7th column added later: old index lines mean "plain".
                        boolean gz = parts.length >= 7 && "1".equals(parts[6]);
                        Entry entry = new Entry(parts[1], parts[2],
                                Long.parseLong(parts[3]), Long.parseLong(parts[4]), keepClass, gz);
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
            // The WebView always gets plain bytes: a gz entry is decompressed
            // on read, so no Content-Encoding header is needed.
            InputStream in = openStored(entry, file);
            String mime = entry.mime.toLowerCase(Locale.US);
            boolean textual = mime.startsWith("text/") || mime.contains("json")
                    || mime.contains("javascript") || mime.contains("xml");
            return new WebResourceResponse(entry.mime, textual ? "UTF-8" : null, in);
        } catch (IOException e) {
            return null;
        }
    }

    /** Opens a stored payload, decompressing it when it was stored gzipped. */
    private static InputStream openStored(Entry entry, File file) throws IOException {
        InputStream in = new FileInputStream(file);
        if (!entry.gz) {
            return in;
        }
        try {
            return new GZIPInputStream(in, 16 * 1024);
        } catch (IOException e) {
            // Corrupt gzip header: don't leak the file handle.
            in.close();
            throw e;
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
        try (InputStream in = openStored(entry, file)) {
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
        boolean gz = isTextualMime(mime);
        byte[] stored = gz ? gzip(data) : data;
        if (stored == null) {
            // Out of heap while compressing: keep the page uncompressed.
            stored = data;
            gz = false;
        }
        // Files are named by content, so identical payloads share one file.
        String name = sha1(stored);
        if (!writeFileAtomic(new File(dir, name), stored)) {
            return false;
        }
        Entry old = index.put(url,
                new Entry(name, mime, System.currentTimeMillis(), stored.length, keepClass, gz));
        if (old != null) {
            totalSize -= old.size;
            if (!old.file.equals(name)) {
                deleteIfUnreferenced(old.file);
            }
        }
        totalSize += stored.length;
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
        boolean gz = isTextualMime(mime);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (Exception e) {
            return false;
        }
        // Stream to a temp file outside the lock: a big download must not
        // stall the notification or a concurrent settings change. The digest
        // sits under the gzip wrapper, so it hashes the stored bytes.
        File temp = new File(dir, "stream." + Thread.currentThread().getId() + ".tmp");
        long written = 0;
        boolean tooBig = false;
        try (FileOutputStream fos = new FileOutputStream(temp)) {
            DigestOutputStream hashed = new DigestOutputStream(fos, digest);
            OutputStream out = gz ? new GZIPOutputStream(hashed, 64 * 1024) : hashed;
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                written += read;
                if (written > limit) {
                    tooBig = true;
                    break;
                }
                out.write(buffer, 0, read);
            }
            if (!tooBig) {
                if (out instanceof GZIPOutputStream) {
                    ((GZIPOutputStream) out).finish();
                }
                out.flush();
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        if (tooBig) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            DebugLog.d("skip oversized stream " + url);
            return false;
        }
        String name = hex(digest.digest());
        File file = new File(dir, name);
        long storedSize = temp.length();
        boolean fresh = !file.isFile();
        if (fresh) {
            if (!temp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
                if (!file.isFile()) {
                    return false;
                }
                fresh = false;
                storedSize = file.length();
            }
        } else {
            // Identical content is already stored: keep the existing file.
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            storedSize = file.length();
        }
        synchronized (this) {
            if (storedSize > maxTotalBytes) {
                if (fresh) {
                    deleteIfUnreferenced(name);
                }
                return false;
            }
            Entry old = index.put(url,
                    new Entry(name, mime, System.currentTimeMillis(), storedSize, keepClass, gz));
            if (old != null) {
                totalSize -= old.size;
                if (!old.file.equals(name)) {
                    deleteIfUnreferenced(old.file);
                }
            }
            totalSize += storedSize;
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
        // Identical payloads share one file: delete it only with its last entry.
        Map<String, Integer> references = new HashMap<>();
        for (Entry entry : index.values()) {
            Integer count = references.get(entry.file);
            references.put(entry.file, count == null ? 1 : count + 1);
        }
        for (Map.Entry<String, Entry> candidate : candidates) {
            if (totalSize <= maxTotalBytes) {
                break;
            }
            index.remove(candidate.getKey());
            totalSize -= candidate.getValue().size;
            String file = candidate.getValue().file;
            Integer count = references.get(file);
            if (count != null && count > 1) {
                references.put(file, count - 1);
            } else {
                references.remove(file);
                //noinspection ResultOfMethodCallIgnored
                new File(dir, file).delete();
            }
        }
        return true;
    }

    private void appendIndex(String url) {
        Entry entry = index.get(url);
        if (entry == null) {
            return;
        }
        try (PrintWriter writer = new PrintWriter(new FileOutputStream(indexPath, true))) {
            writer.println(indexLine(url, entry));
        } catch (IOException ignored) {
        }
    }

    /** One TSV line: url, file, mime, time, size, keepClass, gz (old parsers read 6 columns). */
    private static String indexLine(String url, Entry entry) {
        return url + "\t" + entry.file + "\t" + entry.mime + "\t"
                + entry.time + "\t" + entry.size + "\t" + entry.keepClass
                + "\t" + (entry.gz ? 1 : 0);
    }

    private synchronized void compactIndex() {
        try (PrintWriter writer = new PrintWriter(indexPath)) {
            for (Map.Entry<String, Entry> item : index.entrySet()) {
                writer.println(indexLine(item.getKey(), item.getValue()));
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
            item.setValue(new Entry(old.file, old.mime, old.time, old.size, keepClass, old.gz));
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

    private static String sha1(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return hex(digest.digest(data));
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }

    private static String hex(byte[] hash) {
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
        }
        return sb.toString();
    }

    /**
     * True for text-like payloads (HTML, CSS, JS, JSON, XML, SVG...): they
     * gzip to a fraction of their size. Images, video, audio, PDF and ZIP are
     * already compressed and are stored as-is.
     */
    static boolean isTextualMime(String mime) {
        if (mime == null) {
            return false;
        }
        String m = mime.toLowerCase(Locale.US);
        return m.startsWith("text/") || m.contains("html") || m.contains("xml")
                || m.contains("json") || m.contains("javascript") || m.contains("css")
                || m.contains("svg");
    }

    /** @return the gzipped bytes, or null when the heap could not hold them. */
    private static byte[] gzip(byte[] data) {
        try {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream(Math.max(64, data.length / 2));
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(data);
            }
            return out.toByteArray();
        } catch (IOException | OutOfMemoryError e) {
            return null;
        }
    }

    /**
     * Writes a payload under its content-addressed name. The name is the
     * SHA-1 of the bytes, so an existing file already holds exactly this
     * content: skip the rewrite and never expose a half-written file.
     */
    private boolean writeFileAtomic(File target, byte[] data) {
        if (target.isFile()) {
            return true;
        }
        File temp = new File(dir,
                target.getName() + "." + Thread.currentThread().getId() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(data);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return false;
        }
        if (target.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            return true;
        }
        if (temp.renameTo(target)) {
            return true;
        }
        //noinspection ResultOfMethodCallIgnored
        temp.delete();
        return target.isFile();
    }

    /** Deletes a payload file once no index entry references it (files are shared by content). */
    private void deleteIfUnreferenced(String name) {
        for (Entry entry : index.values()) {
            if (entry.file.equals(name)) {
                return;
            }
        }
        //noinspection ResultOfMethodCallIgnored
        new File(dir, name).delete();
    }
}
