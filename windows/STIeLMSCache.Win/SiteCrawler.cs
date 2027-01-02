using System;
using System.Buffers;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace STIeLMSCache;

/// <summary>
/// Crawler that fills <see cref="OfflineStore"/> using the logged-in WebView2
/// cookies. Gentle on the server, weak hardware and the user's data.
/// </summary>
internal sealed class SiteCrawler
{
    public sealed class Config
    {
        public bool Enrolled = true;
        public bool Finished;
        public bool Messages = true;
        public bool Notifications = true;
        public bool Todo = true;
        public bool Calendar = true;
        public bool Files = true;
        public bool OtherPages = true;
        public bool Images = true;
        public bool Styles = true;
        public bool Scripts = true;
        public bool Docs = true;
        public bool Pdf = true;
        public bool Video = true;
        public bool Audio = true;
        public bool LargeFiles = true;

        public static bool DefaultFor(string key) => key != "cache_finished";

        public static Config FromSettings() => new()
        {
            Enrolled = AppSettings.GetBool("cache_enrolled", true),
            Finished = AppSettings.GetBool("cache_finished", DefaultFor("cache_finished")),
            Messages = AppSettings.GetBool("cache_messages", true),
            Notifications = AppSettings.GetBool("cache_notifications", true),
            Todo = AppSettings.GetBool("cache_todo", true),
            Calendar = AppSettings.GetBool("cache_calendar", true),
            Files = AppSettings.GetBool("cache_files", true),
            OtherPages = AppSettings.GetBool("cache_other_pages", true),
            Images = AppSettings.GetBool("cache_images", true),
            Styles = AppSettings.GetBool("cache_styles", true),
            Scripts = AppSettings.GetBool("cache_scripts", true),
            Docs = AppSettings.GetBool("cache_docs", true),
            Pdf = AppSettings.GetBool("cache_pdf", true),
            Video = AppSettings.GetBool("cache_video", DefaultFor("cache_video")),
            Audio = AppSettings.GetBool("cache_audio", true),
            LargeFiles = AppSettings.GetBool("cache_large_files", true)
        };
    }

    private const int CatEnrolled = 0;
    private const int CatMessages = 1;
    private const int CatNotifications = 2;
    private const int CatTodo = 3;
    private const int CatCalendar = 4;
    private const int CatFiles = 5;
    private const int CatFinished = 6;
    private const int CatOther = 7;

    private const long DelayMs = 750;
    private const int MaxPages = 20000;
    private const int MaxSeen = 100000;
    private const long LargeFileBytes = 10L * 1024 * 1024;
    private const int MaxRedirects = 10;

