using System;
using System.Collections.Generic;
using System.Net.Http;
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
    private readonly OpenFilm _film = new();
    private readonly Stalls _stalls = new();
    private readonly Func<string, string> _way;
    private int _buffering = -1, _streamChanges;
    private volatile IReadOnlyList<string>? _variants;
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(20) };

    /// <summary>The request of a video that the test opens, not the scene.</summary>
    public const int Ours = int.MaxValue;

    /// <param name="way">the address that a film opens from instead of its own</param>
    public TestPlayer(IScenePlayer player, Func<string, string> way)
    {
        (_player, _way) = (player, way);
        player.StateChanged += s =>
        {
            _stalls.Heard(s, Environment.TickCount64);
            if (_film.Heard(s)) TestLog.Write('I', $"player: {s.Phase}{(s.ErrorKind != SceneErrorKind.None ? $", {s.ErrorKind}: {s.Error}" : "")}");
            StateChanged?.Invoke(s);
        };
    }

    public VideoRect Rect { get; private set; }

    /// <summary>The film that the scene opened last, and the first position it sought in it.</summary>
    public (string Url, long Position)? Last { get; private set; }

    public event Action<ScenePlayerState>? StateChanged;

    public void Execute(PlayerCommand command)
    {
        TestLog.Write('I', $"player command: {command.Type}");
        if (command.Type is PlayerCommandType.Close or PlayerCommandType.Open) _native = null;
        _film.Sent(command);
        _stalls.Sent(command, Environment.TickCount64);
        if (command is { Type: PlayerCommandType.Open, Url: { } url })
        {
            var ours = command.RequestId == Ours;
            if (!ours)
            {
                command = command with { Url = _way(url) };
                Last = (command.Url, 0);
            }
            _variants = null;
            if (command.Url!.StartsWith("http", StringComparison.Ordinal)) _ = ReadVariants(command.Url);
        }
        // Where Quay goes first in it: to the saved position.
        if (command.Type == PlayerCommandType.Seek && Last is { Position: 0 } last) Last = (last.Url, command.PositionMs);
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

    public bool IsPlaying => _film.State is { Phase: ScenePlayerPhase.Ready, PlayWhenReady: true, Buffering: false };

    public Stalled Stalled
    {
        get
        {
            var stalled = _stalls.Report(Environment.TickCount64);
            return stalled with { LastFailure = stalled.LastFailure is { } f ? TestLog.WithoutAddresses(f) : null };
        }
    }

    public object? Report()
    {
        if (_film.State is not { } s) return null;
        var native = _native;
        return new
        {
            phase = s.Phase.ToString(), s.PlayWhenReady, s.Buffering, s.PositionMs, s.DurationMs, s.VideoWidth, s.VideoHeight,
            error = s.Error is { } e ? TestLog.WithoutAddresses(e) : null, errorKind = s.ErrorKind.ToString(),
            variants = _variants,
            rect = $"{Rect.Mode} {Rect.X},{Rect.Y} {Rect.Width}x{Rect.Height}",
            tv = native == null ? null : new
            {
                state = Try(() => native.State.ToString()),
                positionMs = Try(() => native.GetPlayPosition()),
                stream = Try(() => native.StreamInfo.GetVideoProperties() is var v ? $"{v.Size.Width}x{v.Size.Height}, {v.Fps} frames a second, {v.BitRate} bit/s" : ""),
                codec = Try(() => native.StreamInfo.GetVideoCodec()),
                // What it decodes, also when the film has several: surround sound has 6 channels.
                audio = Try(() => native.StreamInfo.GetAudioProperties() is var a ? $"{native.StreamInfo.GetAudioCodec()}, {a.Channels} channels, {a.SampleRate} Hz" : ""),
                rawVideo = Try(() => Tizen.System.Information.TryGetValue("http://tizen.org/feature/multimedia.raw_video", out bool has) ? has : "unknown"),
                visible = Try(() => native.DisplaySettings.IsVisible),
                mode = Try(() => native.DisplaySettings.Mode.ToString()),
                loaded = Try(() => native.GetDownloadProgress().ToString()),
                bufferingPercent = _buffering, streamChanges = _streamChanges,
            },
        };
    }

    /// <summary>For log and report: which formats the film has. The player itself tells of the one it plays.</summary>
    private async Task ReadVariants(string film)
    {
        try
        {
            var master = await Http.GetStringAsync(film).ConfigureAwait(false);
            var variants = new List<string>(Variants.Of(master));
            foreach (var name in Variants.Playlists(master))
            {
                var playlist = new Uri(new Uri(film), name);
                if (Variants.Init(await Http.GetStringAsync(playlist).ConfigureAwait(false)) is not { } init) continue;
                variants.Add($"{name.Split('.')[0]}: {Variants.Picture(await Http.GetByteArrayAsync(new Uri(playlist, init)).ConfigureAwait(false))}");
            }
            _variants = variants;
            foreach (var variant in variants) TestLog.Write('I', $"the film has {variant}");
        }
        catch (Exception e) { TestLog.Write('W', $"no playlist: {TestLog.WithoutAddresses(e.Message)}"); }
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
