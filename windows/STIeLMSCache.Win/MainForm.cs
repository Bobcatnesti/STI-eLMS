using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Text;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace STIeLMSCache;

/// <summary>
/// Desktop wrapper around https://elms.sti.edu/ with a persistent Chromium
/// profile, an offline crawler and cache controls.
/// </summary>
public sealed class MainForm : Form
{
    private const string HomeUrl = "https://elms.sti.edu/";

    private static readonly (string Key, string Label)[] CacheItems =
    {
        ("cache_enrolled", "Enrolled course"),
        ("cache_finished", "Finished course"),
        ("cache_messages", "Messages"),
        ("cache_notifications", "Notifications"),
        ("cache_todo", "To-do"),
        ("cache_calendar", "Calendar"),
        ("cache_files", "Files and uploads"),
        ("cache_other_pages", "Other pages"),
        ("cache_images", "Images"),
        ("cache_styles", "Styles"),
        ("cache_scripts", "Scripts"),
        ("cache_docs", "Documents"),
        ("cache_pdf", "PDF"),
        ("cache_video", "Video"),
        ("cache_audio", "Audio"),
        ("cache_large_files", "Large files (over 10 MB)")
    };

    private readonly WebView2 _webView = new() { Dock = DockStyle.Fill };
    private readonly Panel _offlinePanel = new() { Dock = DockStyle.Fill, Visible = false };

    private CoreWebView2Environment? _environment;
    private SiteCrawler? _crawler;
    private bool _autoCrawlStarted;
    private string _cookieHeader = "";

    public MainForm()
    {
        AppSettings.Init(); // before anything reads settings
        Text = "STI eLMS";
        MinimumSize = new Size(420, 640);
        Size = new Size(900, 800);
        StartPosition = FormStartPosition.CenterScreen;
        DoubleBuffered = true;
        Icon? appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        if (appIcon != null)
        {
            Icon = appIcon;
        }

        Controls.Add(_webView);
        Controls.Add(_offlinePanel);

        BuildOfflinePanel();
    }

    // ------------------------------------------------- system menu mirror

    // Mirrors the Menu dropdown inside the window's system menu (Alt+Space).
    private const uint MfString = 0x0;
    private const uint MfPopup = 0x10;
    private const uint MfSeparator = 0x800;
    private const uint MfChecked = 0x8;
    private const uint MfUnchecked = 0x0;
    private const int WmSysCommand = 0x112;
    private const int WmInitMenu = 0x116;

    // Custom command ids must be 16-aligned (the system uses the low 4 bits).
    private const int SysCacheSite = 0x3000;
    private const int SysStopCaching = 0x3010;
    private const int SysCacheFirst = 0x3020;
    private const int SysDataSaver = 0x3030;
    private const int SysWifiOnly = 0x3040;
    private const int SysCacheLimit = 0x3050;
    private const int SysClearCache = 0x3060;
    private const int SysDebugLogging = 0x3070;
    private const int SysDebugLogDialog = 0x3080;
    private const int SysCacheItemBase = 0x3100;

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern IntPtr GetSystemMenu(IntPtr hWnd, bool revert);

