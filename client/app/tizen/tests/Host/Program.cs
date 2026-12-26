using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using DotKtX.Compose.Tizen.Host;
using DotKtX.Compose.Tizen.Player;
using Quay.Host;

// When the TV app asks for the screen to stay on, and when it lets go: the TV's own player bridge on a player without video.
var failures = 0;
const string Url = "https://example.org/master.m3u8";

var parts = new Dictionary<string, Action<Session>>
{
    ["pause"] = t =>
    {
        t.Open(1, Url);
        t.Expect("a playing video keeps the screen on", true);
        t.Do(PlayerCommandType.Pause);
        t.Expect("a paused one doesn't", false);
        t.Do(PlayerCommandType.Seek, 60_000);
        t.WaitFor("seeks", s => s is { PositionMs: 60_000, Buffering: false });
        t.Do(PlayerCommandType.Play);
        t.Expect("it does when it plays on", true);
        t.Do(PlayerCommandType.Seek, 90_000);
        t.WaitFor("seeks", s => s is { PositionMs: >= 90_000, Buffering: false });
        t.Asked("asked for once each time", true, false, true);
    },
    ["opens paused"] = t =>
    {
        t.Open(1, Url, play: false);
        t.WaitFor("opens", s => s.Phase == ScenePlayerPhase.Ready);
        t.Asked("nothing plays, nothing is asked for");
    },
    ["waits for more"] = t =>
    {
        t.Open(1, Url + "?stall=300");
        t.WaitFor("stands still", s => s is { Phase: ScenePlayerPhase.Ready, Buffering: true, PositionMs: > 0 });
        t.WaitFor("goes on", s => s is { Buffering: false, PositionMs: > 400 });
        t.Asked("the screen stays on", true);
    },
    ["end"] = t =>
    {
        t.Open(1, Url + "?duration=500");
        t.WaitFor("ends", s => s.Phase == ScenePlayerPhase.Ended);
        t.Asked("until the end", true, false);
    },
    ["error"] = t =>
    {
        t.Open(1, Url + "?error=network&errorAt=300");
        t.WaitFor("fails", s => s.Phase == ScenePlayerPhase.Failed);
        t.Asked("until the error", true, false);
        t.Open(2, Url + "?error=source");
        t.WaitFor("doesn't open", s => s is { RequestId: 2, Phase: ScenePlayerPhase.Failed });
        t.Asked("not for one that doesn't open", true, false);
    },
    ["closing"] = t =>
    {
        t.Open(1, Url);
        t.Expect("plays", true);
        t.Do(PlayerCommandType.Close, request: 7);
        t.Expect("closing another stream changes nothing", true);
        t.Do(PlayerCommandType.Close);
        t.Expect("lets go when it is closed", false);
        t.Open(2, Url);
        t.Expect("the next one", true);
        t.Open(3, Url, play: false);
        t.Expect("lets go when a paused one replaces it", false);
        Thread.Sleep(200); // What the closed ones still have to say must not count.
        t.Asked("in this order", true, false, true, false);
    },
    ["leaving the app"] = t =>
    {
        t.Open(1, Url);
        t.Expect("plays", true);
        t.Player.Dispose();
        t.Asked("lets go", true, false);
    },
};

var threads = parts.Select(part => new Thread(() =>
{
    using var session = new Session((what, ok, details) =>
    {
        if (!ok) Interlocked.Increment(ref failures);
        Console.WriteLine($"{(ok ? "ok  " : "FAIL")} {part.Key}: {what}{(ok ? "" : "  " + details)}");
    });
    try { part.Value(session); }
    catch (Exception e)
    {
        Interlocked.Increment(ref failures);
        Console.WriteLine($"FAIL {part.Key}: {e}");
    }
})).ToList();
threads.ForEach(t => t.Start());
threads.ForEach(t => t.Join());
Console.WriteLine(failures == 0 ? "host test passed" : $"{failures} checks failed");
return failures == 0 ? 0 : 1;

internal sealed class Session : IDisposable
{
    private readonly Action<string, bool, string> _check;
    private readonly List<bool> _asked = new();
    private int _requestId;
    private volatile ScenePlayerState? _last;

    public Session(Action<string, bool, string> check)
    {
        _check = check;
        Player = new AwakePlayer(new PlayerBridge(() => new FakeMediaBackend()), on => { lock (_asked) _asked.Add(on); });
        Player.StateChanged += s => _last = s;
    }

    public AwakePlayer Player { get; }

    private bool[] All { get { lock (_asked) return _asked.ToArray(); } }

    public void Open(int id, string url, bool play = true)
    {
        _requestId = id;
        Player.Execute(new PlayerCommand(PlayerCommandType.Open, url, 0, id, -1, 0, play));
    }

    public void Do(PlayerCommandType type, long position = 0, int? request = null) =>
        Player.Execute(new PlayerCommand(type, null, position, request ?? _requestId, -1, 0, false));

    public void Expect(string what, bool on) => Wait(what, () => All.LastOrDefault() == on);

    public void WaitFor(string what, Func<ScenePlayerState, bool> ok) => Wait(what, () => _last is { } s && ok(s));

    /// <summary>All that was asked for so far.</summary>
    public void Asked(string what, params bool[] all) => _check(what, All.SequenceEqual(all), string.Join(", ", All));

    private void Wait(string what, Func<bool> ok)
    {
        var clock = Stopwatch.StartNew();
        while (!ok() && clock.ElapsedMilliseconds < 5000) Thread.Sleep(2);
        _check(what, ok(), $"{string.Join(", ", All)}; {_last}");
    }

    public void Dispose() => Player.Dispose();
}
