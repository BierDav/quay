using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace Quay.Host.TestPort;

internal sealed record Request(string Method, string Path, IReadOnlyDictionary<string, string> Query, string Body)
{
    public string? this[string name] => Query.TryGetValue(name, out var value) ? value : null;
    public int Int(string name, int otherwise) => int.TryParse(this[name], NumberStyles.Integer, CultureInfo.InvariantCulture, out var value) ? value : otherwise;
}

/// <param name="Info">goes into the header Quay-Info, on one line</param>
internal sealed record Answer(int Status, string Type, byte[] Body, string? Info = null)
{
    public static Answer Text(string text, int status = 200) => new(status, "text/plain; charset=utf-8", Encoding.UTF8.GetBytes(text + "\n"));
    public static Answer Json(string json) => new(200, "application/json", Encoding.UTF8.GetBytes(json + "\n"));
}

/// <summary>What the handler throws when it cannot do it; the text is the answer.</summary>
internal sealed class CannotException : Exception
{
    public CannotException(string message) : base(message) { }
}

/// <summary>
/// HTTP for the test port, on this device only. A web page on the TV could reach 127.0.0.1 too, so a request must have a header that
/// a page can only send after asking (which is refused), must not come from a page (Origin), and must name this device as its host,
/// not a page's own domain that points here.
/// </summary>
internal sealed class TestServer : IDisposable
{
    public const string Header = "X-Quay-Test";
    private const int MaxRequest = 1024 * 1024;
    private readonly TcpListener _listener;
    private readonly Func<Request, Answer> _handle;

    /// <param name="handle">called on a thread of its own for each request, so that one that hangs doesn't keep others waiting</param>
    public TestServer(int port, Func<Request, Answer> handle)
    {
        _handle = handle;
        _listener = new TcpListener(IPAddress.Loopback, port);
        _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _listener.Start();
        new Thread(Accept) { IsBackground = true, Name = "test port" }.Start();
    }

    public int Port => ((IPEndPoint)_listener.LocalEndpoint).Port;

    private void Accept()
    {
        while (true)
        {
            TcpClient client;
            try { client = _listener.AcceptTcpClient(); }
            catch (Exception e) when (e is SocketException or ObjectDisposedException or InvalidOperationException) { return; }
            new Thread(() => Serve(client)) { IsBackground = true, Name = "test request" }.Start();
        }
    }

    private void Serve(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.ReceiveTimeout = 10_000;
                client.SendTimeout = 120_000; // a picture, over a slow line
                var stream = client.GetStream();
                var answer = Read(stream);
                var head = new StringBuilder($"HTTP/1.1 {answer.Status} {(HttpStatusCode)answer.Status}\r\nContent-Type: {answer.Type}\r\nContent-Length: {answer.Body.Length}\r\n");
                if (answer.Info != null) head.Append($"Quay-Info: {answer.Info}\r\n");
                head.Append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
                stream.Write(Encoding.ASCII.GetBytes(head.ToString()));
                stream.Write(answer.Body);
            }
        }
        catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException) { } // the other side has gone
    }

    private Answer Read(Stream stream)
    {
        var bytes = new List<byte>();
        var buffer = new byte[4096];
        int end;
        while ((end = HeadEnd(bytes)) < 0)
        {
            var count = stream.Read(buffer, 0, buffer.Length);
            if (count == 0 || bytes.Count + count > MaxRequest) return Answer.Text("not a request", 400);
            bytes.AddRange(buffer.Take(count));
        }
        var lines = Encoding.ASCII.GetString(bytes.ToArray(), 0, end).Split("\r\n");
        var first = lines[0].Split(' ');
        if (first.Length != 3) return Answer.Text("not a request", 400);
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var line in lines.Skip(1))
        {
            var colon = line.IndexOf(':');
            if (colon > 0) headers[line[..colon].Trim()] = line[(colon + 1)..].Trim();
        }
        if (Refusal(headers) is { } why) return Answer.Text(why, 403);
        if (first[0] is not ("GET" or "POST")) return Answer.Text("only GET and POST", 405);

        var length = 0;
        if (headers.TryGetValue("Content-Length", out var l) && (!int.TryParse(l, NumberStyles.None, CultureInfo.InvariantCulture, out length) || length > MaxRequest))
            return Answer.Text("too long", 413);
        while (bytes.Count < end + 4 + length)
        {
            var count = stream.Read(buffer, 0, buffer.Length);
            if (count == 0) return Answer.Text("the body is not complete", 400);
            bytes.AddRange(buffer.Take(count));
        }
        var parts = first[1].Split('?', 2);
        var query = new Dictionary<string, string>();
        foreach (var pair in parts.Length > 1 ? parts[1].Split('&') : Array.Empty<string>())
        {
            var p = pair.Split('=', 2);
            query[Uri.UnescapeDataString(p[0])] = p.Length > 1 ? Uri.UnescapeDataString(p[1]) : "";
        }
        try { return _handle(new Request(first[0], parts[0], query, Encoding.UTF8.GetString(bytes.ToArray(), end + 4, length))); }
        catch (CannotException e) { return Answer.Text(e.Message, 503); }
        catch (Exception e) { return Answer.Text(e.ToString(), 500); }
    }

    private static string? Refusal(IReadOnlyDictionary<string, string> headers)
    {
        if (!headers.TryGetValue(Header, out var value) || value != "1") return $"needs the header {Header}: 1";
        if (headers.ContainsKey("Origin")) return "not for web pages";
        if (!headers.TryGetValue("Host", out var host) || host.Split(':')[0] is not ("127.0.0.1" or "localhost")) return "only for this device";
        return null;
    }

    private static int HeadEnd(List<byte> bytes)
    {
        for (var i = 3; i < bytes.Count; i++)
            if (bytes[i] == '\n' && bytes[i - 1] == '\r' && bytes[i - 2] == '\n' && bytes[i - 3] == '\r') return i - 3;
        return -1;
    }

    public void Dispose() => _listener.Stop();
}
