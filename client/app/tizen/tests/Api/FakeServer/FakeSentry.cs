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

    public int Port { get; }

    public string Dsn { get; }

    /// <summary>All requests, also refused ones.</summary>
    public int Requests => Volatile.Read(ref requests);

    /// <summary>What was wrong with a request, or null.</summary>
    public string Problem { get; private set; }

    /// <param name="port">Where it is; 0 for any free one.</param>
    public FakeSentry(int port)
    {
        if (port == 0)
        {
            var probe = new TcpListener(IPAddress.Loopback, 0);
            probe.Start();
            port = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
        }
        Port = port;
        Dsn = $"http://key@127.0.0.1:{port}/7";
        listener.Prefixes.Add($"http://127.0.0.1:{port}/");
        listener.Start();
        _ = Task.Run(Accept);
    }

    /// <summary>The contents of all items of <paramref name="type"/>: a JSON object each, or a replay's recording.</summary>
    public string[] Items(string type) => envelopes.SelectMany(Parse).Where(i => i.Type == type).Select(i => i.Content).ToArray();

    /// <summary>Everything but the replays' recordings.</summary>
    public string Reports => string.Join("\n", envelopes.SelectMany(Parse).Where(i => i.Type != "replay_recording").Select(i => i.Content));

    /// <summary>A picture of a replay, and when it was taken, in ms since 1970.</summary>
    public sealed record Picture(string Replay, int Segment, long Time, byte[] Webp);

    /// <summary>The pictures of all replays, as they came.</summary>
    public Picture[] Pictures() => envelopes.Select(Parse).Where(e => e[0].Type == "replay_event").SelectMany(e =>
    {
        var replay = JsonNode.Parse(e[0].Content)!;
        // The events of a page: one is the page with its first picture, the others put another picture into it.
        return JsonNode.Parse(e[1].Content.Split('\n')[1])!.AsArray().Select(event_ => (Time: (long)event_!["timestamp"], Match: PictureUrl.Match(event_.ToJsonString())))
            .Where(p => p.Match.Success)
            .Select(p => new Picture((string)replay["replay_id"], (int)replay["segment_id"], p.Time, Convert.FromBase64String(p.Match.Groups[1].Value.Replace("\\u002B", "+"))));
    }).ToArray();

    static readonly System.Text.RegularExpressions.Regex PictureUrl = new("data:image/webp;base64,([^\"]+)\"");

    /// <summary>The items of an envelope. One without a length ends with its line.</summary>
    static List<(string Type, string Content)> Parse(string envelope)
    {
        var items = new List<(string, string)>();
        var bytes = Encoding.UTF8.GetBytes(envelope);
        for (var at = Array.IndexOf(bytes, (byte)'\n') + 1; at < bytes.Length;)
        {
            var line = Array.IndexOf(bytes, (byte)'\n', at);
            var header = JsonNode.Parse(bytes.AsSpan(at, line - at))!;
            var end = header["length"] is { } length ? line + 1 + (int)length : Array.IndexOf(bytes, (byte)'\n', line + 1);
            if (bytes[end] != '\n') throw new FormatException("an item is longer than its length says");
            items.Add(((string)header["type"], Encoding.UTF8.GetString(bytes, line + 1, end - line - 1)));
            at = end + 1;
        }
        return items;
    }

    /// <summary>Everything that arrived, to look for what must not be in it.</summary>
    public string All => string.Join("\n", envelopes);

    /// <summary>As the TV host does when an error ends it (Crashes.cs).</summary>
    public static void CrashHost(string data)
    {
        Host.Crashes.Watch(data);
        try { throw new InvalidOperationException("no window\nhere"); }
        catch (InvalidOperationException e) { Host.Crashes.Keep(e); }
    }

    /// <summary>
    /// Runs this program again with <paramref name="arguments"/> until it ends, and returns whether it ended by itself with 0. What
    /// it prints is kept back: an unhandled error looks like a failed test.
    /// </summary>
    public static bool RunAgain(params string[] arguments)
    {
        var start = new System.Diagnostics.ProcessStartInfo(Environment.ProcessPath!) { RedirectStandardError = true, RedirectStandardOutput = true };
        // On the .NET runtime the process is "dotnet", with the program as its first argument.
        if (Path.GetFileNameWithoutExtension(start.FileName) == "dotnet") start.ArgumentList.Add(Environment.GetCommandLineArgs()[0]);
        foreach (var argument in arguments) start.ArgumentList.Add(argument);
        using var process = System.Diagnostics.Process.Start(start)!;
        process.OutputDataReceived += (_, _) => { };
        process.ErrorDataReceived += (_, _) => { };
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();
        process.WaitForExit();
        return process.ExitCode == 0;
    }

    /// <summary>Hears of what nothing catches as the TV's library does (UnhandledErrors.cs), then ends this process by such an error.</summary>
    public static void EndByError(Action<Exception> report)
    {
        Library.UnhandledErrors.To(report);
        var thread = new Thread(() => throw new InvalidOperationException("nobody catches this"));
        thread.Start();
        thread.Join();
        Thread.Sleep(Timeout.Infinite); // The process ends meanwhile.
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
            var header = body.Split('\n')[0];
            if (!DateTimeOffset.TryParse((string)JsonNode.Parse(header)!["sent_at"], out _)) return "no sent_at: " + header;
            var items = Parse(body);
            JsonNode.Parse(items[0].Content)!.AsObject();
            if (items.Count == 1) return items[0].Type == "replay_event" ? "a replay without its recording" : null;
            return items.Select(i => i.Type).SequenceEqual(["replay_event", "replay_recording"]) ? CheckReplay(items[0].Content, items[1].Content) : "items: " + string.Join(", ", items.Select(i => i.Type));
        }
        catch (Exception e) { return e.Message; }
    }

    /// <summary>What Sentry needs to play it: https://develop.sentry.dev/sdk/telemetry/replays/</summary>
    static string CheckReplay(string content, string recording)
    {
        var replay = JsonNode.Parse(content)!;
        if ((string)replay["type"] != "replay_event" || (string)replay["replay_type"] != "session") return "types: " + content;
        if (!Guid.TryParseExact((string)replay["replay_id"], "N", out _)) return "replay_id: " + content;
        if ((double)replay["replay_start_timestamp"]! > (double)replay["timestamp"]!) return "it ends before it starts: " + content;
        var lines = recording.Split('\n');
        if (lines.Length != 2 || (int)JsonNode.Parse(lines[0])!["segment_id"] != (int)replay["segment_id"]) return "the recording starts with " + lines[0];
        return JsonNode.Parse(lines[1])!.AsArray().Count > 0 ? null : "an empty recording";
    }

    public void Dispose() => listener.Close();
}
