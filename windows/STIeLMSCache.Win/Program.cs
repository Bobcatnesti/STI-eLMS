using System;
using System.Threading;
using System.Windows.Forms;

namespace STIeLMSCache;

internal static class Program
{
    // Single-instance mutex + global exception handlers.
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();

        // One instance per session: both would write the same cache index with
        // per-process locks, and WebView2 locks the shared profile folder
        // anyway. A second launch just says so and exits.
        using var mutex = new Mutex(false, @"Local\STIeLMSCache.SingleInstance");
        bool owned;
        try
        {
            owned = mutex.WaitOne(0);
        }
        catch (AbandonedMutexException)
        {
            // The previous instance crashed without releasing it: we own it now.
            owned = true;
        }
        if (!owned)
        {
            MessageBox.Show(
                "STI eLMS is already running. Look for it in the taskbar or the notification area.",
                "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }

        // Catch anything that escapes the UI handlers or a background thread:
        // log it, tell the user, and keep the app alive where possible.
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) => ReportFatal(e.Exception, terminating: false);
        AppDomain.CurrentDomain.UnhandledException +=
            (_, e) => ReportFatal(e.ExceptionObject as Exception, terminating: true);
        System.Threading.Tasks.TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            DebugLog.W("unobserved task error: " + e.Exception?.GetBaseException().Message);
            e.SetObserved();
        };

        try
        {
            Application.Run(new MainForm());
        }
        finally
        {
            // Disposing the mutex while owning it would abandon it; release it
            // so the next launch takes it cleanly instead of through the
            // AbandonedMutexException path reserved for a crashed instance.
            if (owned)
            {
                mutex.ReleaseMutex();
            }
        }
    }

    private static void ReportFatal(Exception? error, bool terminating)
    {
        DebugLog.E($"unhandled (terminating={terminating}): {error}");
        try
        {
            MessageBox.Show(
                "STI eLMS hit an unexpected error:\n\n" + (error?.Message ?? "unknown error")
                + (terminating ? "\n\nThe app has to close." : ""),
                "STI eLMS", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        catch
        {
            // Nothing left to do if even the message box fails.
        }
    }
}
