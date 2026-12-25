using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Threading;
using DotKtX.Compose.Tizen.Host;
using static Screen;

/// <summary>
/// QuaySceneTest &lt;libtvscene.so&gt; &lt;part&gt; &lt;data folder&gt; &lt;height of the frames&gt; &lt;folder for pictures&gt; [folder of QuayTestServer]
///   ask        without a server's address: the app asks for one, and refuses one without HTTPS; Back leaves
///   sign-in    types the server's address and signs in two profiles with the remote, over HTTPS, and picks one on the Account page; measures memory; hides
///              and shows the app; loses the GL context
///   library    afterwards: opens a profile; its library comes through the sync while Home shows; opens the film and plays it. Another app
///              comes in front: the server still gets how far it was watched, a minute later the sync pauses, and once Quay shows again
///              it catches up. The server's Sentry gets how long the film took to start
///   restart    afterwards, without the server: shows the profiles, and opens one
///   leave      after sign-in, by an older version: its library comes, and it plays the film while the server refuses what it uploads
///   updated    after leave and restart, by this version: uploads that, and goes on with the film where the older version stopped
///   untrusted  the server's certificate is not trusted: the app must not talk to it
///   website    the address in the data folder is a real website: its certificate must be trusted
///   walk       after sign-in, with a library that measures itself (app/trace): the walk of app/trace/walk.py, 60 frames a second, into
///              trace.txt. QUAY_SWITCHES as in TvExperiment.kt
/// One process each, as on the TV. The app logs what it shows, without names (QuayScene.kt).
/// QuayTvScreens=shared: the library was built with the shared pages instead of Android TV's own, and the remote takes other ways there.
/// </summary>
internal static class Program
{
    private static readonly Services Host = new();
    private static HeadlessGl _gl = null!;
    private static NativeScene _scene = null!;
    private static GlContextInfo _surface;
    private static int _height;
    private static long _time = 1_000_000_000;
    private static int _drawn;
    private static string _pictures = "", _server = "";

    private static bool Older => !string.IsNullOrEmpty(Environment.GetEnvironmentVariable("QUAY_OLDER"));

    /// <summary>Whether the library shows Android TV's own pages. An older version's doesn't have them.</summary>
    private static bool AndroidTv => Environment.GetEnvironmentVariable("QuayTvScreens") != "shared" && !Older;

    private static int Main(string[] args)
    {
        CultureInfo.CurrentCulture = CultureInfo.InvariantCulture;
        NativeLibrary.SetDllImportResolver(typeof(NativeScene).Assembly, (_, _, _) => NativeLibrary.Load(Path.GetFullPath(args[0])));
        var data = Directory.CreateDirectory(args[2]).FullName;
        _height = int.Parse(args[3]);
        _pictures = Directory.CreateDirectory(args[4]).FullName;
        if (args.Length > 5) _server = Path.GetFullPath(args[5]);
        _gl = new HeadlessGl();
        MakeSurface();
        Console.WriteLine($".NET {Environment.Version}, {RuntimeInformation.ProcessArchitecture}, {_gl.Version}");
        if (args[1] is "untrusted") File.WriteAllText(Path.Combine(data, "server.txt"), File.ReadAllText(Path.Combine(_server, "address.txt")));

        var before = Memory();
        var clock = Stopwatch.StartNew();
        _scene = new NativeScene(Host, data, Directory.CreateDirectory(Path.Combine(data, "cache")).FullName, "de-AT",
            new SceneDevice("Test TV", "Europe/Vienna", null, 60));
        Host.TextInput.StateChanged += _scene.SetTextInputState;
        try { _scene.Init(_surface, _height / 540f); }
        catch { Log(); throw; }
        var created = clock.ElapsedMilliseconds;
        Check("the first frame is drawn", Frame());
        Console.WriteLine($"     start-up: scene created {created} ms, first frame done {clock.ElapsedMilliseconds} ms");
        switch (args[1])
        {
            case "ask": Ask(); break;
            case "sign-in": SignIn(before); break;
            case "library": Library(); break;
            case "restart": Restart(); break;
            case "leave": Leave(); break;
            case "updated": Updated(); break;
            case "untrusted": Untrusted(); break;
            case "website": Website(); break;
            case "walk": Walk(); break;
            default: throw new ArgumentException(args[1]);
        }
        Check($"no GL error", HeadlessGl.Error() == 0);
        _scene.Dispose();
        Log();
        foreach (var error in Host.Lines().Where(l => l[0] == '3')) Check(error, false);
        Console.WriteLine(Failures == 0 ? $"Quay scene test passed: {args[1]}" : $"{Failures} checks failed: {args[1]}");
        return Failures == 0 ? 0 : 1;
    }

