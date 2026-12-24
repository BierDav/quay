using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using DotKtX.Compose.Tizen.Host;
using Quay.Host.TestPort;

// The test port without a TV: who may ask, pictures, what the log keeps to itself, and a picture of a scene that stands still.
var failures = 0;

void Check(string what, bool ok, object? got = null)
{
    Console.WriteLine($"{(ok ? "ok    " : "FAILED")} {what}{(ok ? "" : $": {got}")}");
    if (!ok) failures++;
}

using (var server = new TestServer(0, r => r.Path switch
{
    "/echo" => Answer.Text($"{r.Method} {r["a"]} {r.Body}"),
    "/cannot" => throw new CannotException("not now"),
    "/hang" => Hang(),
    _ => throw new InvalidOperationException("broken"),
}))
{
    string Ask(string first, string headers, string body = "")
    {
        using var client = new TcpClient("127.0.0.1", server.Port) { ReceiveTimeout = 5000 };
        var stream = client.GetStream();
        stream.Write(Encoding.UTF8.GetBytes($"{first} HTTP/1.1\r\n{headers}\r\n"));
        Thread.Sleep(20); // the body in a packet of its own
        stream.Write(Encoding.UTF8.GetBytes(body));
        return new StreamReader(stream).ReadToEnd();
    }
    const string Good = "Host: 127.0.0.1:18811\r\nX-Quay-Test: 1\r\n";
    void Says(string what, string answer, string status, string end = "") =>
        Check(what, answer.StartsWith($"HTTP/1.1 {status} ") && answer.TrimEnd().EndsWith(end) && !answer.Contains("Access-Control"), answer);

    Says("answers", Ask("GET /echo?a=b%20c", Good), "200", "GET b c");
    Says("gets a body", Ask("POST /echo?a=1", Good + "Content-Length: 5\r\n", "Grüß"[..3] + "e"), "200", "POST 1 Grüe");
    Says("not without the header", Ask("GET /echo", "Host: 127.0.0.1\r\n"), "403");
    Says("not for a web page", Ask("GET /echo", Good + "Origin: http://example.org\r\n"), "403");
    Says("not for a page's own name of this device", Ask("GET /echo", "Host: example.org\r\nX-Quay-Test: 1\r\n"), "403");
    Says("a page that asks first is refused", Ask("OPTIONS /echo", "Host: 127.0.0.1\r\nOrigin: http://example.org\r\nAccess-Control-Request-Headers: x-quay-test\r\n"), "403");
    Says("not too much", Ask("POST /echo", Good + "Content-Length: 99999999\r\n"), "413");
    Says("nonsense", Ask("nonsense", "\r\n"), "400");
    Says("says why it cannot", Ask("GET /cannot", Good), "503", "not now");
    Says("goes on after a failure", Ask("GET /broken", Good), "500");
    var hanging = Task.Run(() => { try { Ask("GET /hang", Good); } catch (IOException) { } });
    Says("answers while another request hangs", Ask("GET /echo?a=1", Good), "200");
}

{
    var film = new OpenFilm();
    ScenePlayerState State(int request, ScenePlayerPhase phase) => new() { RequestId = request, Phase = phase };
    void Send(PlayerCommandType type, int request) => film.Sent(new PlayerCommand(type, null, 0, request, 0, 0, false));
    Send(PlayerCommandType.Open, 1);
    film.Heard(State(1, ScenePlayerPhase.Opening));
    Check("a new phase counts once", film.Heard(State(1, ScenePlayerPhase.Ready)) && !film.Heard(State(1, ScenePlayerPhase.Ready)));
    Send(PlayerCommandType.Pause, 1);
    Check("the open film's state", film.State?.Phase == ScenePlayerPhase.Ready, film.State);
    Send(PlayerCommandType.Close, 1);
    film.Heard(State(1, ScenePlayerPhase.Ready));
    Check("no film after Close, even when its last state comes later", film.State == null, film.State);
    Send(PlayerCommandType.Open, 2);
    film.Heard(State(1, ScenePlayerPhase.Failed));
    film.Heard(State(2, ScenePlayerPhase.Opening));
    Check("the next film's state, not the one before's", film.State is { RequestId: 2, Phase: ScenePlayerPhase.Opening }, film.State);
}

