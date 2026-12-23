using System;
using DotKtX.Compose.Tizen.Host;

namespace Quay.Host;

/// <summary>
/// Passes everything on to the player, and tells when the screen must stay on: while a stream plays, also when it waits for more
/// of it. Not while it opens or is paused, and not once it ended, failed or was closed.
/// </summary>
internal sealed class AwakePlayer : IScenePlayer
{
    private readonly IScenePlayer _player;
    private readonly Action<bool> _keepOn;
    private readonly object _gate = new();
    private int _requestId;
    private bool _on;

    /// <param name="keepOn">called on any thread, in order, and only when it changes</param>
    public AwakePlayer(IScenePlayer player, Action<bool> keepOn)
    {
        (_player, _keepOn) = (player, keepOn);
        player.StateChanged += OnState;
    }

    public event Action<ScenePlayerState>? StateChanged;

    public void Execute(PlayerCommand command)
    {
        // The player says nothing when a stream is closed, and may still say something about it from another thread.
        lock (_gate)
        {
            if (command.Type == PlayerCommandType.Open) Follow(command.RequestId);
            if (command.Type == PlayerCommandType.Close && (command.RequestId == 0 || command.RequestId == _requestId)) Follow(0);
        }
        _player.Execute(command);
    }

    public void SetVideoRect(VideoRect rect) => _player.SetVideoRect(rect);

    private void OnState(ScenePlayerState state)
    {
        lock (_gate)
        {
            if (state.RequestId == _requestId && _requestId != 0) Set(state is { Phase: ScenePlayerPhase.Ready, PlayWhenReady: true });
        }
        StateChanged?.Invoke(state);
    }

    private void Follow(int requestId)
    {
        _requestId = requestId;
        Set(false);
    }

    private void Set(bool on)
    {
        if (_on == on) return;
        _on = on;
        _keepOn(on);
    }

    public void Dispose()
    {
        lock (_gate) Follow(0);
        _player.StateChanged -= OnState;
        _player.Dispose();
    }
}
