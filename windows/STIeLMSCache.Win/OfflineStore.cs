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
    private bool _loaded;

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
        lock (_lock)
        {
            if (_loaded)
            {
                return;
            }
            _loaded = true;
            if (!File.Exists(_indexPath))
            {
                return;
            }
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
    }

    public bool Has(string url)
    {
        EnsureLoaded();
        lock (_lock)
        {
            return _index.TryGetValue(url, out OfflineEntry? entry)
                   && File.Exists(Path.Combine(_dir, entry.File));
        }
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
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            string path = Path.Combine(_dir, entry.File);
            if (!File.Exists(path))
            {
                return null;
            }
            return (File.OpenRead(path), entry.Mime);
        }
    }

    public byte[]? Read(string url)
    {
        EnsureLoaded();
        lock (_lock)
        {
            if (!_index.TryGetValue(url, out OfflineEntry? entry))
            {
                return null;
            }
            string path = Path.Combine(_dir, entry.File);
            return File.Exists(path) ? File.ReadAllBytes(path) : null;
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
        lock (_lock)
        {
            if (data.Length > LimitBytes)
            {
                return false;
            }
            string name = Sha1(url);
            File.WriteAllBytes(Path.Combine(_dir, name), data);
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
            return true;
        }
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
            File.Delete(Path.Combine(_dir, victim.Value.File));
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

    public void Clear()
    {
        EnsureLoaded();
        lock (_lock)
        {
            _index.Clear();
            _totalSize = 0;
            foreach (string file in Directory.GetFiles(_dir))
            {
                File.Delete(file);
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
