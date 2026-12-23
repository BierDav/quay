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

    /// <summary>The video playlists it names. The server gives HEVC no CODECS unless the film has surround sound; then their first file tells.</summary>
    public static IReadOnlyList<string> Playlists(string master)
    {
        var lines = master.Split('\n').Select(l => l.Trim()).ToArray();
        return lines.Where((l, i) => i > 0 && lines[i - 1].StartsWith("#EXT-X-STREAM-INF:", StringComparison.Ordinal)).Distinct().ToList();
    }

    public static string? Init(string playlist) => Regex.Match(playlist, "#EXT-X-MAP:URI=\"([^\"]+)\"") is { Success: true } m ? m.Groups[1].Value : null;

    /// <summary>Such as "HEVC, 10 bit, HDR10", from an init segment.</summary>
    public static string Picture(byte[] init)
    {
        int At(string box) => init.AsSpan().IndexOf(System.Text.Encoding.ASCII.GetBytes(box)) is >= 0 and var i ? i + 4 : -1;
        int hevc = At("hvcC"), colour = At("colrnclx");
        // ISO/IEC 14496-15: the version, then two bits of profile space, one of tier, five of profile. ISO/IEC 23001-8: 16 is PQ, 18 is HLG.
        var bits = hevc < 0 || hevc + 1 >= init.Length ? "" : (init[hevc + 1] & 0x1f) switch { 1 => ", 8 bit", 2 => ", 10 bit", var other => $", profile {other}" };
        var light = colour < 0 || colour + 7 >= init.Length ? "" : init[colour + 7] switch { 16 => ", HDR10", 18 => ", HLG", _ => "" };
        return (hevc >= 0 ? "HEVC" : At("avcC") >= 0 ? "H.264" : "another codec") + bits + light + (At("dvcC") >= 0 || At("dvvC") >= 0 ? ", Dolby Vision" : "");
    }
}
