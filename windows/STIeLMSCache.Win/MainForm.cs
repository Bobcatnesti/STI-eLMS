using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.Json;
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
    private bool _webViewInitializing;
    private bool _webViewEventsWired;
    private string? _openInsideUrl;
    private SiteCrawler? _crawler;
    private bool _crawlStarting;
    private bool _autoCrawlStarted;
    private string _cookieHeader = "";
    private NotifyIcon? _trayIcon;
    private ContextMenuStrip? _trayMenu;
    private bool _exitRequested;
    private ReleaseUpdateChecker? _releaseUpdates;
    private NotifyIcon? _updateNoticeIcon;
    private System.Windows.Forms.Timer? _updateNoticeTimer;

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
    private const uint MfByCommand = 0x0;
    private const uint MfByPosition = 0x400;
    private const int WmNcDestroy = 0x82;
    private const int WmSysCommand = 0x112;
    private const int WmInitMenu = 0x116;
    private const int WmInitMenuPopup = 0x117;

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
    private const int SysGitHubReleases = 0x30B0;
    private const int SysAutoCrawl = 0x3090;
    private const int SysRefresh = 0x30A0;
    private const int SysCacheItemBase = 0x3100;

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern IntPtr GetSystemMenu(IntPtr hWnd, bool revert);

    [System.Runtime.InteropServices.DllImport("user32.dll",
        CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern bool AppendMenu(IntPtr menu, uint flags, IntPtr id, string text);

    [System.Runtime.InteropServices.DllImport("user32.dll",
        CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern bool ModifyMenu(IntPtr menu, uint position, uint flags, IntPtr id, string text);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern IntPtr CreatePopupMenu();

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool CheckMenuItem(IntPtr menu, uint id, uint check);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool DestroyMenu(IntPtr menu);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool RemoveMenu(IntPtr menu, uint position, uint flags);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern int GetMenuItemCount(IntPtr menu);

    private IntPtr _sysSubMenu;
    private IntPtr _sysCacheSubMenu;
    private IntPtr _sysMenuHandle;
    private int _sysMenuIndex = -1;

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        // Appended once per window: the popups are detached and destroyed on
        // WM_NCDESTROY, so this only runs again for a brand-new window.
        if (_sysSubMenu != IntPtr.Zero)
        {
            return;
        }
        IntPtr sysMenu = GetSystemMenu(Handle, false);
        _sysMenuHandle = sysMenu;
        AppendMenu(sysMenu, MfSeparator, IntPtr.Zero, "");

        _sysCacheSubMenu = CreatePopupMenu();
        for (int i = 0; i < CacheItems.Length; i++)
        {
            AppendMenu(_sysCacheSubMenu, MfString, (IntPtr)(SysCacheItemBase + i * 16),
                CacheItems[i].Label);
        }

        _sysSubMenu = CreatePopupMenu();
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysRefresh, "Refresh");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysGitHubReleases, "GitHub releases...");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheSite, "Cache site");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysStopCaching, "Stop caching");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheFirst, "Cache-first mode");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDataSaver, "Data saver");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysAutoCrawl, "Auto-crawl");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysWifiOnly, "Wi-Fi Cache only");
        AppendMenu(_sysSubMenu, MfPopup, _sysCacheSubMenu, "What to cache");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysCacheLimit, "Cache limit...");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysClearCache, "Clear cache");
        AppendMenu(_sysSubMenu, MfSeparator, IntPtr.Zero, "");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDebugLogging, "Debug logging");
        AppendMenu(_sysSubMenu, MfString, (IntPtr)SysDebugLogDialog, "Debug log...");
        AppendMenu(sysMenu, MfPopup, _sysSubMenu, "STI eLMS");
        // Position of the popup (the separator sits right before it).
        _sysMenuIndex = GetMenuItemCount(sysMenu) - 1;
    }

    // Hooks system-menu messages (app menu lives there).
    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WmNcDestroy)
        {
            // Last message before the window (and its system menu) dies:
            // detach and free our popups while the menu is still valid.
            RemoveSystemMenuPopups();
        }
        else if (m.Msg == WmInitMenu)
        {
            SyncSystemMenuChecks(IntPtr.Zero);
        }
        else if (m.Msg == WmInitMenuPopup)
        {
            // Every popup is initialized separately as it opens; sync just it.
            SyncSystemMenuChecks(m.WParam);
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
            case SysRefresh:
                _webView.CoreWebView2?.Reload();
                return true;
            case SysGitHubReleases:
                OpenGitHubReleases();
                return true;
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
            case SysAutoCrawl:
                AppSettings.AutoCrawl = !AppSettings.AutoCrawl;
                if (AppSettings.AutoCrawl && _crawler?.IsRunning != true)
                {
                    // Same as Android: turning it on means "start caching
                    // now", not "next launch".
                    StartCrawl();
                }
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
        if (IsCacheItemCommand(command))
        {
            int i = (command - SysCacheItemBase) / 16;
            string key = CacheItems[i].Key;
            string label = CacheItems[i].Label;
            bool value = !AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key));
            AppSettings.SetBool(key, value);
            if (!value)
            {
                // Unchecked: offer to prune what this type already stored.
                long stored = StoredBytes(key);
                if (stored > 0 && ConfirmDeleteCached(label, stored))
                {
                    DeleteCached(key);
                }
            }
            return true;
        }
        return false;
    }

    private void SyncSystemMenuChecks(IntPtr menu)
    {
        if (_sysSubMenu == IntPtr.Zero)
        {
            return;
        }
        if (menu == _sysSubMenu || menu == IntPtr.Zero)
        {
            SetCheck(_sysSubMenu, SysCacheFirst, AppSettings.CacheFirst);
            SetCheck(_sysSubMenu, SysDataSaver, AppSettings.DataSaver);
            SetCheck(_sysSubMenu, SysAutoCrawl, AppSettings.AutoCrawl);
            SetCheck(_sysSubMenu, SysWifiOnly, AppSettings.WifiOnly);
            SetCheck(_sysSubMenu, SysDebugLogging, AppSettings.DebugEnabled);
        }
        if (menu == _sysCacheSubMenu)
        {
            // Stored bytes per type, summed when the submenu itself is about
            // to be shown - never on a timer, and not when only the outer
            // system menu opens (its items are not visible yet).
            Dictionary<string, long> usage = CategoryUsage();
            for (int i = 0; i < CacheItems.Length; i++)
            {
                string key = CacheItems[i].Key;
                int id = SysCacheItemBase + i * 16;
                bool enabled = AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key));
                long bytes = usage.TryGetValue(key, out long stored) ? stored : 0;
                string label = bytes == 0
                    ? CacheItems[i].Label
                    : CacheItems[i].Label + " (" + FormatSize(bytes) + ")";
                // ModifyMenu replaces the item's flags as well as its text, so
                // the check mark goes in here rather than through CheckMenuItem.
                ModifyMenu(_sysCacheSubMenu, (uint)id,
                    MfString | MfByCommand | (enabled ? MfChecked : MfUnchecked),
                    (IntPtr)id, label);
            }
        }
    }

    // ------------------------------------------------------------ window theme

    // DWMWA_USE_IMMERSIVE_DARK_MODE: 20 on Windows 10 2004+ / 11, 19 on the
    // pre-release builds that first shipped the attribute.
    private const int DwmwaUseImmersiveDarkMode = 20;
    private const int DwmwaUseImmersiveDarkModeLegacy = 19;

    [System.Runtime.InteropServices.DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter,
        int x, int y, int cx, int cy, uint flags);

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern bool RedrawWindow(IntPtr hWnd, IntPtr updateRect,
        IntPtr updateRgn, uint flags);

    private const uint SwpNoSize = 0x1, SwpNoMove = 0x2, SwpNoZOrder = 0x4,
        SwpNoActivate = 0x10, SwpFrameChanged = 0x20;
    private const uint RdwInvalidate = 0x1, RdwFrame = 0x400, RdwUpdateNow = 0x100;

    // The dark title bar exists since Windows 10 1809 (build 17763).
    private static readonly bool DarkTitleBarSupported =
        OperatingSystem.IsWindowsVersionAtLeast(10, 0, 17763);

    private static readonly Color DarkChromeColor = Color.FromArgb(32, 32, 32);

    // Last theme applied to the chrome; null until the first page reports one.
    private bool? _lastDarkTheme;

    // eLMS toggles its theme with JavaScript (`javascript:void(0)`), so no
    // navigation fires and the navigation hook alone would miss it. The probe
    // runs on a timer instead; ApplyPageTheme() caches the result, so an
    // unchanged page costs one small script evaluation per tick.
    private readonly System.Windows.Forms.Timer _themeTimer = new() { Interval = 2000 };

    // Runs in every document (AddScriptToExecuteOnDocumentCreated). The site
    // toggles its theme with JavaScript, so a DOM mutation is the earliest
    // signal that it changed; the observer debounces and only messages the
    // host when the page's own luminance result differs from the last one.
    // The host then runs the normal probe, so the scrollbar/chrome logic
    // stays in one place. The timer above remains as a fallback for changes
    // that produce no DOM mutation (e.g. prefers-color-scheme).
    private const string ThemeWatcherScript =
        "(function(){if(window.__stielmsThemeWatch)return;window.__stielmsThemeWatch=true;"
        + "var last=null,pending=false;"
        + "function check(){pending=false;"
        + "var el=document.body||document.documentElement;"
        + "var m=getComputedStyle(el).backgroundColor.match(/\\d+/g);"
        + "var theme='light';"
        + "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
        + "if(theme!==last){last=theme;"
        + "try{window.chrome.webview.postMessage({stielmsTheme:theme});}catch(e){}}}"
        + "function schedule(){if(pending)return;pending=true;setTimeout(check,150);}"
        + "try{new MutationObserver(schedule).observe(document,"
        + "{subtree:true,childList:true,attributes:true,characterData:true});}catch(e){}"
        + "if(document.readyState==='loading'){"
        + "document.addEventListener('DOMContentLoaded',schedule);}else{schedule();}})()";

    /// <summary>
    /// Matches the window chrome to the page: the DWM title bar switches to
    /// dark mode and the form background (visible in the border area) gets a
    /// near-black or the default color. Cached - redundant pages are no-ops.
    /// </summary>
    private void ApplyPageTheme(bool dark)
    {
        if (_lastDarkTheme == dark)
        {
            return;
        }
        _lastDarkTheme = dark;
        BackColor = dark ? DarkChromeColor : SystemColors.Control;
        if (!DarkTitleBarSupported || !IsHandleCreated)
        {
            return;
        }
        int value = dark ? 1 : 0;
        int result = DwmSetWindowAttribute(Handle, DwmwaUseImmersiveDarkMode,
            ref value, sizeof(int));
        if (result != 0)
        {
            // Older builds only know the pre-release attribute number; the
            // second attempt is best effort.
            _ = DwmSetWindowAttribute(Handle, DwmwaUseImmersiveDarkModeLegacy, ref value, sizeof(int));
        }
        // DWM keeps the old frame until the non-client area is refreshed.
        SetWindowPos(Handle, IntPtr.Zero, 0, 0, 0, 0,
            SwpNoMove | SwpNoSize | SwpNoZOrder | SwpNoActivate | SwpFrameChanged);
        RedrawWindow(Handle, IntPtr.Zero, IntPtr.Zero,
            RdwFrame | RdwInvalidate | RdwUpdateNow);
    }

    /// <summary>
    /// Reads the page background's luminance, switches the chrome to it and
    /// keeps the document scrollbars in the matching theme. Runs after every
    /// completed navigation and on the theme timer. The scrollbar part is
    /// idempotent (it only touches the style element when it is missing or
    /// stale), so a new document heals itself on the next tick.
    /// </summary>
    private async System.Threading.Tasks.Task UpdateWindowThemeAsync()
    {
        CoreWebView2? core = _webView.CoreWebView2;
        if (core == null)
        {
            return;
        }
        const string script =
            "(function(){"
            + "var el=document.body||document.documentElement;"
            + "var c=getComputedStyle(el).backgroundColor;var m=c.match(/\\d+/g);"
            + "var theme='light';"
            + "if(m){var lum=(0.299*m[0]+0.587*m[1]+0.114*m[2])/255;theme=lum<0.5?'dark':'light';}"
            + "var id='stielms-scrollbar',s=document.getElementById(id);"
            + "if(theme==='dark'){"
            + "if(!s){s=document.createElement('style');s.id=id;"
            + "(document.head||document.documentElement).appendChild(s);}"
            + "var css='::-webkit-scrollbar{width:12px!important;height:12px!important}'"
            + "+'::-webkit-scrollbar-track{background:#0f0f11!important}'"
            + "+'::-webkit-scrollbar-thumb{background:#3c3c42!important;border-radius:6px;"
            + "border:2px solid #0f0f11!important}'"
            + "+'::-webkit-scrollbar-thumb:hover{background:#55555c!important}'"
            + "+'::-webkit-scrollbar-corner{background:#0f0f11!important}';"
            + "if(s.textContent!==css)s.textContent=css;"
            + "}else if(s){s.parentNode.removeChild(s);}"
            + "return theme;})()";
        string result;
        try
        {
            result = await core.ExecuteScriptAsync(script);
        }
        catch (Exception ex)
        {
            DebugLog.W("theme probe failed: " + ex.Message);
            return;
        }
        // ExecuteScriptAsync returns JSON, so the value arrives quoted; a
        // failed script yields null and must not reset the theme.
        string theme = result.Trim().Trim('"');
        if (theme == "dark" || theme == "light")
        {
            ApplyPageTheme(theme == "dark");
        }
    }

    private async void OnThemeTimerTick(object? sender, EventArgs e)
    {
        try
        {
            await UpdateWindowThemeAsync();
        }
        catch (Exception ex)
        {
            // The window can be closing while a probe is in flight.
            DebugLog.W("theme poll failed: " + ex.Message);
        }
    }

    /// <summary>
    /// The page's theme watcher reports a luminance change: re-probe now
    /// instead of waiting for the next timer tick.
    /// </summary>
    private async void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        try
        {
            using JsonDocument doc = JsonDocument.Parse(e.WebMessageAsJson);
            if (doc.RootElement.ValueKind == JsonValueKind.Object
                && doc.RootElement.TryGetProperty("stielmsTheme", out _))
            {
                await UpdateWindowThemeAsync();
            }
        }
        catch (Exception ex)
        {
            DebugLog.W("theme message failed: " + ex.Message);
        }
    }

    // ----------------------------------------------------- cache categories

    /// <summary>
    /// Maps a stored entry to its "What to cache" setting key: page types by
    /// URL path, assets by mime - the same classification as the Android app.
    /// </summary>
    private static string CacheKeyFor(string url, string mime)
    {
        string m = (mime ?? "").ToLowerInvariant();
        if (m.Contains("html") || m.Contains("xml") || m.Contains("json"))
        {
            // One lowercase string, from the path when the URL parses.
            string path = Uri.TryCreate(url, UriKind.Absolute, out Uri? uri)
                ? uri.AbsolutePath.ToLowerInvariant()
                : url.ToLowerInvariant();
            if (path.Contains("/inbox") || path.Contains("/message"))
            {
                return "cache_messages";
            }
            if (path.Contains("/notification"))
            {
                return "cache_notifications";
            }
            if (path.Contains("to_do") || path.Contains("todo"))
            {
                return "cache_todo";
            }
            if (path.Contains("calendar"))
            {
                return "cache_calendar";
            }
            if (path.Contains("/files/") || path.Contains("/uploads/")
                || path.Contains("/download") || path.Contains("/documents/"))
            {
                return "cache_files";
            }
            if (path.Contains("/student_") || path.Contains("/course") || path.Contains("dashboard"))
            {
                return "cache_enrolled";
            }
            return "cache_other_pages";
        }
        if (m.StartsWith("image/"))
        {
            return "cache_images";
        }
        if (m.Contains("css") || m.Contains("font") || m.Contains("woff"))
        {
            return "cache_styles";
        }
        if (m.Contains("javascript"))
        {
            return "cache_scripts";
        }
        if (m.StartsWith("video/"))
        {
            return "cache_video";
        }
        if (m.StartsWith("audio/"))
        {
            return "cache_audio";
        }
        if (m.Contains("pdf"))
        {
            return "cache_pdf";
        }
        return "cache_docs";
    }

    /// <summary>Stored bytes per cache-type key.</summary>
    private static Dictionary<string, long> CategoryUsage()
    {
        var usage = new Dictionary<string, long>();
        OfflineStore.Instance.VisitEntries((url, mime, size) =>
        {
            string key = CacheKeyFor(url, mime);
            usage[key] = usage.TryGetValue(key, out long total) ? total + size : size;
        });
        return usage;
    }

    private static long StoredBytes(string key)
    {
        long total = 0;
        OfflineStore.Instance.VisitEntries((url, mime, size) =>
        {
            if (key == CacheKeyFor(url, mime))
            {
                total += size;
            }
        });
        return total;
    }

    /// <summary>KB/MB - same format as the Android app.</summary>
    private static string FormatSize(long bytes)
    {
        if (bytes >= 1024L * 1024L)
        {
            return (bytes / (1024.0 * 1024.0))
                .ToString("0.0", CultureInfo.InvariantCulture) + " MB";
        }
        return Math.Max(1, bytes / 1024) + " KB";
    }

    /// <summary>Modal Delete/Keep confirmation before pruning a cache type.</summary>
    private bool ConfirmDeleteCached(string label, long stored)
    {
        using var dialog = new Form
        {
            Text = label,
            Width = 420,
            Height = 180,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false,
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        var message = new Label
        {
            Text = "Delete the cached " + label + " (" + FormatSize(stored) + ") now?",
            AutoSize = false,
            Left = 20,
            Top = 20,
            Width = 370,
            Height = 50
        };
        var delete = new Button
        {
            Text = "Delete",
            DialogResult = DialogResult.Yes,
            Left = 230,
            Top = 100,
            Width = 74
        };
        var keep = new Button
        {
            Text = "Keep",
            DialogResult = DialogResult.No,
            Left = 310,
            Top = 100,
            Width = 74
        };
        dialog.Controls.AddRange(new Control[] { message, delete, keep });
        dialog.AcceptButton = delete;
        dialog.CancelButton = keep;
        return dialog.ShowDialog(this) == DialogResult.Yes;
    }

    /// <summary>
    /// Prunes one cache type on a worker (the scan, file deletes and index
    /// rewrite are disk work) and reports the freed bytes in the title.
    /// </summary>
    private void DeleteCached(string key)
    {
        System.Threading.Tasks.Task.Run(() =>
        {
            long freed;
            try
            {
                freed = OfflineStore.Instance.RemoveMatching(
                    (url, mime) => key == CacheKeyFor(url, mime));
            }
            catch (Exception ex)
            {
                DebugLog.E("cache type delete failed: " + ex.Message);
                return;
            }
            if (IsDisposed || !IsHandleCreated)
            {
                return;
            }
            try
            {
                BeginInvoke(() =>
                {
                    if (!IsDisposed)
                    {
                        ShowStatus("Freed " + FormatSize(freed));
                    }
                });
            }
            catch (InvalidOperationException)
            {
                // The window closed between the check and the post.
            }
        });
    }

    /// <summary>
    /// Detaches the popup menus from the system menu and destroys them.
    /// Idempotent: called from both OnFormClosed and WM_NCDESTROY.
    /// </summary>
    private void RemoveSystemMenuPopups()
    {
        if (_sysSubMenu == IntPtr.Zero)
        {
            return;
        }
        if (_sysMenuIndex > 0 && IsHandleCreated
            && GetSystemMenu(Handle, false) == _sysMenuHandle)
        {
            // Detach before destroying: a destroyed menu still referenced by
            // the system menu would leave dangling handles behind.
            RemoveMenu(_sysMenuHandle, (uint)_sysMenuIndex, MfByPosition);
            RemoveMenu(_sysMenuHandle, (uint)(_sysMenuIndex - 1), MfByPosition);
        }
        // DestroyMenu also destroys the nested "What to cache" popup.
        DestroyMenu(_sysSubMenu);
        _sysSubMenu = IntPtr.Zero;
        _sysCacheSubMenu = IntPtr.Zero;
        _sysMenuHandle = IntPtr.Zero;
        _sysMenuIndex = -1;
    }

    private static void SetCheck(IntPtr menu, int id, bool value)
    {
        CheckMenuItem(menu, (uint)id, value ? MfChecked : MfUnchecked);
    }

    // ------------------------------------------------------------- crawling

    // Re-entrancy-guarded preflight -> SiteCrawler; events marshaled to UI thread.
    private async void StartCrawl()
    {
        // The guard spans every await below: two quick starts (auto crawl
        // plus the menu) would otherwise both pass the IsRunning check before
        // the first crawler exists. It is set before the first await and
        // reset in the finally.
        if (_crawlStarting || _crawler?.IsRunning == true)
        {
            ShowStatus("Caching already running");
            return;
        }
        _crawlStarting = true;
        try
        {
            CoreWebView2? core = _webView.CoreWebView2;
            if (core == null)
            {
                ShowStatus("Browser not ready");
                return;
            }
            if (!SiteCrawler.HasInternet())
            {
                ShowStatus("No internet connection");
                return;
            }
            // Never crawl the anonymous portal: require an eLMS session first.
            string loginCheck = await core.ExecuteScriptAsync(
                "document.querySelector('a[href=\"/log_in/form\"]') ? 'loggedout' : 'loggedin'");
            if (loginCheck.Contains("loggedout"))
            {
                ShowStatus("Log in to eLMS first");
                MessageBox.Show(this,
                    "Log in to eLMS first - caching only runs while logged in.",
                    "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            await RefreshCookiesAsync();
            string startUrl = _webView.Source?.ToString() ?? HomeUrl;
            DebugLog.D("begin crawl seed=" + startUrl);
            DebugLog.D($"store before crawl: {OfflineStore.Instance.Count} entries, "
                       + $"{OfflineStore.Instance.Bytes / (1024 * 1024)} MB");

            var crawler = new SiteCrawler(OfflineStore.Instance, startUrl,
                core.Settings.UserAgent,
                // Session cookies only go to STI hosts, never to a redirect
                // target on another domain.
                url => IsStiCookieHost(url) ? _cookieHeader : null,
                SiteCrawler.Config.FromSettings());
            _crawler = crawler;
            crawler.Progress += (cached, queued, paused, note) =>
            {
                if (IsDisposed || !IsHandleCreated)
                {
                    return;
                }
                BeginInvoke(() =>
                {
                    if (!IsDisposed)
                    {
                        ShowStatus(paused ? note : $"Caching: {cached} cached, {queued} queued");
                    }
                });
            };
            crawler.Finished += (reason, cached) =>
            {
                // The crawler may finish after the form is gone.
                if (IsDisposed || !IsHandleCreated)
                {
                    return;
                }
                try
                {
                    BeginInvoke(() =>
                    {
                        if (IsDisposed)
                        {
                            return;
                        }
                        // A newer crawl may have replaced this crawler while the
                        // event was queued, or may be starting right now (the new
                        // crawler is only assigned after its awaits): it must not
                        // reset the new title or report the old crawl's result.
                        if (_crawlStarting || !ReferenceEquals(_crawler, crawler))
                        {
                            return;
                        }
                        _crawler = null;
                        Text = "STI eLMS";
                        if (!Visible)
                        {
                            // The window was closed to the tray while caching:
                            // with the crawl over, nothing keeps the app alive.
                            _exitRequested = true;
                            Close();
                            return;
                        }
                        MessageBox.Show(this, $"{reason} - {cached} pages cached", "STI eLMS",
                            MessageBoxButtons.OK, MessageBoxIcon.Information);
                    });
                }
                catch (InvalidOperationException)
                {
                    // The window closed between the check and the post.
                }
            };
            crawler.Start();
            ShowStatus("Caching site...");
        }
        catch (Exception ex)
        {
            DebugLog.E("crawl start failed: " + ex.Message);
            ShowStatus("Caching failed to start");
        }
        finally
        {
            _crawlStarting = false;
        }
    }

    /** Status goes in the window title - takes no layout space. */
    private void ShowStatus(string text)
    {
        // A crawl callback can arrive after the window closed; setting Text
        // on a disposed form throws.
        if (!IsDisposed)
        {
            Text = "STI eLMS - " + text;
        }
    }

    /// <summary>Snapshots session cookies on the UI thread for the crawler.</summary>
    private async System.Threading.Tasks.Task RefreshCookiesAsync()
    {
        if (_webView.CoreWebView2 == null)
        {
            return;
        }
        // Cookies are read for the home URL (where the eLMS session lives);
        // the crawler only attaches them to *.sti.edu request hosts.
        var cookies = await _webView.CoreWebView2.CookieManager.GetCookiesAsync(HomeUrl);
        _cookieHeader = string.Join("; ", cookies.Select(c => c.Name + "=" + c.Value));
    }

    /// <summary>sti.edu or a subdomain, over https - the only place session cookies go.</summary>
    private static bool IsStiCookieHost(string? url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out Uri? uri))
        {
            return false;
        }
        // Never hand the session to a plain-http hop, even on an STI host.
        if (uri.Scheme != Uri.UriSchemeHttps)
        {
            return false;
        }
        return uri.Host.Equals("sti.edu", StringComparison.OrdinalIgnoreCase)
               || uri.Host.EndsWith(".sti.edu", StringComparison.OrdinalIgnoreCase);
    }

    // ------------------------------------------------------------ webview

    protected override async void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        try
        {
            DebugLog.Enabled = AppSettings.DebugEnabled;
            _releaseUpdates = new ReleaseUpdateChecker(
                System.Reflection.Assembly.GetExecutingAssembly().GetName().Version?.ToString() ?? "0.0.0",
                ShowUpdateNotification);
            _releaseUpdates.Start();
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
            await StartWebViewAsync();
        }
        catch (Exception ex)
        {
            // StartWebViewAsync reports browser startup failures itself; this
            // only catches unexpected errors from the warm-up above.
            DebugLog.E("startup failed: " + ex);
            MessageBox.Show(this,
                "STI eLMS could not start:\n\n" + ex.Message,
                "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }

    /// <summary>
    /// Initializes the WebView and guides the user through a failure. Retry
    /// loops back into initialization, so installing the WebView2 Runtime and
    /// pressing Retry works without restarting the app.
    /// </summary>
    private async System.Threading.Tasks.Task StartWebViewAsync()
    {
        while (true)
        {
            try
            {
                await InitializeWebViewAsync();
                return;
            }
            catch (Exception ex)
            {
                DebugLog.E("webview init failed: " + ex);
                if (ShowWebViewStartupError(ex) != DialogResult.Retry)
                {
                    return;
                }
            }
        }
    }

    private async System.Threading.Tasks.Task InitializeWebViewAsync()
    {
        // A Retry is only shown after an attempt finished, but a double click
        // must not run two initializations at once (EnsureCoreWebView2Async
        // rejects concurrent calls).
        if (_webViewInitializing)
        {
            return;
        }
        _webViewInitializing = true;
        try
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
            // Reuse an environment that was already created: a Retry only
            // repeats what failed (usually the runtime lookup itself).
            _environment ??= await CoreWebView2Environment.CreateAsync(null, userDataFolder, options);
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

            WireWebViewEvents(core);
            await core.AddScriptToExecuteOnDocumentCreatedAsync(ThemeWatcherScript);
            _themeTimer.Start();
            core.Navigate(HomeUrl);
        }
        finally
        {
            _webViewInitializing = false;
        }
    }

    /// <summary>
    /// Subscribes to the WebView events exactly once: a Retry re-runs the
    /// initialization, and a second subscription would run every handler
    /// twice. Start() on the theme timer is idempotent, so it stays outside.
    /// </summary>
    private void WireWebViewEvents(CoreWebView2 core)
    {
        if (_webViewEventsWired)
        {
            return;
        }
        _webViewEventsWired = true;
        core.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        core.WebResourceRequested += OnWebResourceRequested;
        core.NewWindowRequested += OnNewWindowRequested;
        core.NavigationStarting += OnNavigationStarting;
        core.NavigationCompleted += OnNavigationCompleted;
        core.ProcessFailed += OnProcessFailed;
        core.WebMessageReceived += OnWebMessageReceived;
        _themeTimer.Tick += OnThemeTimerTick;
    }

    // The official overview page, not a direct installer/bootstrapper link:
    // the app never downloads or runs an installer by itself.
    private const string WebView2DownloadUrl = "https://developer.microsoft.com/en-us/microsoft-edge/webview2";

    /// <summary>
    /// Guide shown when the browser engine could not start. Returns Retry
    /// when the user wants initialization to run again (for example after
    /// installing the runtime). The app only opens Microsoft's download page;
    /// it never runs an installer by itself.
    /// </summary>
    private DialogResult ShowWebViewStartupError(Exception error)
    {
        bool runtimeMissing = IsWebView2RuntimeMissing(error);
        using var dialog = new Form
        {
            Text = "STI eLMS",
            Width = 560,
            Height = runtimeMissing ? 300 : 240,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false,
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        var message = new Label
        {
            AutoSize = false,
            Left = 20,
            Top = 18,
            Width = 505,
            Height = runtimeMissing ? 150 : 100,
            Text = runtimeMissing
                ? "STI eLMS could not start its built-in browser: the Microsoft Edge "
                  + "WebView2 Runtime is not installed.\n\n"
                  + "It is a free Microsoft component, already included with Windows 10 "
                  + "and 11. Open the official download page, install it, then click "
                  + "Retry - the app does not need to restart.\n\n"
                  + "The app never installs anything by itself."
                : "STI eLMS could not start the browser:\n\n" + error.Message
        };
        var buttons = new FlowLayoutPanel
        {
            Dock = DockStyle.Bottom,
            FlowDirection = FlowDirection.RightToLeft,
            Height = 44
        };
        var close = new Button { Text = "Close", DialogResult = DialogResult.Cancel, Width = 80 };
        var retry = new Button { Text = "Retry", Width = 80 };
        retry.Click += (_, _) => dialog.DialogResult = DialogResult.Retry;
        buttons.Controls.Add(close);
        buttons.Controls.Add(retry);
        if (runtimeMissing)
        {
            var download = new Button { Text = "Download WebView2", Width = 140 };
            download.Click += (_, _) => OpenWebView2DownloadPage();
            // Right-to-left flow: added last, so it sits leftmost.
            buttons.Controls.Add(download);
        }
        dialog.Controls.Add(message);
        dialog.Controls.Add(buttons);
        dialog.AcceptButton = retry;
        dialog.CancelButton = close;
        return dialog.ShowDialog(this);
    }

    /// <summary>
    /// True when the failure is (or wraps) WebView2RuntimeNotFoundException:
    /// the typed signal that the runtime is missing rather than a profile or
    /// process problem.
    /// </summary>
    private static bool IsWebView2RuntimeMissing(Exception error)
    {
        if (error is AggregateException aggregate)
        {
            return aggregate.InnerExceptions.Any(IsWebView2RuntimeMissing);
        }
        if (error is WebView2RuntimeNotFoundException)
        {
            return true;
        }
        return error.InnerException != null && IsWebView2RuntimeMissing(error.InnerException);
    }

    /// <summary>
    /// Opens Microsoft's official WebView2 download page in the default
    /// browser. Nothing is installed from here.
    /// </summary>
    private void OpenWebView2DownloadPage()
    {
        try
        {
            Process.Start(new ProcessStartInfo(WebView2DownloadUrl) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            DebugLog.W("open WebView2 download page failed: " + ex.Message);
            MessageBox.Show(this,
                "Could not open the browser. The WebView2 Runtime can be downloaded from:\n\n"
                + WebView2DownloadUrl,
                "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
    }

    /// <summary>Reacts to a crashed/hung WebView2 process.</summary>
    private void OnProcessFailed(object? sender, CoreWebView2ProcessFailedEventArgs e)
    {
        DebugLog.W($"process failed: {e.ProcessFailedKind}");
        switch (e.ProcessFailedKind)
        {
            case CoreWebView2ProcessFailedKind.RenderProcessExited:
            case CoreWebView2ProcessFailedKind.FrameRenderProcessExited:
                // The page's renderer died: reloading rebuilds it.
                _webView.CoreWebView2?.Reload();
                break;
            case CoreWebView2ProcessFailedKind.RenderProcessUnresponsive:
                MessageBox.Show(this,
                    "The page stopped responding. Reloading it may help.",
                    "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                break;
            case CoreWebView2ProcessFailedKind.BrowserProcessExited:
                MessageBox.Show(this,
                    "The browser process exited. Restart STI eLMS.",
                    "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Error);
                break;
            default:
                // GPU/utility/helper processes are usually recovered by
                // WebView2 itself; log instead of blocking the user with a
                // modal box for something they cannot act on.
                DebugLog.W($"browser component failed ({e.ProcessFailedKind}) - WebView2 will try to recover");
                break;
        }
    }

    // Interceptor: data-saver image stub (204) + offline/cache-first serving.
    private void OnWebResourceRequested(object? sender, CoreWebView2WebResourceRequestedEventArgs e)
    {
        try
        {
            if (!string.Equals(e.Request.Method, "GET", StringComparison.OrdinalIgnoreCase))
            {
                return;
            }
            // Every response below is built from the environment; it exists
            // once the WebView is up, which is the only time this event fires.
            CoreWebView2Environment? environment = _environment;
            if (environment == null)
            {
                return;
            }
            // TODO(F31): the store lookups below run on the UI thread; using
            // e.GetDeferral() would let them run on a worker instead.
            string url = e.Request.Uri;
            if (AppSettings.DataSaver
                && e.ResourceContext == CoreWebView2WebResourceContext.Image
                && !OfflineStore.Instance.Has(url))
            {
                e.Response = environment.CreateWebResourceResponse(null, 204, "No Content", "");
                return;
            }
            if (AppSettings.CacheFirst || !SiteCrawler.HasInternet())
            {
                var cached = OfflineStore.Instance.Open(url);
                if (cached != null)
                {
                    try
                    {
                        e.Response = environment.CreateWebResourceResponse(
                            cached.Value.Stream, 200, "OK",
                            "Content-Type: " + cached.Value.Mime + "\r\n");
                    }
                    catch (Exception)
                    {
                        // The response was rejected - don't leak the open file.
                        cached.Value.Stream.Dispose();
                        throw;
                    }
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
        if (IsInternal(e.Uri))
        {
            return;
        }
        if (ConsumeOpenInside(e.Uri))
        {
            // The user explicitly chose "Open inside the app" for this URL.
            return;
        }
        e.Cancel = true;
        OpenExternal(e.Uri);
    }

    /// <summary>
    /// Loads an external URL in the app's own WebView - only after the user
    /// chose it in the "could not open" dialog. The one-shot allowance lets
    /// that exact navigation through OnNavigationStarting instead of
    /// bouncing it back to OpenExternal.
    /// </summary>
    private void NavigateInside(string url)
    {
        CoreWebView2? core = _webView.CoreWebView2;
        if (core == null)
        {
            return;
        }
        _openInsideUrl = url;
        core.Navigate(url);
    }

    /// <summary>Consumes the one-shot in-app allowance set by NavigateInside.</summary>
    private bool ConsumeOpenInside(string url)
    {
        if (_openInsideUrl == null)
        {
            return false;
        }
        bool match = string.Equals(_openInsideUrl, url, StringComparison.OrdinalIgnoreCase);
        // One-shot either way: it never becomes a standing exception that
        // would silently pull later external links into the app.
        _openInsideUrl = null;
        return match;
    }

    private async void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        try
        {
            await HandleNavigationCompletedAsync(e);
        }
        catch (Exception ex)
        {
            DebugLog.W("navigation completed handler error: " + ex.Message);
        }
    }

    // Post-load: offline panel, theme, logout/account-switch detection, auto-crawl.
    private async System.Threading.Tasks.Task HandleNavigationCompletedAsync(CoreWebView2NavigationCompletedEventArgs e)
    {
        // A canceled navigation (redirect, stop, a newer navigation) is not
        // an offline error - never cover the page with the offline panel.
        _offlinePanel.Visible = !e.IsSuccess
            && e.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled;
        if (_offlinePanel.Visible)
        {
            _offlinePanel.BringToFront();
        }

        // A canceled navigation (redirect, stop, newer navigation) is not a
        // finished page: probing it would flash the old page's theme.
        if (e.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled)
        {
            await UpdateWindowThemeAsync();
        }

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
            // Another account on this install?
            string result = await _webView.CoreWebView2.ExecuteScriptAsync(
                "(function(){var m=document.documentElement.innerHTML.match(/\\/user\\/(?:show|information|enrolled|completed)\\/(\\d+)/);return m?m[1]:''})()");
            string id = (result ?? "").Trim('"');
            if (id.Length > 0)
            {
                string last = AppSettings.GetString("last_user_id", "");
                if (last != id)
                {
                    if (last.Length > 0)
                    {
                        // Account switch. The user explicitly chose "override
                        // instead of delete": the old account's entries drop to the
                        // lowest keep priority and are evicted as the new account
                        // caches. Trade-off: those pages stay on disk (and in the
                        // offline index) until evicted, so they are still readable
                        // by anyone with file access - but the WebView2 disk cache
                        // is cleared here so the old account's pages are not served
                        // from the browser cache in the meantime.
                        OfflineStore.Instance.DemoteAll(-1);
                        await _webView.CoreWebView2.Profile.ClearBrowsingDataAsync(
                            CoreWebView2BrowsingDataKinds.DiskCache);
                        DebugLog.W("new account - old cached pages demoted, browser disk cache cleared");
                    }
                    // Only on a real change: every dashboard visit would
                    // otherwise rewrite settings.conf.
                    AppSettings.SetString("last_user_id", id);
                }
            }
        }

        if (!_autoCrawlStarted && url != null && url.Contains("user_dashboard")
            && AppSettings.AutoCrawl)
        {
            _autoCrawlStarted = true;
            StartCrawl();
        }
    }

    private void StopCrawlForLogout()
    {
        _crawler?.Stop();
        Text = "STI eLMS";
        // A later login in this session may auto-crawl again.
        _autoCrawlStarted = false;
    }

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
            // Eviction deletes payload files and rewrites the index: disk work
            // that must not freeze the window while it runs.
            _ = System.Threading.Tasks.Task.Run(() =>
            {
                try
                {
                    OfflineStore.Instance.ApplyLimit();
                }
                catch (Exception ex)
                {
                    DebugLog.E("apply cache limit failed: " + ex.Message);
                }
            });
        }
    }

    private static string FormatMb(int mb) =>
        mb >= 1000
            ? (mb / 1000.0).ToString("0.0", CultureInfo.InvariantCulture) + " GB"
            : mb + " MB";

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
        // Monospace font owned here: controls do not dispose the Fonts they
        // are given, so the dialog would leak one GDI handle per open.
        using var logFont = new Font("Consolas", 9);
        var box = new TextBox
        {
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Both,
            Dock = DockStyle.Fill,
            Font = logFont,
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
        var copy = new Button { Text = "Copy", Width = 90 };
        copy.Click += (_, _) =>
        {
            try
            {
                Clipboard.SetText(box.Text);
            }
            catch (Exception ex)
            {
                // Another app can hold the clipboard open; don't crash over it.
                DebugLog.W("clipboard copy failed: " + ex.Message);
            }
        };
        var save = new Button { Text = "Save...", Width = 90 };
        save.Click += (_, _) =>
        {
            using var saveDialog = new SaveFileDialog
            {
                FileName = "debug-log.txt",
                Filter = "Text files (*.txt)|*.txt|All files (*.*)|*.*"
            };
            if (saveDialog.ShowDialog(dialog) != DialogResult.OK)
            {
                return;
            }
            try
            {
                File.WriteAllText(saveDialog.FileName, box.Text);
            }
            catch (Exception ex)
            {
                // A locked or unwritable path must not take down the app.
                MessageBox.Show(dialog, "Could not save the log:\n\n" + ex.Message,
                    "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        };
        buttons.Controls.Add(close);
        buttons.Controls.Add(copy);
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
        try
        {
            // Deleting thousands of payload files on the UI thread froze the
            // window for the whole wipe; Clear is self-contained under the
            // store's locks, so it can run on a worker.
            await System.Threading.Tasks.Task.Run(() => OfflineStore.Instance.Clear());
            // The window can close while the wipe runs; touching the disposed
            // WebView (or showing a box on a disposed owner) would throw.
            if (IsDisposed)
            {
                return;
            }
            if (_webView.CoreWebView2 != null)
            {
                await _webView.CoreWebView2.Profile.ClearBrowsingDataAsync(
                    CoreWebView2BrowsingDataKinds.DiskCache);
                if (IsDisposed)
                {
                    return;
                }
                _webView.CoreWebView2.Reload();
            }
        }
        catch (Exception ex)
        {
            DebugLog.E("clear cache failed: " + ex);
            if (!IsDisposed)
            {
                MessageBox.Show(this, "Could not clear the cache:\n\n" + ex.Message,
                    "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }
    }

    // ------------------------------------------------------------- offline

    private void BuildOfflinePanel()
    {
        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 4,
            BackColor = Color.White
        };
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 40));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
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

        // Message and button each get their own row: sharing one cell made
        // them overlap.
        layout.Controls.Add(new Panel(), 0, 0);
        layout.Controls.Add(message, 0, 1);
        layout.Controls.Add(retry, 0, 2);
        _offlinePanel.Controls.Add(layout);
    }

    protected override async void OnResize(EventArgs e)
    {
        base.OnResize(e);
        // While minimized or hidden the WebView is suspended and probes would
        // only fail (or wake it); the timer resumes with the window.
        UpdateThemeTimer();
        if (_webView.CoreWebView2 is null)
        {
            return;
        }
        try
        {
            if (WindowState == FormWindowState.Minimized)
            {
                // Freeze the browser process while hidden: no CPU, low memory.
                bool suspended = await _webView.CoreWebView2.TrySuspendAsync();
                // The window can be restored while the suspend is still in
                // flight (the Resume below then hits a not-yet-suspended view):
                // resume again so the page is not frozen while visible.
                if (suspended && WindowState != FormWindowState.Minimized)
                {
                    _webView.CoreWebView2.Resume();
                }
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
        catch (Exception ex)
        {
            DebugLog.W("resize handler error: " + ex.Message);
        }
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        // Hidden in the tray: nothing to poll, and the WebView may be suspended.
        UpdateThemeTimer();
    }

    /// <summary>Runs the theme probe only while the window is really on screen.</summary>
    private void UpdateThemeTimer()
    {
        if (IsDisposed)
        {
            return;
        }
        if (Visible && WindowState != FormWindowState.Minimized)
        {
            _themeTimer.Start();
        }
        else
        {
            _themeTimer.Stop();
        }
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        // A running crawl keeps the app alive in the tray instead of quitting;
        // without one, closing the window quits as before.
        if (e.CloseReason == CloseReason.UserClosing && !_exitRequested
            && _crawler?.IsRunning == true)
        {
            e.Cancel = true;
            ShowTrayIcon();
            Hide();
        }
        base.OnFormClosing(e);
    }

    private readonly Dictionary<ToolStripMenuItem, int> _trayCommands = new();

    private void ShowTrayIcon()
    {
        if (_trayIcon != null)
        {
            _trayIcon.Visible = true;
            return;
        }
        _trayMenu = new ContextMenuStrip();
        _trayMenu.Items.Add("Show window", null, (_, _) => RestoreFromTray());
        AddTrayCommand("Refresh", SysRefresh);
        AddTrayCommand("GitHub releases...", SysGitHubReleases);
        _trayMenu.Items.Add(new ToolStripSeparator());

        AddTrayCommand("Cache site", SysCacheSite);
        AddTrayCommand("Stop caching", SysStopCaching);
        _trayMenu.Items.Add(new ToolStripSeparator());
        AddTrayCommand("Cache-first mode", SysCacheFirst);
        AddTrayCommand("Data saver", SysDataSaver);
        AddTrayCommand("Auto-crawl", SysAutoCrawl);
        AddTrayCommand("Wi-Fi Cache only", SysWifiOnly);

        var cacheMenu = new ToolStripMenuItem("What to cache");
        for (int i = 0; i < CacheItems.Length; i++)
        {
            var item = new ToolStripMenuItem(CacheItems[i].Label);
            int command = SysCacheItemBase + i * 16;
            item.Click += (_, _) => HandleSystemMenuCommand(command);
            _trayCommands[item] = command;
            cacheMenu.DropDownItems.Add(item);
        }
        _trayMenu.Items.Add(cacheMenu);

        AddTrayCommand("Cache limit...", SysCacheLimit);
        AddTrayCommand("Clear cache", SysClearCache);
        _trayMenu.Items.Add(new ToolStripSeparator());
        AddTrayCommand("Debug logging", SysDebugLogging);
        AddTrayCommand("Debug log...", SysDebugLogDialog);
        _trayMenu.Items.Add(new ToolStripSeparator());
        _trayMenu.Items.Add("Exit", null, (_, _) =>
        {
            _exitRequested = true;
            // After the click handler unwinds: the menu is disposed by exit.
            BeginInvoke(Close);
        });
        _trayMenu.Opening += (_, _) => SyncTrayMenuChecks();

        _trayIcon = new NotifyIcon
        {
            Icon = Icon ?? SystemIcons.Application,
            Text = "STI eLMS",
            Visible = true,
            ContextMenuStrip = _trayMenu
        };
        _trayIcon.DoubleClick += (_, _) => RestoreFromTray();
    }

    private void AddTrayCommand(string text, int command)
    {
        var item = new ToolStripMenuItem(text);
        item.Click += (_, _) => HandleSystemMenuCommand(command);
        _trayCommands[item] = command;
        _trayMenu!.Items.Add(item);
    }

    /** Keeps tray checkmarks and enabled states in sync with the settings. */
    private void SyncTrayMenuChecks()
    {
        foreach (KeyValuePair<ToolStripMenuItem, int> pair in _trayCommands)
        {
            int command = pair.Value;
            pair.Key.Checked = command switch
            {
                SysCacheFirst => AppSettings.CacheFirst,
                SysDataSaver => AppSettings.DataSaver,
                SysWifiOnly => AppSettings.WifiOnly,
                SysAutoCrawl => AppSettings.AutoCrawl,
                SysDebugLogging => AppSettings.DebugEnabled,
                _ => IsCacheItemCommand(command) && IsCacheItemChecked(command)
            };
            if (command == SysStopCaching)
            {
                pair.Key.Enabled = _crawler?.IsRunning == true;
            }
        }
    }

    /// <summary>True for a "What to cache" command id (one per item, 16 apart).</summary>
    private static bool IsCacheItemCommand(int command) =>
        command >= SysCacheItemBase
        && command < SysCacheItemBase + CacheItems.Length * 16
        && (command - SysCacheItemBase) % 16 == 0;

    private static bool IsCacheItemChecked(int command)
    {
        string key = CacheItems[(command - SysCacheItemBase) / 16].Key;
        return AppSettings.GetBool(key, SiteCrawler.Config.DefaultFor(key));
    }

    private void RestoreFromTray()
    {
        Show();
        if (WindowState == FormWindowState.Minimized)
        {
            WindowState = FormWindowState.Normal;
        }
        Activate();
        // Kept allocated (disposed on close) so it can be shown again if the
        // window is closed to the tray another time.
        if (_trayIcon != null)
        {
            _trayIcon.Visible = false;
        }
    }

    private void OpenGitHubReleases()
    {
        try
        {
            Process.Start(new ProcessStartInfo(
                "https://github.com/Bobcatnesti/STI-eLMS/releases")
            {
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            DebugLog.W("could not open the GitHub releases page: " + ex.Message);
            MessageBox.Show(this, "Could not open the GitHub releases page.",
                "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
    }

    private void ShowUpdateNotification(GitHubReleaseInfo release)
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            try { BeginInvoke(() => ShowUpdateNotification(release)); }
            catch (InvalidOperationException) { }
            return;
        }

        if (_updateNoticeTimer != null)
        {
            _updateNoticeTimer.Stop();
            _updateNoticeTimer.Dispose();
            _updateNoticeTimer = null;
        }
        if (_updateNoticeIcon != null)
        {
            _updateNoticeIcon.Visible = false;
            _updateNoticeIcon.Dispose();
            _updateNoticeIcon = null;
        }

        _updateNoticeIcon = new NotifyIcon
        {
            Icon = Icon ?? SystemIcons.Information,
            Visible = true,
            BalloonTipTitle = "STI eLMS update available",
            BalloonTipText = release.Name + " (" + release.TagName + ") is ready on GitHub. Click to view release notes."
        };
        _updateNoticeIcon.BalloonTipClicked += (_, _) =>
        {
            try
            {
                Process.Start(new ProcessStartInfo(release.HtmlUrl)
                {
                    UseShellExecute = true
                });
            }
            catch (Exception ex)
            {
                DebugLog.W("could not open the update page: " + ex.Message);
            }
        };
        _updateNoticeIcon.ShowBalloonTip(10000);
        _updateNoticeTimer = new System.Windows.Forms.Timer { Interval = 30000 };
        _updateNoticeTimer.Tick += (_, _) =>
        {
            _updateNoticeTimer?.Stop();
            _updateNoticeTimer?.Dispose();
            _updateNoticeTimer = null;
            if (_updateNoticeIcon != null)
            {
                _updateNoticeIcon.Visible = false;
                _updateNoticeIcon.Dispose();
                _updateNoticeIcon = null;
            }
        };
        _updateNoticeTimer.Start();
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        _releaseUpdates?.Dispose();
        _updateNoticeTimer?.Stop();
        _updateNoticeTimer?.Dispose();
        _updateNoticeTimer = null;
        if (_updateNoticeIcon != null)
        {
            _updateNoticeIcon.Visible = false;
            _updateNoticeIcon.Dispose();
            _updateNoticeIcon = null;
        }
        _themeTimer.Stop();
        _themeTimer.Dispose();
        _crawler?.Stop();
        if (_trayIcon != null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            _trayIcon = null;
        }
        _trayMenu?.Dispose();
        _trayMenu = null;
        RemoveSystemMenuPopups();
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

    /// <summary>Opens a link outside the app, but only for known-safe schemes.</summary>
    private void OpenExternal(string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out Uri? uri)
            || uri.Scheme is not ("http" or "https" or "mailto"))
        {
            // Page content must not be able to launch arbitrary handlers
            // (file:, ms-msdt:, shell:...): only http/https/mailto are allowed.
            DebugLog.W("blocked external uri: " + url);
            return;
        }
        try
        {
            Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            // No handler for the scheme: offer to copy the link and, for web
            // links, a deliberate in-app fallback - never a silent redirect.
            DebugLog.W("external open failed: " + ex.Message);
            ShowExternalLinkFailed(uri);
        }
    }

    /// <summary>
    /// "No browser available" fallback for an external link: shows the URL
    /// with Copy link and, for http/https, Open inside the app. The in-app
    /// navigation only happens when the user picks that button.
    /// </summary>
    private void ShowExternalLinkFailed(Uri uri)
    {
        bool webLink = uri.Scheme is "http" or "https";
        using var dialog = new Form
        {
            Text = "STI eLMS",
            Width = 540,
            Height = 260,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false,
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        var message = new Label
        {
            AutoSize = false,
            Left = 20,
            Top = 18,
            Width = 485,
            Height = 36,
            Text = "No app on this PC can open this link:"
        };
        // Read-only text box instead of a label: long URLs wrap and can be
        // selected/scrolled, and nothing here is ever navigated by itself.
        var link = new TextBox
        {
            ReadOnly = true,
            Multiline = true,
            WordWrap = true,
            ScrollBars = ScrollBars.Vertical,
            Left = 20,
            Top = 58,
            Width = 485,
            Height = 54,
            Text = uri.AbsoluteUri
        };
        var buttons = new FlowLayoutPanel
        {
            Dock = DockStyle.Bottom,
            FlowDirection = FlowDirection.RightToLeft,
            Height = 44
        };
        bool openInsideChosen = false;
        var close = new Button { Text = "Close", DialogResult = DialogResult.Cancel, Width = 80 };
        buttons.Controls.Add(close);
        if (webLink && _webView.CoreWebView2 != null)
        {
            var openInside = new Button { Text = "Open inside the app", Width = 140 };
            openInside.Click += (_, _) =>
            {
                openInsideChosen = true;
                dialog.Close();
            };
            buttons.Controls.Add(openInside);
        }
        var copy = new Button { Text = "Copy link", Width = 90 };
        copy.Click += (_, _) =>
        {
            try
            {
                Clipboard.SetText(uri.AbsoluteUri);
                copy.Text = "Copied";
                copy.Enabled = false;
            }
            catch (Exception ex)
            {
                // Another app can hold the clipboard open; don't crash over it.
                DebugLog.W("clipboard copy failed: " + ex.Message);
            }
        };
        buttons.Controls.Add(copy);
        dialog.Controls.Add(message);
        dialog.Controls.Add(link);
        dialog.Controls.Add(buttons);
        dialog.CancelButton = close;
        dialog.ShowDialog(this);
        if (openInsideChosen)
        {
            NavigateInside(uri.AbsoluteUri);
        }
    }
}
