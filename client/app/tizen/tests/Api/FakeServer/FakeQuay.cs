using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;

namespace Quay.FakeServer;

/// <summary>
/// Answers with the files in responses/ (named after the operation in api/openapi.yaml) and keeps every request, which
/// eng/check-contract.py compares with api/openapi.yaml. Sessions work as on the real server: a token is valid until it
/// expires, and the answer is then 401.
/// </summary>
public sealed class FakeQuay : IDisposable
{
    // Method, path and operation, and whether it works without a session.
    static readonly (string Method, string Path, string Operation, bool Public)[] Routes =
    [
        ("GET", "/livez", "getLivez", true),
        ("GET", "/v1/client-config", "getClientConfig", true),
        ("POST", "/v1/auth/pairings", "startPairing", true),
        ("POST", "/v1/auth/pairings/poll", "pollPairing", true),
        ("POST", "/v1/auth/token", "exchangeLoginCode", true),
        ("DELETE", "/v1/auth/session", "revokeSession", false),
        ("POST", "/v1/auth/sync-token", "issueSyncToken", false),
        ("GET", "/v1/me", "getMe", false),
        ("PUT", "/v1/me/settings", "putProfileSettings", false),
        ("GET", "/v1/home/hero", "listHomeHero", false),
        ("GET", "/v1/home/feed", "listHomeFeed", false),
        ("GET", "/v1/titles", "listTitles", false),
        ("GET", "/v1/titles/{titleId}", "getTitle", false),
        ("GET", "/v1/catalog/titles/{titleId}/ratings", "getTitleRatings", false),
        ("GET", "/v1/catalog/titles/{titleId}/recommendations", "listTitleRecommendations", false),
        ("GET", "/v1/catalog/titles/{titleId}/reviews", "listTitleReviews", false),
        ("GET", "/v1/catalog/titles/{titleId}/trailer", "getTitleTrailer", false),
        ("GET", "/v1/catalog/search", "searchCatalog", false),
        ("GET", "/v1/catalog/trending", "listTrendingCatalog", false),
        ("GET", "/v1/catalog/list", "listCatalogSource", false),
        ("POST", "/v1/catalog/import", "importTMDBTitle", false),
        ("POST", "/v1/videos/{videoId}/playback", "startPlayback", false),
        ("GET", "/v1/progress", "listProgress", false),
        ("PUT", "/v1/progress", "putProgress", false),
        ("POST", "/v1/sync/upload", "uploadSyncTransaction", false),
        ("PUT", "/v1/connect/devices/{deviceId}/playback", "reportConnectPlayback", false),
        ("POST", "/v1/connect/devices/{deviceId}/commands", "sendConnectCommand", false),
    ];

    readonly HttpListener listener = new();
    readonly string responses;
    readonly string recordFile;
    readonly CancellationTokenSource stop = new();
    readonly ConcurrentQueue<JsonObject> requests = new();
    readonly ConcurrentDictionary<string, string> sessions = new(); // The user of each token.
    readonly ConcurrentDictionary<string, (bool Autoplay, bool SkipTools)> settingsOf = new();
    readonly ConcurrentQueue<(string Operation, int Status)> failures = new();
    readonly ConcurrentQueue<string> pollAnswers = new();
    readonly ConcurrentDictionary<WebSocket, string> sockets = new();
    int polls, sessionCount, syncTokens;

    public string Url { get; }

    public volatile bool ProgressiveTrailer;
    public volatile bool RefuseTrailer;
    // A retry can begin while the test is still inspecting the error card. Keep the
    // fallback refused for that entire attempt, even if the test enables HLS meanwhile.
    volatile bool refusedPrimary;

    public FakeQuay(string responses, string recordFile)
    {
        this.responses = responses;
        this.recordFile = recordFile;
        var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        Url = $"http://127.0.0.1:{((IPEndPoint)probe.LocalEndpoint).Port}";
        probe.Stop();
        listener.Prefixes.Add(Url + "/");
        listener.Start();
        _ = Task.Run(Accept);
    }

