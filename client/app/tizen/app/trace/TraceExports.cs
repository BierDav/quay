using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using quay.tizen.scene;

namespace Quay.Library;

/// <summary>For the test port (../host/TestPort/Timeline.cs). Only in builds for measuring: patch.py.</summary>
static unsafe class TraceExports
{
    [UnmanagedCallersOnly(EntryPoint = "quay_trace_set", CallConvs = [typeof(CallConvCdecl)])]
    public static void Set(int switches) => FrameTraceKt.traceSet(switches);

    /// <summary>How many numbers there are; copies as many as fit.</summary>
    [UnmanagedCallersOnly(EntryPoint = "quay_trace_read", CallConvs = [typeof(CallConvCdecl)])]
    public static int Read(long* to, int room)
    {
        var rows = FrameTraceKt.traceRead();
        rows.AsSpan(0, Math.Min(rows.Length, room)).CopyTo(new Span<long>(to, room));
        return rows.Length;
    }
}
