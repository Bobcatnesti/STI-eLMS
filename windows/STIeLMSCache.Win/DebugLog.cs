using System;
using System.Collections.Generic;

namespace STIeLMSCache;

/// <summary>
/// In-app debug log: 300-line ring buffer shown by "Debug log".
/// Disabled by default; every write is a no-op until enabled.
/// </summary>
internal static class DebugLog
{
    private const int MaxLines = 300;
    private static readonly object Lock = new();
    private static readonly Queue<string> Lines = new();

    // volatile: set from the UI thread, read from crawler and worker threads.
    private static volatile bool _enabled;

    public static bool Enabled
    {
        get => _enabled;
        set
        {
            _enabled = value;
            if (!value)
            {
                // Off means off: drop what was collected so the dialog is empty.
                lock (Lock)
                {
                    Lines.Clear();
                }
            }
        }
    }

    public static void D(string message) => Add("D", message);
    public static void W(string message) => Add("W", message);
    public static void E(string message) => Add("E", message);

    private static void Add(string level, string message)
    {
        if (!Enabled)
        {
            return;
        }
        lock (Lock)
        {
            Lines.Enqueue($"{DateTime.Now:HH:mm:ss} {level} {message}");
            while (Lines.Count > MaxLines)
            {
                Lines.Dequeue();
            }
        }
        System.Diagnostics.Debug.WriteLine("[STIeLMS] " + message);
    }

    public static string Dump()
    {
        lock (Lock)
        {
            return string.Join(Environment.NewLine, Lines);
        }
    }
}
