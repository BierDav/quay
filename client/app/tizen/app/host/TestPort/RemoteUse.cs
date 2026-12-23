using System.Collections.Generic;

namespace Quay.Host.TestPort;

/// <summary>Whether somebody uses the TV's remote. The keys that the test port presses come to the window like those, so it says them here first.</summary>
internal sealed class RemoteUse
{
    private const long Patience = 3_000;
    private readonly object _lock = new();
    private readonly List<(string Name, bool Down, long At)> _ours = new();
    private int _presses;

    /// <summary>How often a key of the remote was pressed that the test port did not press. Held down, it counts more than once.</summary>
    public int Presses { get { lock (_lock) return _presses; } }

    public void Pressing(string name, bool down, long nowMs)
    {
        lock (_lock) _ours.Add((name, down, nowMs));
    }

    public void Came(string name, bool down, long nowMs)
    {
        lock (_lock)
        {
            // Whatever took a key before the window tells of it, such as the keyboard, leaves it here.
            _ours.RemoveAll(k => nowMs - k.At > Patience);
            var ours = _ours.FindIndex(k => k.Name == name && k.Down == down);
            if (ours >= 0) _ours.RemoveAt(ours);
            else if (down) _presses++;
        }
    }
}
