using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;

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
    private static OfflineStore? _instance;

    public static OfflineStore Instance => _instance ??= new OfflineStore();

    private readonly object _lock = new();
    private readonly string _dir;
    private readonly string _indexPath;
    private readonly Dictionary<string, OfflineEntry> _index = new();
    private long _totalSize;
    private volatile bool _loaded;

    private OfflineStore()
    {
        _dir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "STI eLMS Cache", "offline-cache");
        Directory.CreateDirectory(_dir);
        _indexPath = Path.Combine(_dir, "index.tsv");
    }

    public long LimitBytes => Math.Max(1, AppSettings.CacheLimitMb) * 1024L * 1024L;

    private void EnsureLoaded()
    {
        if (_loaded)
        {
            return;
        }
        lock (_lock)
        {
            if (_loaded)
            {
                return;
            }
            if (File.Exists(_indexPath))
            {
                foreach (string line in File.ReadLines(_indexPath))
                {
                    string[] parts = line.Split('\t');
                    if (parts.Length < 5)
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
                        if (_index.TryGetValue(parts[0], out OfflineEntry? old))
                        {
                            _totalSize -= old.Size;
                        }
                        _index[parts[0]] = entry;
                        _totalSize += entry.Size;
                    }
                    catch (FormatException)
                    {
                    }
                }
            }
            // Only flag a complete load: a failed read is retried next time.
            _loaded = true;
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
        return File.Exists(Path.Combine(_dir, file));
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
        // Open outside the lock: the crawler must not stall the UI thread
        // while it writes or compacts the index. FileShare.Delete lets
        // eviction delete the file while it is being served.
        try
        {
            var stream = new FileStream(Path.Combine(_dir, file), FileMode.Open,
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
        try
        {
            return File.ReadAllBytes(Path.Combine(_dir, file));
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
        // Write the payload outside the lock: a multi-MB write must not stall
        // cache reads on the UI thread. A concurrent Clear can at worst leave
        // an orphaned file, never a broken index.
        string name = Sha1(url);
        File.WriteAllBytes(Path.Combine(_dir, name), data);
        lock (_lock)
        {
            if (_index.TryGetValue(url, out OfflineEntry? old))
            {
                _totalSize -= old.Size;
            }
            var entry = new OfflineEntry
            {
                File = name,
                Mime = mime,
                Time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                Size = data.Length,
                KeepClass = keepClass
            };
            _index[url] = entry;
            _totalSize += data.Length;
            bool evicted = EvictIfNeeded();
            AppendIndex(url, entry);
            if (evicted)
            {
                CompactIndex();
            }
        }
        return true;
    }

    private bool EvictIfNeeded()
    {
        if (_totalSize <= LimitBytes)
        {
            return false;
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
            try
            {
                File.Delete(Path.Combine(_dir, victim.Value.File));
            }
            catch (IOException)
            {
                // Still open for reading; the index entry is gone, so the
                // file is just orphaned until the next Clear().
            }
            catch (UnauthorizedAccessException)
            {
            }
            _totalSize -= victim.Value.Size;
        }
        return true;
    }

    private void AppendIndex(string url, OfflineEntry entry)
    {
        using var writer = new StreamWriter(
            new FileStream(_indexPath, FileMode.Append, FileAccess.Write));
        writer.WriteLine($"{url}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}");
    }

    private void CompactIndex()
    {
        using var writer = new StreamWriter(_indexPath);
        foreach (KeyValuePair<string, OfflineEntry> item in _index)
        {
            OfflineEntry entry = item.Value;
            writer.WriteLine($"{item.Key}\t{entry.File}\t{entry.Mime}\t{entry.Time}\t{entry.Size}\t{entry.KeepClass}");
        }
    }

    public void ApplyLimit()
    {
        EnsureLoaded();
        lock (_lock)
        {
            if (EvictIfNeeded())
            {
                CompactIndex();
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
            CompactIndex();
        }
    }

    public void Clear()
    {
        EnsureLoaded();
        lock (_lock)
        {
            _index.Clear();
            _totalSize = 0;
            foreach (string file in Directory.GetFiles(_dir))
            {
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
