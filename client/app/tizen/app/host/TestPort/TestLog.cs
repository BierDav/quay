using System;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;

namespace Quay.Host.TestPort;

/// <summary>
/// The host's and the library's messages in a file of the app's own, this run's and the previous one's. What the process writes to
/// its standard error goes there too: that is where .NET says why it stops. Addresses are cut out when it is read.
/// </summary>
internal static class TestLog
{
    private static readonly object Gate = new();
    private static FileStream? _file;
    private static string? _path, _previous;

    /// <param name="wholeProcess">false in a test: its standard error stays where it is</param>
    public static void Open(string folder, bool wholeProcess = true)
    {
        lock (Gate)
        {
            _path = Path.Combine(folder, "test-port.log");
            _previous = Path.Combine(folder, "test-port.previous.log");
            _file?.Dispose();
            if (File.Exists(_path)) File.Move(_path, _previous, overwrite: true);
            _file = new FileStream(_path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite, 1); // no buffer: it must be there after a crash
            if (wholeProcess)
            {
                var fd = (int)_file.SafeFileHandle.DangerousGetHandle();
                fcntl(fd, 4 /* F_SETFL */, 0x400 /* O_APPEND */); // or .NET writes where it thinks the end is, over the others' lines
                dup2(fd, 1);
                dup2(fd, 2);
            }
        }
        Write('I', $"--- started {DateTime.UtcNow:yyyy-MM-dd HH:mm:ss} UTC, process {Environment.ProcessId}");
    }

    public static string? LastError { get; private set; }

    public static void Write(char level, string message)
    {
        var line = Encoding.UTF8.GetBytes($"{DateTime.UtcNow:HH:mm:ss.fff} {level} {message}\n");
        lock (Gate)
        {
            if (level == 'E') LastError = message;
            try { _file?.Write(line); }
            catch (IOException) { } // full: the app goes on without
        }
    }

    public static string Read(bool previous, int lines)
    {
        var path = previous ? _previous : _path;
        if (path == null || !File.Exists(path)) return previous ? "(no earlier run)" : "(no log)";
        using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
        file.Seek(-Math.Min(file.Length, 2_000_000), SeekOrigin.End);
        // Tizen's .NET and NUI tell of every garbage collection and wake-up.
        var all = new StreamReader(file).ReadToEnd().TrimEnd('\n').Split('\n').Where(l => !l.StartsWith("[GC_INFO]") && !l.StartsWith("trigger-event.cpp")).ToArray();
        return WithoutAddresses(string.Join('\n', all.TakeLast(lines)));
    }

    private static readonly Regex Addresses = new(@"\b[a-z][a-z0-9+.-]*://[^\s""'<>]+|\b\d{1,3}(\.\d{1,3}){3}\b(:\d+)?|[\w.+-]+@[\w-]+\.[\w.]+|\((?:[\w-]+\.)+[a-z]{2,}:\d+\)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    public static string WithoutAddresses(string text) => Addresses.Replace(text, "<address>");

    [DllImport("libc.so.6")] private static extern int dup2(int from, int to);
    [DllImport("libc.so.6")] private static extern int fcntl(int file, int command, int argument);
}
