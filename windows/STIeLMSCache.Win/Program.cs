using System;
using System.Windows.Forms;

namespace STIeLMSCache;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();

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

        Application.Run(new MainForm());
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
