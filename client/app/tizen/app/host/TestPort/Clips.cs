using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace Quay.Host.TestPort;

/// <summary>
/// The clips in the TPK (app/clips), for the TV's player on this device: over HTTP, as it gets a film from Quay's server. On request the line
/// gets slow after a while, so that the player has to take the smaller picture, and fast again.
/// </summary>
internal sealed class Clips : IDisposable
{
    private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
    private readonly string _folder, _secret = Guid.NewGuid().ToString("N"); // a page on the TV could ask too
    private readonly object _lock = new();
    private readonly List<(string Rendition, int Segments)> _asked = new();
    private (long UntilMs, int KilobitsPerSecond)[] _line = Array.Empty<(long, int)>();
    private Stopwatch _clock = Stopwatch.StartNew();
    private double _freeAt; // when the line has carried what was sent so far

    public Clips(string folder)
    {
        _folder = folder;
        _listener.Start();
        new Thread(Accept) { IsBackground = true, Name = "test clips" }.Start();
    }

    /// <param name="line">how fast the line is until when, from the first request on; after the last one it has no limit</param>
    public string Open(string clip, params (long UntilMs, int KilobitsPerSecond)[] line)
    {
        if (!Regex.IsMatch(clip, "^[a-z0-9-]+$") || !File.Exists(Path.Combine(_folder, clip, "master.m3u8")))
            throw new CannotException($"no such clip; there are: {string.Join(", ", Names())}");
        lock (_lock)
        {
            _asked.Clear();
            (_line, _clock, _freeAt) = (line, Stopwatch.StartNew(), 0);
        }
        return $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}/{_secret}/{clip}/master.m3u8";
    }

    public IEnumerable<string> Names() =>
        Directory.Exists(_folder) ? Directory.GetDirectories(_folder).Select(d => Path.GetFileName(d)!).OrderBy(n => n, StringComparer.Ordinal) : Array.Empty<string>();

    /// <summary>Which picture the player asked for, in order: "fallback x2, main x14, fallback x5".</summary>
    public string Asked { get { lock (_lock) return string.Join(", ", _asked.Select(a => $"{a.Rendition} x{a.Segments}")); } }

    private void Accept()
    {
        while (true)
        {
            TcpClient client;
            try { client = _listener.AcceptTcpClient(); }
            catch (Exception e) when (e is SocketException or ObjectDisposedException or InvalidOperationException) { return; }
            new Thread(() =>
            {
                try { using (client) Serve(client.GetStream()); }
                catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or InvalidOperationException) { } // the player has enough
            }) { IsBackground = true, Name = "test clip" }.Start();
        }
    }

    private void Serve(Stream stream)
    {
        var reader = new StreamReader(stream, Encoding.ASCII);
        while (reader.ReadLine() is { Length: > 0 } first)
        {
            var range = "";
            while (reader.ReadLine() is { Length: > 0 } header)
                if (header.StartsWith("Range:", StringComparison.OrdinalIgnoreCase)) range = header[6..].Trim();
            var words = first.Split(' ');
            var match = Regex.Match(words.Length > 1 ? words[1].Split('?')[0] : "", @"^/([0-9a-f]+)/([a-z0-9-]+)/([a-z0-9-]+\.(m3u8|mp4|m4s))$");
            var file = match.Success ? Path.Combine(_folder, match.Groups[2].Value, match.Groups[3].Value) : "";
            if (match.Groups[1].Value != _secret || !File.Exists(file))
            {
                stream.Write(Encoding.ASCII.GetBytes("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"));
                continue;
            }
            using var content = File.OpenRead(file);
            var (from, to) = (0L, content.Length - 1);
            var part = Regex.Match(range, @"^bytes=(\d+)-(\d*)$");
            if (part.Success)
            {
                from = Math.Min(long.Parse(part.Groups[1].Value, CultureInfo.InvariantCulture), content.Length);
                if (part.Groups[2].Length > 0) to = Math.Min(to, long.Parse(part.Groups[2].Value, CultureInfo.InvariantCulture));
            }
            // As the server's (server/internal/api/playback.go).
            var type = match.Groups[4].Value switch { "m3u8" => "application/vnd.apple.mpegurl", "mp4" => "video/mp4", _ => "video/iso.segment" };
            stream.Write(Encoding.ASCII.GetBytes($"HTTP/1.1 {(part.Success ? "206 Partial Content" : "200 OK")}\r\nContent-Type: {type}\r\nAccept-Ranges: bytes\r\n"
                + (part.Success ? $"Content-Range: bytes {from}-{to}/{content.Length}\r\n" : "") + $"Content-Length: {to - from + 1}\r\n\r\n"));
            if (words[0] == "HEAD") continue;
            if (from == 0) Note(match.Groups[3].Value);
            content.Position = from;
            var buffer = new byte[8 * 1024];
            for (var left = to - from + 1; left > 0;)
            {
                var count = content.Read(buffer, 0, (int)Math.Min(buffer.Length, left));
                if (count == 0) return;
                Pace(count);
                stream.Write(buffer, 0, count);
                left -= count;
            }
        }
    }

    private void Note(string file)
    {
        var rendition = Regex.Match(file, @"^segment-(?:([a-z]+)-)?\d+\.m4s$");
        if (!rendition.Success) return;
        var name = rendition.Groups[1].Success ? rendition.Groups[1].Value : "main";
        lock (_lock)
        {
            if (_asked.Count > 0 && _asked[^1].Rendition == name) _asked[^1] = (name, _asked[^1].Segments + 1);
            else _asked.Add((name, 1));
        }
    }

    /// <summary>All connections share the line.</summary>
    private void Pace(int bytes)
    {
        double wait;
        lock (_lock)
        {
            var now = _clock.Elapsed.TotalMilliseconds;
            var speed = _line.FirstOrDefault(l => now < l.UntilMs).KilobitsPerSecond;
            if (speed == 0) return;
            _freeAt = Math.Max(_freeAt, now) + bytes * 8.0 / speed;
            wait = _freeAt - now;
        }
        if (wait > 1) Thread.Sleep((int)wait);
    }

    public void Dispose() => _listener.Stop();
}
