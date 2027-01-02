using System.Diagnostics;
using System.Reflection;

namespace STIeLMSSetup;

/// <summary>
/// Minimal setup exe: extracts the embedded MSI and hands it to msiexec.
/// Extra arguments are forwarded (e.g. /quiet for unattended installs).
/// </summary>
internal static class Program
{
    // Bootstrapper: extract embedded MSI to temp -> msiexec -> cleanup.
    [STAThread]
    private static int Main(string[] args)
    {
        // High DPI and visual styles for the message boxes; the manifest no
        // longer declares DPI awareness itself (WFAC010).
        ApplicationConfiguration.Initialize();

        // Random name: two setups running at once (or a leftover file from a
        // killed run) must not collide in the temp directory.
        string msiPath = Path.Combine(Path.GetTempPath(),
            Path.ChangeExtension(Path.GetRandomFileName(), ".msi"));
        try
        {
            using Stream? payload =
                Assembly.GetExecutingAssembly().GetManifestResourceStream("STIeLMS.msi");
            if (payload == null)
            {
                MessageBox.Show("Installer payload is missing.", "STI eLMS");
                return 1;
            }
            using (FileStream file = File.Create(msiPath))
            {
                payload.CopyTo(file);
            }

            var startInfo = new ProcessStartInfo("msiexec.exe") { UseShellExecute = false };
            startInfo.ArgumentList.Add("/i");
            startInfo.ArgumentList.Add(msiPath);
            // ArgumentList quotes each argument correctly; concatenating into
            // one string broke on paths or arguments containing spaces.
            foreach (string arg in args)
            {
                startInfo.ArgumentList.Add(arg);
            }
            using Process process = Process.Start(startInfo)!;
            // A wedged msiexec must not leave setup hanging forever.
            if (!process.WaitForExit((int)TimeSpan.FromMinutes(30).TotalMilliseconds))
            {
                MessageBox.Show("Installation timed out.", "STI eLMS");
                try
                {
                    process.Kill();
                }
                catch (Exception)
                {
                    // Best effort: the timeout report matters more.
                }
                return 1;
            }
            return process.ExitCode;
        }
        catch (Exception e)
        {
            MessageBox.Show("Installation failed: " + e.Message, "STI eLMS");
            return 1;
        }
        finally
        {
            try
            {
                File.Delete(msiPath);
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