    /// <summary>Every session so far ends: the next request with one of their tokens gets a 401.</summary>
    public void ExpireSessions() => sessions.Clear();

    /// <summary>The next request for <paramref name="operation"/> gets <paramref name="status"/>. Several calls line up.</summary>
    public void FailNext(string operation, int status) => failures.Enqueue((operation, status));

    /// <summary>Whether uploads get a 503, so that they stay in the app's queue. They count as "refusedUpload".</summary>
    public bool RefusesUploads { get; set; }

    /// <summary>
    /// What the next poll of a pairing says: "pending", "denied", "expired", "approved" or "approved-bob". Several calls line
    /// up. Without any, the first poll is pending and the second approved.
    /// </summary>
    public void AnswerNextPoll(string answer) => pollAnswers.Enqueue(answer);

    /// <summary>What a poll says when no <see cref="AnswerNextPoll"/> waits, instead of approving the second one.</summary>
    public string OtherPolls { get; set; }

    /// <summary>
    /// The sync service that belongs to this server: sync tokens are for it, "alice-1" or "bob-2", and what a user uploads goes into
    /// their bucket there. Without one, tokens are for a service that nobody can reach.
    /// </summary>
    public FakeSync.FakeSync Sync { get; set; }

    /// <summary>The address that sync tokens name instead of <see cref="Sync"/>'s own, such as one with HTTPS in front of it.</summary>
    public string SyncAddress { get; set; }

    /// <summary>The Sentry project for the TV app (<see cref="FakeSentry"/>); without one the server has none, as by default.</summary>
    public string SentryDsn { get; set; }

    /// <summary>Whether TVs are to send no replays. Only with <see cref="SentryDsn"/>.</summary>
    public bool NoReplays { get; set; }

    /// <summary>A PNG that every image under /images/ is, for tests that draw. Artwork is then named by its path, as TMDB's is.</summary>
    public byte[] Picture { get; set; }