{
    var stalls = new Stalls();
    void Send(PlayerCommandType type, int request, long at) => stalls.Sent(new PlayerCommand(type, null, 0, request, 0, 0, false), at);
    void Heard(int request, long at, bool buffering, ScenePlayerPhase phase = ScenePlayerPhase.Ready, bool wants = true) =>
        stalls.Heard(new() { RequestId = request, Phase = phase, PlayWhenReady = wants, Buffering = buffering, ErrorKind = SceneErrorKind.Network, Error = "gone" }, at);
    Send(PlayerCommandType.Open, 1, 0);
    Heard(1, 100, true);
    Heard(1, 900, false);
    Check("opening is no stall", stalls.Report(1_000) == new Stalled(1, 0, 0, 0, 0, null), stalls.Report(1_000));
    Heard(1, 2_000, true);
    Heard(1, 2_100, true);
    Check("a stall counts while it lasts", stalls.Report(2_500) == new Stalled(1, 1, 500, 500, 0, null), stalls.Report(2_500));
    Heard(1, 3_000, false);
    Heard(1, 4_000, true);
    Heard(1, 4_200, true, wants: false);
    Check("two stalls, the second ends with a pause", stalls.Report(9_000) == new Stalled(1, 2, 1_200, 1_000, 0, null), stalls.Report(9_000));
    Heard(1, 9_100, false, ScenePlayerPhase.Failed);
    Heard(1, 9_200, false, ScenePlayerPhase.Failed);
    Send(PlayerCommandType.Close, 1, 9_300);
    Heard(1, 9_400, true);
    Send(PlayerCommandType.Open, 2, 10_000);
    Heard(2, 10_100, false, ScenePlayerPhase.Failed);
    Check("each failure counts once", stalls.Report(20_000) == new Stalled(2, 2, 1_200, 1_000, 2, "Network: gone"), stalls.Report(20_000));
}

{
    var remote = new RemoteUse();
    remote.Pressing("Down", true, 0);
    remote.Pressing("Down", false, 80);
    remote.Came("Down", true, 10);
    remote.Came("Down", false, 90);
    Check("our own keys are nobody's", remote.Presses == 0, remote.Presses);
    remote.Pressing("Down", true, 1_000);
    remote.Came("Up", true, 1_001);
    remote.Came("Up", false, 1_050);
    Check("somebody's key between ours", remote.Presses == 1, remote.Presses);
    remote.Came("Down", true, 20_000);
    Check("a key of ours that never came hides nobody's later on", remote.Presses == 2, remote.Presses);
    remote.Pressing("Right", true, 30_000);
    remote.Came("Right", true, 38_000);
    Check("a key of ours that comes seconds late is still ours", remote.Presses == 2, remote.Presses);
}

