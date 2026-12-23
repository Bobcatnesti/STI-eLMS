package ph.sti.elmscache;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Exercises the real OfflineStore on the desktop JVM (Android stubs):
 * - a text page is zstd+dictionary compressed at rest (code 2), read back
 *   identical (also after reload);
 * - legacy compressed entries (code 1: gzip, zlib or raw deflate) still read;
 * - two URLs with identical content share one file;
 * - binary payloads are stored raw (code 0);
 * - a 6-column (old) index still loads and reads, and CRLF lines parse;
 * - streamed text is compressed too, streamed binary is not;
 * - a new limit applied before the first read parses the index and evicts;
 * - eviction never deletes a file another entry still references;
 * - concurrent writers and a reader stay consistent.
 */
public final class OfflineStoreCheck {

    private static int failures;
    private static File root;

    private OfflineStoreCheck() {
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("storecheck").toFile();
        try {
            zstdRoundTrip();
            legacyGzipEntry();
            legacyCompressedVariants();
            dedupe();
            binaryStoredRaw();
            oldIndexFormat();
            crlfIndex();
            streamedPayloads();
            setLimitEvictsBeforeFirstUse();
            evictionKeepsSharedFile();
            removeMatchingKeepsSharedFile();
            concurrentWritersAndReader();
        } finally {
            deleteTree(root);
        }
        System.out.println(failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECK(S) FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ tests

    private static void zstdRoundTrip() throws Exception {
        System.out.println("-- zstd+dictionary round trip, reload from disk");
        File files = newFilesDir("roundtrip");
        OfflineStore store = freshStore(files);
        String url = "https://elms.sti.edu/student_course/123/";
        byte[] page = htmlPage(80 * 1024).getBytes(StandardCharsets.UTF_8);

        check(store.put(url, "text/html", page, 7), "put stores the page");
        check(Arrays.equals(page, store.read(url)), "read returns identical bytes");
        check("text/html".equals(store.mimeOf(url)), "mime preserved");

        String file = indexFileOf(storeDir(files), url);
        byte[] raw = Files.readAllBytes(new File(storeDir(files), file).toPath());
        check(isZstd(raw), "payload on disk is zstd");
        check(raw.length < page.length / 4, "80 KB page stored as " + raw.length
                + " bytes (" + (raw.length * 100 / page.length) + "% of the original)");
        check("2".equals(indexEncodingColumn(storeDir(files), url)),
                "index line marks encoding=2");
        check(String.valueOf(page.length).equals(indexSizeColumn(storeDir(files), url)),
                "index line carries the plain size");
        check(store.bytes() == raw.length,
                "disk accounting uses the payload file length, not the plain size");

        OfflineStore reloaded = freshStore(files);
        check(reloaded.count() == 1, "index reloaded from disk");
        check(Arrays.equals(page, reloaded.read(url)), "reload: read returns identical bytes");
        WebResourceResponse response = reloaded.open(url);
        check(response != null, "reload: open works");
        if (response != null) {
            check("text/html".equals(response.getMimeType()), "open keeps the mime");
            check("UTF-8".equals(response.getEncoding()), "textual mime gets UTF-8 encoding");
            check(Arrays.equals(page, readAll(response.getData())),
                    "open stream returns identical bytes");
        }
    }

    private static void legacyGzipEntry() throws Exception {
        System.out.println("-- legacy gzip entry (code 1) still reads");
        File files = newFilesDir("legacygzip");
        File dir = storeDir(files);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String url = "https://elms.sti.edu/legacy/page";
        byte[] data = htmlPage(32 * 1024).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(buffer)) {
            gz.write(data);
        }
        byte[] stored = buffer.toByteArray();
        String name = "fedcba9876543210fedcba9876543210fedcba98";
        Files.write(new File(dir, name).toPath(), stored);
        // The size column is the plain length even though the payload is compressed.
        Files.write(new File(dir, "index.tsv").toPath(),
                (url + "\t" + name + "\ttext/html\t123\t" + data.length + "\t3\t1\n")
                        .getBytes(StandardCharsets.UTF_8));

        OfflineStore store = freshStore(files);
        check(store.count() == 1, "legacy gzip line parsed");
        check(Arrays.equals(data, store.read(url)), "legacy gzip entry reads identical bytes");
        WebResourceResponse response = store.open(url);
        check(response != null && Arrays.equals(data, readAll(response.getData())),
                "legacy gzip entry opens identical bytes");
    }

    private static void legacyCompressedVariants() throws Exception {
        System.out.println("-- legacy code-1 entries: zlib-wrapped and raw deflate");
        File files = newFilesDir("legacyvariants");
        File dir = storeDir(files);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        byte[] data = htmlPage(32 * 1024).getBytes(StandardCharsets.UTF_8);
        String zlibUrl = "https://elms.sti.edu/legacy/zlib";
        String rawUrl = "https://elms.sti.edu/legacy/raw";
        byte[] zlib = deflate(data, false);
        byte[] raw = deflate(data, true);
        String zlibName = "1111111111111111111111111111111111111111";
        String rawName = "2222222222222222222222222222222222222222";
        Files.write(new File(dir, zlibName).toPath(), zlib);
        Files.write(new File(dir, rawName).toPath(), raw);
        Files.write(new File(dir, "index.tsv").toPath(),
                (zlibUrl + "\t" + zlibName + "\ttext/html\t123\t" + data.length + "\t3\t1\n"
                        + rawUrl + "\t" + rawName + "\ttext/html\t124\t" + data.length + "\t3\t1\n")
                        .getBytes(StandardCharsets.UTF_8));

        OfflineStore store = freshStore(files);
        check(store.count() == 2, "zlib and raw deflate lines parsed");
        check(Arrays.equals(data, store.read(zlibUrl)),
                "zlib-wrapped deflate reads identical bytes");
        check(Arrays.equals(data, store.read(rawUrl)), "raw deflate reads identical bytes");
        WebResourceResponse zlibResponse = store.open(zlibUrl);
        check(zlibResponse != null && Arrays.equals(data, readAll(zlibResponse.getData())),
                "zlib entry opens identical bytes");
        WebResourceResponse rawResponse = store.open(rawUrl);
        check(rawResponse != null && Arrays.equals(data, readAll(rawResponse.getData())),
                "raw deflate entry opens identical bytes");
    }

    private static void dedupe() throws Exception {
        System.out.println("-- content dedupe");
        File files = newFilesDir("dedupe");
        OfflineStore store = freshStore(files);
        String urlA = "https://elms.sti.edu/course/1/";
        String urlB = "https://elms.sti.edu/course/1/?section_id=2";
        byte[] page = htmlPage(20 * 1024).getBytes(StandardCharsets.UTF_8);

        check(store.put(urlA, "text/html", page, 7), "put A");
        check(store.put(urlB, "text/html", page, 7), "put B");
        check(store.count() == 2, "two index entries");
        check(indexFileOf(storeDir(files), urlA).equals(indexFileOf(storeDir(files), urlB)),
                "identical content -> same file");
        int payloads = payloadFiles(storeDir(files));
        check(payloads == 1, "one payload file on disk (found " + payloads + ")");
        check(Arrays.equals(page, store.read(urlA)) && Arrays.equals(page, store.read(urlB)),
                "both URLs read identical bytes");

        byte[] other = (htmlPage(10 * 1024) + "<!-- different -->")
                .getBytes(StandardCharsets.UTF_8);
        check(store.put(urlB, "text/html", other, 7), "put B with different content");
        check(Arrays.equals(page, store.read(urlA)), "A still reads its bytes");
        check(Arrays.equals(other, store.read(urlB)), "B reads the new bytes");
    }

    private static void binaryStoredRaw() throws Exception {
        System.out.println("-- binary payloads stay uncompressed");
        File files = newFilesDir("binary");
        OfflineStore store = freshStore(files);
        String url = "https://elms.sti.edu/files/photo.png";
        byte[] png = randomBytes(4096, 1);
        check(store.put(url, "image/png", png, 5), "put png");
        byte[] raw = Files.readAllBytes(
                new File(storeDir(files), indexFileOf(storeDir(files), url)).toPath());
        check(Arrays.equals(png, raw), "stored bytes are the original png");
        check("0".equals(indexEncodingColumn(storeDir(files), url)),
                "index line marks encoding=0");
        check(Arrays.equals(png, store.read(url)), "read returns identical bytes");
        WebResourceResponse response = store.open(url);
        check(response != null && response.getEncoding() == null,
                "binary mime gets no text encoding");
        check(response != null && Arrays.equals(png, readAll(response.getData())),
                "binary open returns identical bytes");
    }

    private static void oldIndexFormat() throws Exception {
        System.out.println("-- old 6-column index");
        File files = newFilesDir("oldindex");
        File dir = storeDir(files);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String url = "https://elms.sti.edu/old/page";
        byte[] data = "<html>from the old cache</html>".getBytes(StandardCharsets.UTF_8);
        String name = "0123456789abcdef0123456789abcdef01234567";
        Files.write(new File(dir, name).toPath(), data);
        Files.write(new File(dir, "index.tsv").toPath(),
                (url + "\t" + name + "\ttext/html\t123\t" + data.length + "\t3\n")
                        .getBytes(StandardCharsets.UTF_8));

        OfflineStore store = freshStore(files);
        check(store.count() == 1, "old line parsed");
        check(Arrays.equals(data, store.read(url)), "old entry reads identical bytes");
        check("text/html".equals(store.mimeOf(url)), "old entry keeps its mime");
        check(name.equals(indexFileOf(dir, url)), "old file name kept as-is (opaque)");
    }

    private static void crlfIndex() throws Exception {
        System.out.println("-- CRLF index lines");
        File files = newFilesDir("crlf");
        File dir = storeDir(files);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String url = "https://elms.sti.edu/crlf/page";
        byte[] data = htmlPage(8 * 1024).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(buffer)) {
            gz.write(data);
        }
        byte[] stored = buffer.toByteArray();
        String name = "3333333333333333333333333333333333333333";
        Files.write(new File(dir, name).toPath(), stored);
        Files.write(new File(dir, "index.tsv").toPath(),
                (url + "\t" + name + "\ttext/html\t123\t" + data.length + "\t3\t1\r\n")
                        .getBytes(StandardCharsets.UTF_8));

        OfflineStore store = freshStore(files);
        check(store.count() == 1, "CRLF line parsed");
        check(Arrays.equals(data, store.read(url)), "CRLF entry reads identical bytes");
        check("text/html".equals(store.mimeOf(url)), "CRLF entry keeps its mime");
    }