    /// <summary>Closes every open Connect socket as the server does when it shuts down.</summary>
    public void CloseSockets()
    {
        foreach (var socket in sockets.Keys)
            socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None).GetAwaiter().GetResult();
    }

    /// <summary>The bodies of all requests for <paramref name="operation"/>, a line each.</summary>
    public string Bodies(string operation) => string.Join("\n", requests.Where(r => (string)r["operation"] == operation).Select(r => (string)r["body"]));

    public int RequestCount(string operation) => requests.Count(r => (string)r["operation"] == operation);

    /// <summary>What the latest request for <paramref name="operation"/> held: a header, a query parameter or "body"; null without it.</summary>
    public string Last(string operation, string part, string name)
    {
        var request = requests.LastOrDefault(r => (string)r["operation"] == operation);
        return part == "body" ? (string)request?["body"] : (string)request?[part]?[name];
    }

    /// <summary>The path of the latest request for <paramref name="operation"/>, as it was sent.</summary>
    public string LastPath(string operation) => (string)requests.LastOrDefault(r => (string)r["operation"] == operation)?["path"];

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
                catch (WebSocketException e) when (e.WebSocketErrorCode == WebSocketError.ConnectionClosedPrematurely) { }
                catch (Exception e)
                {
                    Console.Error.WriteLine("Fake server: " + e.Message);
                    context.Response.Abort();
                }
            });
        }
    }

    async Task Handle(HttpListenerContext context)
    {
        var path = context.Request.Url!.AbsolutePath;
        if (path == "/sw.js_data" || path == "/youtubei/v1/player")
        {
            await Trailer(context, path);
            return;
        }
        if (path == "/v1/connect/socket") { await Socket(context); return; }
        if (Picture != null && path.StartsWith("/images/")) { await Reply(context, 200, Picture, "image/png"); return; }

        var route = Routes.FirstOrDefault(r => r.Method == context.Request.HttpMethod && Matches(r.Path, path));
        var token = context.Request.Headers["Authorization"];
        var refused = RefusesUploads && route.Operation == "uploadSyncTransaction";
        await Record(context, refused ? "refusedUpload" : route.Operation ?? "unknown");
        if (route.Operation == null) { await Problem(context, 404); return; }
        if (!route.Public && !(token?.StartsWith("Bearer ") == true && sessions.ContainsKey(token[7..]))) { await Problem(context, 401); return; }

        if (failures.TryPeek(out var failure) && failure.Operation == route.Operation && failures.TryDequeue(out _))
        {
            await Problem(context, failure.Status);
            return;
        }

        switch (route.Operation)
        {
            case "getClientConfig":
                var config = JsonNode.Parse(Response("getClientConfig"))!.AsObject();
                if (SentryDsn == null) config.Remove("telemetry");
                else config["telemetry"]!["tizenDsn"] = SentryDsn;
                if (NoReplays) config["telemetry"]!["tizenNoReplays"] = true;
                await Reply(context, 200, config.ToJsonString());
                break;
            case "startPairing":
                await Reply(context, 201, Response("startPairing"));
                break;
            case "pollPairing":
                if (!pollAnswers.TryDequeue(out var answer)) answer = OtherPolls ?? (Interlocked.Increment(ref polls) == 1 ? "pending" : "approved");
                await Reply(context, 200, answer.StartsWith("approved") ? NewSession("pollPairing." + answer) : Response("pollPairing." + answer));
                break;
            case "exchangeLoginCode":
                await Reply(context, 200, NewSession("exchangeLoginCode"));
                break;
            case "issueSyncToken":
                var name = Sync == null ? "sync-token" : sessions[token![7..]];
                var issued = JsonNode.Parse(Response("issueSyncToken"))!;
                issued["token"] = $"{name}-{Interlocked.Increment(ref syncTokens)}";
                if (Sync != null) issued["endpoint"] = SyncAddress ?? Sync.Url;
                await Reply(context, 200, issued.ToJsonString());
                break;
            case "revokeSession":
                sessions.TryRemove(token![7..], out _);
                await Reply(context, 204, null);
                break;
            case "uploadSyncTransaction" when refused:
                await Problem(context, 503);
                break;
            case "uploadSyncTransaction":
                var uploaded = JsonNode.Parse((string)requests.Last(r => (string)r["operation"] == "uploadSyncTransaction")["body"])!;
                foreach (var row in uploaded["operations"]!.AsArray())
                    Sync?.Put("profile:" + sessions[token![7..]], (string)row!["table"], (string)row["id"], row["data"]!.ToJsonString());
                await Reply(context, 204, null);
                break;
            case "putProfileSettings":
                var settings = JsonNode.Parse((string)requests.Last(r => (string)r["operation"] == "putProfileSettings")["body"])!;
                // Only what changes is in it.
                var user = sessions[token![7..]];
                var kept = settingsOf.AddOrUpdate(user, _ => Merge((true, false)), (_, old) => Merge(old));
                (bool Autoplay, bool SkipTools) Merge((bool Autoplay, bool SkipTools) old) =>
                    ((bool?)settings["autoplayNext"] ?? old.Autoplay, (bool?)settings["skipTools"] ?? old.SkipTools);
                if (Sync != null) TestLibrary.Profile(Sync, user, kept.Autoplay, kept.SkipTools);
                await Reply(context, 204, null);
                break;
            case "startPlayback" when LiveVideo != null && path == $"/v1/videos/{LiveVideo}/playback":
                var live = JsonNode.Parse(Response("startPlayback"))!.AsObject();
                live["live"] = true;
                await Reply(context, 200, live.ToJsonString());
                break;
            case "reportConnectPlayback":
            case "putProgress":
                await Reply(context, 204, null);
                break;
            case "sendConnectCommand":
                await Reply(context, 202, Response("sendConnectCommand"));
                break;
            case "getTitle" when !path.EndsWith("000000000101"):
                await Problem(context, 404);
                break;
            case "listTitleRecommendations":
            case "listTrendingCatalog":
                await Reply(context, 200, Response("searchCatalog")); // the same schema
                break;
            case "listCatalogSource":
                var page = JsonNode.Parse(Response("searchCatalog"))!;
                (page["page"], page["totalPages"]) = (1, 1);
                await Reply(context, 200, page.ToJsonString());
                break;
            default:
                await Reply(context, 200, Response(route.Operation));
                break;
        }
    }

    /// <summary>As server/internal/api/connect.go does it: the first message is the token, then events follow.</summary>
    async Task Socket(HttpListenerContext context)
    {
        // A short keep-alive interval, so that the client has to answer pings during the test.
        var socket = (await context.AcceptWebSocketAsync(null, 16384, TimeSpan.FromMilliseconds(100))).WebSocket;
        var buffer = new byte[8192];
        var first = await socket.ReceiveAsync(buffer, stop.Token);
        var token = Encoding.UTF8.GetString(buffer, 0, first.Count);
        await Record(context, "connectSocket");
        if (first.MessageType != WebSocketMessageType.Text || !sessions.TryGetValue(token, out var profile))
        {
            await socket.CloseOutputAsync(WebSocketCloseStatus.PolicyViolation, "authentication failed", stop.Token);
            return;
        }
        using (socket)
        {
            // Only the API parser tests want the scripted commands. App tests drive the socket themselves.
            if (ReplayConnectEvents)
            {
                foreach (var line in File.ReadLines(Path.Combine(responses, "connectSocket.jsonl")))
                    await socket.SendAsync(Encoding.UTF8.GetBytes(line), WebSocketMessageType.Text, true, stop.Token);
            }
            else
            {
                var hello = new JsonObject { ["event"] = "hello", ["data"] = new JsonObject { ["deviceId"] = context.Request.QueryString["id"] } };
                await socket.SendAsync(Encoding.UTF8.GetBytes(hello.ToJsonString()), WebSocketMessageType.Text, true, stop.Token);
            }
            sockets[socket] = profile;
            try
            {
                while (socket.State is WebSocketState.Open or WebSocketState.CloseSent)
                {
                    var message = await socket.ReceiveAsync(buffer, stop.Token);
                    if (message.MessageType != WebSocketMessageType.Close) continue;
                    if (socket.State == WebSocketState.CloseReceived)
                        await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "", stop.Token);
                    break;
                }
            }
            finally { sockets.TryRemove(socket, out _); }
        }
    }

    public bool ReportedPlayback(string videoId, bool paused)
    {
        var body = Last("reportConnectPlayback", "body", "");
        if (string.IsNullOrEmpty(body)) return false;
        var playback = JsonNode.Parse(body)?["playback"];
        return (string)playback?["videoId"] == videoId && (double?)playback?["durationSeconds"] > 0
            && (bool?)playback?["paused"] == paused;
    }

    public string LiveVideo { get; set; }
    public bool ReplayConnectEvents { get; set; }
    public int ConnectedDevices => sockets.Count;
    public string ConnectedProfiles => string.Join("\n", sockets.Values);

    public void SendConnectEvent(string json)
    {
        var socket = sockets.Keys.Single();
        socket.SendAsync(new ArraySegment<byte>(Encoding.UTF8.GetBytes(json)), WebSocketMessageType.Text, true, stop.Token)
            .GetAwaiter().GetResult();
    }

    string Response(string name)
    {
        var response = File.ReadAllText(Path.Combine(responses, name + ".json"));
        return Picture == null ? response : response.Replace("https://image.example.test/", "/");
    }

    string NewSession(string response)
    {
        var token = $"session-{Interlocked.Increment(ref sessionCount)}";
        sessions[token] = response.EndsWith("-bob") ? "bob" : "alice";
        return Response(response).Replace("session-token", token);
    }

    // Stand in for YouTube on loopback. These requests are outside Quay's OpenAPI contract.
    async Task Trailer(HttpListenerContext context, string path)
    {
        var request = context.Request;
        if (request.Headers["Authorization"] != null || request.Headers["Cookie"] != null)
        {
            await Problem(context, 403);
            return;
        }
        if (path == "/sw.js_data" && request.HttpMethod == "GET")
        {
            await Reply(context, 200, ")]}'\n[[null,null,[[[" + string.Concat(Enumerable.Repeat("null,", 13)) + "\"visitor\"]]]]]");
            return;
        }
        var body = JsonNode.Parse(await new StreamReader(request.InputStream).ReadToEndAsync());
        var client = (string)body?["context"]?["client"]?["clientName"];
        if (request.HttpMethod != "POST" || (string)body?["videoId"] != "testTrailer")
        {
            await Problem(context, 400);
            return;
        }
        if (client == "VISIONOS") refusedPrimary = RefuseTrailer;
        var response = client switch
        {
            "VISIONOS" when !refusedPrimary && !ProgressiveTrailer && request.Headers["X-Goog-Visitor-Id"] == "visitor" =>
                """{"playabilityStatus":{"status":"OK"},"streamingData":{"hlsManifestUrl":"https://media.test/master.m3u8?sig=a%2Fb"}}""",
            "IOS_PRODUCER" when !RefuseTrailer && !refusedPrimary =>
                """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"mimeType":"video/mp4","url":"https://media.test/videoplayback?sig=c%2Fd"}]}}""",
            _ => """{"playabilityStatus":{"status":"UNPLAYABLE"}}""",
        };
        await Reply(context, 200, response);
    }

    async Task Record(HttpListenerContext context, string operation)
    {
        var request = context.Request;
        var query = new JsonObject();
        foreach (var key in request.QueryString.AllKeys) query[key ?? ""] = request.QueryString[key];
        var headers = new JsonObject();
        foreach (var key in request.Headers.AllKeys) headers[key!] = request.Headers[key];
        string body = null;
        if (request.HasEntityBody) body = await new StreamReader(request.InputStream, Encoding.UTF8).ReadToEndAsync();
        // RawUrl, because Url has its escapes normalised.
        requests.Enqueue(new JsonObject
        {
            ["operation"] = operation, ["method"] = request.HttpMethod, ["path"] = request.RawUrl!.Split('?')[0],
            ["query"] = query, ["headers"] = headers, ["body"] = body,
        });
    }

    static bool Matches(string template, string path)
    {
        string[] a = template.Split('/'), b = path.Split('/');
        return a.Length == b.Length && a.Zip(b).All(p => p.First.StartsWith('{') || p.First == p.Second);
    }

    Task Problem(HttpListenerContext context, int status) => Reply(context, status,
        new JsonObject { ["title"] = ((HttpStatusCode)status).ToString(), ["status"] = status, ["detail"] = "From the fake server" }.ToJsonString(),
        "application/problem+json");

    static Task Reply(HttpListenerContext context, int status, string json, string type = "application/json") =>
        Reply(context, status, json == null ? null : Encoding.UTF8.GetBytes(json), type);

    static async Task Reply(HttpListenerContext context, int status, byte[] bytes, string type)
    {
        context.Response.StatusCode = status;
        if (bytes != null)
        {
            context.Response.ContentType = type;
            context.Response.ContentLength64 = bytes.Length;
            await context.Response.OutputStream.WriteAsync(bytes);
        }
        context.Response.Close();
    }

    public void Dispose()
    {
        if (stop.IsCancellationRequested) return;
        stop.Cancel();
        listener.Close();
        File.AppendAllLines(recordFile, requests.Select(r => r.ToJsonString()));
    }
}