{
    // A server that answers with what was asked, and one that says back what it hears.
    var web = new TcpListener(IPAddress.Loopback, 0);
    web.Start();
    new Thread(() =>
    {
        while (true)
        {
            TcpClient client;
            try { client = web.AcceptTcpClient(); }
            catch (Exception) { return; }
            new Thread(() =>
            {
                try
                {
                    using var _ = client;
                    var stream = client.GetStream();
                    var reader = new StreamReader(stream);
                    var first = reader.ReadLine() ?? "";
                    if (first == "echo") while (reader.ReadLine() is { } line) stream.Write(Encoding.ASCII.GetBytes($"{line}!\n"));
                    var range = "";
                    while (reader.ReadLine() is { Length: > 0 } header) if (header.StartsWith("Range:")) range = header;
                    var body = $"{first} {range}";
                    stream.Write(Encoding.ASCII.GetBytes($"HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Range: bytes 0-1/2\r\nContent-Length: {body.Length}\r\nConnection: close\r\n\r\n{body}"));
                }
                catch (IOException) { }
            }) { IsBackground = true }.Start();
        }
    }) { IsBackground = true }.Start();
    var server = $"127.0.0.1:{((IPEndPoint)web.LocalEndpoint).Port}";

    using var network = new TestNetwork();
    using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(1) };
    var film = network.Through($"http://{server}/stream/token/master.m3u8?surround=only");
    async Task<string> Get(string address)
    {
        using var ask = new HttpRequestMessage(HttpMethod.Get, address);
        ask.Headers.TryAddWithoutValidation("Range", "bytes=0-1");
        try
        {
            using var answer = await http.SendAsync(ask);
            return $"{(int)answer.StatusCode} {answer.Content.Headers.ContentType} {answer.Content.Headers.ContentRange} {await answer.Content.ReadAsStringAsync()}";
        }
        catch (TaskCanceledException) { return "nothing"; }
        catch (HttpRequestException) { return "refused"; }
    }
    const string Expected = "206 video/mp4 bytes 0-1/2 GET /stream/token/";
    var got = await Get(film);
    Check("the film comes through the test network", got == Expected + "master.m3u8?surround=only HTTP/1.1 Range: bytes=0-1", got);
    got = await Get(new Uri(new Uri(film), "segment-1.m4s").ToString());
    Check("and what its playlists name", got == Expected + "segment-1.m4s HTTP/1.1 Range: bytes=0-1", got);
    got = await Get(new Uri(new Uri(film), "/0/0/stream").ToString());
    Check("nobody else's requests", got.StartsWith("404"), got);
    Check("a file stays a file", network.Through("/opt/film.mp4") == "/opt/film.mp4", network.Through("/opt/film.mp4"));

    var proxy = new Uri(network.Proxy);
    using var tunnel = new TcpClient(proxy.Host, proxy.Port) { ReceiveTimeout = 400 };
    var talk = new StreamReader(tunnel.GetStream());
    void Tell(string line) => tunnel.GetStream().Write(Encoding.ASCII.GetBytes(line));
    string Hear()
    {
        try { return talk.ReadLine() ?? "the end"; }
        catch (IOException) { return "nothing"; }
    }
    Tell($"CONNECT {server} HTTP/1.1\r\nHost: {server}\r\n\r\necho\none\n");
    Check("a tunnel for the app", Hear().Contains(" 200 ") && Hear() == "" && Hear() == "one!");

    network.Cut(TimeSpan.FromSeconds(2), refuse: false);
    Tell("two\n");
    var heard = Hear();
    Check("gone: nothing arrives", heard == "nothing", heard);
    got = await Get(film);
    Check("gone: a new request gets no answer", got == "nothing", got);
    Thread.Sleep((int)network.CutMsLeft + 100);
    heard = Hear();
    Check("back: the connection goes on where it was", heard == "two!", heard);
    got = await Get(film);
    Check("back: the film comes again", got.StartsWith("206"), got);

    network.Cut(TimeSpan.FromMilliseconds(500), refuse: true);
    heard = Hear();
    Check("without a route: connections end", heard == "the end", heard);
    got = await Get(film);
    Check("without a route: new ones are refused", got == "refused", got);
    Thread.Sleep((int)network.CutMsLeft + 100);
    got = await Get(film);
    Check("and the film comes again", got.StartsWith("206"), got);
    web.Stop();
}

{
    var variants = Variants.Of("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"s\",URI=\"https://example.org/a.m3u8\"\n"
        + "#EXT-X-STREAM-INF:BANDWIDTH=8140000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L120.B0,ec-3\",AUDIO=\"s\"\nhttps://example.org/main.m3u8\n#EXT-X-STREAM-INF:RESOLUTION=1280x720\r\nx\n");
    Check("a film's formats", variants.SequenceEqual(new[] { "1920x1080 hvc1.2.4.L120.B0,ec-3 8.1 Mbit/s", "1280x720 ? ?" }), string.Join(" / ", variants));
    Check("its playlists", Variants.Playlists("#EXT-X-STREAM-INF:A=1\r\nmain.m3u8\r\n#EXT-X-STREAM-INF:A=2\nmain.m3u8\n\n").SequenceEqual(new[] { "main.m3u8" }));
    Check("their first file", Variants.Init("#EXTM3U\n#EXT-X-MAP:URI=\"init-main.mp4\"\n") == "init-main.mp4" && Variants.Init("#EXTM3U") == null);
    byte[] Boxes(string text, params byte[] rest) => Encoding.ASCII.GetBytes(text).Concat(rest).ToArray();
    // "colr", "nclx", then primaries, transfer and matrix in two bytes each.
    var hdr = Boxes("....hvcC", 1, 0x22, 0, 0).Concat(Boxes("....colrnclx", 0, 9, 0, 16, 0, 9)).ToArray();
    Check("HDR10", Variants.Picture(hdr) == "HEVC, 10 bit, HDR10", Variants.Picture(hdr));
    Check("HEVC and H.264", Variants.Picture(Boxes("..hvcC", 1, 1)) == "HEVC, 8 bit" && Variants.Picture(Boxes("..avcC", 1, 1)) == "H.264");
    // The real clips, where they have been made.
    if (Environment.GetEnvironmentVariable("CLIPS") is { } made)
        foreach (var (name, picture) in new[] { ("eac3/init-main.mp4", "HEVC, 8 bit"), ("hdr10-2160/init.mp4", "HEVC, 10 bit, HDR10"), ("mixed/init-fallback.mp4", "H.264") })
            Check($"{name} is {picture}", Variants.Picture(File.ReadAllBytes(Path.Combine(made, name))) == picture, Variants.Picture(File.ReadAllBytes(Path.Combine(made, name))));
}

