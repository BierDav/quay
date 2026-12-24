using System.Collections.Concurrent;
using System.Globalization;
using System.Runtime.ExceptionServices;
using System.Runtime.InteropServices;
using quay.tizen.scene;
using tvscene;

/// <summary>What Exports.cs calls in tvs_init, for each GL context anew.</summary>
static class SceneFactory
{
    static readonly ConcurrentDictionary<string, bool> Told = new();
    static volatile SceneHost? _host;

    public static TvScene Create(SceneEnvironment environment)
    {
        var first = _host == null;
        _host = environment.host;
        if (first)
        {
            AppDomain.CurrentDomain.FirstChanceException += Tell;
            // Not a null dereference on a TV, which ends the app without another call.
            AppDomain.CurrentDomain.UnhandledException += (_, e) => { if (e.ExceptionObject is Exception x) QuaySceneKt.reportCrash(x); };
            UseLanguage(environment.locale);
            Tls.Prepare(environment.dataDir, m => environment.host.log(1, m));
        }
        return QuaySceneKt.createQuayScene(environment);
    }

    /// <summary>The TV's, for dates. The texts are English only, as in the browser app (docs/tizen-dotnet.md, ProvideTranslations).</summary>
    static void UseLanguage(string? tag)
    {
        if (string.IsNullOrEmpty(tag)) return;
        try { CultureInfo.DefaultThreadCurrentUICulture = CultureInfo.CurrentUICulture = CultureInfo.GetCultureInfo(tag); }
        catch (CultureNotFoundException) { } // stays as it is
    }

    /// <summary>
    /// Logs why the network doesn't work, and what ilc left out (eng/AotRoots.targets), even when the app deals with it: on a TV
    /// the log is all there is to look at. Once each. Only types and codes: the messages have addresses in them.
    /// </summary>
    static void Tell(object? sender, FirstChanceExceptionEventArgs e)
    {
        if (e.Exception is OperationCanceledException) return;
        if (MissingMembers.Is(e.Exception)) Log(3, "missing in the native library: " + e.Exception.Message);
        else if (e.Exception is System.Net.Http.HttpRequestException h) Log(2, $"network: {h.HttpRequestError}");
        else if (e.Exception is System.Net.Sockets.SocketException s) Log(2, $"network: socket {s.SocketErrorCode}");
        else if (e.Exception is System.Security.Authentication.AuthenticationException a) Log(2, $"network: TLS: {a.Message}");
        else if (e.Exception is DllNotFoundException or TypeInitializationException) Log(3, e.Exception.Message);
    }

    static void Log(int level, string message)
    {
        if (Told.TryAdd(message, true)) _host?.log(level, message);
    }
}

/// <summary>
/// .NET takes OpenSSL and the certificates it trusts from the system. A TV has OpenSSL 3, because its own .NET links with it, but
/// that is only known from Tizen's public packages. So the app brings both, for a TV without.
/// </summary>
static partial class Tls
{
    [LibraryImport("libc", StringMarshalling = StringMarshalling.Utf8)] private static partial int setenv(string name, string value, int overwrite);

    public static void Prepare(string? data, Action<string> log)
    {
        // .NET opens libssl.so.3 by that name later, and gets the one that is loaded.
        if (Load("libssl.so.3")) log("tls: the system's OpenSSL 3");
        else if (Load("libquay-crypto.so") && Load("libquay-ssl.so")) log("tls: the app's own OpenSSL 3");
        else log("tls: no OpenSSL 3");
        if (data == null) return;
        try
        {
            using var built = typeof(Tls).Assembly.GetManifestResourceStream("cacert.pem")!;
            var file = Path.Combine(data, "cacert.pem");
            var bytes = new byte[built.Length];
            built.ReadExactly(bytes);
            if (!File.Exists(file) || !File.ReadAllBytes(file).AsSpan().SequenceEqual(bytes))
            {
                File.WriteAllBytes(file + ".new", bytes);
                File.Move(file + ".new", file, true);
            }
            // .NET trusts these and those in the system's folder. Environment.SetEnvironmentVariable would not reach OpenSSL.
            setenv("SSL_CERT_FILE", file, 0);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { log($"tls: only the system's certificates: {e.GetType().Name}"); }
    }

    static bool Load(string library) => NativeLibrary.TryLoad(library, out _);
}
