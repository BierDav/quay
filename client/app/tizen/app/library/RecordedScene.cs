using System.Diagnostics;
using quay.tizen.telemetry;
using tvscene;

namespace Quay.Library;

/// <summary>
/// The scene, and pictures of it for the session replays while <see cref="ScreenRecording"/> wants some: one a second at most. All of it
/// happens on the GL thread, after a frame is drawn and in as many small steps as there are frames, so that none of them waits for the GPU.
/// Nothing is drawn for a picture: while the screen stands still, there is no new one.
/// </summary>
sealed class RecordedScene(TvScene scene, SceneEnvironment environment, ScreenRecording recording) : TvScene
{
    static readonly TimeSpan Interval = TimeSpan.FromSeconds(1);

    enum Step { None, Reading, Copying }

    SmallPicture? _picture;
    Step _step;
    bool _fresh, _broken;
    long _taken;
    TimeSpan _longest;

    public bool frame(int framebuffer, int width, int height, long timeNanos)
    {
        var drew = scene.frame(framebuffer, width, height, timeNanos);
        if (_broken) return drew;
        try { Record(drew, framebuffer, width, height); }
        catch (Exception e)
        {
            // The app goes on without. Not even as a warning with the text of the error: this is no fault of what it shows.
            _broken = true;
            environment.host.log(2, $"quay: no more pictures for replays: {e.Message}");
        }
        return drew;
    }

    void Record(bool drew, int framebuffer, int width, int height)
    {
        var on = recording.isOn();
        if (!on)
        {
            _fresh = false;
            if (_step == Step.None) return;
        }
        var start = Stopwatch.GetTimestamp();
        if (_step != Step.None && !recording.isExpected()) _step = Step.None;
        if (on && drew)
        {
            if (_picture?.Fits(width, height) == false) Forget();
            _picture ??= new SmallPicture(environment.glProcAddress, width, height);
            // Every frame, and not only when a picture is due: the last one drawn stays on the screen, and nobody knows which that is.
            _picture.Shrink(framebuffer);
            _fresh = true;
        }
        switch (_step)
        {
            case Step.None when _fresh && Stopwatch.GetElapsedTime(_taken) >= Interval:
                recording.begin();
                _picture!.StartReading();
                (_fresh, _taken, _longest, _step) = (false, start, TimeSpan.Zero, Step.Reading);
                break;
            case Step.Reading when _picture!.HasArrived() && recording.buffer(_picture.Size) is { } buffer:
                _picture.StartCopying(buffer);
                _step = Step.Copying;
                break;
            case Step.Copying when _picture!.CopyPart():
                _step = Step.None;
                recording.taken(_picture.Width, _picture.Height, (long)Stopwatch.GetElapsedTime(_taken).TotalMilliseconds, Longest(start).TotalMilliseconds);
                return;
        }
        Longest(start);
    }

    TimeSpan Longest(long start)
    {
        var now = Stopwatch.GetElapsedTime(start);
        return _longest = now > _longest ? now : _longest;
    }

    void Forget()
    {
        _picture?.Dispose();
        (_picture, _step, _fresh) = (null, Step.None, false);
    }

    public bool key(SceneKey e)
    {
        if (e.action == 0) recording.used();
        return scene.key(e);
    }

    public void textInput(SceneTextInputState state)
    {
        recording.used();
        scene.textInput(state);
    }

    public void resize(int width, int height, float density) => scene.resize(width, height, density);
    public void playerState(ScenePlayerState state) => scene.playerState(state);

    public void appEvent(int e)
    {
        if (e == 1) recording.hidden(); // TVS_APP_HIDDEN
        scene.appEvent(e);
    }

    public void dispose()
    {
        // Without its context, GL has freed them.
        if (environment.gl.hasContext()) Forget();
        scene.dispose();
    }
}