{
    var folder = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), $"test-clips-{Environment.ProcessId}")).FullName;
    Directory.CreateDirectory(Path.Combine(folder, "one"));
    File.WriteAllText(Path.Combine(folder, "secret.mp4"), "no");
    foreach (var name in new[] { "master.m3u8", "segment-main-000001.m4s", "segment-main-000002.m4s", "segment-fallback-000003.m4s", "segment-audio-0-000001.m4s" })
        File.WriteAllBytes(Path.Combine(folder, "one", name), Enumerable.Range(0, 40_000).Select(i => (byte)i).ToArray());
    using var clips = new Clips(folder);
    using var http = new HttpClient();
    byte[] Get(string address, long? from = null, long? to = null)
    {
        using var ask = new HttpRequestMessage(HttpMethod.Get, address);
        if (from != null) ask.Headers.Range = new(from, to);
        using var answer = http.Send(ask);
        return answer.IsSuccessStatusCode ? answer.Content.ReadAsByteArrayAsync().Result : Array.Empty<byte>();
    }
    string Of(string clip, string file) => new Uri(new Uri(clip), file).ToString();
    var clip = clips.Open("one", (600, 80_000), (1_800, 400));
    Check("a clip, whole", Get(clip).Length == 40_000);
    Check("a part of it", Get(clip, 10, 13).SequenceEqual(new byte[] { 10, 11, 12, 13 }) && Get(clip, 39_999).Length == 1);
    Check("nothing beside the clips", Get(Of(clip, "%2e%2e/secret.mp4")).Length == 0 && Get(Of(clip, "/one/master.m3u8")).Length == 0);
    var clock = Stopwatch.StartNew();
    foreach (var name in new[] { "segment-main-000001.m4s", "segment-audio-0-000001.m4s", "segment-main-000002.m4s" }) Get(Of(clip, name));
    Check("a fast line", clock.ElapsedMilliseconds < 400, clock.ElapsedMilliseconds);
    Thread.Sleep(700);
    clock.Restart();
    Get(Of(clip, "segment-fallback-000003.m4s"));
    Check("a slow line: 40 kB at 400 kbit/s", clock.ElapsedMilliseconds is > 600 and < 1_600, clock.ElapsedMilliseconds);
    Check("which picture it took", clips.Asked == "main x2, fallback x1", clips.Asked);
    try { clips.Open("../one"); Check("no such clip", false); }
    catch (CannotException e) { Check("no such clip", e.Message.EndsWith("there are: one"), e.Message); }
    Directory.Delete(folder, true);
}

{
    // 4x2, bottom row first: red covers all, half a white, nothing, nothing; the upper row is blue.
    var rgba = new byte[] { 255, 0, 0, 255, 128, 128, 128, 128, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255, 0, 0, 255, 255, 0, 0, 255, 255, 0, 0, 255, 255 };
    var picture = new Picture(rgba, 4, 2);
    var video = new VideoPicture(new byte[] { 0, 200, 0 }, 1, 1);
    Check("upside down, on black", Pixels(picture.Png(0)) == "0000FF 0000FF 0000FF 0000FF / FF0000 808080 000000 000000", Pixels(picture.Png(0)));
    // The video keeps its shape: a square in the middle of the rectangle.
    var together = Pixels(picture.Png(0, video, new VideoRect(VideoMode.Rect, 0, 1, 3, 1)));
    Check("on the video", together == "0000FF 0000FF 0000FF 0000FF / FF0000 80E380 000000 000000", together);
    together = Pixels(picture.Png(0, video, new VideoRect(VideoMode.Crop, 0, 1, 3, 1)));
    Check("on a video that fills its rectangle", together == "0000FF 0000FF 0000FF 0000FF / FF0000 80E380 00C800 000000", together);
    Check("smaller", Pixels(picture.Png(2)) == "5F209F 00007F", Pixels(picture.Png(2)));
    Check("what lets the video through", picture.CoverOf(new VideoRect(VideoMode.Rect, 0, 1, 4, 1)) == new Cover(0.5, 0.25), picture.CoverOf(new VideoRect(VideoMode.Rect, 0, 1, 4, 1)));
    Check("a hidden video", picture.CoverOf(new VideoRect(VideoMode.Hidden, 0, 0, 4, 1)) == default);
}

