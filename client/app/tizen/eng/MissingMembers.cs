using System;
using System.Collections.Concurrent;
using System.Runtime.ExceptionServices;
using System.Text.RegularExpressions;

/// <summary>
/// Fails a native test program when DotKt's library didn't find a member that ilc left out ("Missing projected member
/// Contains"), also when the code under test caught the exception. See AotRoots.targets.
/// </summary>
static class MissingMembers
{
    static readonly Regex Message = new(@"^Missing (\w+ )*(member|view|slot|parent|enum)\b|missing native code or metadata");
    static readonly ConcurrentDictionary<string, bool> Seen = new();

    public static void Run(Action program)
    {
        AppDomain.CurrentDomain.FirstChanceException += Look;
        // Not after program(): the tests end the process themselves.
        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            if (Seen.IsEmpty) return;
            Console.WriteLine($"FAILED: missing in the native program:\n  {string.Join("\n  ", Seen.Keys)}");
            Environment.ExitCode = 1;
        };
        program();
    }

    public static bool Is(Exception e) => Message.IsMatch(e.Message);

    static void Look(object sender, FirstChanceExceptionEventArgs e)
    {
        if (!Is(e.Exception) || !Seen.TryAdd(e.Exception.Message, true)) return;
        // Here too, with the place: the program may not get to its end.
        Console.WriteLine($"MISSING IN THE NATIVE PROGRAM: {e.Exception.Message}\n{Environment.StackTrace}");
    }
}
