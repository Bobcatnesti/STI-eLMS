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
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import com.github.luben.zstd.ZstdOutputStreamNoFinalizer;

/**
 * Disk store for crawled pages/assets plus a small TSV index.
 * Thread-safe: the crawler writes from its worker thread while the WebView
 * reads from its IO threads.
 */
class OfflineStore {

    static final long DEFAULT_LIMIT_BYTES = 500L * 1024 * 1024;
    /** Entries older than this are evicted first when space is needed (never deleted on a timer). */
    static final long TTL_MS = 30L * 24 * 60 * 60 * 1000;

    /** Index encoding codes for stored payloads. */
    static final int ENC_RAW = 0;
    /** Legacy compressed entries written before the zstd dictionary: gzip, zlib or raw deflate. */
    static final int ENC_GZIP = 1;
    /** zstd-compressed with the shared eLMS dictionary. */
    static final int ENC_ZSTD = 2;

    /** Trained dictionary packaged as an asset and shared by every payload. */
    private static final String DICT_ASSET = "elms-dict.zstd";
    private static final int ZSTD_LEVEL = 3;

    static final class Entry {
        final String file;
        final String mime;
        final long time;
        /** Plain (uncompressed) byte count of the payload. */
        final long size;
        /** Higher = kept longer when the store is full. */
        final int keepClass;
        /** How the stored file is encoded: {@link #ENC_RAW}, {@link #ENC_GZIP} or {@link #ENC_ZSTD}. */
        final int encoding;

        Entry(String file, String mime, long time, long size, int keepClass, int encoding) {
            this.file = file;
            this.mime = mime;
            this.time = time;
            this.size = size;
            this.keepClass = keepClass;
            this.encoding = encoding;
        }
    }

    private final File dir;
    private final File indexPath;
    /** Trained zstd dictionary, loaded once; null when the asset is missing. */
    private final byte[] dict;
    private final Map<String, Entry> index = new ConcurrentHashMap<>();
    // Read outside the lock (bytes(), limitBytes()), written under it.
    private volatile long totalSize;
    private volatile long maxTotalBytes;
    // Volatile: read on every WebView request without taking the lock.
    private volatile boolean loaded;

