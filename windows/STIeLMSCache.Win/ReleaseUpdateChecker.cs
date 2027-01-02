using System;
using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace STIeLMSCache;

internal sealed class GitHubReleaseInfo
{
    public string TagName { get; init; } = "";
    public string Name { get; init; } = "";
    public string HtmlUrl { get; init; } = "";
}

/// <summary>
/// Best-effort release polling while the Windows app is running. The last
/// announced tag is stored per user so a release produces one notification.
/// </summary>
internal sealed class ReleaseUpdateChecker : IDisposable
{
    private const string Repository = "Bobcatnesti/STI-eLMS";
    private static readonly HttpClient Http = CreateClient();
    private readonly string _currentVersion;
    private readonly Action<GitHubReleaseInfo> _onUpdate;
    private readonly string _statePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "STI eLMS Cache", "last-update-notified.txt");
    private System.Threading.Timer? _timer;
    private int _checking;
    private bool _disposed;

    public ReleaseUpdateChecker(string currentVersion, Action<GitHubReleaseInfo> onUpdate)
    {
        _currentVersion = currentVersion;
        _onUpdate = onUpdate;
    }

    private static HttpClient CreateClient()
    {
        var client = new HttpClient { Timeout = TimeSpan.FromSeconds(12) };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("STI-eLMS-UpdateChecker");
        client.DefaultRequestHeaders.Accept.Add(
            new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));
        return client;
    }

    public void Start()
    {
        if (_disposed) return;
        _timer ??= new System.Threading.Timer(async _ => await CheckAsync().ConfigureAwait(false),
            null, TimeSpan.Zero, TimeSpan.FromHours(12));
    }

    // Non-reentrant GitHub poll; notifies once per tag (persisted).
    private async Task CheckAsync()
    {
        if (_disposed || Interlocked.Exchange(ref _checking, 1) != 0) return;
        try
        {
            string endpoint = $"https://api.github.com/repos/{Repository}/releases/latest";
            using HttpResponseMessage response = await Http.GetAsync(endpoint).ConfigureAwait(false);
            response.EnsureSuccessStatusCode();
            await using Stream stream = await response.Content.ReadAsStreamAsync().ConfigureAwait(false);
            using JsonDocument document = await JsonDocument.ParseAsync(stream).ConfigureAwait(false);
            JsonElement root = document.RootElement;
            string tag = root.TryGetProperty("tag_name", out var tagValue)
                ? tagValue.GetString() ?? "" : "";
            if (tag.Length == 0 || CompareVersions(tag, _currentVersion) <= 0) return;

            string previous = "";
            try { previous = File.Exists(_statePath) ? File.ReadAllText(_statePath).Trim() : ""; }
            catch (IOException) { }
            if (string.Equals(previous, tag, StringComparison.OrdinalIgnoreCase)) return;

            string name = root.TryGetProperty("name", out var nameValue)
                ? nameValue.GetString() ?? tag : tag;
            string url = root.TryGetProperty("html_url", out var urlValue)
                ? urlValue.GetString() ?? $"https://github.com/{Repository}/releases" :
                    $"https://github.com/{Repository}/releases";
            _onUpdate(new GitHubReleaseInfo { TagName = tag, Name = name, HtmlUrl = url });

            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(_statePath)!);
                File.WriteAllText(_statePath, tag);
            }
            catch (IOException)
            {
                // A failed state write may cause a repeat notification next run.
            }
        }
        catch (Exception ex) when (ex is HttpRequestException
                                   || ex is TaskCanceledException
                                   || ex is JsonException
                                   || ex is IOException
                                   || ex is InvalidOperationException)
        {
            // Offline/rate-limited checks are retried at the next interval.
        }
        finally
        {
            Interlocked.Exchange(ref _checking, 0);
        }
    }

    // Numeric segment-wise version compare; non-digits ignored.
    private static int CompareVersions(string left, string right)
    {
        static long[] Parts(string value)
        {
            var numbers = new System.Collections.Generic.List<long>();
            var current = "";
            foreach (char character in value)
            {
                if (char.IsDigit(character)) current += character;
                else if (current.Length > 0)
                {
                    numbers.Add(long.TryParse(current, out long number) ? number : long.MaxValue);
                    current = "";
                }
            }
            if (current.Length > 0)
                numbers.Add(long.TryParse(current, out long number) ? number : long.MaxValue);
            return numbers.ToArray();
        }

        long[] a = Parts(left), b = Parts(right);
        for (int index = 0; index < Math.Max(a.Length, b.Length); index++)
        {
            long av = index < a.Length ? a[index] : 0;
            long bv = index < b.Length ? b[index] : 0;
            if (av != bv) return av.CompareTo(bv);
        }
        return 0;
    }

    public void Dispose()
    {
        _disposed = true;
        _timer?.Dispose();
        _timer = null;
    }
}
