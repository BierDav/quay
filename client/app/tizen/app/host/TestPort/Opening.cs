using System;
using System.Diagnostics;
using System.Threading;
using System.Threading.Tasks;
using Tizen.Multimedia;
using MmPlayer = Tizen.Multimedia.Player;

namespace Quay.Host.TestPort;

/// <summary>
/// How long the TV's player takes to open a film and to play it from a position, without a sound and out of sight. It is the test's own player,
/// so Quay notes no position. Each step is one that TizenMediaBackend takes.
/// </summary>
internal static class Opening
{
    private static readonly TimeSpan Patience = TimeSpan.FromSeconds(40);

    /// <param name="player">new, with a display</param>
    /// <param name="preBuffer">how much to load before it plays, in milliseconds; -1 leaves it to the TV</param>
    /// <param name="accurate">false: from the key frame before the position, as far as it is away</param>
    public static object Time(MmPlayer player, string film, int position, int preBuffer, bool accurate)
    {
        using var ended = new CancellationTokenSource(Patience);
        string? error = null;
        using (player)
        {
            player.ErrorOccurred += (_, e) => error = e.Error.ToString();
            player.DisplaySettings.IsVisible = false;
            player.Muted = true;
            if (preBuffer >= 0) player.BufferingTime = new PlayerBufferingTime(preBuffer, -1);
            player.SetSource(new MediaUriSource(film));
            var clock = Stopwatch.StartNew();
            Wait(player.PrepareAsync(ended.Token), "open", () => error);
            var opened = clock.ElapsedMilliseconds;
            if (position > 0) Wait(player.SetPlayPositionAsync(position, accurate), "seek", () => error);
            var seeked = clock.ElapsedMilliseconds;
            player.Start();
            // The first positions may still be where it was, or stand.
            int first = player.GetPlayPosition(), now = first;
            while (now <= first || Math.Abs(now - position) > 15_000)
            {
                if (error != null || clock.Elapsed > Patience) throw new CannotException($"it does not play: {error ?? $"at {now} ms after {Patience.TotalSeconds} s"}");
                Thread.Sleep(20);
                now = player.GetPlayPosition();
            }
            var plays = clock.ElapsedMilliseconds;
            player.Stop();
            player.Unprepare();
            return new { openMs = opened, seekMs = seeked - opened, playMs = plays - seeked, totalMs = plays, awayMs = first - position };
        }
    }

    private static void Wait(Task step, string what, Func<string?> error)
    {
        var clock = Stopwatch.StartNew();
        try
        {
            while (!step.Wait(100))
                if (error() != null || clock.Elapsed > Patience) throw new CannotException($"{what}: {error() ?? "no answer"}");
        }
        catch (AggregateException e) { throw new CannotException($"{what}: {e.InnerException!.GetType().Name}: {TestLog.WithoutAddresses(e.InnerException.Message)}"); }
    }
}