    private static void Log()
    {
        foreach (var line in Host.Lines()) Console.WriteLine("     log: " + line);
    }

    private static void Ask()
    {
        Shows("asking for the server");
        See("ask-1");
        Check("something is drawn", Ink(200, 100, 560, 340) > 1);
        foreach (var key in new[] { RemoteKey.Down, RemoteKey.Up, RemoteKey.Up, RemoteKey.Down, RemoteKey.Right, RemoteKey.Left, RemoteKey.Play, RemoteKey.Digit1, RemoteKey.Red }) Press(key);
        Check("the app is still there", !Host.Exited);

        for (var i = 0; i < 3; i++) Press(RemoteKey.Up);
        Check("moving to the field does not open the keyboard", !Host.TextInput.IsOpen);
        Remote("Return");
        Check("OK does", Host.Field is { Shown: true, Opened: { Layout: TextLayout.Url, Action: TextAction.Go } });
        Check("... with nothing typed", Host.Field!.Opened!.Text == (AndroidTv ? "https://" : ""));
        if (AndroidTv) Host.Field!.SetText("http://quay.example.test", 24, 24);
        else Host.Field!.Type("http://quay.example.test");
        Remote("Return");
        Check("Go closes it", !Host.TextInput.IsOpen);
        Rest(5);
        See("ask-2-refused");
        if (AndroidTv) Press(RemoteKey.Up); // The button has the focus now.
        Remote("Return");
        Check("the address is still there", Host.Field.Opened is { Text: "http://quay.example.test" });
        Remote("XF86Back");
        Check("Back closes the keyboard and not the app", !Host.TextInput.IsOpen && !Host.Exited);
        Press(RemoteKey.Back);
        Check("Back leaves it", Host.Exited);
    }

