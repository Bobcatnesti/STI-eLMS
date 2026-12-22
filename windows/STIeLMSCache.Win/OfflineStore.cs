using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace STIeLMSCache;

internal sealed class OfflineEntry
{
    public string File = "";
    public string Mime = "";
    public long Time;
    public long Size;
    public int KeepClass;
}

/// <summary>
/// Disk store for crawled pages/assets plus a TSV index
/// (url \t file \t mime \t time \t size \t keepClass - same format as Android).
/// </summary>
internal sealed class OfflineStore
{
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

    private OfflineStore()
    {
        _dir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "STI eLMS Cache", "offline-cache");
        Directory.CreateDirectory(_dir);
        _dirWithSeparator = Path.GetFullPath(_dir).TrimEnd(Path.DirectorySeparatorChar)
                            + Path.DirectorySeparatorChar;
        _indexPath = Path.Combine(_dir, "index.tsv");
    }

    public long LimitBytes => Math.Max(1, AppSettings.CacheLimitMb) * 1024L * 1024L;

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
                                KeepClass = parts.Length > 5 ? int.Parse(parts[5]) : 0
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
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            file = entry.File;
            mime = entry.Mime;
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
            return (stream, mime);
        }
        catch (IOException)
        {
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            return null;
        }
    }

    public byte[]? Read(string url)
    {
        EnsureLoaded();
        string file;
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            file = entry.File;
        }
        if (!TryResolveFile(file, out string path))
        {
            return null;
        }
        try
        {
            return File.ReadAllBytes(path);
        }
        catch (IOException)
        {
            return null;
        }
        catch (UnauthorizedAccessException)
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
        string name = Sha1(url);
        // The payload write, the index update and the index append share
        // _ioLock so a concurrent Clear() cannot delete the payload between
        // the write and its index entry. Reads only take _lock, so a multi-MB
        // write still never stalls cache reads on the UI thread.
        lock (_ioLock)
        {
            File.WriteAllBytes(Path.Combine(_dir, name), data);
            var entry = new OfflineEntry
            {
                File = name,
                Mime = mime,
                Time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                Size = data.Length,
                KeepClass = keepClass
            };
            List<string> evicted;
            lock (_lock)
            {
                if (_index.TryGetValue(url, out OfflineEntry? old))
                {
                    _totalSize -= old.Size;
                }
                _index[url] = entry;
                _totalSize += data.Length;
                evicted = EvictIfNeeded();
            }
            // Index-file I/O happens outside _lock: the UI thread only ever
            // waits for the in-memory update above.
            AppendIndex(url, entry);
            if (evicted.Count > 0)
            {
                DeleteFiles(evicted);
                CompactIndexLocked();
            }
        }
        return true;
    }

    /// <summary>
    /// Drops the lowest-priority entries until the store fits the limit.
    /// The caller holds _lock; the returned files must be deleted outside it.
    /// </summary>
    private List<string> EvictIfNeeded()
    {
        var victims = new List<string>();
        if (_totalSize <= LimitBytes)
        {
            return victims;
        }
        foreach (KeyValuePair<string, OfflineEntry> victim in _index
                     .OrderBy(kv => kv.Value.KeepClass)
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

    /// <summary>Deletes payload files; the caller holds _ioLock.</summary>
    private void DeleteFiles(IEnumerable<string> names)
    {
        foreach (string name in names)
        {
            if (!TryResolveFile(name, out string path))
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
        writer.WriteLine($"{url}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}");
    }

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
                OfflineEntry entry = item.Value;
                writer.WriteLine($"{item.Key}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}");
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
                DeleteFiles(victims);
                CompactIndexLocked();
            }
        }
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
                    KeepClass = keepClass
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

    private static string Sha1(string text)
    {
        byte[] hash = SHA1.HashData(Encoding.UTF8.GetBytes(text));
        var sb = new StringBuilder(hash.Length * 2);
        foreach (byte b in hash)
        {
            sb.Append(b.ToString("x2"));
        }
        return sb.ToString();
    }
}
