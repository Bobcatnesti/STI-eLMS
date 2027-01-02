using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;

namespace STIeLMSCache;

/// <summary>Tiny key=value preference store (same keys as the Android app).</summary>
internal static class AppSettings
{
    private static readonly object Lock = new();
    private static readonly Dictionary<string, string> Values = new();
    private static string _path = "";

    // Loads key=value settings.conf.
    public static void Init()
    {
        try
        {
            string dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "STI eLMS Cache");
            Directory.CreateDirectory(dir);
            _path = Path.Combine(dir, "settings.conf");
            if (!File.Exists(_path))
            {
                return;
            }
            foreach (string line in File.ReadAllLines(_path))
            {
                int eq = line.IndexOf('=');
                if (eq > 0)
                {
                    Values[line[..eq]] = line[(eq + 1)..];
                }
            }
        }
        catch (Exception ex)
        {
            // A locked or unreadable settings file must not stop startup:
            // defaults apply for this session and the failure is logged.
            DebugLog.E("settings load failed: " + ex.Message);
        }
    }

    // Atomic persist via temp-file swap.
    private static void Save()
    {
        lock (Lock)
        {
            if (_path.Length == 0)
            {
                // Init failed (no profile directory): keep the values in
                // memory instead of writing a stray ".tmp" next to the exe.
                return;
            }
            try
            {
                var lines = new List<string>();
                foreach (KeyValuePair<string, string> kv in Values)
                {
                    lines.Add(kv.Key + "=" + kv.Value);
                }
                // Write to a temp file and swap it in: a crash mid-write must not
                // leave a truncated settings file behind.
                string temp = _path + ".tmp";
                File.WriteAllLines(temp, lines);
                if (File.Exists(_path))
                {
                    File.Replace(temp, _path, null);
                }
                else
                {
                    File.Move(temp, _path);
                }
            }
            catch (Exception ex)
            {
                // Called from menu handlers: a read-only profile or a full
                // disk must not take the app down. The value stays in memory
                // for this session and the failure is logged.
                DebugLog.E("settings save failed: " + ex.Message);
            }
        }
    }

    public static bool GetBool(string key, bool fallback)
    {
        lock (Lock)
        {
            return Values.TryGetValue(key, out string? v) ? v == "true" : fallback;
        }
    }

    public static void SetBool(string key, bool value)
    {
        lock (Lock)
        {
            Values[key] = value ? "true" : "false";
        }
        Save();
    }

    public static int GetInt(string key, int fallback)
    {
        lock (Lock)
        {
            return Values.TryGetValue(key, out string? v)
                && int.TryParse(v, NumberStyles.Integer, CultureInfo.InvariantCulture, out int n)
                ? n
                : fallback;
        }
    }

    public static string GetString(string key, string fallback)
    {
        lock (Lock)
        {
            return Values.TryGetValue(key, out string? v) ? v : fallback;
        }
    }

    public static void SetString(string key, string value)
    {
        lock (Lock)
        {
            Values[key] = value;
        }
        Save();
    }

    public static void SetInt(string key, int value)
    {
        lock (Lock)
        {
            // Invariant: the file is read back with the same format, and a
            // locale-specific negative sign would not survive a copy.
            Values[key] = value.ToString(CultureInfo.InvariantCulture);
        }
        Save();
    }

    public static bool CacheFirst { get => GetBool("cache_first", false); set => SetBool("cache_first", value); }
    public static bool DataSaver { get => GetBool("block_images", false); set => SetBool("block_images", value); }
    public static bool WifiOnly { get => GetBool("wifi_only", true); set => SetBool("wifi_only", value); }
    public static bool AutoCrawl { get => GetBool("auto_crawl", false); set => SetBool("auto_crawl", value); }
    public static bool DebugEnabled { get => GetBool("debug_log", false); set => SetBool("debug_log", value); }
    public static int CacheLimitMb { get => GetInt("cache_limit_mb", 500); set => SetInt("cache_limit_mb", value); }
}
