using System;
using System.Buffers;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Security.Cryptography;
using System.Threading;
using ZstdSharp;

namespace STIeLMSCache;

internal sealed class OfflineEntry
{
    public string File = "";
    public string Mime = "";
    public long Time;
    /// <summary>Plain (uncompressed) byte count, as written to the index.</summary>
    public long Size;
    /// <summary>Bytes the payload file occupies on disk; not written to the index.</summary>
    public long StoredSize;
    public int KeepClass;
    /// <summary>How the stored file is encoded: 0 raw, 1 legacy compressed, 2 zstd+dictionary.</summary>
    public int Encoding;
}

/// <summary>
/// Disk store for crawled pages/assets plus a TSV index
/// (url \t file \t mime \t time \t size \t keepClass [\t encoding] - the size
/// column is the plain length; same format as Android).
/// </summary>
internal sealed class OfflineStore
{
    /// <summary>Index encoding codes for stored payloads.</summary>
    public const int EncRaw = 0;
    /// <summary>
    /// Legacy compressed entries written before the zstd dictionary: the
    /// payload may be gzip, zlib or raw deflate.
    /// </summary>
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
    /// <summary>Lines currently in index.tsv (live + stale); guarded by _ioLock.</summary>
    private long _indexLines;
    private volatile bool _loaded;