    private static void SignIn(long before)
    {
        Shows("asking for the server");
        Rest(5);
        Remote("Return");
        Check("OK on the address opens the keyboard", Host.Field is { Shown: true });
        // Android TV's field has "https://" already, and the cursor behind it.
        var address = File.ReadAllText(Path.Combine(_server, "address.txt"));
        Host.Field!.Type(AndroidTv ? address.Replace("https://", "") : address);
        for (var i = 0; i < 6; i++) Frame();
        See("sign-in-0-address");
        Remote("Return");
        Shows("showing a code");
        Check("the server is asked for the code's approval", Wait(() => Polls() > 0));
        Check("... and is told the TV's name", File.ReadAllText(Path.Combine(_server, "pairing.txt")).Contains("Test TV"));
        Rest();
        See("sign-in-1-code");
        for (var i = 0; i < (AndroidTv ? 2 : 1); i++) Press(AndroidTv ? RemoteKey.Down : RemoteKey.Up);
        Press(RemoteKey.Enter);
        Check($"\"Sign in on this TV\" opens the page in the TV's browser: {Host.Opened}", Host.Opened == "https://quay.example.test/pair");

        Answer("approved");
        Shows("signed in");
        Rest();
        See("sign-in-2-signed-in");
        AtRest("signed in", before);

        OpenAccount();
        See("sign-in-3-account");
        Press(RemoteKey.Right); // "Add profile", beside the only one
        Press(RemoteKey.Enter);
        Shows("showing a code");
        for (var i = 0; i < 6; i++) Frame();
        // By now the server has named its Sentry, and keys are what a replay is made for.
        var codeFrom = Now();
        Press(RemoteKey.Up);
        Press(RemoteKey.Down);
        For(3);
        var codeTo = Now();
        Answer("approved-bob");
        Shows("signed in");
        Rest();
        AtRest("on Home with two profiles", before);

        // ---- the TV's owner goes to another app and comes back, which the host tells on another thread ----
        FromElsewhere(AppEvent.Hidden);
        FromElsewhere(AppEvent.LowMemory);
        FromElsewhere(AppEvent.Shown);
        Check("the app is drawn again", Frame());
        Rest();

        // ---- the TV takes the GL context away and gives a new one ----
        _scene.Dispose();
        _gl.Destroy();
        _gl = new HeadlessGl();
        MakeSurface();
        try { _scene.Init(_surface, _height / 540f); }
        catch { Log(); throw; }
        Check("a new GL context is drawn into", Frame());
        Rest();
        See("sign-in-4-new-context");
        OpenAccount();
        See("sign-in-5-two-profiles");
        Host.Forget();
        Press(RemoteKey.Left);
        Press(RemoteKey.Enter);
        Shows("signed in");
        Rest();
        See("sign-in-6-picked");
        // The versions up to 0.4.0 take none.
        if (!Older)
        {
            Check("the server's Sentry gets pictures of the pages", Wait(() => Pictures().Length > 0));
            For(10); // the last of them
            Keep("sign-in");
            Check($"... of which none was taken while the code showed: {string.Join(" ", Pictures().Select(p => p.Time - codeFrom))}, of {codeTo - codeFrom} ms",
                !Pictures().Any(p => p.Time >= codeFrom && p.Time <= codeTo));
        }
        LeaveHome();
        Check("Back leaves the app from Home", Host.Exited);
    }

    /// <summary>
    /// From the top of Home, where the remote is on "Start watching": Back leads to Home in the rail, and Account is below Search there.
    /// The versions up to 0.4.0 have Account beside "Start watching", and their first Left goes to a button of the title before, which
    /// can't be seen (docs/tizen-dotnet.md). On the page, the open profile has the focus.
    /// </summary>
    private static void OpenAccount()
    {
        if (Older)
        {
            Press(RemoteKey.Left);
            Press(RemoteKey.Left);
        }
        else
        {
            // Back leads to the menu, onto Home. Android TV has Account right below it, the shared rail one further.
            Press(RemoteKey.Back);
            Press(RemoteKey.Down);
            if (!AndroidTv) Press(RemoteKey.Down);
        }
        Press(RemoteKey.Enter);
        Rest();
    }

    /// <summary>From the button of Home's first picture to its title's page.</summary>
    private static void OpenFirst()
    {
        if (!AndroidTv) Press(RemoteKey.Right); // "More", beside "Start watching". Android TV has only "Explore".
        Press(RemoteKey.Enter);
        Rest(100);
    }

    /// <summary>From the top of Home, Back leads to the menu first. The versions up to 0.4.0 leave the app at once.</summary>
    private static void LeaveHome()
    {
        if (!Older) Press(RemoteKey.Back);
        Check("the app is still there", !Host.Exited);
        Press(RemoteKey.Back);
    }

