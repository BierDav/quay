using System;
using System.Reflection;
using System.Threading.Tasks;
using DotKtX.Compose.Tizen.Host;
using DotKtX.Compose.Tizen.Player;
using Tizen.Multimedia;
using MmPlayer = Tizen.Multimedia.Player;

namespace Quay.Host.TestPort;

/// <summary>What the scene asks of the player and hears from it, and what the TV's own player says about the video.</summary>
internal sealed class TestPlayer : IScenePlayer
{
    private readonly IScenePlayer _player;
    private volatile MmPlayer? _native;
    private volatile ScenePlayerState? _state;
    private int _buffering = -1, _streamChanges;

    public TestPlayer(IScenePlayer player)
    {
        _player = player;
        player.StateChanged += s =>
        {
            if (_state?.Phase != s.Phase) TestLog.Write('I', $"player: {s.Phase}{(s.ErrorKind != SceneErrorKind.None ? $", {s.ErrorKind}: {s.Error}" : "")}");
            _state = s;
            StateChanged?.Invoke(s);
        };
    }

    public VideoRect Rect { get; private set; }
    public event Action<ScenePlayerState>? StateChanged;

    public void Execute(PlayerCommand command)
    {
        TestLog.Write('I', $"player command: {command.Type}");
        if (command.Type is PlayerCommandType.Close or PlayerCommandType.Open) (_native, _state) = (null, null);
        _player.Execute(command);
    }

    public void SetVideoRect(VideoRect rect)
    {
        TestLog.Write('I', $"video: {rect.Mode} {rect.X},{rect.Y} {rect.Width}x{rect.Height}");
        _player.SetVideoRect(Rect = rect);
    }

    public void Dispose()
    {
        _native = null;
        _player.Dispose();
    }

    /// <summary>The backend for a stream that opens. It keeps its player to itself.</summary>
    public void Watch(IMediaBackend backend)
    {
        if (typeof(TizenMediaBackend).GetField("_player", BindingFlags.NonPublic | BindingFlags.Instance)?.GetValue(backend) is not MmPlayer native) return;
        (_buffering, _streamChanges) = (-1, 0);
        native.BufferingProgressChanged += (_, e) => _buffering = e.Percent;
        native.VideoStreamChanged += (_, e) =>
        {
            _streamChanges++;
            TestLog.Write('I', $"video stream: {e.Size.Width}x{e.Size.Height}, {e.Fps} frames a second, {e.BitRate} bit/s");
        };
        _native = native;
    }

    public bool IsPlaying => _state is { Phase: ScenePlayerPhase.Ready, PlayWhenReady: true, Buffering: false };

    public object? Report()
    {
        if (_state is not { } s) return null;
        var native = _native;
        return new
        {
            phase = s.Phase.ToString(), s.PlayWhenReady, s.Buffering, s.PositionMs, s.DurationMs, s.VideoWidth, s.VideoHeight,
            error = s.Error is { } e ? TestLog.WithoutAddresses(e) : null, errorKind = s.ErrorKind.ToString(),
            rect = $"{Rect.Mode} {Rect.X},{Rect.Y} {Rect.Width}x{Rect.Height}",
            tv = native == null ? null : new
            {
                state = Try(() => native.State.ToString()),
                positionMs = Try(() => native.GetPlayPosition()),
                stream = Try(() => native.StreamInfo.GetVideoProperties() is var v ? $"{v.Size.Width}x{v.Size.Height}, {v.Fps} frames a second, {v.BitRate} bit/s" : ""),
                codec = Try(() => native.StreamInfo.GetVideoCodec()),
                rawVideo = Try(() => Tizen.System.Information.TryGetValue("http://tizen.org/feature/multimedia.raw_video", out bool has) ? has : "unknown"),
                visible = Try(() => native.DisplaySettings.IsVisible),
                mode = Try(() => native.DisplaySettings.Mode.ToString()),
                loaded = Try(() => native.GetDownloadProgress().ToString()),
                bufferingPercent = _buffering, streamChanges = _streamChanges,
            },
        };
    }

    private static object Try(Func<object> read)
    {
        try { return read(); }
        catch (Exception e) { return $"{e.GetType().Name}: {TestLog.WithoutAddresses(e.Message)}"; }
    }

    /// <summary>The frame that shows now, from the TV's player itself.</summary>
    public VideoPicture Capture(TimeSpan patience)
    {
        var native = _native ?? throw new CannotException("no video is open");
        Task<CapturedFrame> frame;
        try
        {
            frame = native.CaptureVideoAsync();
            if (!frame.Wait(patience)) throw new CannotException("the TV's player gives no picture: no answer");
        }
        catch (AggregateException e) { throw new CannotException($"the TV's player gives no picture: {e.InnerException!.GetType().Name}: {e.InnerException.Message}"); }
        var (data, size) = (frame.Result.Buffer, frame.Result.Size);
        if (data.Length < size.Width * size.Height * 3) throw new CannotException($"the TV's player gives {data.Length} bytes for {size.Width}x{size.Height}");
        return new VideoPicture(data, size.Width, size.Height);
    }
}
