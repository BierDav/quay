using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;

namespace Quay.FakeSync;

/// <summary>
/// Speaks the PowerSync service's protocol: POST /sync/stream, whose answer goes on with a line of JSON for everything that
/// changes, and GET /write-checkpoint2.json. Rows live in buckets with a log of operations and real checksums, which the core
/// extension checks. A client that comes back only gets what it lacks. Tokens are "user" or "user-anything"; a user has the
/// bucket "library" and their own, "profile:user".
/// </summary>
public sealed class FakeSync : IDisposable
{
    sealed record Operation(long Id, bool Put, string Table, string Row, string Data, uint Checksum);

    sealed class Stream(HttpListenerContext context, string token)
    {
        public readonly HttpListenerContext Context = context;
        public readonly string Token = token;
        public readonly SemaphoreSlim Changed = new(1);
        public readonly Queue<string> Lines = new();
        public string Client;
        public volatile bool End;
    }

    readonly HttpListener listener = new();
    readonly CancellationTokenSource stop = new();
    readonly object gate = new();
    readonly SortedDictionary<string, List<Operation>> buckets = new(StringComparer.Ordinal);
    readonly HashSet<string> expired = [];
    readonly Dictionary<string, long> writeCheckpoints = [];
    readonly List<Stream> streams = [];
    readonly List<JsonObject> streamRequests = [];
    readonly List<string> authorizations = [];
    long lastOperation, sentOperations, sentBytes, writeCheckpointRequests;

    public string Url { get; }

    readonly Network network;

    /// <summary>Open connections are reset and new ones refused.</summary>
    public bool Offline { set { if (value) network.Down(); else network.Up(); } }

    /// <summary>Connections stay open, but nothing arrives any more.</summary>
    public bool Silent { set => network.Silent = value; }

    public FakeSync()
    {
        var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        var port = ((IPEndPoint)probe.LocalEndpoint).Port;
        probe.Stop();
        listener.Prefixes.Add($"http://127.0.0.1:{port}/");
        listener.Start();
        network = new Network(port);
        Url = $"http://127.0.0.1:{network.Port}";
        _ = Task.Run(Accept);
    }

    /// <summary>Adds or replaces a row; <paramref name="json"/> holds its columns.</summary>
    public void Put(string bucket, string table, string row, string json) => Add(bucket, true, table, row, json);

    public void Remove(string bucket, string table, string row) => Add(bucket, false, table, row, null);

    void Add(string bucket, bool put, string table, string row, string json)
    {
        lock (gate)
        {
            if (!buckets.TryGetValue(bucket, out var log)) buckets[bucket] = log = [];
            log.Add(new Operation(++lastOperation, put, table, row, json, 0x9E3779B9u * (uint)lastOperation));
        }
        Announce(null);
    }

    /// <summary>The token is refused from now on, and streams that use it end as the service ends them.</summary>
    public void Expire(string token)
    {
        lock (gate) expired.Add(token);
        foreach (var stream in Streams().Where(s => s.Token == token))
        {
            stream.End = true;
            Send(stream, """{"token_expires_in":0}""");
        }
    }

    /// <summary>Sends this line to every open stream, such as {"token_expires_in":30}.</summary>
    public void SendLine(string line) { foreach (var stream in Streams()) Send(stream, line); }

    /// <summary>Resets every open connection, as a restarted router does.</summary>
    public void DropStreams() => network.Reset();

    public int OpenStreams => Streams().Length;
    public int StreamCount { get { lock (gate) return streamRequests.Count; } }
    public long SentOperations => Interlocked.Read(ref sentOperations);
    public long SentBytes => Interlocked.Read(ref sentBytes);
    public long WriteCheckpoints => Interlocked.Read(ref writeCheckpointRequests);

    /// <summary>The tokens that asked for a stream, in order, refused ones included.</summary>
    public string Tokens { get { lock (gate) return string.Join(",", authorizations); } }

    /// <summary>A field of the latest stream's request, as JSON.</summary>
    public string LastRequest(string field) { lock (gate) return streamRequests[^1][field]?.ToJsonString(); }

    Stream[] Streams() { lock (gate) return streams.ToArray(); }

    static void Send(Stream stream, string line)
    {
        lock (stream.Lines) stream.Lines.Enqueue(line);
        stream.Changed.Release();
    }

    void Announce(string client)
    {
        foreach (var stream in Streams())
            if (client == null || stream.Client == client) stream.Changed.Release();
    }