    private static void Library()
    {
        var started = Now();
        Shows("choosing a profile");
        Rest();
        Press(RemoteKey.Enter);
        Shows("signed in");
        Rest();
        See("library-1-before");
        var before = _drawn;
        Answer("library");
        Check("Home changes when the library comes", Wait(() => _drawn > before));
        Rest(200);
        See("library-2-home");
        OpenFirst();
        See("library-3-film");

        Press(RemoteKey.Enter); // "Watch now", which only a title with a video has
        Check("the film plays", Wait(() => Host.Playing is { Url: "https://stream.example.test/film.m3u8?surround=only&video=hevc" }));
        for (var second = 600; second < 620; second++) Plays(second);
        Heard();
        See("library-4-playing");
        Behind();
        Press(RemoteKey.Play);
        Plays(800);
        Heard();
        Press(RemoteKey.Stop);
        Check("Stop closes the player", Wait(() => Host.Playing == null));
        Check("the server gets how far it was watched", Wait(() => Uploaded(800)));
        Console.WriteLine($"     uploaded, in seconds: {Uploads()}");
        // Twenty seconds after the start at the earliest.
        Check("the server's Sentry gets how long the film took to start", Wait(() => Reports().Contains("\"name\":\"playback.startup\"")));
        Check("... and by whom it was watched, by id and not by name, in a report as Sentry wants it",
            Reports().StartsWith('\n') && Reports().Contains("\"user.id\"") && !Reports().Contains("\"user.name\"") && !Reports().Contains("\"username\""));
        Check("... on which TV", Reports().Contains("Test TV"));
        // Under QEMU a frame takes longer than a recording goes on after a key. There, signing in has pictures and this may have none.
        if (RuntimeInformation.ProcessArchitecture == Architecture.X64) Check("it gets pictures of the pages", Wait(() => Pictures().Any(p => p.Time > started)));
        Console.WriteLine($"     pictures of this part: {Pictures().Count(p => p.Time > started)}");
        Keep("library");
        foreach (Match m in Regex.Matches(Reports(), "\"replay\\.capture\".*")) Console.WriteLine("     " + m.Value[..Math.Min(m.Length, 900)]);
        Rest(100);
        See("library-5-stopped");
        Check("the film's page has the text that came meanwhile", AndroidTv ? Ink(48, 158, 170, 18) > 1 : Ink(260, 236, 190, 15) > 1);
        Press(RemoteKey.Back);
        Rest();
        LeaveHome();
        Check("Back leaves the film, then the app", Host.Exited);
    }

    /// <summary>
    /// Another app comes in front while the film plays, and nothing is drawn, as on the TV. The film has only just got to where it
    /// stands, so that the app's regular saves, every ten seconds, hardly have it.
    /// </summary>
    private static void Behind()
    {
        Check("the sync is on", Streams() == 1);
        Plays(700);
        Heard();
        FromElsewhere(AppEvent.Hidden);
        var clock = Stopwatch.StartNew();
        Check("behind another app the film pauses", Host.LastType == PlayerCommandType.Pause);
        Check("... and the server gets where it stood", Sleep(30, () => Uploaded(700)));
        Console.WriteLine($"     uploaded, in seconds: {Uploads()}");
        Check("the sync is still on then", Streams() == 1);
        var paused = Sleep(120, () => Streams() == 0);
        Check($"the sync pauses after {clock.Elapsed.TotalSeconds:F0} s", paused && clock.Elapsed.TotalSeconds >= 59);
        Answer("overview");
        Thread.Sleep(1000);
        Check("it stays off", Streams() == 0);
        FromElsewhere(AppEvent.Shown);
        Check("in front again, the sync is on", Wait(() => Streams() == 1));
    }

    private static void Plays(int second, bool playing = true)
    {
        _scene.SetPlayerState(new ScenePlayerState
        {
            RequestId = Host.Playing!.RequestId, Phase = ScenePlayerPhase.Ready, PlayWhenReady = playing, VideoWidth = 1920, VideoHeight = 1080,
            PositionMs = second * 1000, DurationMs = 7_200_000, CommandId = Host.LastCommand,
        });
        Frame();
    }

    /// <summary>The app looks a few times a second where the player stands.</summary>
    private static void Heard()
    {
        for (var clock = Stopwatch.StartNew(); clock.Elapsed.TotalSeconds < 1;) Frame();
    }

    /// <summary>Waits without a frame.</summary>
    private static bool Sleep(int seconds, Func<bool> until)
    {
        for (var clock = Stopwatch.StartNew(); clock.Elapsed.TotalSeconds < seconds; Thread.Sleep(50))
            if (until()) return true;
        return false;
    }