    private static readonly Regex LinkPattern = new(
        "(?:href|src|action|data-src)\\s*=\\s*[\"']([^\"'#][^\"']*)[\"']",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);
    private static readonly Regex CssUrlPattern = new(
        "url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);
    private static readonly Regex CompletedCourseId = new(
        "href=\"[^\"]*(?:course|classes|lesson)[^\"]*?(\\d{5,})\"",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);
    private static readonly Regex UrlId = new("(\\d{5,})", RegexOptions.Compiled);

    private static readonly HttpClient Http = new(new HttpClientHandler
    {
        AutomaticDecompression = DecompressionMethods.All,
        // Redirects are followed by hand in FetchAsync: the automatic
        // follower re-sends the Cookie header to the redirect target, even
        // when that is another host. The session must only ever go to
        // sti.edu over https, so each hop is checked before the cookie is
        // attached.
        AllowAutoRedirect = false,
        UseCookies = false
    });

    private sealed class PendingItem
    {
        public string Url = "";
        public int Priority;
        public long Seq;
    }

    /// <summary>Orders by category priority, then FIFO. Seq is unique, so no ties.</summary>
    private sealed class PendingOrder : IComparer<PendingItem>
    {
        public static readonly PendingOrder Instance = new();

        public int Compare(PendingItem? x, PendingItem? y)
        {
            int byPriority = x!.Priority.CompareTo(y!.Priority);
            return byPriority != 0 ? byPriority : x.Seq.CompareTo(y.Seq);
        }
    }

    private readonly OfflineStore _store;
    private readonly string _startUrl;
    private readonly string _userAgent;
    private readonly Func<string, string?> _cookieProvider;
    private readonly Config _config;
    private readonly bool _weak;

    private readonly object _queueLock = new();
    private readonly SortedSet<PendingItem> _queue = new(PendingOrder.Instance);
    private readonly HashSet<ulong> _seen = new();
    private readonly HashSet<string> _completedIds = new();
    private readonly CancellationTokenSource _cts = new();
    private long _seq;
    private int _cached;
    private int _inFlight;
    private string? _stopReason;
    private volatile bool _running;

    public event Action<int, int, bool, string>? Progress;
    public event Action<string, int>? Finished;

    public SiteCrawler(OfflineStore store, string startUrl, string userAgent,
        Func<string, string?> cookieProvider, Config config)
    {
        _store = store;
        _startUrl = startUrl;
        _userAgent = userAgent;
        _cookieProvider = cookieProvider;
        _config = config;
        _weak = Environment.ProcessorCount <= 2;
    }

    // _running is volatile: a plain read already sees the latest value.
    public bool IsRunning => _running;

    public void Stop()
    {
        _running = false;
        // Cancel the in-flight fetch/delay so stopping is immediate instead
        // of waiting for the current request to finish.
        _cts.Cancel();
        lock (_queueLock)
        {
            Monitor.PulseAll(_queueLock);
        }
    }

    public void Start()
    {
        _running = true;
        Task.Run(RunAsync);
    }

    // Seeds queue, awaits 1-2 workers, raises Finished.
    private async Task RunAsync()
    {
        Enqueue(_startUrl);
        int workers = _weak ? 1 : 2;
        DebugLog.D($"crawl start seed={_startUrl} workers={workers}");
        Task[] tasks = Enumerable.Range(0, workers).Select(_ => Task.Run(WorkerAsync)).ToArray();
        await Task.WhenAll(tasks);
        _running = false;
        int queueSize;
        int seenCount;
        bool idle;
        lock (_queueLock)
        {
            queueSize = _queue.Count;
            seenCount = _seen.Count;
            idle = queueSize == 0 && _inFlight == 0;
        }
        string reason = _stopReason ?? (idle ? "Finished" : "Stopped");
        DebugLog.D($"crawl end: {reason} cached={_cached} queue={queueSize} seen={seenCount}");
        Finished?.Invoke(reason, _cached);
    }

    private int QueueSize()
    {
        lock (_queueLock)
        {
            return _queue.Count;
        }
    }

    // Dequeue -> cache walk/network gate -> fetch -> store -> extract.
    private async Task WorkerAsync()
    {
        CancellationToken token = _cts.Token;
        while (_running)
        {
            PendingItem? item = Take();
            if (item == null)
            {
                return;
            }
            try
            {
                if (_cached >= MaxPages)
                {
                    _stopReason ??= "Page limit reached";
                    Stop();
                    return;
                }
                if (_store.Has(item.Url))
                {
                    WalkCached(item.Url);
                    continue;
                }
                // Read live, not captured at start: unchecking "Wi-Fi Cache
                // only" mid-crawl must let a paused crawl continue. The short
                // delay keeps that responsive without busy-waiting.
                if (AppSettings.WifiOnly && !HasWifiOrWired())
                {
                    // Requeue, not Enqueue: the URL is already in _seen, so
                    // Enqueue would silently drop it.
                    Requeue(item.Url);
                    Progress?.Invoke(_cached, QueueSize(), true, "Paused - waiting for Wi-Fi");
                    await Task.Delay(500, token);
                    continue;
                }
                if (!HasInternet())
                {
                    Requeue(item.Url);
                    Progress?.Invoke(_cached, QueueSize(), true, "Paused - waiting for connection");
                    await Task.Delay(5000, token);
                    continue;
                }
                Progress?.Invoke(_cached, QueueSize() + 1, false, "");

                FetchResult result = await FetchAsync(item.Url, token);
                if (result.StopReason != null)
                {
                    _stopReason = result.StopReason;
                    Stop();
                    return;
                }
                if (result.RateLimited)
                {
                    Requeue(item.Url);
                    DebugLog.W("backing off 30s after rate limit");
                    await Task.Delay(30000, token);
                    continue;
                }
                if (result.Data != null)
                {
                    bool markup = IsMarkup(result.Mime);
                    bool css = !markup && result.Mime.Contains("css");
                    if (_store.Put(item.Url, result.Mime, result.Data, KeepClassOf(item.Priority)))
                    {
                        Interlocked.Increment(ref _cached);
                        // Only markup and CSS get parsed - decoding an image or
                        // video to a string just to discard it is pure waste.
                        if (markup || css)
                        {
                            string text = Encoding.UTF8.GetString(result.Data);
                            if (markup)
                            {
                                LearnCompletedCourses(item.Url, text);
                                Extract(LinkPattern, text, item.Url);
                            }
                            else
                            {
                                Extract(CssUrlPattern, text, item.Url);
                            }
                        }
                    }
                }
                await Task.Delay((int)DelayMs, token);
            }
            catch (OperationCanceledException)
            {
                // Stop() cancelled the in-flight fetch or delay.
            }
            catch (Exception e)
            {
                DebugLog.W($"worker error: {e.Message}");
            }
            finally
            {
                lock (_queueLock)
                {
                    _inFlight--;
                    Monitor.PulseAll(_queueLock);
                }
            }
        }
    }

    // Blocking priority dequeue; null = drained or stopped.
    private PendingItem? Take()
    {
        lock (_queueLock)
        {
            while (_running)
            {
                if (_queue.Count > 0)
                {
                    // SortedSet: Min + Remove are O(log n); the old
                    // OrderBy/ThenBy/First sorted the whole queue per item.
                    PendingItem best = _queue.Min!;
                    _queue.Remove(best);
                    // Counted while the lock is held: an item that left the
                    // queue but is not yet in flight could let the other
                    // worker see an empty queue and exit early.
                    _inFlight++;
                    return best;
                }
                if (_inFlight == 0)
                {
                    return null;
                }
                Monitor.Wait(_queueLock, 500);
            }
            return null;
        }
    }

    // Re-parse cached markup/CSS so resumed crawls reach deeper links.
    private void WalkCached(string url)
    {
        string? mime = _store.MimeOf(url);
        if (mime == null || !(IsMarkup(mime) || mime.Contains("css")))
        {
            return;
        }
        byte[]? data = _store.Read(url);
        if (data == null)
        {
            return;
        }
        string text = Encoding.UTF8.GetString(data);
        if (IsMarkup(mime))
        {
            LearnCompletedCourses(url, text);
            Extract(LinkPattern, text, url);
        }
        if (mime.Contains("css"))
        {
            Extract(CssUrlPattern, text, url);
        }
    }

    // Scrapes /user/completed/ for finished-course IDs.
    private void LearnCompletedCourses(string url, string html)
    {
        if (!PathOf(url).Contains("/user/completed/"))
        {
            return;
        }
        int count;
        bool changed;
        // Same lock as IsFinishedCourse: the crawler workers read this set
        // while another worker may be adding to it.
        lock (_completedIds)
        {
            int before = _completedIds.Count;
            foreach (Match match in CompletedCourseId.Matches(html))
            {
                _completedIds.Add(match.Groups[1].Value);
            }
            count = _completedIds.Count;
            changed = count != before;
        }
        if (changed)
        {
            DebugLog.D($"learned completed course ids: {count}");
        }
    }

    private sealed class FetchResult
    {
        public byte[]? Data;
        public string Mime = "";
        public bool RateLimited;
        public string? StopReason;
    }

    // Manual redirects (per-hop cookie scoping), session/rate-limit detection, capped read.
    private async Task<FetchResult> FetchAsync(string url, CancellationToken token)
    {
        var result = new FetchResult();
        string current = url;
        int redirects = 0;
        while (true)
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, current);
            request.Headers.TryAddWithoutValidation("User-Agent", _userAgent);
            // Re-evaluated on every hop: the provider only hands the session
            // cookie to sti.edu over https, so a redirect to another host (or
            // to http) never carries it.
            string? cookie = _cookieProvider(current);
            if (!string.IsNullOrEmpty(cookie))
            {
                request.Headers.TryAddWithoutValidation("Cookie", cookie);
            }

            using HttpResponseMessage response = await Http.SendAsync(
                request, HttpCompletionOption.ResponseHeadersRead, token);
            int code = (int)response.StatusCode;

            if (code is 301 or 302 or 303 or 307 or 308)
            {
                Uri? location = response.Headers.Location;
                if (location == null)
                {
                    DebugLog.D($"redirect without location {current}");
                    return result;
                }
                if (++redirects > MaxRedirects)
                {
                    DebugLog.W($"too many redirects, giving up at {current}");
                    return result;
                }
                Uri next = location.IsAbsoluteUri
                    ? location
                    : new Uri(new Uri(current), location);
                if (next.Scheme != Uri.UriSchemeHttp && next.Scheme != Uri.UriSchemeHttps)
                {
                    DebugLog.D($"redirect to unsupported scheme {next}");
                    return result;
                }
                string nextUrl = next.ToString();
                // Don't fetch the login page itself: reaching it means the
                // session is gone.
                if (nextUrl.Contains("login.microsoftonline") || nextUrl.Contains("/log_in"))
                {
                    DebugLog.W($"session expired at {nextUrl}");
                    result.StopReason = "Session expired - log in again";
                    return result;
                }
                DebugLog.D($"redirect {code} {current} -> {nextUrl}");
                current = nextUrl;
                continue;
            }

            if (current.Contains("login.microsoftonline") || current.Contains("/log_in"))
            {
                DebugLog.W($"session expired at {current}");
                result.StopReason = "Session expired - log in again";
                return result;
            }
            if (code == 429 || code == 503)
            {
                DebugLog.W($"rate limited ({code}) {current}");
                result.RateLimited = true;
                return result;
            }
            if (code != 200)
            {
                DebugLog.D($"{code} {current}");
                return result;
            }
            string mime = response.Content.Headers.ContentType?.MediaType?.ToLowerInvariant() ?? "";
            if (mime.Length == 0)
            {
                // The body came from the final hop, so its URL names the type.
                mime = GuessMime(current);
            }
            if (!ShouldCache(url, mime))
            {
                DebugLog.D($"skip type {mime} {url}");
                return result;
            }
            // Cap the read at what could ever be kept: the 10 MB large-file
            // threshold when large files are off, otherwise the store limit
            // (Put drops anything above it). The advertised length is checked
            // for every body first - reading 500 MB only to have Put reject it
            // wastes bandwidth and spikes memory - and chunked bodies without
            // a length are abandoned as soon as they pass the cap.
            long cap = _config.LargeFiles
                ? _store.LimitBytes
                : Math.Min(LargeFileBytes, _store.LimitBytes);
            long? contentLength = response.Content.Headers.ContentLength;
            if (contentLength > cap)
            {
                DebugLog.D($"skip large ({contentLength}B) {url}");
                return result;
            }
            byte[]? data = await ReadCappedAsync(response.Content, cap, contentLength, token);
            if (data == null)
            {
                DebugLog.D($"skip large (over {cap}B) {url}");
                return result;
            }
            result.Data = data;
            result.Mime = mime;
            DebugLog.D($"200 {mime} {data.Length}B {url}");
            return result;
        }
    }

    /// <summary>Reads the body, or null when it exceeds <paramref name="cap"/> bytes.</summary>
    private static async Task<byte[]?> ReadCappedAsync(HttpContent content, long cap,
        long? contentLength, CancellationToken token)
    {
        await using Stream stream = await content.ReadAsStreamAsync(token);
        // One exact allocation when the length is known and sane; no growth
        // doubling for the usual page.
        int capacity = contentLength is long length && length > 0 && length <= cap
            && length <= int.MaxValue ? (int)length : 0;
        using var buffer = new MemoryStream(capacity);
        // Rented: one 80 KB array per fetch would otherwise be gen0 garbage
        // on every page of a long crawl.
        byte[] chunk = ArrayPool<byte>.Shared.Rent(81920);
        try
        {
            int read;
            while ((read = await stream.ReadAsync(chunk, token)) > 0)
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

    // MIME -> user toggle; HTML/XML/JSON gated by URL category.
    private bool ShouldCache(string url, string mime)
    {
        if (mime.Contains("html") || mime.Contains("xml") || mime.Contains("json"))
        {
            switch (CategoryOf(url))
            {
                case CatEnrolled: return _config.Enrolled;
                case CatFinished: return _config.Finished;
                case CatMessages: return _config.Messages;
                case CatNotifications: return _config.Notifications;
                case CatTodo: return _config.Todo;
                case CatCalendar: return _config.Calendar;
                case CatFiles: return _config.Files;
                default: return _config.OtherPages;
            }
        }
        if (mime.StartsWith("image/")) return _config.Images;
        if (mime.Contains("css") || mime.Contains("font") || mime.Contains("woff")) return _config.Styles;
        if (mime.Contains("javascript")) return _config.Scripts;
        if (mime.StartsWith("video/")) return _config.Video;
        if (mime.StartsWith("audio/")) return _config.Audio;
        if (mime.Contains("pdf")) return _config.Pdf;
        return _config.Docs;
    }

    private int CategoryOf(string url) => CategoryOf(url, PathOf(url));

    private int CategoryOf(string url, string path)
    {
        if (path.Contains("/inbox") || path.Contains("/message")) return CatMessages;
        if (path.Contains("/notification")) return CatNotifications;
        if (path.Contains("to_do") || path.Contains("todo")) return CatTodo;
        if (path.Contains("calendar")) return CatCalendar;
        if (path.Contains("/files/") || path.Contains("/uploads/")
            || path.Contains("/download") || path.Contains("/documents/")) return CatFiles;
        if (path.Contains("/student_") || path.Contains("/course") || path.Contains("dashboard"))
        {
            return IsFinishedCourse(url) ? CatFinished : CatEnrolled;
        }
        return CatOther;
    }

    private bool IsFinishedCourse(string url)
    {
        lock (_completedIds)
        {
            if (_completedIds.Count == 0)
            {
                return false;
            }
            foreach (Match match in UrlId.Matches(url))
            {
                if (_completedIds.Contains(match.Groups[1].Value))
                {
                    return true;
                }
            }
        }
        return false;
    }

    private static int KeepClassOf(int category) => category switch
    {
        CatEnrolled => 7,
        CatMessages => 6,
        CatNotifications => 5,
        CatTodo => 4,
        CatCalendar => 3,
        CatFiles => 2,
        CatFinished => 0,
        _ => 1
    };

    private void Extract(Regex pattern, string text, string baseUrl)
    {
        // Parse the page URL once instead of per extracted link.
        Uri? baseUri = Uri.TryCreate(baseUrl, UriKind.Absolute, out Uri? parsed) ? parsed : null;
        foreach (Match match in pattern.Matches(text))
        {
            string? resolved = Resolve(baseUri, baseUrl, match.Groups[1].Value);
            if (resolved != null)
            {
                Enqueue(resolved);
            }
        }
    }

    private static string? Resolve(Uri? baseUri, string baseUrl, string reference)
    {
        try
        {
            return new Uri(baseUri ?? new Uri(baseUrl), reference.Trim()).ToString();
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// Puts a URL back in the queue, bypassing the _seen dedupe. Plain Enqueue
    /// would drop it: the URL was already marked seen when first queued.
    /// </summary>
    private void Requeue(string url)
    {
        lock (_queueLock)
        {
            _queue.Add(new PendingItem
            {
                Url = url,
                Priority = CategoryOf(url),
                Seq = ++_seq
            });
            Monitor.PulseAll(_queueLock);
        }
    }

    // Filter (http(s), *.sti.edu, no logout/destructive paths) -> hash dedupe -> priority queue.
    private void Enqueue(string url)
    {
        url = StripFragment(url);
        if (!Uri.TryCreate(url, UriKind.Absolute, out Uri? uri))
        {
            return;
        }
        // Uri normalizes the scheme to lowercase, so this also accepts
        // "HTTPS://" links that a page may contain.
        if (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps)
        {
            return;
        }
        // Uri already normalizes DNS names to lowercase.
        string host = uri.Host;
        if (!host.Equals("elms.sti.edu", StringComparison.OrdinalIgnoreCase)
            && !host.EndsWith(".sti.edu", StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        string path = uri.AbsolutePath.ToLowerInvariant();
        if (path.Contains("log_out") || path.Contains("logout") || path.Contains("sign_out")
            || path.Contains("/delete") || path.Contains("/auth/"))
        {
            return;
        }
        // Case-insensitive comparisons instead of one lowercase copy of the
        // whole URL for two checks.
        if (url.Contains("select_language", StringComparison.OrdinalIgnoreCase)
            || url.Contains("/account/configure", StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        ulong hash = Hash64(Canonicalize(url, uri));
        int priority = CategoryOf(url, path);
        lock (_queueLock)
        {
            if (_seen.Count >= MaxSeen || !_seen.Add(hash))
            {
                return;
            }
            _queue.Add(new PendingItem
            {
                Url = url,
                Priority = priority,
                Seq = ++_seq
            });
            Monitor.PulseAll(_queueLock);
        }
    }

    /// <summary>Dedup key ignoring cosmetic / per-section query variants.</summary>
    private static string Canonicalize(string url, Uri uri)
    {
        if (string.IsNullOrEmpty(uri.Query))
        {
            return url;
        }
        // Most URLs carry no cosmetic parameter at all: skip the split and
        // URI rebuild (allocations per extracted link) when none is present.
        if (uri.Query.IndexOf("section_id", StringComparison.OrdinalIgnoreCase) < 0
            && uri.Query.IndexOf("excalibur-click", StringComparison.OrdinalIgnoreCase) < 0)
        {
            return url;
        }
        var kept = new List<string>();
        foreach (string part in uri.Query.TrimStart('?').Split('&'))
        {
            // Name only: IndexOf avoids the per-part Split('=') array.
            int eq = part.IndexOf('=');
            string name = (eq < 0 ? part : part[..eq]).ToLowerInvariant();
            if (name is "section_id" or "excalibur-click")
            {
                continue;
            }
            kept.Add(part);
        }
        var builder = new UriBuilder(uri) { Query = string.Join("&", kept) };
        return builder.Uri.ToString();
    }

    private static ulong Hash64(string value)
    {
        ulong hash = 14695981039346656037UL;
        foreach (char c in value)
        {
            hash ^= c;
            hash *= 1099511628211UL;
        }
        return hash;
    }

    private static bool IsMarkup(string mime) => mime.Contains("html") || mime.Contains("xml");

    private static string GuessMime(string url)
    {
        string ext = Path.GetExtension(url.Split('?')[0]).TrimStart('.').ToLowerInvariant();
        return ext switch
        {
            "css" => "text/css",
            "js" => "application/javascript",
            "png" => "image/png",
            "jpg" or "jpeg" => "image/jpeg",
            "gif" => "image/gif",
            "svg" => "image/svg+xml",
            "webp" => "image/webp",
            "pdf" => "application/pdf",
            "mp4" => "video/mp4",
            "mp3" => "audio/mpeg",
            _ => "application/octet-stream"
        };
    }

    private static string PathOf(string url)
    {
        return Uri.TryCreate(url, UriKind.Absolute, out Uri? uri)
            ? uri.AbsolutePath.ToLowerInvariant()
            : url.ToLowerInvariant();
    }

    private static string StripFragment(string url)
    {
        int hash = url.IndexOf('#');
        return hash >= 0 ? url[..hash] : url;
    }

    // NetworkInterface.GetIsNetworkAvailable() walks the adapter list, and the
    // WebView interception path asks on every request - memoize for a second.
    private static long _netCheckedAt = -10000;
    private static int _netAvailable = 1;

    public static bool HasInternet()
    {
        long now = Environment.TickCount64;
        if (now - Interlocked.Read(ref _netCheckedAt) < 1000)
        {
            return Volatile.Read(ref _netAvailable) != 0;
        }
        bool available = NetworkInterface.GetIsNetworkAvailable();
        Volatile.Write(ref _netAvailable, available ? 1 : 0);
        Interlocked.Exchange(ref _netCheckedAt, now);
        return available;
    }

    private static long _wifiCheckedAt = -10000;
    private static int _wifiAvailable = 1;

    /// <summary>Wi-Fi (or wired) - desktop equivalent of "not mobile data".</summary>
    public static bool HasWifiOrWired()
    {
        // Enumerating adapters allocates and costs ~12 ms on a normal desktop
        // (measured, 7 adapters), and the crawl asks once per page. Memoize
        // like HasInternet: unplugging mid-crawl pauses within a few seconds.
        long now = Environment.TickCount64;
        if (now - Interlocked.Read(ref _wifiCheckedAt) < 2000)
        {
            return Volatile.Read(ref _wifiAvailable) != 0;
        }
        bool available = false;
        foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus == OperationalStatus.Up
                && ni.NetworkInterfaceType is NetworkInterfaceType.Wireless80211
                    or NetworkInterfaceType.Ethernet)
            {
                available = true;
                break;
            }
        }
        Volatile.Write(ref _wifiAvailable, available ? 1 : 0);
        Interlocked.Exchange(ref _wifiCheckedAt, now);
        return available;
    }
}
