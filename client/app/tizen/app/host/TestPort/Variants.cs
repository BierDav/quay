using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.RegularExpressions;

namespace Quay.Host.TestPort;

/// <summary>What a film's master playlist says about its formats, and nothing else of it.</summary>
internal static class Variants
{
    /// <summary>Such as "1920x1080 hvc1.2.4.L120.B0,ec-3 8.1 Mbit/s". hvc1.1 has 8 bits, hvc1.2 has 10.</summary>
    public static IReadOnlyList<string> Of(string master) => master.Split('\n').Where(l => l.StartsWith("#EXT-X-STREAM-INF:", StringComparison.Ordinal)).Select(line =>
    {
        string Value(string name) => Regex.Match(line, $"[:,]{name}=(?:\"([^\"]*)\"|([^,]*))") is { Success: true } m ? m.Groups[1].Value + m.Groups[2].Value.Trim() : "?";
        var speed = long.TryParse(Value("BANDWIDTH"), out var bits) ? FormattableString.Invariant($"{bits / 1e6:0.0} Mbit/s") : "?";
        return $"{Value("RESOLUTION")} {Value("CODECS")} {speed}";
    }).Distinct().ToList();
}