    private static void Restart()
    {
        Shows("choosing a profile");
        Rest();
        See("restart-1-profiles");
        Press(RemoteKey.Enter);
        Shows("signed in");
        Rest();
        See("restart-2-signed-in");
    }

    private static void Leave()
    {
        OpenFilm("leave", library: true);
        Play("film.m3u8?surround=only&video=hevc");
        Plays(650);
        // It saves every ten seconds, and when the player closes.
        Check("the server gets how far it was watched", Wait(() => Uploaded(650)));
        Answer("refuse");
        Thread.Sleep(1000); // The server looks for answers twenty times a second.
        Plays(700);
        Check("the server refuses the next one", Wait(() => Refused() > 0));
        Plays(750);
        Heard();
        Stop();
        See("leave-3-stopped");
        Press(RemoteKey.Back);
        Rest();
        LeaveHome();
        Check("Back leaves the film, then the app", Host.Exited);
        Check("the server has nothing of the last two", !Uploaded(700) && !Uploaded(750));
    }

    private static void Updated()
    {
        Check("the server has nothing yet", !Uploaded(700) && !Uploaded(750));
        Answer("accept");
        OpenFilm("updated");
        Check("the server gets what the older version left", Wait(() => Uploaded(750)));
        Console.WriteLine($"     uploaded, in seconds: {Uploads()}");
        Play("film.m3u8?surround=only&video=hevc");
        // A film that goes on somewhere opens paused, and moves there once it is open.
        Plays(0, playing: false);
        Wait(() => Host.Sought != null);
        Check($"... which goes on from second {Host.Sought / 1000}", Host.Sought == 750_000);
        Plays(800);
        Heard();
        Stop();
        Check("... and what comes after", Wait(() => Uploaded(800)));
    }

    /// <summary>From the profiles to the film's page, where the remote is on "Watch now".</summary>
    private static void OpenFilm(string pictures, bool library = false)
    {
        Shows("choosing a profile");
        Rest();
        Press(RemoteKey.Enter);
        Shows("signed in");
        Rest();
        var before = _drawn;
        if (library)
        {
            Answer("library");
            Check("Home changes when the library comes", Wait(() => _drawn > before));
            Rest(200);
        }
        See($"{pictures}-1-home");
        OpenFirst();
        See($"{pictures}-2-film");
    }

    private static void Play(string stream)
    {
        Press(RemoteKey.Enter);
        Check("the film plays", Wait(() => Host.Playing?.Url == "https://stream.example.test/" + stream));
    }

    private static void Stop()
    {
        Press(RemoteKey.Stop);
        Check("Stop closes the player", Wait(() => Host.Playing == null));
        Rest(100);
    }

    private static void Untrusted()
    {
        Shows("showing a code");
        Check("the app refuses the certificate", Wait(() => Host.Said("network: TLS")));
        Check("the server hears nothing", Polls() == 0);
        See("untrusted");
    }

    private static void Website()
    {
        Shows("showing a code");
        // The site doesn't know Quay, so there is no code. Long enough for several tries.
        var clock = Stopwatch.StartNew();
        Wait(() => clock.Elapsed.TotalSeconds > 20 || Host.Said("network: "));
        Check("no network or certificate problem", !Host.Said("network: "));
        See("website");
    }

    private static readonly List<string> Trace = new();

    /// <summary>As the TV's screen: a frame every 16.7 ms, and a key only when one begins.</summary>
    private static void AtSixty(int milliseconds, Func<bool>? done = null)
    {
        for (var end = Stopwatch.GetTimestamp() + milliseconds * 1_000_000L; Stopwatch.GetTimestamp() < end && done?.Invoke() != true;)
        {
            var start = Stopwatch.GetTimestamp();
            _time = start;
            var drew = _scene.Render(_surface, start);
            Trace.Add($"H 4 {start} {Stopwatch.GetTimestamp()} {(drew ? 1 : 0)}");
            Host.RunWork();
            while (Stopwatch.GetTimestamp() - start < 16_600_000) Thread.Sleep(1);
        }
    }