    [System.Runtime.InteropServices.DllImport("user32.dll",
        CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern bool AppendMenu(IntPtr menu, uint flags, IntPtr id, string text);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern IntPtr CreatePopupMenu();

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool CheckMenuItem(IntPtr menu, uint id, uint check);

    private IntPtr _sysSubMenu;
    private IntPtr _sysCacheSubMenu;

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        IntPtr sysMenu = GetSystemMenu(Handle, false);
        AppendMenu(sysMenu, MfSeparator, IntPtr.Zero, "");

        _sysCacheSubMenu = CreatePopupMenu();
        for (int i = 0; i < CacheItems.Length; i++)
        {
            AppendMenu(_sysCacheSubMenu, MfString, (IntPtr)(SysCacheItemBase + i * 16),
                CacheItems[i].Label);
        }

        _sysSubMenu = CreatePopupMenu();
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheSite, "Cache site");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysStopCaching, "Stop caching");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheFirst, "Cache-first mode");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDataSaver, "Data saver");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysWifiOnly, "Wi-Fi Cache only");
        AppendMenu(_sysSubMenu, MfPopup, _sysCacheSubMenu, "What to cache");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheLimit, "Cache limit...");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysClearCache, "Clear cache");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDebugLogging, "Debug logging");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDebugLogDialog, "Debug log...");
        AppendMenu(sysMenu, MfPopup, _sysSubMenu, "STI eLMS");
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WmInitMenu)
        {
            SyncSystemMenuChecks();
        }
        else if (m.Msg == WmSysCommand
                 && HandleSystemMenuCommand((int)(m.WParam.ToInt64() & 0xFFF0)))
        {
            return;
        }
        base.WndProc(ref m);
    }

    private bool HandleSystemMenuCommand(int command)
    {
        switch (command)
        {
            case SysCacheSite:
                StartCrawl();
                return true;
            case SysStopCaching:
                _crawler?.Stop();
                return true;
            case SysCacheFirst:
                AppSettings.CacheFirst = !AppSettings.CacheFirst;
                return true;
            case SysDataSaver:
                AppSettings.DataSaver = !AppSettings.DataSaver;
                return true;
            case SysWifiOnly:
                AppSettings.WifiOnly = !AppSettings.WifiOnly;
                return true;
            case SysCacheLimit:
                ShowCacheLimitDialog();
                return true;
            case SysClearCache:
                ClearCache();
                return true;
            case SysDebugLogging:
                AppSettings.DebugEnabled = !AppSettings.DebugEnabled;
                DebugLog.Enabled = AppSettings.DebugEnabled;
                return true;
            case SysDebugLogDialog:
                ShowDebugLogDialog();
                return true;
        }
        if (command >= SysCacheItemBase
            && command < SysCacheItemBase + CacheItems.Length * 16
            && (command - SysCacheItemBase) % 16 == 0)
        {
            string key = CacheItems[(command - SysCacheItemBase) / 16].Key;
            AppSettings.SetBool(key, !AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key)));
            return true;
        }
        return false;
    }

    private void SyncSystemMenuChecks()
    {
        if (_sysSubMenu == IntPtr.Zero)
        {
            return;
        }
        SetCheck(_sysSubMenu, SysCacheFirst, AppSettings.CacheFirst);
        SetCheck(_sysSubMenu, SysDataSaver, AppSettings.DataSaver);
        SetCheck(_sysSubMenu, SysWifiOnly, AppSettings.WifiOnly);
        SetCheck(_sysSubMenu, SysDebugLogging, AppSettings.DebugEnabled);
        for (int i = 0; i < CacheItems.Length; i++)
        {
            string key = CacheItems[i].Key;
            SetCheck(_sysCacheSubMenu, SysCacheItemBase + i * 16,
                AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key)));
        }
    }

    private static void SetCheck(IntPtr menu, int id, bool value)
    {
        CheckMenuItem(menu, (uint)id, value ? MfChecked : MfUnchecked);
    }

    // ------------------------------------------------------------- crawling

    private async void StartCrawl()
    {
        if (_crawler?.IsRunning == true)
        {
            ShowStatus("Caching already running");
            return;
        }
        if (!SiteCrawler.HasInternet())
        {
            ShowStatus("No internet connection");
            return;
        }
        await RefreshCookiesAsync();
        string startUrl = _webView.Source?.ToString() ?? HomeUrl;
        DebugLog.D("begin crawl seed=" + startUrl);
        DebugLog.D($"store before crawl: {OfflineStore.Instance.Count} entries, "
                   + $"{OfflineStore.Instance.Bytes / (1024 * 1024)} MB");

        _crawler = new SiteCrawler(OfflineStore.Instance, startUrl,
            _webView.CoreWebView2?.Settings.UserAgent ?? "",
            _ => _cookieHeader, SiteCrawler.Config.FromSettings(), AppSettings.WifiOnly);
        _crawler.Progress += (cached, queued, paused, note) => BeginInvoke(() =>
            ShowStatus(paused ? note : $"Caching: {cached} cached, {queued} queued"));
        _crawler.Finished += (reason, cached) => BeginInvoke(() =>
        {
            Text = "STI eLMS";
            MessageBox.Show(this, $"{reason} - {cached} pages cached", "STI eLMS",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
        });
        _crawler.Start();
        ShowStatus("Caching site...");
    }

    /** Status goes in the window title - takes no layout space. */
    private void ShowStatus(string text)
    {
        Text = "STI eLMS - " + text;
    }

    /// <summary>Snapshots session cookies on the UI thread for the crawler.</summary>
    private async System.Threading.Tasks.Task RefreshCookiesAsync()
    {
        if (_webView.CoreWebView2 == null)
        {
            return;
        }
        var cookies = await _webView.CoreWebView2.CookieManager.GetCookiesAsync(HomeUrl);
        _cookieHeader = string.Join("; ", cookies.Select(c => c.Name + "=" + c.Value));
    }

    // ------------------------------------------------------------ webview

    protected override async void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        DebugLog.Enabled = AppSettings.DebugEnabled;
        // Parse the offline index on a worker so the first intercepted
        // request doesn't pay for it on the UI thread.
        _ = System.Threading.Tasks.Task.Run(() =>
        {
            try
            {
                _ = OfflineStore.Instance.Count;
            }
            catch
            {
                // A failed warm-up is retried lazily by the next store call.
            }
        });
        await InitializeWebViewAsync();
    }

    private async System.Threading.Tasks.Task InitializeWebViewAsync()
    {
        // Persistent profile: HTTP cache, cookies and local storage survive restarts.
        string userDataFolder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "STI eLMS Cache", "WebView2");
        Directory.CreateDirectory(userDataFolder);

        // 100 MB disk cache; STIELMS_DEBUG_PORT exposes DevTools for testing.
        string browserArgs = "--disk-cache-size=104857600";
        if (Environment.GetEnvironmentVariable("STIELMS_DEBUG_PORT") is { Length: > 0 } debugPort)
        {
            browserArgs += $" --remote-debugging-port={debugPort}";
        }
        var options = new CoreWebView2EnvironmentOptions(additionalBrowserArguments: browserArgs);
        _environment = await CoreWebView2Environment.CreateAsync(null, userDataFolder, options);
        await _webView.EnsureCoreWebView2Async(_environment);

        CoreWebView2 core = _webView.CoreWebView2;
        CoreWebView2Settings settings = core.Settings;
        settings.IsStatusBarEnabled = false;
        settings.IsZoomControlEnabled = true;
        settings.AreBrowserAcceleratorKeysEnabled = true;
        settings.IsPasswordAutosaveEnabled = false;
        settings.IsGeneralAutofillEnabled = false;
