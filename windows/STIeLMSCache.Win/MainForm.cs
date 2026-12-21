using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace STIeLMSCache;

/// <summary>
/// Desktop wrapper around https://elms.sti.edu/ with a persistent
/// Chromium profile (HTTP cache + login cookies) to keep data usage low.
/// </summary>
public sealed class MainForm : Form
{
    private const string HomeUrl = "https://elms.sti.edu/";

    private static readonly string[] InternalHostSuffixes =
    {
        "sti.edu", "neolms.com",
        "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
        "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net"
    };

    private readonly WebView2 _webView = new() { Dock = DockStyle.Fill };
    private readonly ToolStrip _toolStrip = new();
    private readonly Panel _offlinePanel = new() { Dock = DockStyle.Fill, Visible = false };
    private readonly ToolStripButton _backButton = new("Back");
    private readonly ToolStripButton _refreshButton = new("Refresh");

    public MainForm()
    {
        Text = "STI eLMS Cache";
        MinimumSize = new Size(420, 640);
        Size = new Size(900, 800);
        StartPosition = FormStartPosition.CenterScreen;
        DoubleBuffered = true;

        _backButton.Click += (_, _) =>
        {
            if (_webView.CoreWebView2?.CanGoBack == true)
            {
                _webView.CoreWebView2.GoBack();
            }
        };
        _refreshButton.Click += (_, _) =>
        {
            _offlinePanel.Visible = false;
            _webView.CoreWebView2?.Reload();
        };
        var openButton = new ToolStripButton("Open in browser");
        openButton.Click += (_, _) => OpenExternal(_webView.Source?.ToString() ?? HomeUrl);

        _toolStrip.Items.AddRange(new ToolStripItem[] { _backButton, _refreshButton, openButton });
        _toolStrip.GripStyle = ToolStripGripStyle.Hidden;

        Controls.Add(_webView);
        Controls.Add(_offlinePanel);
        Controls.Add(_toolStrip);

        KeyPreview = true;
        KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.BrowserBack || (e.Alt && e.KeyCode == Keys.Left))
            {
                _backButton.PerformClick();
            }
        };

        BuildOfflinePanel();
    }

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

    protected override async void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        await InitializeWebViewAsync();
    }

    private async Task InitializeWebViewAsync()
    {
        // Persistent profile: HTTP cache, cookies and local storage survive restarts.
        string userDataFolder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "STI eLMS Cache", "WebView2");
        Directory.CreateDirectory(userDataFolder);

        // 100 MB disk cache; the Chromium default is small for an LMS.
        // Optional test hook: STIELMS_DEBUG_PORT exposes the DevTools protocol.
        string browserArgs = "--disk-cache-size=104857600";
        if (Environment.GetEnvironmentVariable("STIELMS_DEBUG_PORT") is { Length: > 0 } debugPort)
        {
            browserArgs += $" --remote-debugging-port={debugPort}";
        }
        var options = new CoreWebView2EnvironmentOptions(additionalBrowserArguments: browserArgs);
        var environment = await CoreWebView2Environment.CreateAsync(null, userDataFolder, options);
        await _webView.EnsureCoreWebView2Async(environment);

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

        core.NewWindowRequested += (_, args) =>
        {
            args.Handled = true;
            if (IsInternal(args.Uri))
            {
                core.Navigate(args.Uri);
            }
            else
            {
                OpenExternal(args.Uri);
            }
        };

        core.NavigationStarting += (_, args) =>
        {
            if (!IsInternal(args.Uri))
            {
                args.Cancel = true;
                OpenExternal(args.Uri);
            }
        };

        core.NavigationCompleted += (_, args) =>
        {
            _offlinePanel.Visible = !args.IsSuccess;
            _backButton.Enabled = core.CanGoBack;
        };

        core.ProcessFailed += (_, args) =>
        {
            if (args.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
            {
                core.Reload();
            }
        };

        core.Navigate(HomeUrl);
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
        string host = uri.Host.ToLowerInvariant();
        foreach (string suffix in InternalHostSuffixes)
        {
            if (host == suffix || host.EndsWith("." + suffix, StringComparison.Ordinal))
            {
                return true;
            }
        }
        return false;
    }

    private static void OpenExternal(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch
        {
            MessageBox.Show("No app can open this link.", "STI eLMS Cache",
                MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }
}
