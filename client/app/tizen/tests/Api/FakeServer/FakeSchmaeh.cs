using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Quay.FakeServer;

/// <summary>
/// A stand-in for Schmäh's delivery on 127.0.0.1: the release of one catalogue, and a bundle of texts for each language, named by the
/// SHA-256 of its canonical JSON. For any other catalogue the answer is 404, as when nobody has uploaded it.
/// </summary>
public sealed class FakeSchmaeh : IDisposable
{
    readonly string root, catalog;
    readonly int port;
    readonly object gate = new();
    readonly SortedDictionary<string, SortedDictionary<string, string>> texts = new(StringComparer.Ordinal);
    readonly ConcurrentQueue<string> requests = new();
    HttpListener listener;

    public string Url { get; }

    /// <summary>How long it takes to answer.</summary>
    public int DelayMs { get; set; }

    /// <summary>Each request's path after the catalogue and the status it got, such as "release.json 200".</summary>
    public string[] Requests => requests.ToArray();

    public FakeSchmaeh(string project, string channel, string catalog)
    {
        this.catalog = catalog;
        root = $"/v1/projects/{project}/channels/{channel}/catalogs/";
        var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        port = ((IPEndPoint)probe.LocalEndpoint).Port;
        probe.Stop();
        Url = $"http://127.0.0.1:{port}";
        Away = false;
    }

    /// <summary>Connections are refused.</summary>
    public bool Away
    {
        set
        {
            if (value) { listener?.Close(); listener = null; return; }
            if (listener != null) return;
            listener = new HttpListener();
            listener.Prefixes.Add(Url + "/");
            listener.Start();
            _ = Accept(listener);
        }
    }

    /// <summary>Publishes <paramref name="text"/>, checked by nobody: the app has to.</summary>
    public void Publish(string language, string key, string text)
    {
        lock (gate)
        {
            if (!texts.TryGetValue(language, out var bundle)) texts[language] = bundle = new(StringComparer.Ordinal);
            bundle[key] = text;
        }
    }

    // Canonical JSON (RFC 8785) of what is in it: sorted keys, no spaces, only what must be escaped is. The keys below are in order.
    static readonly JsonSerializerOptions Canonical = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    string Bundle(string language)
    {
        var messages = new JsonObject();
        foreach (var (key, text) in texts[language]) messages[key] = text;
        return new JsonObject { ["catalog"] = catalog, ["locale"] = language, ["messages"] = messages, ["v"] = 1 }.ToJsonString(Canonical);
    }

    static string Digest(string text) => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(text)));

    async Task Accept(HttpListener from)
    {
        while (true)
        {
            HttpListenerContext context;
            try { context = await from.GetContextAsync(); }
            catch (Exception) { return; } // Away.
            _ = Task.Run(async () =>
            {
                try { await Answer(context); }
                catch (Exception) { } // The app has gone.
            });
        }
    }

    async Task Answer(HttpListenerContext context)
    {
        if (DelayMs > 0) await Task.Delay(DelayMs);
        var path = context.Request.Url!.AbsolutePath;
        var known = root + catalog + "/";
        string body = null;
        lock (gate)
        {
            if (path == known + "release.json")
            {
                var bundles = new JsonObject();
                foreach (var language in texts.Keys) bundles[language] = Digest(Bundle(language));
                body = new JsonObject { ["v"] = 1, ["catalog"] = catalog, ["bundles"] = bundles }.ToJsonString();
            }
            else foreach (var language in texts.Keys)
                if (path == $"{known}locales/{language}/{Digest(Bundle(language))}.json") body = Bundle(language);
        }
        var response = context.Response;
        var tag = body == null ? null : $"\"{Digest(body)}\"";
        response.StatusCode = body == null ? 404 : context.Request.Headers["If-None-Match"] == tag ? 304 : 200;
        requests.Enqueue($"{(path.StartsWith(known) ? path[known.Length..] : path)} {response.StatusCode}");
        if (tag != null) response.Headers["ETag"] = tag;
        if (response.StatusCode == 200)
        {
            response.ContentType = "application/json";
            await response.OutputStream.WriteAsync(Encoding.UTF8.GetBytes(body!));
        }
        response.Close();
    }

    public void Dispose() => Away = true;
}