    async Task Accept()
    {
        while (!stop.IsCancellationRequested)
        {
            HttpListenerContext context;
            try { context = await listener.GetContextAsync(); }
            catch (Exception) when (stop.IsCancellationRequested) { return; }
            _ = Task.Run(async () =>
            {
                try { await Handle(context); }
                catch (Exception) { try { context.Response.Abort(); } catch (Exception) { } } // The client has gone.
            });
        }
    }

    async Task Handle(HttpListenerContext context)
    {
        var request = context.Request;
        var body = await new StreamReader(request.InputStream, Encoding.UTF8).ReadToEndAsync();
        var token = request.Headers["Authorization"]?.Split(' ') is ["Token", var value] ? value : null;
        var path = request.Url!.AbsolutePath;
        bool refused;
        lock (gate)
        {
            refused = token == null || expired.Contains(token);
            if (path == "/sync/stream") authorizations.Add(token);
        }
        if (refused) { await Reply(context, 401, """{"error":{"code":"PSYNC_S2103","status":401}}"""); return; }

        switch (request.HttpMethod, path)
        {
            case ("GET", "/write-checkpoint2.json"):
                long checkpoint;
                var client = token.Split('-')[0] + "/" + request.QueryString["client_id"];
                Interlocked.Increment(ref writeCheckpointRequests);
                lock (gate) writeCheckpoints[client] = checkpoint = writeCheckpoints.GetValueOrDefault(client) + 1;
                await Reply(context, 200, $$$"""{"data":{"write_checkpoint":"{{{checkpoint}}}"}}""");
                Announce(client);
                break;
            case ("POST", "/sync/stream"):
                await Sync(new Stream(context, token), JsonNode.Parse(body)!.AsObject());
                break;
            default:
                await Reply(context, 404, "{}");
                break;
        }
    }