    private static unsafe void Walk()
    {
        var library = NativeLibrary.Load(Path.GetFullPath(Environment.GetCommandLineArgs()[1]));
        var set = (delegate* unmanaged[Cdecl]<int, void>)NativeLibrary.GetExport(library, "quay_trace_set");
        var read = (delegate* unmanaged[Cdecl]<long*, int, int>)NativeLibrary.GetExport(library, "quay_trace_read");
        var switches = int.Parse(Environment.GetEnvironmentVariable("QUAY_SWITCHES") ?? "0");
        set(switches);
        Shows("choosing a profile");
        Rest();
        Press(RemoteKey.Enter);
        Shows("signed in");
        Answer("many");
        AtSixty(15_000);
        See("walk-0-home");
        set(switches | 1);
        void Step(int number, RemoteKey? key, int times, int gap)
        {
            Trace.Add($"H 5 {Stopwatch.GetTimestamp()} {number} 0");
            for (var i = 0; i < times; i++)
            {
                if (key is { } k)
                {
                    var start = Stopwatch.GetTimestamp();
                    Trace.Add($"H 1 {start} {(int)k} 1");
                    Trace.Add($"H 2 {start} {(int)k * 10 + 1} 0");
                    _scene.OnKey(new RemoteKeyEvent(k, RemoteKeyAction.Down, false, k.ToString(), 0, 0));
                    Trace.Add($"H 3 {start} {(int)k * 10 + 1} {Stopwatch.GetTimestamp()}");
                    AtSixty(80);
                    _scene.OnKey(new RemoteKeyEvent(k, RemoteKeyAction.Up, false, k.ToString(), 0, 0));
                }
                AtSixty(gap - (key == null ? 0 : 80));
            }
        }
        Step(1, null, 1, 3000);
        // As walk.py: a row's title takes the focus only in the shared pages.
        var perRow = AndroidTv ? 1 : 2;
        Step(2, RemoteKey.Down, 10 * perRow, 600);
        See("walk-1-down");
        Step(3, RemoteKey.Up, 10 * perRow, 600);
        Step(4, RemoteKey.Down, perRow, 500); // this Home has no "Continue watching"
        Step(5, RemoteKey.Right, 15, 400);
        See("walk-2-right");
        Step(8, RemoteKey.Enter, 1, 2500);
        See("walk-3-page");
        Step(9, RemoteKey.Down, 10, 500);
        See("walk-4-page-down");
        Step(10, RemoteKey.Up, 10, 500);
        Step(11, RemoteKey.Back, 1, 2000);
        var rows = new long[200_000];
        int length;
        fixed (long* to = rows) length = Math.Min(read(to, rows.Length), rows.Length);
        Check($"the library wrote down its frames: {length / 14}", length > 14 * 100);
        for (var at = 0; at + 14 <= length; at += 14) Trace.Add("L " + string.Join(" ", rows[at..(at + 14)]));
        File.WriteAllLines(Path.Combine(_pictures, "trace.txt"), Trace);
    }

    // ---- the host ----

    private static void MakeSurface()
    {
        var width = _height * 16 / 9;
        _surface = HeadlessGl.Info(_gl.MakeFramebuffer(width, _height), width, _height);
    }

    /// <summary>
    /// In ns. Home's first picture zooms for ten seconds. Under QEMU a frame of that takes seconds, so there it gets fewer of them.
    /// </summary>
    private static readonly long FrameTime = RuntimeInformation.ProcessArchitecture == Architecture.X64 ? 50_000_000 : 250_000_000;

    private static bool Frame()
    {
        _time += FrameTime;
        var drew = _scene.Render(_surface, _time);
        Host.RunWork();
        if (drew)
        {
            _drawn++;
            HeadlessGl.Finish(); // as a swap would
        }
        else Thread.Sleep(10); // for the threads that wait for the network
        return drew;
    }