{
    var folder = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), $"test-port-{Environment.ProcessId}")).FullName;
    TestLog.Open(folder, wholeProcess: false);
    TestLog.Write('E', "GET https://quay.example.org/api?code=1 from 192.168.1.20:443 by me@example.org failed (quay.example.org:443), 3.14 s");
    var log = TestLog.Read(false, 1);
    Check("no addresses", log.EndsWith("E GET <address> from <address> by <address> failed <address>, 3.14 s"), log);
    TestLog.Open(folder, wholeProcess: false);
    Check("the run before", TestLog.Read(true, 10).Contains("3.14 s") && !TestLog.Read(false, 10).Contains("3.14 s"));
    Check("only the last lines", TestLog.Read(true, 1).Split('\n').Length == 1);
    Directory.Delete(folder, true);
}

{
    var scene = new Still();
    var test = new TestScene(scene, _ => new byte[] { (byte)scene.Draws, 0, 0, 255 });
    var stop = false;
    var gl = new Thread(() =>
    {
        var context = new GlContextInfo(IntPtr.Zero, IntPtr.Zero, 0, 1, 1, IntPtr.Zero);
        test.Init(context, 2f);
        while (!stop) { test.Render(context, 0); Thread.Sleep(1); }
    });
    gl.Start();
    Thread.Sleep(50);
    Check("draws once", scene.Draws == 1, scene.Draws);
    var picture = test.Take(TimeSpan.FromSeconds(5));
    Check("a scene that stands still draws again for a picture", picture.Rgba[0] == 2 && scene.Draws == 2, scene.Draws);
    Check("with nearly the same density", Math.Abs(scene.Density - 2f) < 0.00001f && scene.Density != 2f, scene.Density);
    stop = true;
    gl.Join();
    try { test.Take(TimeSpan.FromMilliseconds(50)); Check("says when GL stands still", false); }
    catch (CannotException e) { Check("says when GL stands still", e.Message.Contains("does not go on"), e.Message); }
}

{
    var times = new FrameTimes();
    for (var i = 1; i <= 100; i++) times.Add(i);
    var report = times.Report().ToString();
    Check("frame times", report == "{ count = 100, medianMs = 51, p95Ms = 96, worstMs = 100, over33Ms = 67 }", report);
    times.Reset();
    Check("from the start again", times.Report().ToString()!.StartsWith("{ count = 0, medianMs = 0"), times.Report());
}

Console.WriteLine(failures == 0 ? "all passed" : $"{failures} failed");
return failures == 0 ? 0 : 1;

static Answer Hang()
{
    Thread.Sleep(3000);
    return Answer.Text("late");
}

// A PNG as this writer makes them: RGB, one chunk, no filters.
static string Pixels(byte[] png)
{
    int Number(int at) => png[at] << 24 | png[at + 1] << 16 | png[at + 2] << 8 | png[at + 3];
    int width = Number(16), height = Number(20), size = Number(33);
    using var rows = new MemoryStream();
    using (var z = new ZLibStream(new MemoryStream(png, 41, size), CompressionMode.Decompress)) z.CopyTo(rows);
    return string.Join(" / ", rows.ToArray().Chunk(1 + width * 3).Take(height).Select(r => string.Join(' ', r.Skip(1).Chunk(3).Select(Convert.ToHexString))));
}

/// <summary>Draws only what has changed, like Compose.</summary>
internal sealed class Still : IComposeSceneHost
{
    private bool _changed;
    public int Draws;
    public float Density;

    public void Init(in GlContextInfo gl, float density)
    {
        _changed = Density != density;
        Density = density;
    }

    public bool Render(in GlContextInfo gl, long nanoTime)
    {
        if (!_changed) return false;
        _changed = false;
        Draws++;
        return true;
    }

    public bool OnKey(in RemoteKeyEvent key) => false;
    public void Dispose() { }
}