    private static void streamedPayloads() throws Exception {
        System.out.println("-- streamed payloads");
        File files = newFilesDir("stream");
        OfflineStore store = freshStore(files);
        String textUrl = "https://elms.sti.edu/files/notes.txt";
        String binUrl = "https://elms.sti.edu/files/archive.bin";
        byte[] text = htmlPage(120 * 1024).getBytes(StandardCharsets.UTF_8);
        byte[] binary = randomBytes(200 * 1024, 2);

        check(store.putStream(textUrl, "text/plain", new ByteArrayInputStream(text), 0, 3),
                "putStream stores text");
        byte[] rawText = Files.readAllBytes(
                new File(storeDir(files), indexFileOf(storeDir(files), textUrl)).toPath());
        check(isZstd(rawText), "streamed text is zstd on disk");
        check("2".equals(indexEncodingColumn(storeDir(files), textUrl)),
                "streamed text marks encoding=2");
        check(String.valueOf(text.length).equals(indexSizeColumn(storeDir(files), textUrl)),
                "streamed text index line carries the plain size");
        check(Arrays.equals(text, store.read(textUrl)), "streamed text reads identical bytes");

        check(store.putStream(binUrl, "application/octet-stream",
                new ByteArrayInputStream(binary), 0, 2), "putStream stores binary");
        byte[] rawBin = Files.readAllBytes(
                new File(storeDir(files), indexFileOf(storeDir(files), binUrl)).toPath());
        check(Arrays.equals(binary, rawBin), "streamed binary stays raw");
        check(Arrays.equals(binary, store.read(binUrl)), "streamed binary reads identical bytes");

        // A cap smaller than the payload must reject it and leave no file behind.
        String bigUrl = "https://elms.sti.edu/files/big.txt";
        int before = payloadFiles(storeDir(files));
        check(!store.putStream(bigUrl, "text/plain",
                new ByteArrayInputStream(htmlPage(64 * 1024).getBytes(StandardCharsets.UTF_8)),
                1024, 3), "oversized stream rejected");
        check(payloadFiles(storeDir(files)) == before, "rejected stream leaves no file");
    }