    /**
     * Compressor contexts reused across puts: loading the dictionary and
     * rebuilding its match state on every call measured ~7x slower than
     * reusing one. zstd-jni only frees the native memory on close(), and the
     * crawl worker threads are recreated per crawl, so a ThreadLocal would
     * leak one context per worker per crawl: a small shared pool is capped.
     */
    private final java.util.ArrayDeque<ZstdCompressCtx> compressPool = new java.util.ArrayDeque<>();
    private static final int MAX_COMPRESS_CTX = 2;
    /** Same reasoning for reads: reusing the context skips reloading the dictionary. */
    private final java.util.ArrayDeque<ZstdDecompressCtx> decompressPool = new java.util.ArrayDeque<>();
    private static final int MAX_DECOMPRESS_CTX = 2;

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
        dict = loadDictionary(context);
        int limitMb = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getInt("cache_limit_mb", (int) (DEFAULT_LIMIT_BYTES / (1024 * 1024)));
        maxTotalBytes = limitMb * 1024L * 1024L;
    }

    /** Reads the shared dictionary from the APK assets; null when unavailable. */
    private static byte[] loadDictionary(Context context) {
        try (InputStream in = context.getAssets().open(DICT_ASSET)) {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream(112 * 1024);
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            DebugLog.w("zstd dictionary unavailable: " + e);
            return null;
        }
    }

    /** Parses the index on first use instead of on the main thread at startup. */
    private void ensureLoaded() {
        // Double-checked on a volatile flag: after the first parse, WebView
        // reads never wait on the lock a crawler worker holds while storing.
        if (loaded) {
            return;
        }
        synchronized (this) {
            if (!loaded) {
                load();
                loaded = true;
            }
        }
    }

    long limitBytes() {
        return maxTotalBytes;
    }

    /** Applies a new limit immediately: evicts the oldest entries if needed. */
    synchronized void setLimitMb(int mb) {
        // Parse first: on a fresh process the index may not be loaded yet, and
        // evicting an empty index would silently postpone the limit.
        ensureLoaded();
        maxTotalBytes = mb * 1024L * 1024L;
        if (evictIfNeeded(maxTotalBytes)) {
            compactIndex();
        }
    }

    /**
     * Low-water mark used by puts: after an eviction the store is left some
     * slack below the limit, so the next eviction (a full sort plus a whole
     * index rewrite) happens after hundreds of pages instead of on every put
     * once the store is full.
     */
    private long evictionTarget() {
        return maxTotalBytes - Math.min(maxTotalBytes / 20, 32L * 1024 * 1024);
    }

    // Index TSV replay (last write wins) + two-way entry/payload reconciliation.
    private synchronized void load() {
        // A compaction interrupted between deleting and renaming (a filesystem
        // where renameTo refuses an existing target) leaves the new index as
        // .tmp: read it instead of losing everything.
        File tmpIndex = new File(dir, indexPath.getName() + ".tmp");
        File source = indexPath.isFile() ? indexPath : tmpIndex;
        if (!source.isFile()) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(source))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // Tolerate CRLF indexes: strip the \r before splitting the fields.
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                String[] parts = line.split("\t");
                if (parts.length >= 5) {
                    try {
                        int keepClass = parts.length >= 6 ? Integer.parseInt(parts[5]) : 0;
                        // 7th column: 0 raw, 1 legacy compressed, 2 zstd+dictionary.
                        int encoding = parseEncoding(parts.length >= 7 ? parts[6] : "0");
                        Entry entry = new Entry(parts[1], parts[2],
                                Long.parseLong(parts[3]), Long.parseLong(parts[4]), keepClass, encoding);
                        Entry old = index.put(parts[0], entry);
                        if (old != null) {
                            totalSize -= payloadLength(old);
                        }
                        totalSize += payloadLength(entry);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        File[] files = dir.listFiles();
        Set<String> present = new HashSet<>();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    present.add(file.getName());
                }
            }
        }
        // Drop entries whose payload vanished (interrupted clear or eviction):
        // the index is not the only truth, the file has to exist too.
        Iterator<Map.Entry<String, Entry>> it = index.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> item = it.next();
            if (!present.contains(item.getValue().file)) {
                it.remove();
                totalSize -= payloadLength(item.getValue());
            }
        }
        // Drop files left behind by a crash between writing the data file and
        // its index line (or by an interrupted eviction): the index is truth.
        Set<String> referenced = new HashSet<>();
        for (Entry entry : index.values()) {
            referenced.add(entry.file);
        }
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && !file.getName().equals(indexPath.getName())
                        && !file.getName().equals(tmpIndex.getName())
                        && !referenced.contains(file.getName())) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
    }

    /** Actual payload length on disk: the index size column is the plain byte count. */
    private long payloadLength(Entry entry) {
        return new File(dir, entry.file).length();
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

    // Cache hit -> WebResourceResponse streaming plaintext; null = miss.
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
            // The WebView always gets plain bytes: compressed entries are
            // decoded on read, so no Content-Encoding header is needed. The
            // text/binary split is the same one the writers use.
            InputStream in = openStored(entry, file);
            return new WebResourceResponse(entry.mime,
                    isTextualMime(entry.mime) ? "UTF-8" : null, in);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Opens a stored payload, decoding it according to its index encoding. */
    private InputStream openStored(Entry entry, File file) throws IOException {
        InputStream in = new FileInputStream(file);
        try {
            switch (entry.encoding) {
                case ENC_GZIP:
                    // Legacy entries written before the zstd dictionary.
                    return openLegacyCompressed(in);
                case ENC_ZSTD:
                    if (dict == null) {
                        throw new IOException("zstd dictionary missing");
                    }
                    ZstdInputStreamNoFinalizer zstd = new ZstdInputStreamNoFinalizer(in);
                    zstd.setDict(dict);
                    return zstd;
                default:
                    return in;
            }
        } catch (IOException | RuntimeException e) {
            // Corrupt header: don't leak the file handle. zstd-jni throws
            // runtime exceptions for some corrupt frames.
            in.close();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException(e);
        }
    }

    /**
     * Code 1 is "legacy compressed", which every platform can read: gzip
     * (RFC 1952), zlib-wrapped deflate (RFC 1950) or raw deflate (RFC 1951).
     * The header decides which; the payload is never re-encoded here.
     */
    private static InputStream openLegacyCompressed(InputStream in) throws IOException {
        java.io.BufferedInputStream buffered = new java.io.BufferedInputStream(in, 16 * 1024);
        buffered.mark(2);
        int b0 = buffered.read();
        int b1 = buffered.read();
        buffered.reset();
        if (b0 == 0x1f && b1 == 0x8b) {
            return new GZIPInputStream(buffered, 16 * 1024);
        }
        // zlib header: deflate method (low nibble 8) and the two bytes are a multiple of 31.
        boolean zlib = b0 >= 0 && b1 >= 0 && (b0 & 0x0f) == 8 && (((b0 << 8) | b1) % 31) == 0;
        final Inflater inflater = new Inflater(!zlib);
        // InflaterInputStream.close() does not end a caller-supplied Inflater.
        return new InflaterInputStream(buffered, inflater, 16 * 1024) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    inflater.end();
                }
            }
        };
    }

    String mimeOf(String url) {
        ensureLoaded();
        Entry entry = index.get(url);
        return entry == null ? null : entry.mime;
    }

    // Cache hit -> fully buffered plaintext; null = miss or I/O error.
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
        try {
            if (entry.encoding == ENC_ZSTD) {
                return zstdDecompress(readFile(file));
            }
            try (InputStream in = openStored(entry, file)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static byte[] readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream((int) Math.min(file.length(), 1 << 20));
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** @return the plain bytes, or null when the payload or dictionary is unusable. */
    private byte[] zstdDecompress(byte[] stored) {
        if (stored == null || dict == null) {
            return null;
        }
        try {
            long size = Zstd.getFrameContentSize(stored);
            if (size > 0 && size <= Integer.MAX_VALUE) {
                ZstdDecompressCtx ctx;
                try {
                    ctx = borrowDecompressCtx();
                } catch (RuntimeException | OutOfMemoryError e) {
                    return null;
                }
                boolean ok = false;
                try {
                    byte[] output = ctx.decompress(stored, (int) size);
                    ok = true;
                    return output;
                } finally {
                    if (ok) {
                        returnDecompressCtx(ctx);
                    } else {
                        // A failed call may have left the context unusable: drop it.
                        try {
                            ctx.close();
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
            }
            // Streamed entries do not record the content size: decode as a stream.
            try (ZstdInputStreamNoFinalizer in = new ZstdInputStreamNoFinalizer(
                    new java.io.ByteArrayInputStream(stored))) {
                in.setDict(dict);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private ZstdDecompressCtx borrowDecompressCtx() {
        synchronized (decompressPool) {
            ZstdDecompressCtx pooled = decompressPool.poll();
            if (pooled != null) {
                return pooled;
            }
        }
        ZstdDecompressCtx ctx = new ZstdDecompressCtx();
        ctx.loadDict(dict);
        return ctx;
    }

    private void returnDecompressCtx(ZstdDecompressCtx ctx) {
        synchronized (decompressPool) {
            if (decompressPool.size() < MAX_DECOMPRESS_CTX) {
                decompressPool.push(ctx);
                return;
            }
        }
        ctx.close();
    }

    /** @return true when the response was stored. */
    boolean put(String url, String mime, byte[] data, int keepClass) {
        ensureLoaded();
        if (data.length > maxTotalBytes) {
            return false;
        }
        // Textual payloads go through zstd+dictionary; keep the raw bytes when
        // compression does not actually shrink them. Compression is the
        // expensive part and runs outside the lock: a 32 MB page must not
        // stall every WebView read while a crawl worker compresses it.
        int encoding = ENC_RAW;
        byte[] stored = data;
        if (isTextualMime(mime)) {
            byte[] compressed = zstdCompress(data);
            if (compressed != null && compressed.length < data.length) {
                stored = compressed;
                encoding = ENC_ZSTD;
            }
        }
        // Hash outside the lock: it is pure CPU over up to 32 MB of markup and
        // must not stall WebView reads while a crawl worker hashes it.
        // Files are named by content, so identical payloads share one file.
        String name = sha1(stored);
        synchronized (this) {
            // The write stays under the lock so an eviction cannot delete the
            // file between the write and the index line that references it.
            if (!writeFileAtomic(new File(dir, name), stored)) {
                return false;
            }
            return indexStored(url,
                    new Entry(name, mime, System.currentTimeMillis(), data.length, keepClass, encoding),
                    new File(dir, name).length());
        }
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
        MessageDigest rawDigest;
        try {
            rawDigest = MessageDigest.getInstance("SHA-1");
        } catch (Exception e) {
            return false;
        }
        // First pass: the raw body to a temp file outside the lock, so a big
        // download never stalls the notification or a settings change. The
        // digest hashes the raw bytes in case no compression is kept.
        File temp = new File(dir, "stream." + Thread.currentThread().getId() + ".tmp");
        long written = 0;
        boolean tooBig = false;
        try (FileOutputStream fos = new FileOutputStream(temp)) {
            DigestOutputStream hashed = new DigestOutputStream(fos, rawDigest);
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                written += read;
                if (written > limit) {
                    tooBig = true;
                    break;
                }
                hashed.write(buffer, 0, read);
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
        // Second pass for text: compress the temp file with the dictionary and
        // keep whichever representation is smaller, hashing the kept bytes.
        File storedFile = temp;
        MessageDigest digest = rawDigest;
        int encoding = ENC_RAW;
        if (isTextualMime(mime)) {
            File compressed =
                    new File(dir, "stream." + Thread.currentThread().getId() + ".zst.tmp");
            MessageDigest compressedDigest;
            try {
                compressedDigest = MessageDigest.getInstance("SHA-1");
            } catch (Exception e) {
                compressedDigest = null;
            }
            if (compressedDigest != null
                    && zstdCompressFile(temp, compressed, compressedDigest)
                    && compressed.length() < temp.length()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
                storedFile = compressed;
                digest = compressedDigest;
                encoding = ENC_ZSTD;
            } else {
                //noinspection ResultOfMethodCallIgnored
                compressed.delete();
            }
        }
        String name = hex(digest.digest());
        File file = new File(dir, name);
        long storedSize = storedFile.length();
        boolean fresh = !file.isFile();
        if (fresh) {
            if (!storedFile.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                storedFile.delete();
                if (!file.isFile()) {
                    return false;
                }
                fresh = false;
                storedSize = file.length();
            }
        } else {
            // Identical content is already stored: keep the existing file.
            //noinspection ResultOfMethodCallIgnored
            storedFile.delete();
            storedSize = file.length();
        }
        synchronized (this) {
            if (storedSize > maxTotalBytes) {
                if (fresh) {
                    deleteIfUnreferenced(name);
                }
                return false;
            }
            return indexStored(url,
                    new Entry(name, mime, System.currentTimeMillis(), written, keepClass, encoding),
                    storedSize);
        }
    }

    /**
     * Publishes a payload file that is already on disk: replaces the URL's
     * entry, keeps the accounting exact, evicts when the store is full and
     * appends the index line. Runs under the store lock (see {@link #put}).
     */
    private synchronized boolean indexStored(String url, Entry entry, long storedSize) {
        Entry old = index.put(url, entry);
        if (old != null) {
            totalSize -= payloadLength(old);
            if (!old.file.equals(entry.file)) {
                deleteIfUnreferenced(old.file);
            }
        }
        totalSize += storedSize;
        boolean evicted = evictIfNeeded(evictionTarget());
        appendIndex(url);
        if (evicted) {
            compactIndex();
        } else {
            compactIndexIfBloated();
        }
        return true;
    }

    /** How many index entries point at each payload file (files are shared by content). */
    private Map<String, Integer> countFileReferences() {
        Map<String, Integer> references = new HashMap<>();
        for (Entry entry : index.values()) {
            Integer count = references.get(entry.file);
            references.put(entry.file, count == null ? 1 : count + 1);
        }
        return references;
    }

    // Eviction order: TTL-expired -> keepClass -> oldest; ref-counted payload delete.
    private boolean evictIfNeeded(long targetBytes) {
        if (totalSize <= targetBytes) {
            return false;
        }
        // One sorted pass instead of a full scan per deleted file.
        List<Map.Entry<String, Entry>> candidates = new ArrayList<>(index.entrySet());
        // Hoisted out of the comparator: it runs O(n log n) times otherwise.
        final long now = System.currentTimeMillis();
        // Collections.sort (API 1) instead of List#sort (API 24).
        Collections.sort(candidates, (a, b) -> {
            // Expired (older than the TTL) goes first, then keep class, then age.
            boolean aExpired = now - a.getValue().time > TTL_MS;
            boolean bExpired = now - b.getValue().time > TTL_MS;
            if (aExpired != bExpired) {
                return aExpired ? -1 : 1;
            }
            int byClass = Integer.compare(a.getValue().keepClass, b.getValue().keepClass);
            return byClass != 0 ? byClass : Long.compare(a.getValue().time, b.getValue().time);
        });
        // Identical payloads share one file: delete it only with its last entry.
        Map<String, Integer> references = countFileReferences();
        for (Map.Entry<String, Entry> candidate : candidates) {
            if (totalSize <= targetBytes) {
                break;
            }
            index.remove(candidate.getKey());
            Entry victim = candidate.getValue();
            totalSize -= payloadLength(victim);
            String file = victim.file;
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

    /** One TSV line: url, file, mime, time, size, keepClass, encoding (old parsers read 6 columns). */
    private static String indexLine(String url, Entry entry) {
        return url + "\t" + entry.file + "\t" + entry.mime + "\t"
                + entry.time + "\t" + entry.size + "\t" + entry.keepClass
                + "\t" + entry.encoding;
    }

    /** Unknown or missing codes mean raw: old index lines had no 7th column. */
    private static int parseEncoding(String value) {
        if ("1".equals(value)) {
            return ENC_GZIP;
        }
        if ("2".equals(value)) {
            return ENC_ZSTD;
        }
        return ENC_RAW;
    }

    // Full index rewrite via .tmp + rename (crash-safe).
    private synchronized void compactIndex() {
        File temp = new File(dir, indexPath.getName() + ".tmp");
        try (PrintWriter writer = new PrintWriter(temp)) {
            for (Map.Entry<String, Entry> item : index.entrySet()) {
                writer.println(indexLine(item.getKey(), item.getValue()));
            }
            if (writer.checkError()) {
                // Keep the old index; the next compaction retries.
                return;
            }
        } catch (IOException e) {
            DebugLog.w("index compaction failed: " + e);
            return;
        }
        // Replace atomically: a crash mid-rewrite must never leave a truncated
        // index (load() would then delete every payload as unreferenced).
        // renameTo replaces the target atomically on Android; where it refuses
        // an existing target, retry after deleting it (load() recovers the .tmp).
        if (!temp.renameTo(indexPath)) {
            //noinspection ResultOfMethodCallIgnored
            indexPath.delete();
            if (!temp.renameTo(indexPath)) {
                DebugLog.w("index compaction: rename failed, kept .tmp");
            }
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

    interface EntryVisitor {
        void visit(String url, String mime, long size);
    }

    /** Read-only walk over every stored entry (used for per-category sizes). */
    void visitEntries(EntryVisitor visitor) {
        ensureLoaded();
        // Snapshot under the lock, visit outside it: consumers do per-entry
        // string/URI work that must not stall crawler writes - or the UI
        // thread waiting on them.
        List<Map.Entry<String, Entry>> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(index.entrySet());
        }
        for (Map.Entry<String, Entry> item : snapshot) {
            Entry entry = item.getValue();
            visitor.visit(item.getKey(), entry.mime, payloadLength(entry));
        }
    }

    interface EntryFilter {
        boolean matches(String url, String mime);
    }

    /** Removes every matching entry (file deleted when no longer referenced). @return bytes freed. */
    synchronized long removeMatching(EntryFilter filter) {
        ensureLoaded();
        // Reference counts in one pass: rescanning the index per removed entry
        // made clearing a big category O(k*n).
        Map<String, Integer> references = countFileReferences();
        long freed = 0;
        Iterator<Map.Entry<String, Entry>> it = index.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> item = it.next();
            Entry entry = item.getValue();
            if (!filter.matches(item.getKey(), entry.mime)) {
                continue;
            }
            it.remove();
            long payload = payloadLength(entry);
            totalSize -= payload;
            freed += payload;
            Integer count = references.get(entry.file);
            if (count != null && count > 1) {
                references.put(entry.file, count - 1);
            } else {
                references.remove(entry.file);
                //noinspection ResultOfMethodCallIgnored
                new File(dir, entry.file).delete();
            }
        }
        if (freed > 0) {
            compactIndex();
        }
        return freed;
    }

    /** Lowers the priority of every entry, e.g. when another account logs in. */
    synchronized void demoteAll(int keepClass) {
        ensureLoaded();
        for (Map.Entry<String, Entry> item : index.entrySet()) {
            Entry old = item.getValue();
            item.setValue(new Entry(old.file, old.mime, old.time, old.size, keepClass,
                    old.encoding));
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
     * compress to a fraction of their size. Images, video, audio, PDF and ZIP
     * are already compressed and are stored as-is.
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

    /** @return zstd+dictionary bytes, or null when unavailable or out of heap. */
    private byte[] zstdCompress(byte[] data) {
        if (dict == null) {
            return null;
        }
        ZstdCompressCtx ctx;
        try {
            ctx = borrowCompressCtx();
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
        boolean ok = false;
        try {
            byte[] output = ctx.compress(data);
            ok = true;
            return output;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        } finally {
            if (ok) {
                returnCompressCtx(ctx);
            } else {
                // A failed call may have left the context unusable: drop it.
                try {
                    ctx.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private ZstdCompressCtx borrowCompressCtx() {
        synchronized (compressPool) {
            ZstdCompressCtx pooled = compressPool.poll();
            if (pooled != null) {
                return pooled;
            }
        }
        ZstdCompressCtx ctx = new ZstdCompressCtx();
        ctx.setLevel(ZSTD_LEVEL);
        ctx.setContentSize(true);
        ctx.loadDict(dict);
        return ctx;
    }

    private void returnCompressCtx(ZstdCompressCtx ctx) {
        synchronized (compressPool) {
            if (compressPool.size() < MAX_COMPRESS_CTX) {
                compressPool.push(ctx);
                return;
            }
        }
        ctx.close();
    }

    /** Compresses a file into another with the dictionary, hashing the output. */
    private boolean zstdCompressFile(File source, File target, MessageDigest digest) {
        if (dict == null) {
            return false;
        }
        try (FileInputStream in = new FileInputStream(source);
             DigestOutputStream hashed =
                     new DigestOutputStream(new FileOutputStream(target), digest);
             ZstdOutputStreamNoFinalizer out = new ZstdOutputStreamNoFinalizer(hashed)) {
            out.setLevel(ZSTD_LEVEL);
            out.setDict(dict);
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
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
