using System;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

namespace Quay.Host.TestPort;

/// <summary>
/// The way of every key to the picture, and every frame, as the host sees them; and what the library writes down itself if it is one
/// for measuring (app/trace/patch.py). All times are those of CLOCK_MONOTONIC in ns, in both. app/trace/walk.py reads it.
/// </summary>
internal sealed unsafe class Timeline
{
    /// <summary>1 records, 2 waits for the GPU after each frame, 4 no pictures for replays; the others are in app/trace/TvExperiment.kt.</summary>
    private readonly string _kept;
    private const int Room = 40_000;
    private readonly long[] _rows = new long[Room * 4];
    private int _count;
    private volatile bool _on;
    private delegate* unmanaged[Cdecl]<int, void> _set;
    private delegate* unmanaged[Cdecl]<long*, int, int> _read;
    private bool _looked;

    /// <summary>The one the app uses.</summary>
    public static string Library = Path.Combine(AppContext.BaseDirectory, "../lib/libtvscene.so");
    private int _switches;

    // Profile
    private IntPtr _native;
    private volatile int _profile; // 1 asked for, 2 runs, 3 to stop
    private int _profileResult;

    public Timeline(string dataFolder)
    {
        _kept = Path.Combine(dataFolder, "trace-switches");
        if (File.Exists(_kept)) int.TryParse(File.ReadAllText(_kept), out _switches);
    }

    public static long Now => Stopwatch.GetTimestamp();

    private void Write(long kind, long a, long b, long c)
    {
        if (!_on) return;
        var at = Interlocked.Increment(ref _count) - 1;
        if (at >= Room) return;
        (_rows[at * 4], _rows[at * 4 + 1], _rows[at * 4 + 2], _rows[at * 4 + 3]) = (kind, a, b, c);
    }

    /// <summary>The test port gives the window a key.</summary>
    public void Fed(int key, bool down) => Write(1, Now, key, down ? 1 : 0);

    /// <summary>The window tells of it; its own time is the event's, in ms.</summary>
    public void Came(int key, bool down, uint time) => Write(2, Now, key * 10 + (down ? 1 : 0), time);

    /// <summary>The scene gets it, on the GL thread.</summary>
    public void Got(int key, bool down, long start) => Write(3, start, key * 10 + (down ? 1 : 0), Now);

    public void Frame(long start, long end, bool drawn) => Write(4, start, end, drawn ? 1 : 0);

    public void Mark(int number) => Write(5, Now, number, 0);

    /// <summary>On the GL thread before each frame: the library is loaded by then, and only this thread can start a profile of it.</summary>
    public void BeforeFrame()
    {
        if (!_looked) Look();
        if (_profile == 1)
        {
            _profileResult = _native == IntPtr.Zero ? -999 : ((delegate* unmanaged[Cdecl]<int, int>)NativeLibrary.GetExport(_native, "testport_profile_start"))(1000);
            _profile = 2;
        }
        else if (_profile == 3)
        {
            if (_native != IntPtr.Zero) ((delegate* unmanaged[Cdecl]<void>)NativeLibrary.GetExport(_native, "testport_profile_stop"))();
            _profile = 0;
        }
    }

