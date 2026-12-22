using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using ZstdSharp;

namespace STIeLMSCache;

internal sealed class OfflineEntry
{
    public string File = "";
    public string Mime = "";
    public long Time;
    /// <summary>Stored (post-compression) bytes on disk.</summary>
    public long Size;
    public int KeepClass;
    /// <summary>How the stored file is encoded: 0 raw, 1 gzip (legacy), 2 zstd+dictionary.</summary>
    public int Encoding;
}

/// <summary>
/// Disk store for crawled pages/assets plus a TSV index
/// (url \t file \t mime \t time \t size \t keepClass - same format as Android).
/// </summary>
internal sealed class OfflineStore
{
    /// <summary>Index encoding codes for stored payloads.</summary>
    public const int EncRaw = 0;
    /// <summary>Legacy: gzip-compressed entries written before the zstd dictionary.</summary>
    public const int EncGzip = 1;
    /// <summary>zstd-compressed with the shared eLMS dictionary.</summary>
    public const int EncZstd = 2;

    /// <summary>Entries older than this are evicted first when space is needed (never deleted on a timer).</summary>
    public const long TtlMs = 30L * 24 * 60 * 60 * 1000;

    /// <summary>Trained dictionary embedded in the assembly and shared by every payload.</summary>
    private const string DictionaryResource = "elms-dict.zstd";
    private const int ZstdLevel = 3;

    private static readonly Lazy<byte[]?> LazyDictionary = new(LoadDictionary);

    // Lazy<T> in its default mode guarantees thread-safe, exactly-once
    // construction - _instance ??= was a race between the crawler and UI.
    private static readonly Lazy<OfflineStore> LazyInstance = new(() => new OfflineStore());

    public static OfflineStore Instance => LazyInstance.Value;

    /// <summary>Guards the in-memory index; never held during file I/O.</summary>
    private readonly object _lock = new();

    /// <summary>Serializes payload writes and index-file writes.</summary>
    private readonly object _ioLock = new();

    private readonly string _dir;
    private readonly string _indexPath;
    private readonly string _dirWithSeparator;
    private readonly Dictionary<string, OfflineEntry> _index = new();
    private long _totalSize;
    private volatile bool _loaded;

