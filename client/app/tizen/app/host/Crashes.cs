#nullable enable
using System;
using System.Globalization;
using System.IO;

namespace Quay.Host;

/// <summary>
/// Keeps what ended the host for the next start, when the library sends it (ReportQueue.kt). The library has a .NET of its own and
/// sees none of the host's exceptions.
/// </summary>
internal static class Crashes
{
    private static string? _folder;

    /// <param name="data">The app's data folder. The library makes "reports" in it only when the server wants reports.</param>
    public static void Watch(string data)
    {
        _folder = Path.Combine(data, "reports");
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            if (e.ExceptionObject is Exception x) Keep(x);
        };
    }

    /// <summary>The time, the type and the message, a line each, then the calls. Of several only the last stays.</summary>
    public static void Keep(Exception error)
    {
        try
        {
            if (!Directory.Exists(_folder)) return;
            var time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString(CultureInfo.InvariantCulture);
            var message = error.Message.Replace('\r', ' ').Replace('\n', ' ');
            File.WriteAllText(Path.Combine(_folder!, "host.crash"), $"{time}\n{error.GetType().Name}\n{message}\n{error.StackTrace}");
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { } // The app ends anyway.
    }
}
