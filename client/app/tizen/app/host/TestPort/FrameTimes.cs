using System;

namespace Quay.Host.TestPort;

/// <summary>The newest times of one kind, in milliseconds. Any thread.</summary>
internal sealed class FrameTimes
{
    private readonly float[] _times = new float[6000]; // the last 100 s at 60 a second
    private long _count, _slow;
    private double _worst;

    public void Add(double ms)
    {
        lock (_times)
        {
            _times[_count++ % _times.Length] = (float)ms;
            if (ms > 33.4) _slow++; // two frames of a 60 Hz screen
            _worst = Math.Max(_worst, ms);
        }
    }

    public void Reset()
    {
        lock (_times) (_count, _slow, _worst) = (0, 0, 0);
    }

    /// <summary>Median and 95th percentile are of the newest 6000, the others of all since the reset.</summary>
    public object Report()
    {
        lock (_times)
        {
            var sorted = _times.AsSpan(0, (int)Math.Min(_count, _times.Length)).ToArray();
            Array.Sort(sorted);
            double At(double share) => sorted.Length == 0 ? 0 : Math.Round(sorted[(int)Math.Min(sorted.Length - 1, sorted.Length * share)], 1);
            return new { count = _count, medianMs = At(0.5), p95Ms = At(0.95), worstMs = Math.Round(_worst, 1), over33Ms = _slow };
        }
    }
}