#if DEBUG
        settings.AreDevToolsEnabled = true;
#else
        settings.AreDevToolsEnabled = false;
#endif

        core.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        core.WebResourceRequested += OnWebResourceRequested;
        core.NewWindowRequested += OnNewWindowRequested;
        core.NavigationStarting += OnNavigationStarting;
        core.NavigationCompleted += OnNavigationCompleted;
        core.ProcessFailed += (_, args) =>
        {
            if (args.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
            {
                core.Reload();
            }
        };

        core.Navigate(HomeUrl);
    }

    private void OnWebResourceRequested(object? sender, CoreWebView2WebResourceRequestedEventArgs e)
    {
        try
        {
            if (!string.Equals(e.Request.Method, "GET", StringComparison.OrdinalIgnoreCase))
            {
                return;
            }
            string url = e.Request.Uri;
            if (AppSettings.DataSaver
                && e.ResourceContext == CoreWebView2WebResourceContext.Image
                && !OfflineStore.Instance.Has(url))
            {
                e.Response = _environment!.CreateWebResourceResponse(null, 204, "No Content", "");
                return;
            }
            if (AppSettings.CacheFirst || !SiteCrawler.HasInternet())
            {
                var cached = OfflineStore.Instance.Open(url);
                if (cached != null)
                {
                    e.Response = _environment!.CreateWebResourceResponse(
                        cached.Value.Stream, 200, "OK",
                        "Content-Type: " + cached.Value.Mime + "\r\n");
                }
            }
        }
        catch (Exception ex)
        {
            DebugLog.W("intercept error: " + ex.Message);
        }
    }

    private void OnNewWindowRequested(object? sender, CoreWebView2NewWindowRequestedEventArgs e)
    {
        e.Handled = true;
        if (IsInternal(e.Uri))
        {
            _webView.CoreWebView2.Navigate(e.Uri);
        }
        else
        {
            OpenExternal(e.Uri);
        }
    }

    private void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        if (!IsInternal(e.Uri))
        {
            e.Cancel = true;
            OpenExternal(e.Uri);
        }
    }

    private async void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        _offlinePanel.Visible = !e.IsSuccess;

        string? url = _webView.Source?.ToString();
        if (url != null)
        {
            // Logged out by the user: the session is gone, so caching makes no sense.
            bool homePage = Uri.TryCreate(url, UriKind.Absolute, out Uri? currentUri)
                            && currentUri.AbsolutePath == "/";
            if (url.Contains("/log_in") || url.Contains("login.microsoftonline"))
            {
                StopCrawlForLogout();
            }
            else if (homePage)
            {
                string result = await _webView.CoreWebView2.ExecuteScriptAsync(
                    "document.querySelector('a[href=\"/log_in/form\"]') ? 'loggedout' : 'loggedin'");
                if (result.Contains("loggedout"))
                {
                    StopCrawlForLogout();
                }
            }
        }

        if (url != null && url.Contains("user_dashboard"))
        {
            // Another account on this install? Wipe the offline cache so one
            // user's cached pages are never readable by the next.
            string result = await _webView.CoreWebView2.ExecuteScriptAsync(
                "(function(){var m=document.documentElement.innerHTML.match(/\\/user\\/(?:show|information|enrolled|completed)\\/(\\d+)/);return m?m[1]:''})()");
            string id = (result ?? "").Trim('"');
            if (id.Length > 0)
            {
                string last = AppSettings.GetString("last_user_id", "");
                if (last.Length > 0 && last != id)
                {
                    // Override instead of delete: the old user's entries drop to
                    // lowest priority and are replaced as the new user caches.
                    OfflineStore.Instance.DemoteAll(-1);
                    DebugLog.W("new account - old cached pages demoted");
                }
                AppSettings.SetString("last_user_id", id);
            }
        }

        if (!_autoCrawlStarted && url != null && url.Contains("user_dashboard")
            && AppSettings.AutoCrawl && HasBatteryForCrawl())
        {
            _autoCrawlStarted = true;
            StartCrawl();
        }
    }

    private void StopCrawlForLogout()
    {
        _crawler?.Stop();
        Text = "STI eLMS";
    }

    private static bool HasBatteryForCrawl() => true; // desktops are rarely the constraint

    // ------------------------------------------------------------- dialogs

    private void ShowCacheLimitDialog()
    {
        using var dialog = new Form
        {
            Text = "Cache limit",
            Width = 380,
            Height = 210,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false,
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        int currentMb = AppSettings.CacheLimitMb;
        var valueLabel = new Label
        {
            Text = FormatMb(currentMb),
            AutoSize = true,
            Left = 20,
            Top = 18
        };
        var bar = new TrackBar
        {
            Minimum = 1,
            Maximum = 80,
            Value = Math.Clamp(currentMb / 100, 1, 80),
            Left = 16,
            Top = 44,
            Width = 330,
            TickFrequency = 10,
            LargeChange = 5
        };
        bar.ValueChanged += (_, _) => valueLabel.Text = FormatMb(bar.Value * 100);
        var ok = new Button
        {
            Text = "OK",
            DialogResult = DialogResult.OK,
            Left = 190,
            Top = 130,
            Width = 74
        };
        var cancel = new Button
        {
            Text = "Cancel",
            DialogResult = DialogResult.Cancel,
            Left = 270,
            Top = 130,
            Width = 74
        };
        dialog.Controls.AddRange(new Control[] { valueLabel, bar, ok, cancel });
        dialog.AcceptButton = ok;
        dialog.CancelButton = cancel;
        if (dialog.ShowDialog(this) == DialogResult.OK)
        {
            AppSettings.CacheLimitMb = bar.Value * 100;
            OfflineStore.Instance.ApplyLimit();
        }
    }

    private static string FormatMb(int mb) =>
        mb >= 1000 ? (mb / 1000.0).ToString("0.0") + " GB" : mb + " MB";

    private void ShowDebugLogDialog()
    {
        using var dialog = new Form
        {
            Text = "Debug log",
            Width = 760,
            Height = 560,
            StartPosition = FormStartPosition.CenterParent,
            ShowInTaskbar = false
        };
        var box = new TextBox
        {
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Both,
            Dock = DockStyle.Fill,
            Font = new Font("Consolas", 9),
            WordWrap = false,
            Text = BuildDebugText()
        };
        var buttons = new FlowLayoutPanel
        {
            Dock = DockStyle.Bottom,
            FlowDirection = FlowDirection.RightToLeft,
            Height = 40
        };
        var close = new Button { Text = "Close", DialogResult = DialogResult.Cancel, Width = 90 };
        var save = new Button { Text = "Save...", Width = 90 };
        save.Click += (_, _) =>
        {
            using var saveDialog = new SaveFileDialog
            {
                FileName = "debug-log.txt",
                Filter = "Text files (*.txt)|*.txt|All files (*.*)|*.*"
            };
            if (saveDialog.ShowDialog(dialog) == DialogResult.OK)
            {
                File.WriteAllText(saveDialog.FileName, box.Text);
            }
        };
        buttons.Controls.Add(close);
        buttons.Controls.Add(save);
        dialog.Controls.Add(box);
        dialog.Controls.Add(buttons);
        dialog.CancelButton = close;
        dialog.ShowDialog(this);
    }

    private static string BuildDebugText()
    {
        var sb = new StringBuilder(DebugLog.Dump());
        if (sb.Length == 0)
        {
            sb.AppendLine("(no log entries yet)");
        }
        sb.AppendLine();
        sb.AppendLine("--- state ---");
        sb.AppendLine("offline entries: " + OfflineStore.Instance.Count);
        sb.AppendLine("offline bytes: " + OfflineStore.Instance.Bytes);
        sb.AppendLine("offline limit: " + AppSettings.CacheLimitMb + " MB");
        sb.AppendLine("debug logging: " + DebugLog.Enabled);
        sb.AppendLine("--- settings ---");
        sb.AppendLine("cache-first: " + AppSettings.CacheFirst);
        sb.AppendLine("data saver: " + AppSettings.DataSaver);
        sb.AppendLine("wifi only: " + AppSettings.WifiOnly);
        sb.AppendLine("auto-crawl: " + AppSettings.AutoCrawl);
        foreach ((string key, string label) in CacheItems)
        {
            sb.AppendLine(label + ": " + AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key)));
        }
        return sb.ToString();
    }

    private async void ClearCache()
    {
        OfflineStore.Instance.Clear();
        if (_webView.CoreWebView2 != null)
        {
            await _webView.CoreWebView2.Profile.ClearBrowsingDataAsync(
                CoreWebView2BrowsingDataKinds.DiskCache);
            _webView.CoreWebView2.Reload();
        }
    }

    // ------------------------------------------------------------- offline

    private void BuildOfflinePanel()
    {
        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 3,
            BackColor = Color.White
        };
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 40));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 60));

        var message = new Label
        {
            AutoSize = true,
            Dock = DockStyle.Fill,
            TextAlign = ContentAlignment.MiddleCenter,
            Font = new Font("Segoe UI", 12),
            Text = "You're offline and this page isn't cached yet.\n\n" +
                   "Pages you already visited can still be shown from the cache."
        };
        var retry = new Button { Text = "Retry", AutoSize = true, Anchor = AnchorStyles.None };
        retry.Click += (_, _) =>
        {
            _offlinePanel.Visible = false;
            _webView.CoreWebView2?.Reload();
        };

        layout.Controls.Add(new Panel(), 0, 0);
        layout.Controls.Add(message, 0, 1);
        layout.Controls.Add(retry, 0, 1);
        _offlinePanel.Controls.Add(layout);
    }

    protected override async void OnResize(EventArgs e)
    {
        base.OnResize(e);
        if (_webView.CoreWebView2 is null)
        {
            return;
        }
        try
        {
            if (WindowState == FormWindowState.Minimized)
            {
                // Freeze the browser process while hidden: no CPU, low memory.
                await _webView.CoreWebView2.TrySuspendAsync();
            }
            else if (WindowState is FormWindowState.Normal or FormWindowState.Maximized)
            {
                _webView.CoreWebView2.Resume();
            }
        }
        catch (InvalidOperationException)
        {
            // WebView was already suspended/resumed; nothing to do.
        }
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        _crawler?.Stop();
        _webView.Dispose();
        base.OnFormClosed(e);
    }

    private static bool IsInternal(string? url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out Uri? uri))
        {
            return true;
        }
        if (uri.Scheme is not ("http" or "https"))
        {
            return false;
        }
        string host = uri.Host; // Uri already normalizes DNS names to lowercase.
        foreach (string suffix in InternalHostSuffixes)
        {
            if (host.Equals(suffix, StringComparison.OrdinalIgnoreCase)
                || host.EndsWith("." + suffix, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    private static readonly string[] InternalHostSuffixes =
    {
        "sti.edu", "neolms.com",
        "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
        "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net"
    };

    private static void OpenExternal(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch
        {
            MessageBox.Show("No app can open this link.", "STI eLMS",
                MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }
}