    /// <summary>In seconds. See <see cref="FrameTime"/>.</summary>
    private static readonly int Patience = RuntimeInformation.ProcessArchitecture == Architecture.X64 ? 120 : 600;

    private static bool Wait(Func<bool> until)
    {
        for (var clock = Stopwatch.StartNew(); clock.Elapsed.TotalSeconds < Patience;)
        {
            Frame();
            if (until()) return true;
        }
        return false;
    }

    private static void Shows(string state) => Check($"it is {state}", Wait(() => Host.State == state));

    /// <summary>Until nothing is drawn for a while: the focus ring looks twice a second where to go.</summary>
    /// <param name="calls">fewer where a text field has the focus: its cursor blinks</param>
    private static void Rest(int calls = 20)
    {
        int quiet = 0, drawn = 0;
        var clock = Stopwatch.StartNew();
        var rests = Wait(() =>
        {
            if (Frame()) (quiet, drawn) = (0, drawn + 1);
            else quiet++;
            return quiet > calls;
        });
        Check($"it comes to rest after {drawn} drawn frames in {clock.Elapsed.TotalSeconds:F0} s", rests);
    }

    private static void Press(RemoteKey key)
    {
        foreach (var action in new[] { RemoteKeyAction.Down, RemoteKeyAction.Up })
        {
            _scene.OnKey(new RemoteKeyEvent(key, action, false, key.ToString(), 0, 0));
            for (var i = 0; i < 6; i++) Frame();
        }
    }

    /// <summary>A key as the TV's window gets it: the host decides whether the scene or the keyboard is to have it.</summary>
    private static void Remote(string name)
    {
        var key = name == "Return" ? RemoteKey.Enter : RemoteKey.Back;
        foreach (var down in new[] { true, false })
        {
            if (Host.TextInput.IsForScene(name, down, _time / 1_000_000))
                _scene.OnKey(new RemoteKeyEvent(key, down ? RemoteKeyAction.Down : RemoteKeyAction.Up, false, name, 0, 0));
            else Host.Field!.Send(name, down);
            for (var i = 0; i < 6; i++) Frame();
        }
    }

    private static void FromElsewhere(AppEvent e)
    {
        var thread = new Thread(() => _scene.AppEvent(e));
        thread.Start();
        thread.Join();
    }

    private static void See(string picture)
    {
        Screen.See((int)_surface.Framebuffer, _surface.Width, _surface.Height, _height / 540f);
        Save(_pictures, picture);
    }

    private static void AtRest(string when, long before)
    {
        // Not measured on a clock: how many of the host's calls draw although nothing happens.
        var drawn = Enumerable.Range(0, 200).Count(_ => Frame());
        Check($"{when}: {drawn} of 200 frames drawn while nothing happens", drawn < 20);
        _scene.OnKey(new RemoteKeyEvent(RemoteKey.Info, RemoteKeyAction.Down, true, "XF86Info", 0, 0)); // collects garbage
        for (var i = 0; i < 5; i++) Frame();
        var now = Memory();
        Console.WriteLine($"     memory at rest, {when}: {now / 1024} MB in this process, {before / 1024} MB of it before the library was loaded ({Memory("RssAnon") / 1024} MB data, {Memory("RssFile") / 1024} MB files)");
    }

    /// <summary>In KB, with the emulator's own under QEMU.</summary>
    private static long Memory(string part = "VmRSS") =>
        long.Parse(File.ReadLines("/proc/self/status").First(l => l.StartsWith(part)).Split(' ', StringSplitOptions.RemoveEmptyEntries)[^2]);

    // ---- the server ----

    private static int Streams() => int.Parse(File.ReadAllText(Path.Combine(_server, "streams.txt")));

