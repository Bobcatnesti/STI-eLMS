namespace STIeLMSCache;

/// <summary>
/// The real AppSettings is the app's WinForms settings store; the check only
/// needs the cache limit, so it stands in with a plain settable value.
/// </summary>
internal static class AppSettings
{
    public static int CacheLimitMb { get; set; } = 500;
}