    private OfflineStore() : this(Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "STI eLMS Cache", "offline-cache"))
    {
    }

    /// <summary>Test seam: builds a store rooted at an arbitrary directory.</summary>
    internal OfflineStore(string dir)
    {
        // Normalized once so TryResolveFile can build paths by concatenation.
        _dir = Path.GetFullPath(dir);
        Directory.CreateDirectory(_dir);
        _dirWithSeparator = _dir.TrimEnd(Path.DirectorySeparatorChar)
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
    /// Resolves an index file name to a full path. Only a plain lowercase
    /// SHA-1 hex name is accepted: it cannot contain a separator, a drive
    /// letter or "..", so validation alone keeps the path inside the cache
    /// dir and the hot path skips Path.Combine/GetFullPath.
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
        path = _dirWithSeparator + name;
        return true;
    }

    /// <summary>
    /// Bytes a payload file occupies on disk, or 0 when it is missing.
    /// The index's size column is the plain length, so disk accounting must
    /// ask the file itself, not the entry. The caller resolved the path.
    /// </summary>
    private static long PayloadLength(string path)
    {
        try
        {
            return new FileInfo(path).Length;
        }
        catch (IOException)
        {
            // Missing or unreadable: counts as no stored bytes.
            return 0;
        }
        catch (UnauthorizedAccessException)
        {
            return 0;
        }
    }

    // Lazy index replay + reconciliation against on-disk payloads.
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
            long lines = 0;
            if (File.Exists(_indexPath))
            {
                try
                {
                    foreach (string line in File.ReadLines(_indexPath))
                    {
                        lines++;
                        // Tolerate CRLF indexes: without this the \r stays
                        // glued to the last field and hides the encoding.
                        string text = line.Length > 0 && line[line.Length - 1] == '\r'
                            ? line.Substring(0, line.Length - 1)
                            : line;
                        string[] parts = text.Split('\t');
                        // A corrupt or hostile index line must never point the
                        // store at a file outside its own directory. The path
                        // is resolved once and reused for the disk accounting.
                        if (parts.Length < 5 || !TryResolveFile(parts[1], out string payloadPath))
                        {
                            continue;
                        }
                        try
                        {
                            var entry = new OfflineEntry
                            {
                                File = parts[1],
                                Mime = parts[2],
                                // Invariant: the index format is shared with the
                                // other platforms, independent of the locale.
                                Time = long.Parse(parts[3], CultureInfo.InvariantCulture),
                                Size = long.Parse(parts[4], CultureInfo.InvariantCulture),
                                KeepClass = parts.Length > 5
                                    ? int.Parse(parts[5], CultureInfo.InvariantCulture)
                                    : 0,
                                // 7th column: 0 raw, 1 legacy compressed, 2 zstd+dictionary.
                                Encoding = ParseEncoding(parts.Length > 6 ? parts[6] : "0"),
                                // Disk accounting tracks the payload file, never
                                // the index's plain size.
                                StoredSize = PayloadLength(payloadPath)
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
                catch (UnauthorizedAccessException)
                {
                    // Same for an index this process may not read.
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
                        _totalSize -= old.StoredSize;
                    }
                    _index[item.Key] = item.Value;
                    _totalSize += item.Value.StoredSize;
                }
                _indexLines = lines;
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
            // Names present on disk, filled while sweeping. An index line whose
            // payload is gone is a crash leftover (the line is appended after the
            // payload write, but a deferred index rewrite can leave lines of
            // evicted entries behind) and must not resurrect the entry.
            HashSet<string>? existing = null;
            try
            {
                existing = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (string path in Directory.GetFiles(_dir))
                {
                    if (string.Equals(path, _indexPath, StringComparison.OrdinalIgnoreCase))
                    {
                        continue;
                    }
                    string name = Path.GetFileName(path);
                    existing.Add(name);
                    if (referenced.Contains(name))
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
                existing = null;
            }
            catch (UnauthorizedAccessException)
            {
                existing = null;
            }
            if (existing != null)
            {
                lock (_lock)
                {
                    var missing = new List<string>();
                    foreach (KeyValuePair<string, OfflineEntry> item in _index)
                    {
                        if (!existing.Contains(item.Value.File))
                        {
                            missing.Add(item.Key);
                        }
                    }
                    foreach (string key in missing)
                    {
                        _totalSize -= _index[key].StoredSize;
                        _index.Remove(key);
                    }
                }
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

    /// <summary>Stored bytes on disk (one full payload length per index entry).</summary>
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
                byte[]? plain = Decode(stream, encoding);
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

    // Plaintext payload or null; file I/O outside _lock.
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
                // One exact allocation and one copy: the file length is the
                // payload length (content-addressed, never rewritten in place).
                long length = stream.Length;
                if (length > MaxPayloadBytes || length > int.MaxValue)
                {
                    return null;
                }
                byte[] plain = new byte[(int)length];
                stream.ReadExactly(plain);
                return plain;
            }
            return Decode(stream, encoding);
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

    // Compress-if-smaller -> SHA-1 content-addressed write -> index + evict.
    public bool Put(string url, string mime, byte[] data, int keepClass)
    {
        EnsureLoaded();
        // One snapshot: the same limit gates this put and the eviction it
        // triggers, even if the user changes it in between.
        long limit = LimitBytes;
        if (data.Length > limit)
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
                // The index records the plain length; disk accounting uses
                // what the payload file actually holds.
                Size = data.Length,
                StoredSize = stored.Length,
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
                    _totalSize -= old.StoredSize;
                    replaced = old.File;
                }
                _index[url] = entry;
                _totalSize += entry.StoredSize;
                evicted = EvictIfNeeded(limit);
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
            if (replaced != null)
            {
                evicted.Add(replaced);
            }
            if (evicted.Count > 0)
            {
                DeleteUnreferenced(evicted);
                // Not a full rewrite per page: at the limit every Put evicts
                // something, so compaction is amortized over many writes.
                CompactIndexIfNeededLocked();
            }
            return kept;
        }
    }

    /// <summary>
    /// Drops the lowest-priority entries until the store fits
    /// <paramref name="limit"/>. Expired entries (older than
    /// <see cref="TtlMs"/>) go first, then the lowest keep class, then the
    /// oldest. The caller holds _lock; the returned files must be deleted
    /// outside it.
    /// </summary>
    private List<string> EvictIfNeeded(long limit)
    {
        var victims = new List<string>();
        if (_totalSize <= limit)
        {
            return victims;
        }
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        // A full store usually overflows by one payload, so picking the best
        // victim with a linear scan (no allocation, O(n)) beats sorting the
        // whole index (O(n log n) plus a full copy of it). A lowered limit
        // can need thousands of victims: after a few scans, sort the rest.
        while (_totalSize > limit)
        {
            if (victims.Count >= 32)
            {
                EvictBySort(victims, now, limit);
                break;
            }
            KeyValuePair<string, OfflineEntry>? best = null;
            foreach (KeyValuePair<string, OfflineEntry> candidate in _index)
            {
                if (best == null || EvictionComesFirst(candidate, best.Value, now))
                {
                    best = candidate;
                }
            }
            if (best == null)
            {
                break;
            }
            _index.Remove(best.Value.Key);
            victims.Add(best.Value.Value.File);
            _totalSize -= best.Value.Value.StoredSize;
        }
        return victims;
    }

    /// <summary>Expired first, then lowest keep class, then oldest.</summary>
    private static bool EvictionComesFirst(KeyValuePair<string, OfflineEntry> a,
        KeyValuePair<string, OfflineEntry> b, long now)
    {
        bool aExpired = now - a.Value.Time > TtlMs;
        bool bExpired = now - b.Value.Time > TtlMs;
        if (aExpired != bExpired)
        {
            return aExpired;
        }
        int byClass = a.Value.KeepClass.CompareTo(b.Value.KeepClass);
        if (byClass != 0)
        {
            return byClass < 0;
        }
        return a.Value.Time < b.Value.Time;
    }

    /// <summary>One sort for a large overflow; the caller holds _lock.</summary>
    private void EvictBySort(List<string> victims, long now, long limit)
    {
        foreach (KeyValuePair<string, OfflineEntry> victim in _index
                     .OrderBy(kv => now - kv.Value.Time > TtlMs ? 0 : 1)
                     .ThenBy(kv => kv.Value.KeepClass)
                     .ThenBy(kv => kv.Value.Time)
                     .ToList())
        {
            if (_totalSize <= limit)
            {
                break;
            }
            _index.Remove(victim.Key);
            victims.Add(victim.Value.File);
            _totalSize -= victim.Value.StoredSize;
        }
    }

    /// <summary>
    /// Deletes payload files that no index entry references anymore.
    /// Identical payloads share one content-addressed file, so a file can
    /// outlive the entry being evicted. The caller holds _ioLock, so the
    /// index cannot change between the snapshot and the deletes.
    /// </summary>
    private void DeleteUnreferenced(List<string> names)
    {
        // A full store evicts roughly one payload per Put: for a few names a
        // scan of the index values (no allocation) is cheaper than building a
        // HashSet of every referenced file. Large batches (limit lowered,
        // cache type cleared) still get the set.
        HashSet<string>? referenced = null;
        if (names.Count > 4)
        {
            lock (_lock)
            {
                referenced = new HashSet<string>(
                    _index.Values.Select(v => v.File), StringComparer.OrdinalIgnoreCase);
            }
        }
        foreach (string name in names)
        {
            bool stillReferenced;
            if (referenced != null)
            {
                stillReferenced = referenced.Contains(name);
            }
            else
            {
                stillReferenced = false;
                lock (_lock)
                {
                    foreach (OfflineEntry entry in _index.Values)
                    {
                        if (string.Equals(entry.File, name, StringComparison.OrdinalIgnoreCase))
                        {
                            stillReferenced = true;
                            break;
                        }
                    }
                }
            }
            if (stillReferenced || !TryResolveFile(name, out string path))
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
        _indexLines++;
    }

    /// <summary>One TSV line: url, file, mime, time, size, keepClass, encoding (old parsers read 6 columns).</summary>
    private static string IndexLine(string url, OfflineEntry entry) =>
        // Invariant: the index format is shared with the other platforms and
        // must not follow the machine's locale (e.g. a different minus sign).
        FormattableString.Invariant(
            $"{url}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}\t{entry.Encoding}");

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
        _indexLines = snapshot.Count;
    }

    /// <summary>
    /// Compacts only once stale lines (entries evicted or replaced since the
    /// last rewrite) exceed a quarter of the live index. Without this, a full
    /// store rewrites the whole index on every Put - measured 6.2 ms/put vs
    /// 1.9 ms below the limit at just 2k entries, and the gap grows with the
    /// entry count. The threshold keeps index.tsv under ~1.25x its live size.
    /// The caller holds _ioLock.
    /// </summary>
    private void CompactIndexIfNeededLocked()
    {
        int live;
        lock (_lock)
        {
            live = _index.Count;
        }
        if (_indexLines - live > Math.Max(64, live / 4))
        {
            CompactIndexLocked();
        }
    }

    public void ApplyLimit()
    {
        EnsureLoaded();
        List<string> victims;
        lock (_lock)
        {
            victims = EvictIfNeeded(LimitBytes);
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
            visitor(item.Key, item.Value.Mime, item.Value.StoredSize);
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
                    _totalSize -= item.Value.StoredSize;
                    freed += item.Value.StoredSize;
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
        // Entries never escape the store, and every KeepClass read happens
        // under _lock, so the class is updated in place instead of rebuilding
        // one OfflineEntry (plus a key list) per entry.
        lock (_lock)
        {
            foreach (OfflineEntry entry in _index.Values)
            {
                entry.KeepClass = keepClass;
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
                _indexLines = 0;
            }
            catch (IOException)
            {
            }
            catch (UnauthorizedAccessException)
            {
            }
        }
    }

    private static string Sha1(byte[] data)
    {
        byte[] hash = SHA1.HashData(data);
        // Lowercase hex, written straight into one string: the old
        // b.ToString("x2") per byte allocated 20 strings per Put.
        const string digits = "0123456789abcdef";
        Span<char> hex = stackalloc char[hash.Length * 2];
        for (int i = 0; i < hash.Length; i++)
        {
            hex[i * 2] = digits[hash[i] >> 4];
            hex[i * 2 + 1] = digits[hash[i] & 0xF];
        }
        return new string(hex);
    }

    /// <summary>
    /// True for text-like payloads (HTML, CSS, JS, JSON, XML, SVG...): they
    /// compress to a fraction of their size. Images, video, audio, PDF and ZIP
    /// are already compressed and are stored as-is. Case-insensitive without
    /// a lowercase copy of the mime.
    /// </summary>
    private static bool IsTextualMime(string mime)
    {
        return mime.StartsWith("text/", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("html", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("xml", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("json", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("javascript", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("css", StringComparison.OrdinalIgnoreCase)
            || mime.Contains("svg", StringComparison.OrdinalIgnoreCase);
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

    /// <summary>
    /// Decodes a non-raw payload from its stream: code 1 sniffs the legacy
    /// wrapper, code 2 reads zstd+dictionary. Shared by <see cref="Open"/> and
    /// <see cref="Read"/> so the two can never drift. @return null for an
    /// unknown code or an unusable/corrupt payload.
    /// </summary>
    private byte[]? Decode(Stream stream, int encoding) => encoding switch
    {
        EncGzip => InflateLegacy(stream, MaxInflateBytes),
        EncZstd => ReadAll(stream, MaxPayloadBytes) is { } stored
            ? ZstdDecompress(stored, MaxInflateBytes)
            : null,
        _ => null
    };

    /// <summary>
    /// Decodes an encoding-1 payload. Code 1 is "legacy compressed" and may be
    /// any deflate wrapper another app wrote: gzip (RFC 1952), zlib (RFC 1950)
    /// or raw deflate (RFC 1951), recognized by its header.
    /// </summary>
    private static byte[]? InflateLegacy(Stream stream, long cap)
    {
        if (!stream.CanSeek)
        {
            // Both callers pass a FileStream: the header cannot be sniffed
            // without seeking back to the start.
            return null;
        }
        long start = stream.Position;
        int b0 = stream.ReadByte();
        int b1 = stream.ReadByte();
        if (b0 < 0 || b1 < 0)
        {
            return null;
        }
        stream.Position = start;
        Stream inflater;
        if (b0 == 0x1f && b1 == 0x8b)
        {
            inflater = new GZipStream(stream, CompressionMode.Decompress);
        }
        else if ((b0 & 0x0f) == 8 && ((b0 << 8) | b1) % 31 == 0)
        {
            // CM=8 (deflate) plus the zlib FCHECK: (CMF<<8 | FLG) % 31 == 0.
            inflater = new ZLibStream(stream, CompressionMode.Decompress);
        }
        else
        {
            inflater = new DeflateStream(stream, CompressionMode.Decompress);
        }
        using (inflater)
        {
            return ReadAll(inflater, cap);
        }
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
        // Rented: this runs for every compressed page read or served.
        byte[] chunk = ArrayPool<byte>.Shared.Rent(81920);
        try
        {
            int read;
            while ((read = stream.Read(chunk, 0, chunk.Length)) > 0)
            {
                if (buffer.Length + read > cap)
                {
                    return null;
                }
                buffer.Write(chunk, 0, read);
            }
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(chunk);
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
