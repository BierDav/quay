// The host logs with Tizen.Log, which nobody can read on a TV that has its log turned off. In this assembly the name now means this
// class, not TizenFX's: the compiler prefers its own source (CS0436).
namespace Tizen;

internal static class Log
{
    public static void Info(string tag, string message) => Quay.Host.TestPort.TestLog.Write('I', message);
    public static void Warn(string tag, string message) => Quay.Host.TestPort.TestLog.Write('W', message);
    public static void Error(string tag, string message) => Quay.Host.TestPort.TestLog.Write('E', message);
}
