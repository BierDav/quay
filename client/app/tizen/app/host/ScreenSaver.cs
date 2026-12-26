using System;
using System.Runtime.InteropServices;
using DotKtX.Compose.Tizen.Host;
using Tizen.Applications;
using Tizen.NUI;

namespace Quay.Host;

/// <summary>
/// Holds off the TV's screen saver, as Samsung's own Flutter plugins do (flutter-tizen/plugins, wakelock_plus): a TV starts it when
/// no key was pressed for a while, and this starts that while over again. So nothing stays behind if the app dies.
/// The library is on TVs only and in no SDK, so this is not tried anywhere else.
/// </summary>
internal sealed class ScreenSaver
{
    /// <summary>Samsung's plugins use the same. The shortest time a TV can be set to is two minutes.</summary>
    private const uint IntervalMs = 30_000;

    private Timer? _timer;
    private bool _prepared, _failed;

    /// <summary>On any thread; done on the UI thread, in the order it was asked.</summary>
    public void HoldOff(bool on) => CoreApplication.Post(() =>
    {
        _timer?.Stop();
        if (!on || !Restart()) return;
        if (_timer == null)
        {
            _timer = new Timer(IntervalMs);
            _timer.Tick += (_, _) => Restart();
        }
        _timer.Start();
    });

    /// <summary>False if this TV can't: then the video plays on, and only the log says so.</summary>
    private bool Restart()
    {
        if (_failed) return false;
        try
        {
            if (!_prepared) Check("screensaver_override_reset", OverrideReset(0));
            _prepared = true;
            _failed = !Check("screensaver_reset_timeout", ResetTimeout());
        }
        catch (Exception e) when (e is DllNotFoundException or EntryPointNotFoundException)
        {
            _failed = true;
            Log.Warn($"the screen saver can't be held off: {e.Message}");
        }
        return !_failed;
    }

    private static bool Check(string function, int result)
    {
        if (result != 0) Log.Warn($"{function}: error {result}");
        return result == 0;
    }

    [DllImport("libcapi-screensaver.so", EntryPoint = "screensaver_reset_timeout")]
    private static extern int ResetTimeout();

    /// <param name="on">C's bool; not 0: other apps may start the while over again too</param>
    [DllImport("libcapi-screensaver.so", EntryPoint = "screensaver_override_reset")]
    private static extern int OverrideReset(int on);
}