    /// <summary>Every position that the server got.</summary>
    private static string Uploads() => string.Join(" ", Regex.Matches(File.ReadAllText(Path.Combine(_server, "uploads.txt")),
        "\"position_seconds\":\\s*([0-9]+)").Select(m => m.Groups[1].Value));

    private static bool Uploaded(int second) => Uploads().Split(' ').Contains($"{second}");

    /// <summary>What was wrong with one, if anything, and on the next lines all that came.</summary>
    private static string Reports() => File.ReadAllText(Path.Combine(_server, "sentry.txt"));

    /// <summary>Of the replays that the server's Sentry got.</summary>
    private static (long Time, string File)[] Pictures() =>
        (File.Exists(Path.Combine(_server, "replays.txt")) ? File.ReadAllLines(Path.Combine(_server, "replays.txt")) : Array.Empty<string>())
        .Select(l => l.Split(' ', 3)).Select(l => (long.Parse(l[0]), l[2])).ToArray();

    /// <summary>Copies them to the test's own pictures.</summary>
    private static void Keep(string part)
    {
        var folder = Directory.CreateDirectory(Path.Combine(_pictures, "replays-" + part)).FullName;
        foreach (var (_, file) in Pictures()) File.Copy(file, Path.Combine(folder, Path.GetFileName(file)), true);
    }

    private static long Now() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    /// <summary>Goes on drawing for so many seconds.</summary>
    private static void For(int seconds)
    {
        for (var clock = Stopwatch.StartNew(); clock.Elapsed.TotalSeconds < seconds;) Frame();
    }

    private static int Refused() => int.Parse(File.ReadAllText(Path.Combine(_server, "refused.txt")));

    private static int Polls() => int.Parse(File.ReadAllText(Path.Combine(_server, "polls.txt")));

    private static void Answer(string answer) => File.AppendAllText(Path.Combine(_server, "answers.txt"), answer + "\n");

    private sealed class Services : ISceneServices
    {
        private readonly List<string> _log = new();
        private readonly Queue<Action> _work = new();

        public Services() => TextInput = new TextInput(() => Field = new FakeTextField());

        /// <summary>The host's own, with a keyboard that the test types on.</summary>
        public TextInput TextInput { get; }
        public FakeTextField? Field { get; private set; }

        /// <summary>What the TV host does on its UI thread.</summary>
        public void RunWork()
        {
            while (true)
            {
                Action next;
                lock (_work)
                {
                    if (_work.Count == 0) return;
                    next = _work.Dequeue();
                }
                next();
            }
        }

        public bool Exited { get; private set; }
        public string? Opened { get; private set; }

        /// <summary>How the player was opened, until it is closed. The scene hears from it only what the test says.</summary>
        public PlayerCommand? Playing { get; private set; }
        /// <summary>Where the app last moved it to.</summary>
        public long? Sought { get; private set; }
        public long LastCommand { get; private set; }
        public PlayerCommandType LastType { get; private set; }

        /// <summary>What the app said last that it shows.</summary>
        public string? State { get; private set; }

        public void Forget() => State = null;

        public void Log(int level, string message)
        {
            lock (_log) _log.Add($"{level} {message}");
            if (message.StartsWith("quay: ")) State = message["quay: ".Length..];
        }

        public bool Said(string what) { lock (_log) return _log.Any(l => l.Contains(what)); }
        public List<string> Lines() { lock (_log) return _log.ToList(); }
        public void Exit() => Exited = true;
        public void OpenBrowser(string url) => Opened = url;
        public void Player(PlayerCommand command)
        {
            (LastCommand, LastType) = (command.CommandId, command.Type);
            if (command.Type == PlayerCommandType.Open) (Playing, Sought) = (command, null);
            if (command.Type == PlayerCommandType.Seek) Sought = command.PositionMs;
            if (command.Type == PlayerCommandType.Close) Playing = null;
        }

        public void SetVideoRect(VideoRect rect) { }
        void ISceneServices.TextInput(TextInputRequest request) { lock (_work) _work.Enqueue(() => TextInput.Execute(request)); }
    }
}