    private OfflineStore() : this(Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "STI eLMS Cache", "offline-cache"))
    {
    }

    /// <summary>Test seam: builds a store rooted at an arbitrary directory.</summary>
    internal OfflineStore(string dir)
    {
        _dir = dir;
        Directory.CreateDirectory(_dir);
        _dirWithSeparator = Path.GetFullPath(_dir).TrimEnd(Path.DirectorySeparatorChar)
                            + Path.DirectorySeparatorChar;
        _indexPath = Path.Combine(_dir, "index.tsv");
    }

    public long LimitBytes => Math.Max(1, AppSettings.CacheLimitMb) * 1024L * 1024L;

    /// <summary>
    /// Upper bound for one stored payload, compressed or plain. Nothing larger
    /// than the cache limit is ever stored (Put enforces it), with a 64 MB
    /// floor for entries written before the limit was lowered. A corrupt or
    /// hostile file is refused instead of being inflated into an OOM.
    /// </summary>
    private long MaxPayloadBytes => Math.Max(64L * 1024 * 1024, LimitBytes);

    /// <summary>The zstd API takes an int; the cap itself may exceed 2 GB.</summary>
    private int MaxInflateBytes => (int)Math.Min(int.MaxValue, MaxPayloadBytes);

    /// <summary>
    /// Resolves an index file name to a full path. Rejects anything that is
    /// not a plain SHA-1 hex name or that would land outside the cache dir.
    /// </summary>
    private bool TryResolveFile(string name, out string path)
    {
        path = "";
        if (name.Length != 40)
        {
            return false;
        }
        foreach (char c in name)
        {
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
            {
                return false;
            }
        }
        string full = Path.GetFullPath(Path.Combine(_dir, name));
        if (!full.StartsWith(_dirWithSeparator, StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }
        path = full;
        return true;
    }

    private void EnsureLoaded()
    {
        if (_loaded)
        {
            return;
        }
        // Parse the index under _ioLock: File.ReadLines holds the file with
        // FileShare.Read, so a concurrent AppendIndex (which requests write
        // access) would fail with an IOException and drop the page. UI
        // readers only take _lock, so they stay unblocked; this slow path runs
        // once, from the startup warm-up or the first store call.
        lock (_ioLock)
        {
            if (_loaded)
            {
                return;
            }
            var loaded = new Dictionary<string, OfflineEntry>();
            if (File.Exists(_indexPath))
            {
                try
                {
                    foreach (string line in File.ReadLines(_indexPath))
                    {
                        string[] parts = line.Split('\t');
                        // A corrupt or hostile index line must never point the
                        // store at a file outside its own directory.
                        if (parts.Length < 5 || !TryResolveFile(parts[1], out _))
                        {
                            continue;
                        }
                        try
                        {
                            var entry = new OfflineEntry
                            {
                                File = parts[1],
                                Mime = parts[2],
                                Time = long.Parse(parts[3]),
                                Size = long.Parse(parts[4]),
                                KeepClass = parts.Length > 5 ? int.Parse(parts[5]) : 0,
                                // 7th column: 0 raw, 1 gzip (legacy), 2 zstd+dictionary.
                                Encoding = ParseEncoding(parts.Length > 6 ? parts[6] : "0")
                            };
                            loaded[parts[0]] = entry;
                        }
                        catch (FormatException)
                        {
                        }
                        catch (OverflowException)
                        {
                        }
                    }
                }
                catch (IOException)
                {
                    // A failed read is retried by the next store call.
                    return;
                }
            }
            lock (_lock)
            {
                if (_loaded)
                {
                    return;
                }
                foreach (KeyValuePair<string, OfflineEntry> item in loaded)
                {
                    if (_index.TryGetValue(item.Key, out OfflineEntry? old))
                    {
                        _totalSize -= old.Size;
                    }
                    _index[item.Key] = item.Value;
                    _totalSize += item.Value.Size;
                }
                // Only flag a complete load: a failed read is retried next time.
                _loaded = true;
            }
            // Drop files no index entry references (crash leftovers, files of
            // evicted entries that were still open, stale temp files): the
            // index is truth. Safe under _ioLock - no writer can be mid-Put.
            HashSet<string> referenced;
            lock (_lock)
            {
                referenced = new HashSet<string>(
                    _index.Values.Select(v => v.File), StringComparer.OrdinalIgnoreCase);
            }
            try
            {
                foreach (string path in Directory.GetFiles(_dir))
                {
                    if (string.Equals(path, _indexPath, StringComparison.OrdinalIgnoreCase)
                        || referenced.Contains(Path.GetFileName(path)))
                    {
                        continue;
                    }
                    try
                    {
                        File.Delete(path);
                    }
                    catch (IOException)
                    {
                    }
                    catch (UnauthorizedAccessException)
                    {
                    }
                }
            }
            catch (IOException)
            {
            }
            catch (UnauthorizedAccessException)
            {
            }
        }
    }

    public bool Has(string url)
    {
        EnsureLoaded();
        string file;
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return false;
            }
            file = entry.File;
        }
        return TryResolveFile(file, out string path) && File.Exists(path);
    }

    public int Count
    {
        get
        {
            EnsureLoaded();
            lock (_lock)
            {
                return _index.Count;
            }
        }
    }

    public long Bytes
    {
        get
        {
            EnsureLoaded();
            lock (_lock)
            {
                return _totalSize;
            }
        }
    }

    public (Stream Stream, string Mime)? Open(string url)
    {
        EnsureLoaded();
        string file;
        string mime;
        int encoding;
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            file = entry.File;
            mime = entry.Mime;
            encoding = entry.Encoding;
        }
        if (!TryResolveFile(file, out string path))
        {
            return null;
        }
        // Open outside the lock: the crawler must not stall the UI thread
        // while it writes or compacts the index. FileShare.Delete lets
        // eviction delete the file while it is being served.
        try
        {
            var stream = new FileStream(path, FileMode.Open,
                FileAccess.Read, FileShare.Read | FileShare.Delete,
                64 * 1024, FileOptions.SequentialScan);
            if (encoding == EncRaw)
            {
                return (stream, mime);
            }
            // WebView2 needs an IStream it can query and seek; the compression
            // streams are neither, so a compressed payload is inflated into
            // memory first. Only text is compressed, and text responses are small.
            using (stream)
            {
                byte[]? plain = encoding switch
                {
                    EncGzip => InflateGzip(stream, MaxInflateBytes),
                    EncZstd => ReadAll(stream, MaxPayloadBytes) is { } stored
                        ? ZstdDecompress(stored, MaxInflateBytes)
                        : null,
                    _ => null
                };
                if (plain == null)
                {
                    return null;
                }
                // MemoryStream over the inflated array: no second copy of the page.
                return (new MemoryStream(plain, writable: false), mime);
            }
        }
        catch (IOException)
        {
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            return null;
        }
        catch (InvalidDataException)
        {
            // Corrupt compressed payload: same as missing, never a crash.
            return null;
        }
    }

    public byte[]? Read(string url)
    {
        EnsureLoaded();
        string file;
        int encoding;
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            file = entry.File;
            encoding = entry.Encoding;
        }
        if (!TryResolveFile(file, out string path))
        {
            return null;
        }
        try
        {
            using var stream = new FileStream(path, FileMode.Open,
                FileAccess.Read, FileShare.Read | FileShare.Delete);
            if (encoding == EncRaw)
            {
                using var plain = new MemoryStream(
                    (int)Math.Min(stream.Length, 16 * 1024 * 1024));
                stream.CopyTo(plain);
                return plain.ToArray();
            }
            if (encoding == EncGzip)
            {
                return InflateGzip(stream, MaxInflateBytes);
            }
            if (encoding == EncZstd)
            {
                byte[]? stored = ReadAll(stream, MaxPayloadBytes);
                return stored == null ? null : ZstdDecompress(stored, MaxInflateBytes);
            }
            return null;
        }
        catch (IOException)
        {
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            return null;
        }
        catch (InvalidDataException)
        {
            return null;
        }
    }

    public string? MimeOf(string url)
    {
        EnsureLoaded();
        lock (_lock)
        {
            return _index.TryGetValue(url, out OfflineEntry? entry) ? entry.Mime : null;
        }
    }

    public bool Put(string url, string mime, byte[] data, int keepClass)
    {
        EnsureLoaded();
        if (data.Length > LimitBytes)
        {
            return false;
        }
        // Textual payloads go through zstd+dictionary; keep the raw bytes when
        // compression does not actually shrink them.
        int encoding = EncRaw;
        byte[] stored = data;
        if (IsTextualMime(mime))
        {
            byte[]? compressed = ZstdCompress(data);
            if (compressed != null && compressed.Length < data.Length)
            {
                stored = compressed;
                encoding = EncZstd;
            }
        }
        // Files are named by content, so identical payloads share one file.
        string name = Sha1(stored);
        // The payload write, the index update and the index append share
        // _ioLock so a concurrent Clear() cannot delete the payload between
        // the write and its index entry. Reads only take _lock, so a multi-MB
        // write still never stalls cache reads on the UI thread.
        lock (_ioLock)
        {
            if (!WriteFileIfMissing(Path.Combine(_dir, name), stored))
            {
                return false;
            }
            var entry = new OfflineEntry
            {
                File = name,
                Mime = mime,
                Time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                Size = stored.Length,
                KeepClass = keepClass,
                Encoding = encoding
            };
            List<string> evicted;
            string? replaced;
            bool kept;
            lock (_lock)
            {
                replaced = null;
                if (_index.TryGetValue(url, out OfflineEntry? old))
                {
                    _totalSize -= old.Size;
                    replaced = old.File;
                }
                _index[url] = entry;
                _totalSize += stored.Length;
                evicted = EvictIfNeeded();
                // The new entry can be the first victim (lowest keep class in
                // a full store). Then nothing was stored: no index line and no
                // "cached" count for it - and the compaction below drops any
                // older line this URL still has.
                kept = _index.ContainsKey(url);
            }
            // Index-file I/O happens outside _lock: the UI thread only ever
            // waits for the in-memory update above.
            if (kept)
            {
                AppendIndex(url, entry);
            }
            bool evictedAny = evicted.Count > 0;
            if (replaced != null)
            {
                evicted.Add(replaced);
            }
            if (evicted.Count > 0)
            {
                DeleteUnreferenced(evicted);
            }
            if (evictedAny)
            {
                CompactIndexLocked();
            }
            return kept;
        }
    }

    /// <summary>
    /// Drops the lowest-priority entries until the store fits the limit.
    /// Expired entries (older than <see cref="TtlMs"/>) go first, then the
    /// lowest keep class, then the oldest. The caller holds _lock; the
    /// returned files must be deleted outside it.
    /// </summary>
    private List<string> EvictIfNeeded()
    {
        var victims = new List<string>();
        if (_totalSize <= LimitBytes)
        {
            return victims;
        }
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (KeyValuePair<string, OfflineEntry> victim in _index
                     .OrderBy(kv => now - kv.Value.Time > TtlMs ? 0 : 1)
                     .ThenBy(kv => kv.Value.KeepClass)
                     .ThenBy(kv => kv.Value.Time)
                     .ToList())
        {
            if (_totalSize <= LimitBytes)
            {
                break;
            }
            _index.Remove(victim.Key);
            victims.Add(victim.Value.File);
            _totalSize -= victim.Value.Size;
        }
        return victims;
    }

    /// <summary>
    /// Deletes payload files that no index entry references anymore.
    /// Identical payloads share one content-addressed file, so a file can
    /// outlive the entry being evicted. The caller holds _ioLock, so the
    /// index cannot change between the snapshot and the deletes.
    /// </summary>
    private void DeleteUnreferenced(IEnumerable<string> names)
    {
        HashSet<string> referenced;
        lock (_lock)
        {
            referenced = new HashSet<string>(
                _index.Values.Select(v => v.File), StringComparer.OrdinalIgnoreCase);
        }
        foreach (string name in names.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            if (referenced.Contains(name) || !TryResolveFile(name, out string path))
            {
                continue;
            }
            try
            {
                File.Delete(path);
            }
            catch (IOException)
            {
                // Still open for reading; the index entry is gone, so the
                // file is just orphaned until the next Clear().
            }
            catch (UnauthorizedAccessException)
            {
            }
        }
    }

    /// <summary>Appends one index line; the caller holds _ioLock.</summary>
    private void AppendIndex(string url, OfflineEntry entry)
    {
        // FileShare.Read: the store's readers may open the index while the
        // crawler appends to it.
        using var writer = new StreamWriter(
            new FileStream(_indexPath, FileMode.Append, FileAccess.Write, FileShare.Read));
        writer.WriteLine(IndexLine(url, entry));
    }

    /// <summary>One TSV line: url, file, mime, time, size, keepClass, encoding (old parsers read 6 columns).</summary>
    private static string IndexLine(string url, OfflineEntry entry) =>
        $"{url}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}\t{entry.Encoding}";

    /// <summary>Unknown or missing codes mean raw: old index lines had no 7th column.</summary>
    private static int ParseEncoding(string value) => value switch
    {
        "1" => EncGzip,
        "2" => EncZstd,
        _ => EncRaw
    };

    private void CompactIndex()
    {
        lock (_ioLock)
        {
            CompactIndexLocked();
        }
    }

    /// <summary>Rewrites the index from memory; the caller holds _ioLock.</summary>
    private void CompactIndexLocked()
    {
        List<KeyValuePair<string, OfflineEntry>> snapshot;
        lock (_lock)
        {
            snapshot = _index.ToList();
        }
        string temp = _indexPath + ".tmp";
        using (var writer = new StreamWriter(temp))
        {
            foreach (KeyValuePair<string, OfflineEntry> item in snapshot)
            {
                writer.WriteLine(IndexLine(item.Key, item.Value));
            }
        }
        File.Move(temp, _indexPath, overwrite: true);
    }

    public void ApplyLimit()
    {
        EnsureLoaded();
        List<string> victims;
        lock (_lock)
        {
            victims = EvictIfNeeded();
        }
        if (victims.Count > 0)
        {
            lock (_ioLock)
            {
                DeleteUnreferenced(victims);
                CompactIndexLocked();
            }
        }
    }

    /// <summary>Read-only walk over every stored entry (used for per-category sizes).</summary>
    public void VisitEntries(Action<string, string, long> visitor)
    {
        EnsureLoaded();
        // Snapshot under the lock, call out outside it: the visitor runs on
        // the UI thread and must never deadlock against the crawler.
        List<KeyValuePair<string, OfflineEntry>> snapshot;
        lock (_lock)
        {
            snapshot = _index.ToList();
        }
        foreach (KeyValuePair<string, OfflineEntry> item in snapshot)
        {
            visitor(item.Key, item.Value.Mime, item.Value.Size);
        }
    }

    /// <summary>
    /// Removes every entry matching the filter, deleting a payload file only
    /// when no remaining entry references it. @return the bytes freed.
    /// </summary>
    public long RemoveMatching(Func<string, string, bool> filter)
    {
        EnsureLoaded();
        long freed = 0;
        // Same lock order as Put and Clear: _ioLock keeps a concurrent write
        // from racing the payload deletes and the index rewrite below.
        lock (_ioLock)
        {
            var files = new List<string>();
            lock (_lock)
            {
                foreach (KeyValuePair<string, OfflineEntry> item in _index.ToList())
                {
                    if (!filter(item.Key, item.Value.Mime))
                    {
                        continue;
                    }
                    _index.Remove(item.Key);
                    _totalSize -= item.Value.Size;
                    freed += item.Value.Size;
                    files.Add(item.Value.File);
                }
            }
            if (files.Count > 0)
            {
                DeleteUnreferenced(files);
                CompactIndexLocked();
            }
        }
        return freed;
    }

    /// <summary>Lowers the priority of every entry, e.g. when another account logs in.</summary>
    public void DemoteAll(int keepClass)
    {
        EnsureLoaded();
        lock (_lock)
        {
            foreach (string key in _index.Keys.ToList())
            {
                OfflineEntry old = _index[key];
                _index[key] = new OfflineEntry
                {
                    File = old.File,
                    Mime = old.Mime,
                    Time = old.Time,
                    Size = old.Size,
                    KeepClass = keepClass,
                    Encoding = old.Encoding
                };
            }
        }
        CompactIndex();
    }

    public void Clear()
    {
        EnsureLoaded();
        // _ioLock first, matching Put: a concurrent Put either finishes
        // before the wipe or starts after it, never in the middle.
        lock (_ioLock)
        {
            lock (_lock)
            {
                _index.Clear();
                _totalSize = 0;
            }
            foreach (string file in Directory.GetFiles(_dir))
            {
                if (string.Equals(file, _indexPath, StringComparison.OrdinalIgnoreCase))
                {
                    continue; // truncated below, never deleted
                }
                try
                {
                    File.Delete(file);
                }
                catch (IOException)
                {
                }
                catch (UnauthorizedAccessException)
                {
                }
            }
            try
            {
                File.WriteAllText(_indexPath, "");
            }
            catch (IOException)
            {
            }
        }
    }

    private static string Sha1(byte[] data)
    {
        byte[] hash = SHA1.HashData(data);
        var sb = new StringBuilder(hash.Length * 2);
        foreach (byte b in hash)
        {
            sb.Append(b.ToString("x2"));
        }
        return sb.ToString();
    }

    /// <summary>
    /// True for text-like payloads (HTML, CSS, JS, JSON, XML, SVG...): they
    /// compress to a fraction of their size. Images, video, audio, PDF and ZIP
    /// are already compressed and are stored as-is.
    /// </summary>
    private static bool IsTextualMime(string mime)
    {
        string m = mime.ToLowerInvariant();
        return m.StartsWith("text/") || m.Contains("html") || m.Contains("xml")
            || m.Contains("json") || m.Contains("javascript") || m.Contains("css")
            || m.Contains("svg");
    }

    // One zstd context per thread with the dictionary loaded once: loading the
    // 256 KB dictionary dominates each call (measured on a 90 KB page: 3.08 ms
    // per call vs 0.39 ms reused for compression, 0.30 vs 0.16 ms for
    // decompression). Contexts are not thread-safe, so they cannot be shared;
    // they live for the process because thread-pool threads are reused.
    [ThreadStatic] private static Compressor? _threadCompressor;
    [ThreadStatic] private static Decompressor? _threadDecompressor;

    private static Compressor? ThreadCompressor()
    {
        byte[]? dict = LazyDictionary.Value;
        if (dict == null)
        {
            return null;
        }
        Compressor? compressor = _threadCompressor;
        if (compressor == null)
        {
            compressor = new Compressor(ZstdLevel);
            compressor.LoadDictionary(dict);
            _threadCompressor = compressor;
        }
        return compressor;
    }

    private static Decompressor? ThreadDecompressor()
    {
        byte[]? dict = LazyDictionary.Value;
        if (dict == null)
        {
            return null;
        }
        Decompressor? decompressor = _threadDecompressor;
        if (decompressor == null)
        {
            decompressor = new Decompressor();
            decompressor.LoadDictionary(dict);
            _threadDecompressor = decompressor;
        }
        return decompressor;
    }

    /// <summary>Reads the shared dictionary once from the embedded resource.</summary>
    private static byte[]? LoadDictionary()
    {
        try
        {
            using Stream? stream = typeof(OfflineStore).Assembly
                .GetManifestResourceStream(DictionaryResource);
            if (stream == null)
            {
                return null;
            }
            using var buffer = new MemoryStream();
            stream.CopyTo(buffer);
            return buffer.ToArray();
        }
        catch (IOException)
        {
            return null;
        }
    }

    /// <summary>@return zstd+dictionary bytes, or null when unavailable.</summary>
    private static byte[]? ZstdCompress(byte[] data)
    {
        Compressor? compressor = ThreadCompressor();
        if (compressor == null)
        {
            return null;
        }
        try
        {
            return compressor.Wrap(data).ToArray();
        }
        catch (Exception)
        {
            // A failed context may be left half-updated: drop it so the next
            // call starts from a clean one.
            _threadCompressor = null;
            compressor.Dispose();
            return null;
        }
    }

    /// <summary>
    /// @return the plain bytes, or null when the payload or dictionary is
    /// unusable or the frame inflates past <paramref name="maxBytes"/>.
    /// </summary>
    private static byte[]? ZstdDecompress(byte[] stored, int maxBytes)
    {
        Decompressor? decompressor = ThreadDecompressor();
        if (decompressor == null)
        {
            return null;
        }
        try
        {
            return decompressor.Unwrap(stored, maxBytes).ToArray();
        }
        catch (Exception)
        {
            _threadDecompressor = null;
            decompressor.Dispose();
            return null;
        }
    }

    private static byte[]? InflateGzip(Stream stream, long cap)
    {
        using var gzip = new GZipStream(stream, CompressionMode.Decompress);
        return ReadAll(gzip, cap);
    }

    /// <summary>
    /// Reads the whole stream, or null when it is longer than
    /// <paramref name="cap"/> bytes: a truncated/corrupt payload must not grow
    /// memory without bound.
    /// </summary>
    private static byte[]? ReadAll(Stream stream, long cap)
    {
        if (stream.CanSeek && stream.Length > cap)
        {
            return null;
        }
        // Pre-size for the usual small payload instead of doubling repeatedly;
        // the cap keeps a huge stream from reserving gigabytes up front.
        using var buffer = new MemoryStream(
            stream.CanSeek ? (int)Math.Min(stream.Length, 16 * 1024 * 1024) : 0);
        byte[] chunk = new byte[81920];
        int read;
        while ((read = stream.Read(chunk, 0, chunk.Length)) > 0)
        {
            if (buffer.Length + read > cap)
            {
                return null;
            }
            buffer.Write(chunk, 0, read);
        }
        return buffer.ToArray();
    }

    /// <summary>
    /// Writes a payload under its content-addressed name. The name is the
    /// SHA-1 of the bytes, so an existing file already holds exactly this
    /// content: skip the rewrite and never expose a half-written file.
    /// The caller holds _ioLock.
    /// </summary>
    private static bool WriteFileIfMissing(string path, byte[] data)
    {
        if (File.Exists(path))
        {
            return true;
        }
        string temp = path + "." + Environment.CurrentManagedThreadId + ".tmp";
        try
        {
            File.WriteAllBytes(temp, data);
            if (File.Exists(path))
            {
                File.Delete(temp);
                return true;
            }
            File.Move(temp, path);
            return true;
        }
        catch (IOException)
        {
        }
        catch (UnauthorizedAccessException)
        {
        }
        try
        {
            File.Delete(temp);
        }
        catch (IOException)
        {
        }
        catch (UnauthorizedAccessException)
        {
        }
        return File.Exists(path);
    }
}
