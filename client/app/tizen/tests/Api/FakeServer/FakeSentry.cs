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
            var lines = body.Split('\n');
            if (lines.Length != 4 || lines[3] != "") return $"{lines.Length} lines";
            foreach (var line in lines[..3]) JsonNode.Parse(line)!.AsObject();
            if (!DateTimeOffset.TryParse((string)JsonNode.Parse(lines[0])!["sent_at"], out _)) return "no sent_at: " + lines[0];
            return null;
        }
        catch (Exception e) { return e.Message; }
    }

    public void Dispose() => listener.Close();
}
