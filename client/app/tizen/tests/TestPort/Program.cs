using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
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
