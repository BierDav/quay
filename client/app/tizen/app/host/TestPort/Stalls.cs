using System;
using DotKtX.Compose.Tizen.Host;

namespace Quay.Host.TestPort;

/// <summary>How often a film stood still although it should play, and failed: all films since the app started. The TV's player doesn't tell of pictures it left out.</summary>
internal sealed class Stalls
{
    private readonly object _lock = new();
    private int? _request;
    private int _opened, _count, _failures;
    private long _total, _longest;
    private long? _since;
    private bool _played, _failed;
    private string? _lastFailure;

    public void Sent(PlayerCommand command, long nowMs)
    {
        if (command.Type is not (PlayerCommandType.Open or PlayerCommandType.Close)) return;
        lock (_lock)
        {
            Ends(nowMs);
            (_request, _played, _failed) = (null, false, false);
            if (command.Type == PlayerCommandType.Close) return;
            _request = command.RequestId;
            _opened++;
        }
    }

    public void Heard(ScenePlayerState state, long nowMs)
    {
        lock (_lock)
        {
            if (state.RequestId != _request) return;
            if (state.Phase == ScenePlayerPhase.Failed && !_failed)
            {
                _failed = true;
                _failures++;
                _lastFailure = $"{state.ErrorKind}: {state.Error}";
            }
            var wants = state.Phase == ScenePlayerPhase.Ready && state.PlayWhenReady;
            _played |= wants && !state.Buffering;
            // Before the first picture it opens: that is no stall.
            if (!wants || !state.Buffering || !_played) Ends(nowMs);
            else if (_since == null) (_since, _count) = (nowMs, _count + 1);
        }
    }

    private void Ends(long nowMs)
    {
        if (_since is not { } since) return;
        _since = null;
        _total += nowMs - since;
        _longest = Math.Max(_longest, nowMs - since);
    }

    public Stalled Report(long nowMs)
    {
        lock (_lock)
        {
            var now = _since is { } since ? nowMs - since : 0;
            return new Stalled(_opened, _count, _total + now, Math.Max(_longest, now), _failures, _lastFailure);
        }
    }
}

/// <param name="Opened">streams, also those of retries</param>
/// <param name="Count">how often a film stood still, also after a seek</param>
internal sealed record Stalled(int Opened, int Count, long TotalMs, long LongestMs, int Failures, string? LastFailure);