    private static void setLimitEvictsBeforeFirstUse() throws Exception {
        System.out.println("-- setLimitMb parses the index before evicting");
        File files = newFilesDir("setlimit");
        File dir = storeDir(files);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String url = "https://elms.sti.edu/big/file.bin";
        String name = "4444444444444444444444444444444444444444";
        Files.write(new File(dir, name).toPath(), randomBytes(2 * 1024 * 1024, 4));
        Files.write(new File(dir, "index.tsv").toPath(),
                (url + "\t" + name + "\tapplication/octet-stream\t123\t2048\t7\t0\n")
                        .getBytes(StandardCharsets.UTF_8));
        SharedPreferences.cacheLimitMb = 500;
        try {
            OfflineStore store = freshStore(files);
            // Before any read: without parsing the index first nothing would be
            // evicted and the limit would silently apply only on the next put.
            store.setLimitMb(1);
            check(store.bytes() <= 1024 * 1024, "limit applied before the first read");
            check(store.count() == 0, "over-limit entry evicted");
            check(!new File(dir, name).isFile(), "over-limit payload deleted");
        } finally {
            SharedPreferences.cacheLimitMb = 500;
        }
    }

    private static void evictionKeepsSharedFile() throws Exception {
        System.out.println("-- eviction respects shared files");
        SharedPreferences.cacheLimitMb = 1; // 1 MB
        try {
            File files = newFilesDir("evict");
            OfflineStore store = freshStore(files);
            String sharedA = "https://elms.sti.edu/shared/a";
            String sharedB = "https://elms.sti.edu/shared/b";
            byte[] shared = randomBytes(400 * 1024, 7);
            // application/octet-stream: stored raw, so sizes are predictable.
            store.put(sharedA, "application/octet-stream", shared, 7);
            store.put(sharedB, "application/octet-stream", shared, 7);
            String sharedFile = indexFileOf(storeDir(files), sharedA);
            check(sharedFile.equals(indexFileOf(storeDir(files), sharedB)),
                    "shared entries point at one file");

            store.put("https://elms.sti.edu/victim", "application/octet-stream",
                    randomBytes(400 * 1024, 8), 0);
            check(new File(storeDir(files), sharedFile).isFile(),
                    "shared file survives other evictions");

            boolean anySharedLeft = true;
            for (int i = 0; i < 4; i++) {
                store.put("https://elms.sti.edu/filler/" + i, "application/octet-stream",
                        randomBytes(400 * 1024, 100 + i), 7);
                anySharedLeft = store.has(sharedA) || store.has(sharedB);
                check(new File(storeDir(files), sharedFile).isFile() == anySharedLeft,
                        "after filler " + i + ": shared file exists iff still referenced ("
                                + anySharedLeft + ")");
            }
            check(!anySharedLeft, "both shared entries eventually evicted");
        } finally {
            SharedPreferences.cacheLimitMb = 500;
        }
    }

