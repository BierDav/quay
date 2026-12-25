using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using DotKtX.Compose.Tizen.Host;
using DotKtX.Compose.Tizen.Player;
using Quay.Host.TestPort;
using Tizen.Applications;
using Tizen.NUI;

namespace Quay.Host;

/// <summary>
/// The test port: only with -p:QuayTestPort=true, see ../../README.md. Without it the calls of these partial methods in Program.cs
/// are not compiled either.
/// </summary>
internal sealed partial class Program
{
    private const int TestPortNumber = 18811;
    private static readonly JsonSerializerOptions Json = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase, WriteIndented = true };
    private static readonly JsonSerializerOptions JsonLine = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };

    private readonly Dictionary<string, long> _reached = new();
    private readonly Stopwatch _sinceStart = new();
    private DateTime _started;
    private TestServer? _server;
    private TestScene? _testScene;
    private TestPlayer? _testPlayer;
    private TextInput? _testInput;
    private ITextField? _testField;
    private string? _problem;
    private readonly RemoteUse _remote = new();
    private Timeline? _trace;
    private TestNetwork? _network;
    private bool _shown = true;
    private Clips? _clips;
    private volatile string? _instead;
    private VideoRect? _rectBefore;

    partial void OnStarting()
    {
        try
        {
            _started = DateTime.UtcNow;
            _sinceStart.Start();
            TestLog.Open(Current.DirectoryInfo.Data);
            WatchCrashes();
            _trace = new Timeline(Current.DirectoryInfo.Data);
            _server = new TestServer(TestPortNumber, Handle);
            TestLog.Write('I', $"test port {TestPortNumber}");
            GoThroughTestNetwork();
            UseSettings();
        }
        catch (Exception e) { TestLog.Write('E', $"no test port: {e}"); }
    }

    /// <summary>Asked for with POST /network?use=1, from the start after that one on: the library reads HTTPS_PROXY when it first asks for something.</summary>
    private void GoThroughTestNetwork()
    {
        if (!File.Exists(NetworkFile)) return;
        var network = new TestNetwork();
        // Not .NET's own way to set one: that only reaches the host's .NET, not the library's.
        if (setenv("HTTPS_PROXY", network.Proxy, 1) != 0) throw new InvalidOperationException("setenv");
        _network = network;
        TestLog.Write('I', "everything goes through the test network");
    }

    /// <summary>
    /// Of the environment, for the library's .NET, which reads them as it starts: DOTNET_GCgen0size=2000000 and the like, in hexadecimal.
    /// QUAY_LIBRARY=android takes lib/libtvscene-android.so in place of libtvscene.so, when the package has both.
    /// From POST /settings?all=NAME=VALUE,NAME=VALUE, for every start from the next one on until it is asked for with none.
    /// </summary>
    private static void UseSettings()
    {
        if (!File.Exists(SettingsFile)) return;
        foreach (var setting in File.ReadAllLines(SettingsFile).Select(l => l.Split('=', 2)).Where(s => s.Length == 2))
        {
            if (setting[0] == LibrarySetting) UseLibrary(setting[1]);
            else if (setenv(setting[0], setting[1], 1) != 0) throw new InvalidOperationException("setenv");
            TestLog.Write('I', $"setting {setting[0]}={setting[1]}");
        }
    }

    private static void UseLibrary(string name)
    {
        var file = System.IO.Path.GetFullPath(System.IO.Path.Combine(AppContext.BaseDirectory, $"../lib/libtvscene-{name}.so"));
        if (!File.Exists(file)) throw new FileNotFoundException(file);
        Timeline.Library = file;
        NativeLibrary.SetDllImportResolver(typeof(NativeScene).Assembly, (asked, _, _) => asked.Contains("tvscene", StringComparison.Ordinal) ? NativeLibrary.Load(file) : IntPtr.Zero);
    }

    private static string Settings(Request request)
    {
        var all = (request["all"] ?? "").Split(',', StringSplitOptions.RemoveEmptyEntries);
        if (all.Any(s => !s.Contains('=') || !s.StartsWith("DOTNET_", StringComparison.Ordinal) && !s.StartsWith(LibrarySetting + "=", StringComparison.Ordinal)))
            throw new CannotException($"only DOTNET_NAME=VALUE and {LibrarySetting}=NAME");
        File.WriteAllLines(SettingsFile, all);
        return $"from the next start on: {(all.Length == 0 ? "none" : string.Join(" ", all))}";
    }

    private const string LibrarySetting = "QUAY_LIBRARY";

    private static string SettingsFile => System.IO.Path.Combine(Current.DirectoryInfo.Data, "test-settings");

    private static string NetworkFile => System.IO.Path.Combine(Current.DirectoryInfo.Data, "test-network");

    [DllImport("libc.so.6")] private static extern int setenv(string name, string value, int replace);

    /// <summary>native/crash.c. Before the library loads, whose own handler has to come first.</summary>
    private static unsafe void WatchCrashes()
    {
        try
        {
            var library = NativeLibrary.Load(System.IO.Path.Combine(AppContext.BaseDirectory, "../lib/libtestport.so"));
            _signal = (delegate* unmanaged[Cdecl]<int, uint*, uint*, int>)NativeLibrary.GetExport(library, "testport_signal");
            Handlers("start");
            var result = ((delegate* unmanaged[Cdecl]<int>)NativeLibrary.GetExport(library, "testport_watch_crashes"))();
            TestLog.Write(result == 0 ? 'I' : 'W', $"crashes are written down: {result}");
            if (!Handlers("recorder set").StartsWith("SEGV libtestport")) WatchBehindCoreClr(library);
        }
        catch (Exception e) { TestLog.Write('W', $"crashes are not written down: {e.Message}"); }
    }

    /// <summary>
    /// The TV's kernel keeps CoreCLR's handler for SEGV whatever anybody asks for. CoreCLR passes on what it can't explain to the handler
    /// it has replaced, Samsung's; the recorder takes that one's place. Where CoreCLR keeps it is only known for this one version of it
    /// (sigsegv_handler, the operand of its last calls), so it must look like that handler.
    /// </summary>
    private static unsafe void WatchBehindCoreClr(IntPtr library)
    {
        var coreClr = Convert.ToUInt32(File.ReadLines("/proc/self/maps").First(l => l.EndsWith("/libcoreclr.so")).Split('-')[0], 16);
        var previous = (uint*)(coreClr + 0x43d474);
        if (!File.ReadLines("/proc/self/maps").Any(l => l.Contains("rw-p") && Within(l, (uint)previous)) || !Place(*previous).StartsWith("libdotnet_plugin.so"))
        {
            TestLog.Write('W', "crashes are not written down: another CoreCLR");
            return;
        }
        ((delegate* unmanaged[Cdecl]<int, uint*, void>)NativeLibrary.GetExport(library, "testport_after"))(11, previous);
        TestLog.Write('I', $"crashes are written down behind CoreCLR: {Place(*previous)}");
    }

    private static bool Within(string map, uint address)
    {
        var range = map.Split(' ', 2)[0].Split('-');
        return address >= Convert.ToUInt32(range[0], 16) && address < Convert.ToUInt32(range[1], 16);
    }

    private static unsafe delegate* unmanaged[Cdecl]<int, uint*, uint*, int> _signal;

    /// <summary>Who gets a signal first, as the kernel and as the C library say.</summary>
    private static string Handlers(string when)
    {
        try { return ReadHandlers(when); }
        catch (Exception e) { TestLog.Write('W', $"handlers, {when}: {e}"); return e.Message; }
    }

    private static unsafe string ReadHandlers(string when)
    {
        if (_signal == null) return "";
        var said = new List<string>();
        uint* kernel = stackalloc uint[5], c = stackalloc uint[40];
        foreach (var (name, signal) in new[] { ("SEGV", 11), ("ABRT", 6), ("BUS", 7), ("FPE", 8), ("ILL", 4), ("RTMIN", 34), ("RTMIN+1", 35) })
        {
            _signal(signal, null, kernel);
            sigaction(signal, null, c);
            said.Add($"{name} {Place(kernel[0])} flags {kernel[1]:x}{(c[0] == kernel[0] ? "" : $", C says {Place(c[0])}")}");
        }
        said.Add($"sigaction is in {Place((uint)(int)dlsym(IntPtr.Zero, "sigaction"))}");
        var text = string.Join("; ", said);
        TestLog.Write('I', $"handlers, {when}: {text}");
        return text;
    }

    private static string Place(uint address)
    {
        if (address < 2) return address == 0 ? "default" : "ignored";
        ulong start = 0;
        foreach (var line in File.ReadLines("/proc/self/maps"))
        {
            var parts = line.Split(' ', 6);
            if (Convert.ToUInt64(parts[2], 16) == 0) start = Convert.ToUInt32(parts[0].Split('-')[0], 16);
            if (Within(line, address))
                return $"{(parts.Length > 5 ? System.IO.Path.GetFileName(parts[5].Trim()) : "?")}+0x{address - start:x}";
        }
        return $"0x{address:x}";
    }

    [DllImport("libdl.so.2")] private static extern IntPtr dlsym(IntPtr library, string name);
    [DllImport("libc.so.6")] private static extern unsafe int sigaction(int signal, void* to, uint* old);

    partial void Observe(ref IScenePlayer player) => player = _testPlayer = new TestPlayer(player,
        url => _instead is { } clip ? _clips!.Open(clip) : _network?.Through(url) ?? url);
    partial void Observe(IMediaBackend backend) => _testPlayer?.Watch(backend);
    partial void Observe(TextInput input) => _testInput = input;
    partial void Observe(ITextField field) => _testField = field;

    partial void Observe(ref IComposeSceneHost scene)
    {
        Reached("libraryLoaded");
        Window.Default.KeyEvent += (_, e) =>
        {
            _trace?.Came(Number(e.Key.KeyPressedName), e.Key.State == Key.StateType.Down, e.Key.Time);
            _remote.Came(e.Key.KeyPressedName, e.Key.State == Key.StateType.Down, Environment.TickCount64);
        };
        scene = _testScene = new TestScene(scene, ReadPixels, _trace);
        _testScene.Reached += Reached;
    }

    partial void OnProblem(string problem) => _problem = problem;
    partial void OnShown(bool shown)
    {
        _shown = shown;
        TestLog.Write('I', shown ? "shown" : "hidden");
    }

    partial void OnEnding() => TestLog.Write('I', "--- the app ends");

    /// <summary>
    /// Milliseconds since the app's own code started; only the first time counts. Not since the process started: the TV has one waiting
    /// for the next app, sometimes for minutes.
    /// </summary>
    private void Reached(string what)
    {
        lock (_reached)
        {
            if (!_reached.TryAdd(what, _sinceStart.ElapsedMilliseconds)) return;
            TestLog.Write('I', $"{what} after {_reached[what]} ms");
            Handlers(what);
        }
    }

    private Answer Handle(Request request) => (request.Method, request.Path) switch
    {
        ("GET", "/state") => Answer.Json(Report(request["reset"] == "1")),
        ("GET", "/log") => Answer.Text(TestLog.Read(request["previous"] == "1", Math.Clamp(request.Int("lines", 200), 1, 20_000))),
        ("GET", "/shot") => Shot(request),
        ("GET", "/video") => new Answer(200, "image/png", Picture.Png((_testPlayer ?? throw new CannotException("no player")).Capture(TimeSpan.FromSeconds(10)))),
        ("POST", "/play") => Play(),
        ("POST", "/clip") => Clip(request),
        ("POST", "/faults") => Fault(request),
        ("GET", "/handlers") => Answer.Text(Handlers("asked").Replace("; ", "\n")),
        ("POST", "/key") => PressKey(request),
        ("POST", "/text") => TypeText(request),
        ("GET", "/trace") => Answer.Text(Traced.Read()),
        ("POST", "/trace") => Answer.Text(Traces(request)),
        ("GET", "/profile") => Answer.Text(Traced.ReadProfile()),
        ("POST", "/profile") => Answer.Text(Traced.Profile(request["on"] == "1")),
        ("POST", "/settings") => Answer.Text(Settings(request)),
        ("GET", "/machine") => Answer.Text(Timeline.Machine()),
        ("POST", "/network") => Network(request),
        ("POST", "/opening") => TimeOpening(request),
        _ => Answer.Text("GET /state[?reset=1], /log[?lines=200&previous=1], /shot[?width=960&video=0], /video; POST /key?name=Down[&hold=ms], /text, /play, /faults?part=11&times=100, /network?use=1 or ?cut=60[&refuse=1], /opening[?at=ms&buffer=ms&inexact=1], /clip?name=eac3[&slow=1 or &instead=1] or ?stop=1, /trace[?switches=1 or ?mark=2], /profile[?on=1], /machine", 404),
    };

    private Timeline Traced => _trace ?? throw new CannotException("no trace");

    private string Traces(Request request)
    {
        if (request["mark"] is null) return Traced.Set(request.Int("switches", 1));
        Traced.Mark(request.Int("mark", 0));
        return "marked";
    }

    /// <summary>The remote's key as RemoteKey numbers it, or -1.</summary>
    private static int Number(string? name) => name != null && RemoteKeys.ByName.TryGetValue(name, out var key) ? (int)key : -1;

    private string Report(bool reset)
    {
        var status = Proc("/proc/self/status");
        Dictionary<string, long> reached;
        lock (_reached) reached = new(_reached);
        var state = JsonSerializer.Serialize(new
        {
            version = PackageVersion(), testPort = true, startedUtc = _started, nowUtc = DateTime.UtcNow, uptimeMs = _sinceStart.ElapsedMilliseconds, afterStartMs = reached,
            frames = _testScene?.Report(),
            memoryMb = new
            {
                rss = Mb(status, "VmRSS"), highestRss = Mb(status, "VmHWM"), managedHost = GC.GetTotalMemory(false) >> 20,
                freeOnTv = Mb(Proc("/proc/meminfo"), "MemAvailable"),
            },
            threads = status.GetValueOrDefault("Threads"), processorSeconds = Math.Round(Process.GetCurrentProcess().TotalProcessorTime.TotalSeconds, 1),
            player = _testPlayer?.Report(),
            films = _testPlayer?.Stalled,
            clipAsked = _clips?.Asked,
            remotePresses = _remote.Presses,
            shown = _shown, display = Display(),
            network = _network?.Report(),
            keyboardOpen = _testInput?.IsOpen ?? false,
            message = _problem is { } p ? TestLog.WithoutAddresses(p) : null,
            lastError = TestLog.LastError is { } e ? TestLog.WithoutAddresses(e) : null,
        }, Json);
        if (reset)
        {
            _testScene?.Work.Reset();
            _testScene?.Intervals.Reset();
        }
        return state;
    }

    private static readonly PropertyInfo? DisplayState = Type.GetType("Tizen.System.Display, Tizen.System.PowerManagement")?.GetProperty("State", BindingFlags.Public | BindingFlags.Static);

    private static string Display()
    {
        try { return DisplayState?.GetValue(null)?.ToString() ?? "unknown"; }
        catch (Exception e) { return $"unknown: {e.GetBaseException().GetType().Name}"; }
    }

    /// <summary>The network for this app only. The TV's own stays as it is, and with it the connection to the computer.</summary>
    private Answer Network(Request request)
    {
        if (request["use"] is { } use)
        {
            if (use == "1") File.WriteAllText(NetworkFile, "");
            else File.Delete(NetworkFile);
            return Answer.Text($"from the next start on: {(use == "1" ? "through the test port" : "as usual")}");
        }
        if (_network is not { } network) throw new CannotException("the app does not go through the test network: use=1 and start it anew");
        var seconds = Math.Clamp(request.Int("cut", 0), 0, 600);
        var refuse = request["refuse"] == "1";
        TestLog.Write('I', $"the network is gone for {seconds} s, {(refuse ? "and says so" : "silently")}");
        network.Cut(TimeSpan.FromSeconds(seconds), refuse);
        return Answer.Text($"{seconds} s");
    }

    private static string PackageVersion()
    {
        try { return Regex.Match(File.ReadAllText(System.IO.Path.Combine(AppContext.BaseDirectory, "../tizen-manifest.xml")), @"package=""[^""]+"" version=""([^""]+)").Groups[1].Value; }
        catch (Exception e) { return $"unknown: {e.GetType().Name}"; }
    }

    private static Dictionary<string, string> Proc(string file)
    {
        try { return File.ReadLines(file).Select(l => l.Split(':', 2)).Where(p => p.Length == 2).ToDictionary(p => p[0], p => p[1].Trim()); }
        catch (Exception) { return new(); }
    }

    private static long Mb(Dictionary<string, string> values, string name) =>
        values.TryGetValue(name, out var v) && long.TryParse(v.Split(' ')[0], out var kb) ? kb >> 10 : -1;

    /// <summary>
    /// The window as GL has it. Not in there: the video, which has a plane of its own below, and Program's own message above. With a video,
    /// the TV's player gives a picture of it, and this puts the two together.
    /// </summary>
    private Answer Shot(Request request)
    {
        var scene = _testScene ?? throw new CannotException($"no scene{(_problem != null ? $", but this message: {TestLog.WithoutAddresses(_problem)}" : " yet")}");
        var picture = scene.Take(TimeSpan.FromSeconds(10));
        VideoPicture? video = null;
        string videoIs = "none is open";
        VideoRect rect = default;
        if (_testPlayer is { } player && player.Report() != null)
        {
            rect = player.Rect;
            if (request["video"] == "0") videoIs = "left out, as asked";
            else
            {
                try
                {
                    video = player.Capture(TimeSpan.FromSeconds(10));
                    videoIs = $"put into this picture from the TV's player, {video.Width}x{video.Height}: the two were not taken at the same moment";
                }
                catch (CannotException e) { videoIs = $"missing: {TestLog.WithoutAddresses(e.Message)}"; }
            }
        }
        var cover = picture.CoverOf(rect);
        var info = JsonSerializer.Serialize(new
        {
            window = $"{picture.Width}x{picture.Height}", video = videoIs, videoPlays = _testPlayer?.IsPlaying ?? false,
            videoRect = $"{rect.Mode} {rect.X},{rect.Y} {rect.Width}x{rect.Height}",
            clearInRect = Math.Round(cover.Clear, 4), coveredInRect = Math.Round(cover.Covered, 4),
            keyboardOnTop = _testInput?.IsOpen ?? false, messageOnTop = _problem is { } p ? TestLog.WithoutAddresses(p) : null,
        }, JsonLine);
        return new Answer(200, "image/png", picture.Png(request.Int("width", 0), video, rect), info);
    }

    /// <summary>
    /// The test build's own video, if it has one, as if the scene had asked for it, but behind the scene. It tells what the TV's player
    /// can do, without a server. The scene's next video closes it.
    /// </summary>
    private Answer Play()
    {
        var file = System.IO.Path.Combine(Current.DirectoryInfo.Resource, "test-video.mp4");
        if (_testPlayer is not { } player || !File.Exists(file)) throw new CannotException("no player, or no res/test-video.mp4 in this TPK");
        return OnUiThread(() =>
        {
            player.Execute(new PlayerCommand(PlayerCommandType.Open, file, 0, TestPlayer.Ours, 0, 0, true));
            return Answer.Text("opening");
        });
    }

    /// <summary>
    /// One of the clips in the TPK (app/clips), on the whole screen. The scene is out of sight meanwhile and knows nothing of it. With slow=1
    /// the line to it is slow from the 15th to the 35th second, too slow for the larger picture of the clip "mixed". With instead=1 it opens
    /// only when Quay opens a film, in place of that film and of every later one until stop=1: on Quay's own page, under its window.
    /// </summary>
    private Answer Clip(Request request)
    {
        if (_testPlayer is not { } player) throw new CannotException("no player");
        var layer = Window.Default.GetDefaultLayer();
        if (request["stop"] == "1")
            return OnUiThread(() =>
            {
                _instead = null;
                if (_rectBefore == null) return Answer.Text("films are films again");
                player.Execute(new PlayerCommand(PlayerCommandType.Close, null, 0, TestPlayer.Ours, 0, 0, false));
                if (_rectBefore is { } rect) player.SetVideoRect(rect);
                _rectBefore = null;
                layer.Visibility = true;
                return Answer.Text("closed");
            });
        if (_rectBefore == null && player.Report() != null) throw new CannotException("a video is open: Stop closes it");
        _clips ??= new Clips(System.IO.Path.Combine(Current.DirectoryInfo.Resource, "clips"));
        if (request["instead"] == "1")
        {
            _clips.Open(request["name"] ?? ""); // says so if there is none
            _instead = request["name"];
            return Answer.Text("the next film is this clip");
        }
        var url = request["slow"] == "1" ? _clips.Open(request["name"] ?? "", (15_000, 12_000), (35_000, 3_000), (long.MaxValue, 12_000)) : _clips.Open(request["name"] ?? "");
        return OnUiThread(() =>
        {
            _rectBefore ??= player.Rect;
            layer.Visibility = false;
            player.Execute(new PlayerCommand(PlayerCommandType.Open, url, 0, TestPlayer.Ours, 0, 0, true));
            player.SetVideoRect(new VideoRect(VideoMode.Fill, 0, 0, 0, 0));
            return Answer.Text("opening");
        });
    }

    /// <summary>Opens the last film again in a player of the test's own, see Opening.cs. Quay has to have closed it: the TV may have one decoder only.</summary>
    private Answer TimeOpening(Request request)
    {
        if (_testPlayer is not { Last: { } film } player) throw new CannotException("no film was open yet");
        if (player.Report() != null) throw new CannotException("a video is open: Stop closes it");
        int at = request.Int("at", (int)film.Position), buffer = request.Int("buffer", -1);
        var accurate = request["inexact"] != "1";
        TestLog.Write('I', $"opening, at {at} ms, buffer {buffer}, accurate {accurate}");
        var own = OnUiThread(() => new Tizen.Multimedia.Player { Display = new Tizen.Multimedia.Display(Window.Default) });
        return Answer.Json(JsonSerializer.Serialize(Opening.Time(own, film.Url, at, buffer, accurate), JsonLine));
    }

    /// <summary>tests/Faults, if this TPK has it. The process may end.</summary>
    private static unsafe Answer Fault(Request request)
    {
        var file = System.IO.Path.Combine(AppContext.BaseDirectory, "../lib/libfaults.so");
        if (!File.Exists(file)) throw new CannotException("no lib/libfaults.so in this TPK");
        int part = request.Int("part", 1), times = request.Int("times", 1);
        TestLog.Write('I', $"faults: part {part}, {times} times");
        var caught = ((delegate* unmanaged[Cdecl]<int, int, int>)NativeLibrary.GetExport(NativeLibrary.Load(file), "faults_run"))(part, times);
        TestLog.Write('I', $"faults: part {part}, {caught} of {times} caught");
        return Answer.Text($"part {part}: {caught} of {times} caught");
    }

    /// <summary>Into the window like the remote's, so the text field and the keyboard's rules see it too.</summary>
    private Answer PressKey(Request request)
    {
        var asked = request["name"] ?? "";
        var name = RemoteKeys.ByName.ContainsKey(asked) ? asked
            : RemoteKeys.ByName.FirstOrDefault(k => string.Equals(k.Value.ToString(), asked, StringComparison.OrdinalIgnoreCase)).Key
              ?? throw new CannotException($"no such key; there are {string.Join(", ", RemoteKeys.ByName.Values.Distinct())}");
        var hold = Math.Clamp(request.Int("hold", 80), 0, 20_000);
        var clock = Stopwatch.StartNew();
        Feed(name, Key.StateType.Down);
        // The TV's remote repeats after half a second, about ten times a second.
        for (var next = 500; next < hold; next += 100)
        {
            Thread.Sleep((int)Math.Max(0, next - clock.ElapsedMilliseconds));
            Feed(name, Key.StateType.Down);
        }
        Thread.Sleep((int)Math.Max(0, hold - clock.ElapsedMilliseconds));
        Feed(name, Key.StateType.Up);
        return Answer.Text(name);
    }

    private void Feed(string name, Key.StateType state) => OnUiThread(() =>
    {
        _remote.Pressing(name, state == Key.StateType.Down, Environment.TickCount64);
        _trace?.Fed(Number(name), state == Key.StateType.Down);
        // TizenFX has it, but not in public.
        using var key = (Key)Activator.CreateInstance(typeof(Key), BindingFlags.NonPublic | BindingFlags.Instance, null,
            new object[] { name, "", 0, 0, (uint)Environment.TickCount, state }, null)!;
        Window.Default.FeedKey(key);
        return true;
    });

    private Answer TypeText(Request request) => OnUiThread(() =>
    {
        if (_testInput is not { IsOpen: true } || _testField is not { } field) throw new CannotException("no text field is open");
        var text = field.Value.Text + request.Body;
        field.SetText(text, text.Length, text.Length);
        return Answer.Text($"{text.Length} characters in the field");
    });

    private static T OnUiThread<T>(Func<T> action)
    {
        var done = new TaskCompletionSource<T>(TaskCreationOptions.RunContinuationsAsynchronously);
        CoreApplication.Post(() =>
        {
            try { done.SetResult(action()); }
            catch (Exception e) { done.SetException(e); }
        });
        if (!done.Task.ContinueWith(_ => { }).Wait(10_000)) throw new CannotException("the UI thread does not answer");
        return done.Task.GetAwaiter().GetResult();
    }

    private static unsafe byte[] ReadPixels(GlContextInfo gl)
    {
        var pixels = new byte[gl.Width * gl.Height * 4];
        int before;
        Native.glGetIntegerv(0x8CAA /* GL_READ_FRAMEBUFFER_BINDING */, &before);
        glBindFramebuffer(0x8CA8 /* GL_READ_FRAMEBUFFER */, gl.Framebuffer);
        glBindBuffer(0x88EB /* GL_PIXEL_PACK_BUFFER */, 0);
        glPixelStorei(0x0D05 /* GL_PACK_ALIGNMENT */, 4);
        glPixelStorei(0x0D02 /* GL_PACK_ROW_LENGTH */, 0);
        while (glGetError() != 0) { }
        fixed (byte* p = pixels) glReadPixels(0, 0, gl.Width, gl.Height, 0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, p);
        var error = glGetError();
        glBindFramebuffer(0x8CA8, (uint)before);
        return error == 0 ? pixels : throw new CannotException($"glReadPixels: error 0x{error:x}");
    }

    [DllImport("GLESv2")] private static extern void glBindFramebuffer(int target, uint framebuffer);
    [DllImport("GLESv2")] private static extern void glBindBuffer(int target, uint buffer);
    [DllImport("GLESv2")] private static extern void glPixelStorei(int name, int value);
    [DllImport("GLESv2")] private static extern int glGetError();
    [DllImport("GLESv2")] private static extern unsafe void glReadPixels(int x, int y, int width, int height, int format, int type, void* pixels);
}
