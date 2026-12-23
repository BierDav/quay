using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace Quay.Host.TestPort;

/// <summary>
/// The app's way to the network, if a test asks for it, so that it can be gone for a while without touching the TV's own: as a proxy for
/// what the library asks (HTTPS_PROXY), and under an address of its own for the film, which the TV's player opens by itself.
/// </summary>
internal sealed class TestNetwork : IDisposable
{
    private const int MaxHead = 64 * 1024;
    private static readonly string[] Asked = { "Range", "If-Range", "User-Agent", "Accept" };
    private static readonly string[] Answered = { "Accept-Ranges", "ETag" };
    private static readonly string[] AnsweredContent = { "Content-Type", "Content-Length", "Content-Range", "Last-Modified" };

    private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
    private readonly HttpClient _http = new(new SocketsHttpHandler { UseProxy = false, AllowAutoRedirect = true }) { Timeout = Timeout.InfiniteTimeSpan };
    private readonly string _secret = Guid.NewGuid().ToString("N"); // a page on the TV could ask too
    private readonly object _lock = new();
    private readonly List<string> _servers = new();
    private readonly HashSet<TcpClient> _open = new();
    private long _backAt; // Environment.TickCount64; in the past: the network is there
    private bool _refuses, _ended;
    private long _bytes;
    private int _tunnels, _film;

    public TestNetwork()
    {
        _listener.Start();
        new Thread(Accept) { IsBackground = true, Name = "test network" }.Start();
    }