    private static void removeMatchingKeepsSharedFile() throws Exception {
        System.out.println("-- removeMatching respects shared files");
        File files = newFilesDir("remove");
        OfflineStore store = freshStore(files);
        String urlA = "https://elms.sti.edu/rm/a";
        String urlB = "https://elms.sti.edu/rm/b";
        byte[] shared = randomBytes(64 * 1024, 21);
        store.put(urlA, "application/octet-stream", shared, 7);
        store.put(urlB, "application/octet-stream", shared, 7);
        String sharedFile = indexFileOf(storeDir(files), urlA);
        check(sharedFile.equals(indexFileOf(storeDir(files), urlB)),
                "shared entries point at one file");

        long freed = store.removeMatching((url, mime) -> url.equals(urlA));
        check(freed > 0, "removeMatching reports bytes freed");
        check(new File(storeDir(files), sharedFile).isFile(), "file kept while B references it");
        check(!store.has(urlA) && store.has(urlB), "only A removed");

        freed = store.removeMatching((url, mime) -> url.equals(urlB));
        check(freed > 0, "second removal frees bytes");
        check(!new File(storeDir(files), sharedFile).isFile(), "file deleted with its last reference");
        check(store.count() == 0, "store empty afterwards");
    }

    private static void concurrentWritersAndReader() throws Exception {
        System.out.println("-- two writers + reader");
        File files = newFilesDir("concurrent");
        OfflineStore store = freshStore(files);
        int count = 60;
        List<byte[]> pages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            pages.add((htmlPage(2 * 1024) + "<!-- page " + i + " -->")
                    .getBytes(StandardCharsets.UTF_8));
        }
        List<Throwable> errors = new ArrayList<>();
        int[] mismatch = new int[1];

