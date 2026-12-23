using DotKtX.Compose.Tizen.Host;

namespace Quay.Host.TestPort;

/// <summary>The last state of the film that is open. A state of a film that was closed can still arrive after that: it isn't kept.</summary>
internal sealed class OpenFilm
{
    private readonly object _lock = new();
    private int? _request;
    private ScenePlayerState? _state;

    public ScenePlayerState? State { get { lock (_lock) return _state; } }

    public void Sent(PlayerCommand command)
    {
        if (command.Type is not (PlayerCommandType.Open or PlayerCommandType.Close)) return;
        lock (_lock) (_request, _state) = (command.Type == PlayerCommandType.Open ? command.RequestId : null, null);
    }

    /// <summary>Whether the film is in another phase now.</summary>
    public bool Heard(ScenePlayerState state)
    {
        lock (_lock)
        {
            if (state.RequestId != _request) return false;
            var changed = _state?.Phase != state.Phase;
            _state = state;
            return changed;
        }
    }
}
