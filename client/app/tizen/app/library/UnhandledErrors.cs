#nullable enable
using System;

namespace Quay.Library;

/// <summary>What nothing in the library caught, on any thread, and what ends the app with it.</summary>
internal static class UnhandledErrors
{
    /// <summary>Not a null dereference on a TV, which ends the app without another call.</summary>
    public static void To(Action<Exception> report) => AppDomain.CurrentDomain.UnhandledException += (_, e) =>
    {
        if (e.ExceptionObject is Exception error) report(error);
    };
}
