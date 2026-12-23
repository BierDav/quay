using System;
using System.Runtime.InteropServices;

unsafe
{
    if (args.Length > 1) ((delegate* unmanaged[Cdecl]<int>)NativeLibrary.GetExport(NativeLibrary.Load(args[1]), "testport_watch_crashes"))();
    var run = (delegate* unmanaged[Cdecl]<int, int, int>)NativeLibrary.GetExport(NativeLibrary.Load(args[0]), "faults_run");
    var failed = 0;
    foreach (var (part, times) in new[] { (1, 100), (2, 100), (3, 100), (11, 100), (12, 100), (13, 100), (20, 2000) })
    {
        var caught = run(part, times);
        Console.WriteLine($"part {part}: {caught} of {times} caught");
        if (caught != times) failed++;
    }
    // And the host's own, with the library's handler in front of its .NET's.
    try { Console.WriteLine(((string)null).Length); failed++; }
    catch (NullReferenceException) { Console.WriteLine("the host's own is caught"); }
    return failed;
}
