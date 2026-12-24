using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;

namespace Quay.FakeServer;

/// <summary>A stand-in for Sentry on 127.0.0.1: keeps the envelopes it gets, and refuses those that aren't well-formed.</summary>
public sealed class FakeSentry : IDisposable
{
    readonly HttpListener listener = new();
    readonly ConcurrentQueue<string> envelopes = new();
    int requests;

    /// <summary>What a request for envelopes gets; one with another status than 200 isn't kept.</summary>
    public int Status { get; set; } = 200;

    public string Dsn { get; }

    /// <summary>All requests, also refused ones.</summary>
    public int Requests => Volatile.Read(ref requests);

    /// <summary>What was wrong with a request, or null.</summary>
    public string Problem { get; private set; }

    public FakeSentry()
    {
        var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        var port = ((IPEndPoint)probe.LocalEndpoint).Port;
        probe.Stop();
        Dsn = $"http://key@127.0.0.1:{port}/7";
        listener.Prefixes.Add($"http://127.0.0.1:{port}/");
        listener.Start();
        _ = Task.Run(Accept);
    }

    /// <summary>The contents of all items of <paramref name="type"/>, a JSON object each.</summary>
    public string[] Items(string type) => envelopes.Select(e => e.Split('\n')).Where(e => (string)JsonNode.Parse(e[1])!["type"] == type).Select(e => e[2]).ToArray();

    /// <summary>Everything that arrived, to look for what must not be in it.</summary>
    public string All => string.Join("\n", envelopes);

    /// <summary>As the TV host does when an error ends it (Crashes.cs).</summary>
    public static void CrashHost(string data)
    {
        Host.Crashes.Watch(data);
        try { throw new InvalidOperationException("no window\nhere"); }
        catch (InvalidOperationException e) { Host.Crashes.Keep(e); }
    }

    async Task Accept()
    {
        while (listener.IsListening)
        {
            HttpListenerContext context;
            try { context = await listener.GetContextAsync(); }
            catch (Exception) when (!listener.IsListening) { return; }
            var body = await new StreamReader(context.Request.InputStream, Encoding.UTF8).ReadToEndAsync();
            var status = Status;
            if (status == 200)
            {
                Problem ??= Check(context.Request, body);
                envelopes.Enqueue(body);
            }
            // Last: whoever sees a new number finds the envelope too.
            Interlocked.Increment(ref requests);
            context.Response.StatusCode = status;
            context.Response.Close();
        }
    }

    static string Check(HttpListenerRequest request, string body)
    {
        if (request.HttpMethod != "POST" || request.Url!.AbsolutePath != "/api/7/envelope/") return $"{request.HttpMethod} {request.Url!.AbsolutePath}";
        if (request.ContentType != "application/x-sentry-envelope") return "Content-Type: " + request.ContentType;
        var auth = request.Headers["X-Sentry-Auth"];
        if (auth?.StartsWith("Sentry sentry_version=7, sentry_client=") != true || !auth.EndsWith("sentry_key=key")) return "X-Sentry-Auth: " + auth;
        try
        {
            var lines = body.Split('\n');
            if (lines.Length != 4 || lines[3] != "") return $"{lines.Length} lines";
            foreach (var line in lines[..3]) JsonNode.Parse(line)!.AsObject();
            return null;
        }
        catch (Exception e) { return e.Message; }
    }

    public void Dispose() => listener.Close();
}