    private void Look()
    {
        _looked = true;
        var folder = Path.Combine(AppContext.BaseDirectory, "../lib");
        try
        {
            var library = NativeLibrary.Load(Library);
            if (NativeLibrary.TryGetExport(library, "quay_trace_set", out var set) && NativeLibrary.TryGetExport(library, "quay_trace_read", out var read))
            {
                _set = (delegate* unmanaged[Cdecl]<int, void>)set;
                _read = (delegate* unmanaged[Cdecl]<long*, int, int>)read;
                _set(_switches);
            }
            _native = NativeLibrary.Load(Path.Combine(folder, "libtestport.so"));
        }
        catch (Exception e) { TestLog.Write('W', $"trace: {e.Message}"); }
        TestLog.Write('I', $"trace: the library {(_set == null ? "doesn't measure itself" : "measures itself")}, switches {_switches}");
    }

    /// <summary>Bit 0 starts anew. Kept for the next start too, without that bit.</summary>
    public string Set(int switches)
    {
        _switches = switches;
        File.WriteAllText(_kept, (switches & ~1).ToString(CultureInfo.InvariantCulture));
        if ((switches & 1) != 0) Interlocked.Exchange(ref _count, 0);
        _on = (switches & 1) != 0;
        if (_set != null)
        {
            _set(switches & ~1);
            _set(switches);
        }
        return _set == null ? "only the host's part: the library doesn't measure itself" : $"switches {switches}";
    }

    /// <summary>Lines of numbers: H and 4 of the host, L and 14 of the library (app/trace/FrameTrace.kt).</summary>
    public string Read()
    {
        var text = new StringBuilder();
        for (int at = 0, count = Math.Min(Volatile.Read(ref _count), Room); at < count; at++) Line(text, 'H', _rows, at * 4, 4);
        if (_read != null)
        {
            var rows = new long[200_000];
            int length;
            fixed (long* to = rows) length = Math.Min(_read(to, rows.Length), rows.Length);
            for (var at = 0; at + 14 <= length; at += 14) Line(text, 'L', rows, at, 14);
        }
        return text.ToString();
    }

    private static void Line(StringBuilder text, char kind, long[] rows, int from, int length)
    {
        text.Append(kind);
        for (var i = 0; i < length; i++) text.Append(' ').Append(rows[from + i].ToString(CultureInfo.InvariantCulture));
        text.Append('\n');
    }

    /// <summary>Of the GL thread's processor time. The kernel looks at that a few hundred times a second.</summary>
    public string Profile(bool on)
    {
        if (on && _profile == 0) _profile = 1;
        else if (!on && _profile == 2) _profile = 3;
        for (var i = 0; i < 100 && _profile is 1 or 3; i++) Thread.Sleep(20);
        return $"profile {(on ? "started" : "stopped")}: {_profileResult}, state {_profile}";
    }

    /// <summary>The libraries' addresses, then a line of hexadecimal words for each sample: pc, lr, and the stack.</summary>
    public string ReadProfile()
    {
        var text = new StringBuilder();
        foreach (var line in File.ReadLines("/proc/self/maps").Where(l => l.Contains(" r-xp ") || l.Contains(".so"))) text.Append("M ").Append(line).Append('\n');
        if (_native == IntPtr.Zero) return text.ToString();
        uint* words;
        var count = ((delegate* unmanaged[Cdecl]<uint**, int>)NativeLibrary.GetExport(_native, "testport_profile_read"))(&words);
        for (var at = 0; at < count; at += 128)
        {
            text.Append('S');
            for (var i = 0; i < 128; i++) text.Append(' ').Append(words[at + i].ToString("x", CultureInfo.InvariantCulture));
            text.Append('\n');
        }
        return text.ToString();
    }

    /// <summary>What decides how fast things can be: the processor, its clock, and who else is busy. From files that every program may read.</summary>
    public static string Machine()
    {
        var text = new StringBuilder();
        foreach (var file in new[]
                 {
                     "/proc/cpuinfo", "/proc/loadavg", "/proc/version", "/sys/devices/system/cpu/online", "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor",
                     "/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", "/sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq",
                     "/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq", "/proc/self/cgroup", "/proc/self/sched",
                 })
        {
            text.Append("== ").Append(file).Append('\n');
            try { text.Append(File.ReadAllText(file).TrimEnd()).Append('\n'); }
            catch (Exception e) { text.Append(e.GetType().Name).Append('\n'); }
        }
        text.Append("== threads: name, processor time in ticks (user, system), policy, priority, nice\n");
        foreach (var folder in Directory.GetDirectories("/proc/self/task"))
        {
            try
            {
                var stat = File.ReadAllText(folder + "/stat");
                var name = stat[(stat.IndexOf('(') + 1)..stat.LastIndexOf(')')];
                var rest = stat[(stat.LastIndexOf(')') + 2)..].Split(' ');
                text.Append($"{Path.GetFileName(folder)} {name}: {rest[11]} {rest[12]}, policy {rest[38]}, priority {rest[15]}, nice {rest[16]}\n");
            }
            catch (IOException) { } // it ended
        }
        return text.ToString();
    }
}
