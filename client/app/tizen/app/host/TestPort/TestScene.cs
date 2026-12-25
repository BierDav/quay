using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Threading;
using System.Threading.Tasks;
using DotKtX.Compose.Tizen.Host;

namespace Quay.Host.TestPort;

/// <summary>
/// The scene with a look at its frames: how long they take, and a copy of one when somebody asks. The scene draws only what has
/// changed, and what the surface has between two frames is not defined. So when nothing moves, a density that is different in its last
/// digit makes it draw all again.
/// </summary>
internal sealed class TestScene : IComposeSceneHost
{
    private readonly IComposeSceneHost _scene;
    private readonly Func<GlContextInfo, byte[]> _read;
    private readonly Timeline? _trace;
    private TaskCompletionSource<Picture>? _wanted;
    private int _waited;
    private bool _ready;
    private float _density;
    private long _last; // when the previous frame began, if it changed anything
    private long _calls, _drawn, _alive;

    /// <param name="read">the framebuffer's pixels, on the GL thread</param>
    public TestScene(IComposeSceneHost scene, Func<GlContextInfo, byte[]> read, Timeline? trace = null) => (_scene, _read, _trace) = (scene, read, trace);

    /// <summary>What the scene takes for a frame that changes, on the processor.</summary>
    public FrameTimes Work { get; } = new();
    /// <summary>From one such frame to the next, when they follow each other: what somebody sees.</summary>
    public FrameTimes Intervals { get; } = new();
    public event Action<string>? Reached;

    public object Report()
    {
        var alive = Interlocked.Read(ref _alive);
        return new
        {
            calls = Interlocked.Read(ref _calls), drawn = Interlocked.Read(ref _drawn),
            lastCallMsAgo = alive == 0 ? -1 : (long)Ms(alive, Stopwatch.GetTimestamp()),
            work = Work.Report(), intervals = Intervals.Report(),
        };
    }

    /// <summary>The next frame, on any thread.</summary>
    public Picture Take(TimeSpan patience)
    {
        var mine = new TaskCompletionSource<Picture>(TaskCreationOptions.RunContinuationsAsynchronously);
        var wanted = Interlocked.CompareExchange(ref _wanted, mine, null) ?? mine;
        if (wanted.Task.Wait(patience)) return wanted.Task.Result;
        Interlocked.CompareExchange(ref _wanted, null, wanted);
        throw new CannotException(Interlocked.Read(ref _alive) == 0 ? "no frame yet: GL has not started" : "no frame: GL does not go on, or the app is not on the screen");
    }

    public void Init(in GlContextInfo gl, float density)
    {
        Reached?.Invoke("sceneInit");
        _ready = false;
        _scene.Init(gl, _density = density);
        _ready = true;
        Reached?.Invoke("sceneReady");
    }

    public bool Render(in GlContextInfo gl, long nanoTime)
    {
        var wanted = Volatile.Read(ref _wanted);
        if (wanted == null) _waited = 0;
        else if (++_waited % 30 == 4 && _ready) _scene.Init(gl, _density = MathF.BitIncrement(_density));

        _trace?.BeforeFrame();
        var start = Stopwatch.GetTimestamp();
        Interlocked.Exchange(ref _alive, start);
        var drawn = _scene.Render(gl, nanoTime);
        _trace?.Frame(start, Stopwatch.GetTimestamp(), drawn);
        Interlocked.Increment(ref _calls);
        if (drawn)
        {
            if (Interlocked.Increment(ref _drawn) == 1) Reached?.Invoke("firstFrame");
            Work.Add(Ms(start, Stopwatch.GetTimestamp()));
            if (_last != 0) Intervals.Add(Ms(_last, start));
        }
        _last = drawn ? start : 0;
        if (wanted != null && drawn)
        {
            Interlocked.CompareExchange(ref _wanted, null, wanted);
            try { wanted.TrySetResult(new Picture(_read(gl), gl.Width, gl.Height)); }
            catch (Exception e) { wanted.TrySetException(e); }
            _last = 0; // the copy took long, not the scene
        }
        return drawn;
    }

    private static double Ms(long from, long to) => (to - from) * 1000.0 / Stopwatch.Frequency;

    public bool OnKey(in RemoteKeyEvent key)
    {
        var start = Stopwatch.GetTimestamp();
        var used = _scene.OnKey(key);
        _trace?.Got((int)key.Key, key.Action == RemoteKeyAction.Down, start);
        return used;
    }

    public void Dispose()
    {
        _ready = false;
        _scene.Dispose();
    }
}
