using System.Globalization;
using System.IO.Compression;
using System.Text;
using STIeLMSCache;

namespace StoreCheck;

/// <summary>
/// Exercises the real OfflineStore against a temp directory:
/// - a text page is zstd+dictionary compressed at rest (code 2), read back
///   identical (also after reload);
/// - legacy gzip, zlib and raw-deflate entries (code 1) still read;
/// - CRLF index lines parse;
/// - byte totals track the stored payloads, not the index's plain sizes;
/// - two URLs with identical content share one file;
/// - binary payloads are stored raw (code 0);
/// - a 6-column (old) index still loads and reads;
/// - eviction never deletes a file another entry still references;
/// - clear wipes entries, payload files and the index, and the store stays usable;
/// - concurrent writers and readers stay consistent.
/// </summary>
internal static class Program
{
    private static int _failures;
    private static readonly string Root = Path.Combine(
        Path.GetTempPath(), "opencode", "storecheck", Guid.NewGuid().ToString("N"));

    private static void Check(bool ok, string what)
    {
        Console.WriteLine((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok)
        {
            _failures++;
        }
    }

    private static string NewDir(string name)
    {
        string dir = Path.Combine(Root, name);
        Directory.CreateDirectory(dir);
        return dir;
    }

    private static int Main()
    {
        Directory.CreateDirectory(Root);
        try
        {
            AppSettingsDefaults();
            DebugLogClearsWhenDisabled();
            ZstdRoundTrip();
            LegacyGzipEntry();
            LegacyZlibEntry();
            LegacyRawDeflateEntry();
            CrlfIndexLoads();
            BytesTracksStoredLength();
            Dedupe();
            BinaryStoredRaw();
            OldIndexFormat();
            EvictionKeepsSharedFile();
            ImmediateEvictionIsNotCounted();
            DeferredCompactionKeepsIndexBounded();
            MissingPayloadLineIsDropped();
            CorruptCompressedPayloadIsRefused();
            RemoveMatchingPrunesSharedFiles();
            ClearWipesEverything();
            DemoteAllRewritesKeepClass();
            ApplyLimitEvictsByPriority();
            TtlEvictsExpiredFirst();
            ConcurrentWritersAndReader();
        }
        finally
        {
            try
            {
                Directory.Delete(Root, recursive: true);
            }
            catch (IOException)
            {
            }
        }
        Console.WriteLine(_failures == 0 ? "ALL CHECKS PASSED" : _failures + " CHECK(S) FAILED");
        return _failures == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ tests

    private static void AppSettingsDefaults()
    {
        Console.WriteLine("-- settings defaults");
        // Fresh settings: nothing stored, so the fallback decides. Auto-crawl
        // must be off until the user turns it on.
        Check(!AppSettings.AutoCrawl, "fresh AppSettings has Auto-crawl off");
        // An explicit choice wins over the fallback and is not overwritten.
        AppSettings.AutoCrawl = true;
        Check(AppSettings.AutoCrawl, "explicit Auto-crawl=true is kept");
        AppSettings.AutoCrawl = false;
    }

    private static void DebugLogClearsWhenDisabled()
    {
        Console.WriteLine("-- debug log clears when disabled");
        DebugLog.Enabled = true;
        DebugLog.D("kept line");
        Check(DebugLog.Dump().Contains("kept line"), "enabled log collects lines");
        DebugLog.Enabled = true;
        Check(DebugLog.Dump().Contains("kept line"), "enabling again keeps the lines");
        DebugLog.Enabled = false;
        Check(DebugLog.Dump().Length == 0, "disabling clears the log");
        DebugLog.D("dropped line");
        Check(DebugLog.Dump().Length == 0, "disabled log drops new lines");
        DebugLog.Enabled = true;
        Check(DebugLog.Dump().Length == 0, "re-enabling does not bring old lines back");
        DebugLog.D("after re-enable");
        Check(DebugLog.Dump().Contains("after re-enable"), "re-enabled log collects again");
        DebugLog.Enabled = false; // leave it off, like the app default
    }

    private static void ZstdRoundTrip()
    {
        Console.WriteLine("-- zstd+dictionary round trip, reload from disk");
        string dir = NewDir("roundtrip");
        const string url = "https://elms.sti.edu/student_course/123/";
        byte[] page = Encoding.UTF8.GetBytes(HtmlPage(80 * 1024));

        var store = new OfflineStore(dir);
        Check(store.Put(url, "text/html", page, 7), "put stores the page");
        Check(store.Read(url)!.SequenceEqual(page), "read returns identical bytes");
        Check(store.MimeOf(url) == "text/html", "mime preserved");

        string file = IndexFileOf(dir, url);
        byte[] raw = File.ReadAllBytes(Path.Combine(dir, file));
        Check(IsZstd(raw), "payload on disk is zstd");
        Check(raw.Length < page.Length / 4,
            $"80 KB page stored as {raw.Length} bytes ({Percent(raw.Length, page.Length)})");
        Check(IndexSizeColumn(dir, url) == page.Length.ToString(CultureInfo.InvariantCulture),
            "index line carries the plain size");
        Check(store.Bytes == raw.Length,
            $"byte total is the stored payload length ({store.Bytes} vs {raw.Length})");
        Check(IndexEncodingColumn(dir, url) == "2", "index line marks encoding=2");

        var reloaded = new OfflineStore(dir);
        Check(reloaded.Count == 1, "index reloaded from disk");
        Check(reloaded.Bytes == raw.Length, "reload: byte total matches the payload file");
        Check(reloaded.Read(url)!.SequenceEqual(page), "reload: read returns identical bytes");
        var open = reloaded.Open(url);
        Check(open != null, "reload: open works");
        if (open != null)
        {
            Check(open.Value.Stream.CanSeek, "open stream is seekable (WebView2 IStream)");
            using var copy = new MemoryStream();
            open.Value.Stream.CopyTo(copy);
            open.Value.Stream.Dispose();
            Check(copy.ToArray().SequenceEqual(page), "open stream returns identical bytes");
        }
    }

    private static void LegacyGzipEntry()
    {
        Console.WriteLine("-- legacy gzip entry (code 1) still reads");
        LegacyCompressedEntry(CompressGzip);
    }

    private static void LegacyZlibEntry()
    {
        Console.WriteLine("-- legacy zlib entry (code 1) still reads");
        LegacyCompressedEntry(CompressZlib);
    }

    private static void LegacyRawDeflateEntry()
    {
        Console.WriteLine("-- legacy raw-deflate entry (code 1) still reads");
        LegacyCompressedEntry(CompressRawDeflate);
    }

    /// <summary>
    /// A code-1 entry in any legacy wrapper: the index records the plain size,
    /// the payload file holds the compressed bytes.
    /// </summary>
    private static void LegacyCompressedEntry(Func<byte[], byte[]> compress)
    {
        string dir = NewDir("legacy" + Guid.NewGuid().ToString("N"));
        const string url = "https://elms.sti.edu/legacy/page";
        byte[] data = Encoding.UTF8.GetBytes(HtmlPage(32 * 1024));
        byte[] stored = compress(data);
        const string name = "fedcba9876543210fedcba9876543210fedcba98";
        File.WriteAllBytes(Path.Combine(dir, name), stored);
        File.WriteAllText(Path.Combine(dir, "index.tsv"),
            url + "\t" + name + "\ttext/html\t123\t" + data.Length + "\t3\t1\n");

        var store = new OfflineStore(dir);
        Check(store.Count == 1, "legacy line parsed");
        Check(store.Read(url)!.SequenceEqual(data), "legacy entry reads identical bytes");
        Check(store.Bytes == stored.Length, "byte total counts the stored payload");
        var open = store.Open(url);
        Check(open != null, "legacy entry opens");
        if (open != null)
        {
            using var copy = new MemoryStream();
            open.Value.Stream.CopyTo(copy);
            open.Value.Stream.Dispose();
            Check(copy.ToArray().SequenceEqual(data), "legacy entry opens identical bytes");
        }
    }

    private static byte[] CompressGzip(byte[] data)
    {
        using var buffer = new MemoryStream();
        using (var stream = new GZipStream(buffer, CompressionLevel.Optimal, leaveOpen: true))
        {
            stream.Write(data);
        }
        return buffer.ToArray();
    }

    private static byte[] CompressZlib(byte[] data)
    {
        using var buffer = new MemoryStream();
        using (var stream = new ZLibStream(buffer, CompressionLevel.Optimal, leaveOpen: true))
        {
            stream.Write(data);
        }
        return buffer.ToArray();
    }

    private static byte[] CompressRawDeflate(byte[] data)
    {
        using var buffer = new MemoryStream();
        using (var stream = new DeflateStream(buffer, CompressionLevel.Optimal, leaveOpen: true))
        {
            stream.Write(data);
        }
        return buffer.ToArray();
    }

    private static void CrlfIndexLoads()
    {
        Console.WriteLine("-- CRLF index line keeps the encoding column");
        string dir = NewDir("crlf");
        const string url = "https://elms.sti.edu/crlf/page";
        byte[] data = Encoding.UTF8.GetBytes(HtmlPage(8 * 1024));
        byte[] stored = CompressGzip(data);
        const string name = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
        File.WriteAllBytes(Path.Combine(dir, name), stored);
        // Encoding 1 with a CRLF ending: if the parser keeps the \r it falls
        // back to raw and serves the gzip bytes instead of the page.
        File.WriteAllText(Path.Combine(dir, "index.tsv"),
            url + "\t" + name + "\ttext/html\t123\t" + data.Length + "\t3\t1\r\n");

        var store = new OfflineStore(dir);
        Check(store.Count == 1, "CRLF line parsed");
        Check(store.Read(url)!.SequenceEqual(data), "CRLF line: encoding column read, payload inflates");
    }

    private static void BytesTracksStoredLength()
    {
        Console.WriteLine("-- byte total tracks stored payloads, not plain sizes");
        AppSettings.CacheLimitMb = 1; // 1 MB
        try
        {
            string dir = NewDir("storedbytes");
            var store = new OfflineStore(dir);
            long storedTotal = 0;
            for (int i = 0; i < 3; i++)
            {
                // 400 KB plain each: 1.2 MB plain in total, far less stored.
                byte[] page = Encoding.UTF8.GetBytes(HtmlPage(400 * 1024) + "<!-- " + i + " -->");
                string url = "https://elms.sti.edu/size/" + i;
                Check(store.Put(url, "text/html", page, 7), $"put compressed page {i}");
                storedTotal += new FileInfo(Path.Combine(dir, IndexFileOf(dir, url))).Length;
                Check(IndexSizeColumn(dir, url) == page.Length.ToString(CultureInfo.InvariantCulture),
                    $"index line for page {i} carries the plain size");
            }
            Check(store.Count == 3, "plain sizes exceed the limit but stored bytes do not");
            Check(store.Bytes == storedTotal,
                $"byte total is the stored payload length ({store.Bytes} vs {storedTotal})");
            long visited = 0;
            store.VisitEntries((url, mime, size) => visited += size);
            Check(visited == storedTotal,
                $"VisitEntries reports stored bytes for the UI ({visited} vs {storedTotal})");
            var reloaded = new OfflineStore(dir);
            Check(reloaded.Bytes == storedTotal, "reload: byte total matches the payload files");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void Dedupe()
    {
        Console.WriteLine("-- content dedupe");
        string dir = NewDir("dedupe");
        string urlA = "https://elms.sti.edu/course/1/";
        string urlB = "https://elms.sti.edu/course/1/?section_id=2";
        byte[] page = Encoding.UTF8.GetBytes(HtmlPage(20 * 1024));
        var store = new OfflineStore(dir);

        Check(store.Put(urlA, "text/html", page, 7), "put A");
        Check(store.Put(urlB, "text/html", page, 7), "put B");
        Check(store.Count == 2, "two index entries");
        Check(IndexFileOf(dir, urlA) == IndexFileOf(dir, urlB), "identical content -> same file");
        int payloads = Directory.GetFiles(dir).Count(f => !f.EndsWith("index.tsv", StringComparison.Ordinal));
        Check(payloads == 1, $"one payload file on disk (found {payloads})");
        Check(store.Read(urlA)!.SequenceEqual(page) && store.Read(urlB)!.SequenceEqual(page),
            "both URLs read identical bytes");

        // A re-put with different content must not break the still-shared old file.
        byte[] other = Encoding.UTF8.GetBytes(HtmlPage(10 * 1024) + "<!-- different -->");
        Check(store.Put(urlB, "text/html", other, 7), "put B with different content");
        Check(store.Read(urlA)!.SequenceEqual(page), "A still reads its bytes");
        Check(store.Read(urlB)!.SequenceEqual(other), "B reads the new bytes");
    }

    private static void BinaryStoredRaw()
    {
        Console.WriteLine("-- binary payloads stay uncompressed");
        string dir = NewDir("binary");
        const string url = "https://elms.sti.edu/files/photo.png";
        byte[] png = new byte[4096];
        new Random(1).NextBytes(png);
        var store = new OfflineStore(dir);
        Check(store.Put(url, "image/png", png, 5), "put png");
        byte[] raw = File.ReadAllBytes(Path.Combine(dir, IndexFileOf(dir, url)));
        Check(raw.SequenceEqual(png), "stored bytes are the original png");
        Check(IndexEncodingColumn(dir, url) == "0", "index line marks encoding=0");
        Check(store.Read(url)!.SequenceEqual(png), "read returns identical bytes");
    }

    private static void OldIndexFormat()
    {
        Console.WriteLine("-- old 6-column index");
        string dir = NewDir("oldindex");
        const string url = "https://elms.sti.edu/old/page";
        byte[] data = Encoding.UTF8.GetBytes("<html>from the old cache</html>");
        const string name = "0123456789abcdef0123456789abcdef01234567";
        File.WriteAllBytes(Path.Combine(dir, name), data);
        File.WriteAllText(Path.Combine(dir, "index.tsv"),
            url + "\t" + name + "\ttext/html\t123\t" + data.Length + "\t3\n");

        var store = new OfflineStore(dir);
        Check(store.Count == 1, "old line parsed");
        Check(store.Read(url)!.SequenceEqual(data), "old entry reads identical bytes");
        Check(store.MimeOf(url) == "text/html", "old entry keeps its mime");
        string file = IndexFileOf(dir, url);
        Check(file == name, "old file name kept as-is (opaque)");
    }

    private static void EvictionKeepsSharedFile()
    {
        Console.WriteLine("-- eviction respects shared files");
        AppSettings.CacheLimitMb = 1; // 1 MB
        try
        {
            string dir = NewDir("evict");
            var store = new OfflineStore(dir);
            string sharedA = "https://elms.sti.edu/shared/a";
            string sharedB = "https://elms.sti.edu/shared/b";
            byte[] shared = RandomBytes(400 * 1024, seed: 7);
            // application/octet-stream: stored raw, so sizes are predictable.
            store.Put(sharedA, "application/octet-stream", shared, 7);
            store.Put(sharedB, "application/octet-stream", shared, 7);
            string sharedFile = IndexFileOf(dir, sharedA);
            Check(sharedFile == IndexFileOf(dir, sharedB), "shared entries point at one file");

            store.Put("https://elms.sti.edu/victim", "application/octet-stream",
                RandomBytes(400 * 1024, seed: 8), 0);
            Check(File.Exists(Path.Combine(dir, sharedFile)), "shared file survives other evictions");

            // Fill up until both shared entries are evicted. After every put the
            // file must exist exactly while at least one entry references it.
            bool anySharedLeft = true;
            for (int i = 0; i < 4; i++)
            {
                store.Put("https://elms.sti.edu/filler/" + i, "application/octet-stream",
                    RandomBytes(400 * 1024, seed: 100 + i), 7);
                anySharedLeft = store.Has(sharedA) || store.Has(sharedB);
                Check(File.Exists(Path.Combine(dir, sharedFile)) == anySharedLeft,
                    $"after filler {i}: shared file exists iff still referenced ({anySharedLeft})");
            }
            Check(!anySharedLeft, "both shared entries eventually evicted");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void ImmediateEvictionIsNotCounted()
    {
        Console.WriteLine("-- a put evicted on arrival reports false");
        AppSettings.CacheLimitMb = 1; // 1 MB
        try
        {
            string dir = NewDir("selfevict");
            var store = new OfflineStore(dir);
            byte[] a = RandomBytes(400 * 1024, seed: 21);
            byte[] b = RandomBytes(400 * 1024, seed: 22);
            byte[] c = RandomBytes(400 * 1024, seed: 23);
            Check(store.Put("https://elms.sti.edu/keep/a", "application/octet-stream", a, 7), "put A");
            Check(store.Put("https://elms.sti.edu/keep/b", "application/octet-stream", b, 7), "put B");
            // C has the lowest keep class in a full store, so eviction picks it
            // first: Put must report that it was not stored.
            Check(!store.Put("https://elms.sti.edu/low/c", "application/octet-stream", c, 0),
                "put of the eviction victim returns false");
            Check(!store.Has("https://elms.sti.edu/low/c"), "victim is not served");
            Check(store.Count == 2, "victim is not in the index");
            Check(store.Bytes == 800L * 1024, "byte total counts only kept entries");
            var reloaded = new OfflineStore(dir);
            Check(reloaded.Count == 2, "reloaded index has no victim line");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void DeferredCompactionKeepsIndexBounded()
    {
        Console.WriteLine("-- index compaction is amortized, reload stays exact");
        AppSettings.CacheLimitMb = 1; // 1 MB
        try
        {
            string dir = NewDir("compaction");
            var store = new OfflineStore(dir);
            byte[] payload = new byte[4096];
            // ~256 live entries; 400 puts force several deferred rewrites.
            for (int i = 0; i < 400; i++)
            {
                BitConverter.GetBytes(i).CopyTo(payload, 0);
                store.Put("https://elms.sti.edu/c/" + i, "application/octet-stream", payload, 1);
            }
            int live = store.Count;
            int lines = File.ReadLines(Path.Combine(dir, "index.tsv")).Count();
            Check(lines <= live + Math.Max(64, live / 4),
                $"index lines stay bounded ({lines} lines, {live} live)");
            Check(lines > live, "stale lines are kept between rewrites (deferred)");
            var reloaded = new OfflineStore(dir);
            Check(reloaded.Count == live,
                $"reload has exactly the live entries ({reloaded.Count} vs {live})");
            int readable = 0;
            for (int i = 0; i < 400; i++)
            {
                if (reloaded.Read("https://elms.sti.edu/c/" + i) != null)
                {
                    readable++;
                }
            }
            Check(readable == live, $"every live entry reads after reload ({readable})");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void MissingPayloadLineIsDropped()
    {
        Console.WriteLine("-- index line without payload does not resurrect");
        string dir = NewDir("missingpayload");
        const string url = "https://elms.sti.edu/gone";
        string name = new('c', 40);
        File.WriteAllText(Path.Combine(dir, "index.tsv"),
            url + "\t" + name + "\ttext/html\t123\t4096\t1\t0\n");
        var store = new OfflineStore(dir);
        Check(store.Count == 0, "entry with a missing payload is dropped on load");
        Check(store.Read(url) == null, "dropped entry is not served");
        Check(store.Bytes == 0, "byte total ignores the dropped entry");
    }

    private static void CorruptCompressedPayloadIsRefused()
    {
        Console.WriteLine("-- corrupt compressed payload is refused");
        string dir = NewDir("corrupt");
        const string url = "https://elms.sti.edu/corrupt";
        const string name = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        // zstd magic followed by garbage: decompression fails.
        File.WriteAllBytes(Path.Combine(dir, name),
            new byte[] { 0x28, 0xb5, 0x2f, 0xfd, 0x00, 0x01, 0x02, 0x03 });
        File.WriteAllText(Path.Combine(dir, "index.tsv"),
            url + "\t" + name + "\ttext/html\t123\t8\t3\t2\n");
        var store = new OfflineStore(dir);
        Check(store.Read(url) == null, "read of corrupt zstd returns null, no throw");
        Check(store.Open(url) == null, "open of corrupt zstd returns null, no throw");
    }

    private static void RemoveMatchingPrunesSharedFiles()
    {
        Console.WriteLine("-- remove matching entries");
        string dir = NewDir("removematching");
        var store = new OfflineStore(dir);
        byte[] shared = Encoding.UTF8.GetBytes(HtmlPage(30 * 1024));
        byte[] other = Encoding.UTF8.GetBytes(HtmlPage(12 * 1024) + "<!-- other -->");
        const string urlA = "https://elms.sti.edu/course/a";
        const string urlB = "https://elms.sti.edu/course/b";
        const string urlC = "https://elms.sti.edu/files/photo.png";
        store.Put(urlA, "text/html", shared, 7);
        store.Put(urlB, "text/html", shared, 7);
        store.Put(urlC, "image/png", other, 5);
        string sharedFile = IndexFileOf(dir, urlA);
        Check(sharedFile == IndexFileOf(dir, urlB), "A and B share one file");

        Check(store.RemoveMatching((url, mime) => url == "https://elms.sti.edu/none") == 0,
            "no match frees nothing");
        Check(store.Count == 3, "no match keeps every entry");

        long freed = store.RemoveMatching((url, mime) => url == urlA);
        Check(freed > 0, $"remove returns the freed bytes ({freed})");
        Check(store.Count == 2, "one entry removed");
        Check(!store.Has(urlA), "removed entry is gone");
        Check(store.Has(urlB), "other entry still served");
        Check(File.Exists(Path.Combine(dir, sharedFile)),
            "shared payload kept while B references it");

        freed = store.RemoveMatching((url, mime) => url == urlB);
        Check(!File.Exists(Path.Combine(dir, sharedFile)),
            "payload deleted with its last reference");
        string indexText = File.ReadAllText(Path.Combine(dir, "index.tsv"));
        Check(!indexText.Contains(urlA) && !indexText.Contains(urlB),
            "index compacted (removed URLs gone)");
        Check(indexText.Contains(urlC), "remaining entry kept in the index");
        Check(store.Bytes == other.Length, "byte total matches the remaining entry");
    }

    private static void ClearWipesEverything()
    {
        Console.WriteLine("-- clear removes entries and payloads");
        string dir = NewDir("clear");
        var store = new OfflineStore(dir);
        byte[] page = Encoding.UTF8.GetBytes(HtmlPage(8 * 1024));
        const string urlA = "https://elms.sti.edu/clear/a";
        const string urlB = "https://elms.sti.edu/clear/b";
        store.Put(urlA, "text/html", page, 7);
        store.Put(urlB, "image/png", RandomBytes(1024, seed: 5), 3);
        Check(store.Count == 2, "entries stored before clear");

        store.Clear();
        Check(store.Count == 0, "clear drops every entry");
        Check(store.Bytes == 0, "clear resets the byte total");
        Check(!store.Has(urlA), "cleared entry is not served");
        Check(Directory.GetFiles(dir).Length == 1, "only the index file remains");
        Check(File.ReadAllText(Path.Combine(dir, "index.tsv")).Length == 0, "index is truncated");

        var reloaded = new OfflineStore(dir);
        Check(reloaded.Count == 0 && reloaded.Bytes == 0, "reload of a cleared store is empty");

        Check(store.Put("https://elms.sti.edu/clear/c", "text/html", page, 7), "put after clear");
        Check(store.Has("https://elms.sti.edu/clear/c"), "entry after clear is served");
    }

    private static void DemoteAllRewritesKeepClass()
    {
        Console.WriteLine("-- demote all entries");
        string dir = NewDir("demote");
        var store = new OfflineStore(dir);
        byte[] page = Encoding.UTF8.GetBytes(HtmlPage(4 * 1024));
        const string urlA = "https://elms.sti.edu/demote/a";
        const string urlB = "https://elms.sti.edu/demote/b";
        store.Put(urlA, "text/html", page, 7);
        store.Put(urlB, "text/html", page, 7);
        Check(IndexKeepClassColumn(dir, urlA) == "7", "keep class stored");

        store.DemoteAll(-1);
        Check(IndexKeepClassColumn(dir, urlA) == "-1", "index rewritten with the new class");
        Check(IndexKeepClassColumn(dir, urlB) == "-1", "every entry demoted");

        var reloaded = new OfflineStore(dir);
        Check(reloaded.Count == 2, "demoted entries reload");
        Check(reloaded.Read(urlA)!.SequenceEqual(page), "demoted entry still reads identical bytes");
    }

    private static void ApplyLimitEvictsByPriority()
    {
        Console.WriteLine("-- apply limit evicts lowest keep class first");
        AppSettings.CacheLimitMb = 500; // store freely first
        try
        {
            string dir = NewDir("applylimit");
            var store = new OfflineStore(dir);
            const int entries = 64;
            for (int i = 0; i < entries; i++)
            {
                store.Put("https://elms.sti.edu/p/" + i, "application/octet-stream",
                    RandomBytes(64 * 1024, seed: 200 + i), i % 8);
            }
            Check(store.Bytes == entries * 64L * 1024, "all entries stored first");

            AppSettings.CacheLimitMb = 1; // 1 MB = 16 payloads
            store.ApplyLimit();
            Check(store.Bytes <= 1024L * 1024, $"store fits the limit ({store.Bytes} bytes)");
            // Eviction takes the lowest keep class first: with 64 entries of
            // classes 0-7 and room for 16, exactly the class 6 and 7 survive.
            bool classesKept = Enumerable.Range(0, entries).All(i =>
                store.Has("https://elms.sti.edu/p/" + i) == (i % 8 >= 6));
            Check(classesKept, "only the highest keep classes survive");
            var reloaded = new OfflineStore(dir);
            Check(reloaded.Count == 16, $"reload matches the survivors ({reloaded.Count})");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void TtlEvictsExpiredFirst()
    {
        Console.WriteLine("-- 30-day TTL: expired entries evicted first");
        AppSettings.CacheLimitMb = 1; // 1 MB
        try
        {
            string dir = NewDir("ttl");
            long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            long month = 31L * 24 * 60 * 60 * 1000;
            const string oldUrl = "https://elms.sti.edu/old";
            const string freshUrl = "https://elms.sti.edu/fresh";
            byte[] payload = RandomBytes(400 * 1024, seed: 11);
            string oldFile = new('a', 40);
            string freshFile = new('b', 40);
            File.WriteAllBytes(Path.Combine(dir, oldFile), payload);
            File.WriteAllBytes(Path.Combine(dir, freshFile), payload);
            // Old entry: expired but highest keep class. Fresh entry: lowest keep class.
            File.WriteAllText(Path.Combine(dir, "index.tsv"),
                oldUrl + "\t" + oldFile + "\ttext/html\t" + (now - month) + "\t"
                + payload.Length + "\t7\t0\n"
                + freshUrl + "\t" + freshFile + "\ttext/html\t" + now + "\t"
                + payload.Length + "\t0\t0\n");

            var store = new OfflineStore(dir);
            Check(store.Count == 2, "both entries loaded");
            // Nothing is deleted on a timer or while the store fits the limit.
            store.ApplyLimit();
            Check(store.Count == 2, "expired entry kept while under the limit");

            // A new put pushes the store over the limit: the expired entry must
            // go before the fresh one despite its higher keep class.
            store.Put("https://elms.sti.edu/new", "application/octet-stream",
                RandomBytes(400 * 1024, seed: 12), 0);
            Check(!store.Has(oldUrl), "expired entry evicted first despite keep class 7");
            Check(store.Has(freshUrl), "fresh low-keep entry survives");
        }
        finally
        {
            AppSettings.CacheLimitMb = 500;
        }
    }

    private static void ConcurrentWritersAndReader()
    {
        Console.WriteLine("-- two writers + reader");
        string dir = NewDir("concurrent");
        var store = new OfflineStore(dir);
        var pages = Enumerable.Range(0, 60)
            .Select(i => Encoding.UTF8.GetBytes(HtmlPage(2 * 1024) + "<!-- page " + i + " -->"))
            .ToArray();
        var errors = new List<Exception>();
        var mismatch = 0;

        var writer1 = Task.Run(() =>
        {
            for (int i = 0; i < pages.Length; i += 2)
            {
                try { store.Put("https://elms.sti.edu/w/" + i, "text/html", pages[i], 7); }
                catch (Exception e) { lock (errors) errors.Add(e); }
            }
        });
        var writer2 = Task.Run(() =>
        {
            for (int i = 1; i < pages.Length; i += 2)
            {
                try { store.Put("https://elms.sti.edu/w/" + i, "text/html", pages[i], 7); }
                catch (Exception e) { lock (errors) errors.Add(e); }
            }
        });
        var reader = Task.Run(() =>
        {
            for (int i = 0; i < pages.Length; i++)
            {
                try
                {
                    byte[]? got = store.Read("https://elms.sti.edu/w/" + i);
                    if (got != null && !got.SequenceEqual(pages[i]))
                    {
                        Interlocked.Increment(ref mismatch);
                    }
                }
                catch (Exception e) { lock (errors) errors.Add(e); }
            }
        });
        Task.WaitAll(writer1, writer2, reader);

        Check(errors.Count == 0, "no exceptions under concurrent access"
            + (errors.Count > 0 ? ": " + errors[0].Message : ""));
        Check(mismatch == 0, "every successful read returned the right bytes");
        int stored = Enumerable.Range(0, pages.Length)
            .Count(i => { byte[]? got = store.Read("https://elms.sti.edu/w/" + i);
                return got != null && got.SequenceEqual(pages[i]); });
        Check(stored == pages.Length, $"all {pages.Length} pages stored ({stored})");

        var reloaded = new OfflineStore(dir);
        Check(reloaded.Count == pages.Length, "reloaded index has every entry");
    }

    // ---------------------------------------------------------------- helpers

    private static string HtmlPage(int targetBytes)
    {
        var sb = new StringBuilder();
        sb.Append("<!DOCTYPE html><html><head><title>STI eLMS</title></head><body>");
        int n = 0;
        while (sb.Length < targetBytes)
        {
            sb.Append("<div class=\"card\"><a href=\"/course/view.php?id=")
              .Append(n)
              .Append("\">Module ").Append(n)
              .Append("</a><p>Lorem ipsum dolor sit amet, consectetur adipiscing elit.</p></div>\n");
            n++;
        }
        sb.Append("</body></html>");
        return sb.ToString();
    }

    private static string IndexFileOf(string dir, string url)
    {
        foreach (string line in File.ReadLines(Path.Combine(dir, "index.tsv")))
        {
            string[] parts = line.Split('\t');
            if (parts.Length >= 2 && parts[0] == url)
            {
                return parts[1];
            }
        }
        throw new InvalidOperationException("no index entry for " + url);
    }

    private static string? IndexSizeColumn(string dir, string url)
    {
        foreach (string line in File.ReadLines(Path.Combine(dir, "index.tsv")))
        {
            string[] parts = line.Split('\t');
            if (parts.Length >= 5 && parts[0] == url)
            {
                return parts[4];
            }
        }
        return null;
    }

    private static string? IndexEncodingColumn(string dir, string url)
    {
        foreach (string line in File.ReadLines(Path.Combine(dir, "index.tsv")))
        {
            string[] parts = line.Split('\t');
            if (parts.Length >= 2 && parts[0] == url)
            {
                return parts.Length > 6 ? parts[6] : "0";
            }
        }
        return null;
    }

    private static string? IndexKeepClassColumn(string dir, string url)
    {
        foreach (string line in File.ReadLines(Path.Combine(dir, "index.tsv")))
        {
            string[] parts = line.Split('\t');
            if (parts.Length >= 2 && parts[0] == url)
            {
                return parts.Length > 5 ? parts[5] : "0";
            }
        }
        return null;
    }

    private static bool IsZstd(byte[] data) =>
        data.Length >= 4 && data[0] == 0x28 && data[1] == 0xb5 && data[2] == 0x2f && data[3] == 0xfd;

    private static byte[] RandomBytes(int length, int seed)
    {
        byte[] data = new byte[length];
        new Random(seed).NextBytes(data);
        return data;
    }

    private static string Percent(long part, long whole) =>
        (part * 100 / whole) + "% of the original";
}
