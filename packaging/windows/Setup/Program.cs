using System.Diagnostics;
using System.Reflection;

namespace STIeLMSSetup;

/// <summary>
/// Minimal setup exe: extracts the embedded MSI and hands it to msiexec.
/// Extra arguments are forwarded (e.g. /quiet for unattended installs).
/// </summary>
internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        string msiPath = Path.Combine(Path.GetTempPath(), "STIeLMS-1.0.0.msi");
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

            string extraArgs = args.Length > 0 ? " " + string.Join(" ", args) : "";
            var startInfo = new ProcessStartInfo("msiexec.exe", $"/i \"{msiPath}\"{extraArgs}")
            {
                UseShellExecute = false
            };
            using Process process = Process.Start(startInfo)!;
            process.WaitForExit();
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
        }
    }
}
