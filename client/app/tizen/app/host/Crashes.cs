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
    private static string? _reports;

    /// <param name="data">The app's data folder. The library makes "reports" in it only when the server wants reports, and in that a folder
    /// for the Sentry project they go to.</param>
    public static void Watch(string data)
    {
        _reports = Path.Combine(data, "reports");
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
            if (!Directory.Exists(_reports)) return;
            // Another project's folder that couldn't be deleted: then nobody knows whose this would be.
            var projects = Directory.GetDirectories(_reports);
            if (projects.Length != 1) return;
            var time = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString(CultureInfo.InvariantCulture);
            var message = error.Message.Replace('\r', ' ').Replace('\n', ' ');
            var file = Path.Combine(projects[0], "host.crash");
            File.WriteAllText(file + ".new", $"{time}\n{error.GetType().Name}\n{message}\n{error.StackTrace}");
            File.Move(file + ".new", file, true);
        }
        catch (Exception) { } // Whatever it is, the error it is about counts, and the app ends anyway.
    }
}