    /// TMP: what lies in the kernel: "hop: unread / unacknowledged"
    public string Kernel()
    {
        if (!System.IO.File.Exists("/proc/net/tcp")) return "no /proc";
        long unread = 0, unacked = 0, clientUnread = 0; var each = new List<string>();
        foreach (var line in System.IO.File.ReadAllLines("/proc/net/tcp").Skip(1).Concat(System.IO.File.ReadAllLines("/proc/net/tcp6").Skip(1)))
        {
            var f = line.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            int Port(string s) => Convert.ToInt32(s.Split(':')[1], 16);
            var service = int.Parse(listener.Prefixes.First().Split(':')[2].TrimEnd('/'));
            if (f[3] != "01") continue;
            var hop = Port(f[1]) == service || Port(f[2]) == service ? "service-proxy" : Port(f[1]) == network.Port || Port(f[2]) == network.Port ? "proxy-client" : null;
            if (hop == null) continue;
            var q = f[4].Split(':'); long tx = Convert.ToInt64(q[0], 16), rx = Convert.ToInt64(q[1], 16);
            unacked += tx; unread += rx;
            if (hop == "proxy-client" && Port(f[2]) == network.Port) clientUnread += rx;
            if (hop == "proxy-client" && Port(f[1]) == network.Port) clientUnread += tx;
            if (tx + rx > 0) each.Add($"{hop} unread {rx} unsent {tx}");
        }
        return $"READ BY CLIENT {Interlocked.Read(ref Network.ToClient) - clientUnread}, passed to its socket {Interlocked.Read(ref Network.ToClient)}, in kernel {unread + unacked} ({string.Join(", ", each)}), managed heap {GC.GetTotalMemory(false) / 1048576} MB";
    }
    static readonly bool Trace = Environment.GetEnvironmentVariable("TMP_TRACE") != null;
    static readonly int Late = int.Parse(Environment.GetEnvironmentVariable("TMP_LATE") ?? "0");
    async Task Sync(Stream stream, JsonObject request)
    {
        var user = stream.Token.Split('-')[0];
        stream.Client = user + "/" + (string)request["client_id"];
        string[] names = ["library", "profile:" + user];
        var has = names.ToDictionary(name => name, _ => 0L);
        foreach (var bucket in request["buckets"]?.AsArray() ?? [])
            if (has.ContainsKey((string)bucket["name"])) has[(string)bucket["name"]] = long.Parse((string)bucket["after"]);

        var response = stream.Context.Response;
        response.ContentType = "application/x-ndjson";
        response.SendChunked = true;
        lock (gate) { streamRequests.Add(request); streams.Add(stream); }
        try
        {
            async Task Line(JsonNode line)
            {
                var bytes = Encoding.UTF8.GetBytes(line.ToJsonString() + "\n");
                await response.OutputStream.WriteAsync(bytes, stop.Token);
                await response.OutputStream.FlushAsync(stop.Token);
                Interlocked.Add(ref sentBytes, bytes.Length);
                if (bytes.Length > 200000 || Trace) Console.WriteLine($"TMP line {bytes.Length} {Encoding.UTF8.GetString(bytes, 0, 24)}");
            }

            (long Operation, long? Written) announced = (-1, null);
            while (true)
            {
                // Without news, the service also sends how long the token is valid. Twice a second, to notice clients that leave.
                if (!await stream.Changed.WaitAsync(500, stop.Token)) await Line(new JsonObject { ["token_expires_in"] = 3600 });
                if (Late > 0) await Task.Delay(Late);
                while (true)
                {
                    string own;
                    lock (stream.Lines) if (!stream.Lines.TryDequeue(out own)) break;
                    await Line(JsonNode.Parse(own));
                }
                if (stream.End) break;

                (long Operation, long? Written) now;
                Dictionary<string, Operation[]> logs;
                lock (gate)
                {
                    now = (lastOperation, writeCheckpoints.TryGetValue(stream.Client, out var written) ? written : null);
                    logs = names.ToDictionary(name => name, name => buckets.GetValueOrDefault(name, []).ToArray());
                }
                if (now == announced) continue;
                var checksums = new JsonArray();
                foreach (var name in names)
                    checksums.Add(new JsonObject
                    {
                        ["bucket"] = name, ["priority"] = 3, ["count"] = logs[name].Length,
                        ["checksum"] = (int)logs[name].Aggregate(0u, (sum, o) => sum + o.Checksum),
                        ["subscriptions"] = new JsonArray(new JsonObject { ["default"] = 0 }),
                    });
                var checkpoint = new JsonObject { ["last_op_id"] = now.Operation.ToString() };
                if (now.Written != null) checkpoint["write_checkpoint"] = now.Written.ToString();
                var first = announced.Operation < 0;
                checkpoint[first ? "buckets" : "updated_buckets"] = checksums;
                if (first)
                    checkpoint["streams"] = new JsonArray(new JsonObject { ["name"] = "quay", ["is_default"] = true, ["errors"] = new JsonArray() });
                else
                    checkpoint["removed_buckets"] = new JsonArray();
                await Line(new JsonObject { [first ? "checkpoint" : "checkpoint_diff"] = checkpoint });
                announced = now;

                foreach (var name in names)
                foreach (var part in logs[name].Where(o => o.Id > has[name]).Chunk(100))
                {
                    var data = new JsonArray();
                    foreach (var operation in part)
                    {
                        var entry = new JsonObject
                        {
                            ["op_id"] = operation.Id.ToString(), ["op"] = operation.Put ? "PUT" : "REMOVE", ["checksum"] = operation.Checksum,
                            ["object_type"] = operation.Table, ["object_id"] = operation.Row,
                        };
                        if (operation.Put) entry["data"] = operation.Data;
                        data.Add(entry);
                    }
                    await Line(new JsonObject { ["data"] = new JsonObject
                    {
                        ["bucket"] = name, ["after"] = has[name].ToString(), ["next_after"] = part[^1].Id.ToString(), ["has_more"] = false, ["data"] = data,
                    } });
                    has[name] = part[^1].Id;
                    Interlocked.Add(ref sentOperations, part.Length);
                }
                await Line(new JsonObject { ["checkpoint_complete"] = new JsonObject { ["last_op_id"] = now.Operation.ToString() } });
            }
            response.Close();
        }
        finally { lock (gate) streams.Remove(stream); }
    }

    static async Task Reply(HttpListenerContext context, int status, string json)
    {
        var bytes = Encoding.UTF8.GetBytes(json);
        context.Response.StatusCode = status;
        context.Response.ContentType = "application/json";
        context.Response.ContentLength64 = bytes.Length;
        await context.Response.OutputStream.WriteAsync(bytes);
        context.Response.Close();
    }

    public void Dispose()
    {
        if (stop.IsCancellationRequested) return;
        stop.Cancel();
        network.Dispose();
        listener.Close();
    }
}