        Thread writer1 = new Thread(() -> writeRange(store, pages, 0, errors),
                "writer-1");
        Thread writer2 = new Thread(() -> writeRange(store, pages, 1, errors),
                "writer-2");
        Thread reader = new Thread(() -> {
            for (int i = 0; i < pages.size(); i++) {
                try {
                    byte[] got = store.read("https://elms.sti.edu/w/" + i);
                    if (got != null && !Arrays.equals(got, pages.get(i))) {
                        synchronized (mismatch) {
                            mismatch[0]++;
                        }
                    }
                } catch (Throwable t) {
                    synchronized (errors) {
                        errors.add(t);
                    }
                }
            }
        }, "reader");
        writer1.start();
        writer2.start();
        reader.start();
        writer1.join();
        writer2.join();
        reader.join();

        check(errors.isEmpty(), "no exceptions under concurrent access"
                + (errors.isEmpty() ? "" : ": " + errors.get(0)));
        check(mismatch[0] == 0, "every successful read returned the right bytes");
        int stored = 0;
        for (int i = 0; i < pages.size(); i++) {
            byte[] got = store.read("https://elms.sti.edu/w/" + i);
            if (got != null && Arrays.equals(got, pages.get(i))) {
                stored++;
            }
        }
        check(stored == pages.size(), "all " + pages.size() + " pages stored (" + stored + ")");
        check(freshStore(files).count() == pages.size(),
                "reloaded index has every entry");
    }

    private static void writeRange(OfflineStore store, List<byte[]> pages, int offset,
                                   List<Throwable> errors) {
        for (int i = offset; i < pages.size(); i += 2) {
            try {
                store.put("https://elms.sti.edu/w/" + i, "text/html", pages.get(i), 7);
            } catch (Throwable t) {
                synchronized (errors) {
                    errors.add(t);
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) {
            failures++;
        }
    }

    private static File newFilesDir(String name) {
        File dir = new File(root, name + "/files");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static File storeDir(File filesDir) {
        return new File(filesDir, "offline-cache");
    }

    /** Clears the process-wide singleton so the index is parsed from disk again. */
    private static OfflineStore freshStore(File filesDir) throws Exception {
        Field instance = OfflineStore.class.getDeclaredField("instance");
        instance.setAccessible(true);
        instance.set(null, null);
        return OfflineStore.getInstance(new Context(filesDir));
    }

    private static String indexFileOf(File dir, String url) throws Exception {
        for (String line : Files.readAllLines(new File(dir, "index.tsv").toPath())) {
            String[] parts = line.split("\t");
            if (parts.length >= 2 && parts[0].equals(url)) {
                return parts[1];
            }
        }
        throw new IllegalStateException("no index entry for " + url);
    }

    private static String indexEncodingColumn(File dir, String url) throws Exception {
        for (String line : Files.readAllLines(new File(dir, "index.tsv").toPath())) {
            String[] parts = line.split("\t");
            if (parts.length >= 2 && parts[0].equals(url)) {
                return parts.length > 6 ? parts[6] : "0";
            }
        }
        return null;
    }

    private static String indexSizeColumn(File dir, String url) throws Exception {
        for (String line : Files.readAllLines(new File(dir, "index.tsv").toPath())) {
            String[] parts = line.split("\t");
            if (parts.length >= 5 && parts[0].equals(url)) {
                return parts[4];
            }
        }
        return null;
    }

    /** Deflates with a zlib wrapper (RFC 1950) or raw (RFC 1951). */
    private static byte[] deflate(byte[] data, boolean raw) throws Exception {
        java.util.zip.Deflater deflater =
                new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, raw);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            while (!deflater.finished()) {
                int written = deflater.deflate(buffer);
                out.write(buffer, 0, written);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static boolean isZstd(byte[] data) {
        return data.length >= 4 && data[0] == 0x28 && data[1] == (byte) 0xb5
                && data[2] == 0x2f && data[3] == (byte) 0xfd;
    }

    private static int payloadFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int count = 0;
        for (File file : files) {
            if (file.isFile() && !file.getName().equals("index.tsv")) {
                count++;
            }
        }
        return count;
    }

    private static String htmlPage(int targetBytes) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><title>STI eLMS</title></head><body>");
        int n = 0;
        while (sb.length() < targetBytes) {
            sb.append("<div class=\"card\"><a href=\"/course/view.php?id=").append(n)
                    .append("\">Module ").append(n)
                    .append("</a><p>Lorem ipsum dolor sit amet, consectetur adipiscing elit.</p></div>\n");
            n++;
        }
        sb.append("</body></html>");
        return sb.toString();
    }

    private static byte[] randomBytes(int length, int seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