    private string Address => $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}";

    /// <summary>For HTTPS_PROXY.</summary>
    public string Proxy => Address;

    /// <summary>The film's address, by way of here. Quay's playlists name everything relative to themselves, so the rest follows.</summary>
    public string Through(string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https")) return url;
        var server = uri.GetLeftPart(UriPartial.Authority);
        lock (_lock)
        {
            if (!_servers.Contains(server)) _servers.Add(server);
            return $"{Address}/{_secret}/{_servers.IndexOf(server)}{uri.PathAndQuery}";
        }
    }

    /// <param name="refuse">
    /// Every connection ends and new ones are refused, as without a route. Otherwise nothing arrives any more and nobody says so, as behind
    /// a router that lost its line; what was on its way arrives afterwards.
    /// </param>
    public void Cut(TimeSpan time, bool refuse)
    {
        lock (_lock)
        {
            Interlocked.Exchange(ref _backAt, Environment.TickCount64 + (long)time.TotalMilliseconds);
            _refuses = refuse;
            Monitor.PulseAll(_lock);
            if (!refuse) return;
            foreach (var client in _open) client.Close();
            _open.Clear();
        }
    }

    public long CutMsLeft => Math.Max(0, Interlocked.Read(ref _backAt) - Environment.TickCount64);

    public object Report()
    {
        lock (_lock) return new { cutMsLeft = CutMsLeft, appConnections = _tunnels, filmRequests = _film, open = _open.Count, megabytes = Interlocked.Read(ref _bytes) >> 20 };
    }

    /// <summary>Returns when there is a network.</summary>
    private void Pass()
    {
        lock (_lock)
            while (!_ended && CutMsLeft is > 0 and var left)
            {
                if (_refuses) throw new IOException("the network is gone");
                Monitor.Wait(_lock, (int)Math.Min(left, 1_000));
            }
    }

    private void Accept()
    {
        while (true)
        {
            TcpClient client;
            try { client = _listener.AcceptTcpClient(); }
            catch (Exception e) when (e is SocketException or ObjectDisposedException or InvalidOperationException) { return; }
            new Thread(() => Serve(client)) { IsBackground = true, Name = "test connection" }.Start();
        }
    }

    private bool Keep(TcpClient client)
    {
        lock (_lock) return !_ended && !(_refuses && CutMsLeft > 0) && _open.Add(client);
    }

    private void Forget(TcpClient client)
    {
        lock (_lock) _open.Remove(client);
        client.Close();
    }

    private void Serve(TcpClient client)
    {
        try
        {
            if (!Keep(client)) return;
            client.NoDelay = true;
            var stream = client.GetStream();
            if (Head(stream) is not { } head) return;
            var first = head[0].Split(' ');
            if (first.Length != 3) return;
            Pass();
            if (first[0] == "CONNECT") Tunnel(client, stream, first[1]);
            else if (first[0] is "GET" or "HEAD") Film(stream, first[0], first[1], head);
            else Say(stream, "405 Method Not Allowed");
        }
        catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or HttpRequestException or OperationCanceledException or InvalidOperationException) { } // the connection ends, as on a bad line
        finally { Forget(client); }
    }

    private static List<string>? Head(Stream stream)
    {
        var bytes = new List<byte>();
        while (bytes.Count < MaxHead)
        {
            // One by one: what follows the head belongs to the tunnel.
            var next = stream.ReadByte();
            if (next < 0) return null;
            bytes.Add((byte)next);
            if (next == '\n' && bytes.Count > 3 && bytes[^2] == '\r' && bytes[^3] == '\n')
                return Encoding.ASCII.GetString(bytes.ToArray()).TrimEnd().Split("\r\n").ToList();
        }
        return null;
    }

    private static void Say(Stream stream, string status) => stream.Write(Encoding.ASCII.GetBytes($"HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"));

    private void Tunnel(TcpClient client, Stream stream, string to)
    {
        var colon = to.LastIndexOf(':');
        using var server = new TcpClient { NoDelay = true };
        try { server.Connect(to[..colon].Trim('[', ']'), int.Parse(to[(colon + 1)..])); }
        catch (Exception e) when (e is SocketException or FormatException or ArgumentException)
        {
            Say(stream, "502 Bad Gateway");
            return;
        }
        if (!Keep(server)) return;
        try
        {
            Interlocked.Increment(ref _tunnels);
            var far = server.GetStream();
            stream.Write(Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection established\r\n\r\n"));
            var up = new Thread(() =>
            {
                try
                {
                    Copy(stream, far);
                    server.Client.Shutdown(SocketShutdown.Send);
                }
                catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or InvalidOperationException) { server.Close(); }
            }) { IsBackground = true, Name = "test connection, up" };
            up.Start();
            Copy(far, stream);
            client.Client.Shutdown(SocketShutdown.Send);
            up.Join();
        }
        finally { Forget(server); }
    }

    private void Film(Stream stream, string method, string path, List<string> head)
    {
        var parts = path.Split('/', 4); // "", secret, server, the rest
        string? server = null;
        lock (_lock)
            if (parts.Length == 4 && parts[1] == _secret && int.TryParse(parts[2], out var number) && number >= 0 && number < _servers.Count) server = _servers[number];
        if (server == null)
        {
            Say(stream, "404 Not Found");
            return;
        }
        Interlocked.Increment(ref _film);
        using var request = new HttpRequestMessage(new HttpMethod(method), $"{server}/{parts[3]}");
        foreach (var line in head.Skip(1))
        {
            var colon = line.IndexOf(':');
            if (colon > 0 && Asked.Contains(line[..colon], StringComparer.OrdinalIgnoreCase)) request.Headers.TryAddWithoutValidation(line[..colon], line[(colon + 1)..].Trim());
        }
        using var answer = _http.Send(request, HttpCompletionOption.ResponseHeadersRead);
        var said = new StringBuilder($"HTTP/1.1 {(int)answer.StatusCode} {answer.ReasonPhrase}\r\n");
        foreach (var (name, values) in answer.Headers.Where(h => Answered.Contains(h.Key)).Concat(answer.Content.Headers.Where(h => AnsweredContent.Contains(h.Key))))
            said.Append($"{name}: {string.Join(", ", values)}\r\n");
        Pass();
        stream.Write(Encoding.ASCII.GetBytes(said.Append("Connection: close\r\n\r\n").ToString()));
        if (method != "HEAD") Copy(answer.Content.ReadAsStream(), stream);
    }

    private void Copy(Stream from, Stream to)
    {
        var buffer = new byte[64 * 1024];
        int count;
        while ((count = from.Read(buffer, 0, buffer.Length)) > 0)
        {
            Pass();
            to.Write(buffer, 0, count);
            Interlocked.Add(ref _bytes, count);
        }
    }

    public void Dispose()
    {
        _listener.Stop();
        lock (_lock)
        {
            _ended = true;
            Monitor.PulseAll(_lock);
            foreach (var client in _open) client.Close();
            _open.Clear();
        }
        _http.Dispose();
    }
}
