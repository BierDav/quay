using System.Text.Json;
using System.Text.Json.Nodes;

namespace Quay.FakeServer;

/// <summary>A film and a series as the sync service sends them, and how far Bob has watched the series elsewhere.</summary>
public static class TestLibrary
{
    // The film that the fake server's Home shows first.
    const string Film = "01950000-0000-7000-8000-000000000101", Series = "01950000-0000-7000-8000-000000000102";
    const string Bob = "01950000-0000-7000-8000-000000000002";
    const string Time = "2026-12-13 04:00:00+00";

    /// <param name="artwork">Whether the titles have pictures: the app asks TMDB for them, unless the test sends it elsewhere.</param>
    public static void Fill(FakeSync.FakeSync sync, bool artwork)
    {
        Title(Series, "show", 1399, "Harbour", "A town by the sea.");
        Video("01950000-0000-7000-8000-000000000201", Film, null);
        Put("library", "seasons", "s1", new() { ["title_id"] = Series, ["number"] = 1, ["name"] = Text("Season 1"), ["overview"] = "{}" });
        string[] episodes = ["High tide", "Low tide", "Ebb"];
        for (var number = 1; number <= episodes.Length; number++)
        {
            Put("library", "episodes", $"e{number}", new()
            {
                ["season_id"] = "s1", ["title_id"] = Series, ["number"] = number, ["name"] = Text(episodes[number - 1]), ["overview"] = "{}",
                ["runtime_minutes"] = 45,
            });
            Video($"v{number}", Series, $"e{number}");
        }
        Put("profile:bob", "progress", "p1", new()
        {
            ["profile_id"] = Bob, ["title_id"] = Series, ["episode_id"] = "e2", ["position_seconds"] = 900, ["duration_seconds"] = 2700,
            ["watched"] = 0,
        });
        // Last: Home shows its length without scrolling, so a test knows that all of it has come.
        Title(Film, "movie", 603, "The Matrix", "A hacker learns the truth.");

        void Title(string id, string kind, int tmdb, string name, string overview) => Put("library", "titles", id, new()
        {
            ["kind"] = kind, ["tmdb_id"] = tmdb, ["original_title"] = name, ["name"] = Text(name), ["overview"] = Text(overview),
            ["original_language"] = "en", ["tagline"] = "{}", ["genres"] = "[" + Text("Drama") + "]", ["year"] = 2026, ["runtime_minutes"] = 136,
            ["poster"] = artwork ? Text($"/{kind}.png") : "{}", ["backdrop"] = artwork ? $"/{kind}.png" : null, ["logo"] = "{}",
            ["fetched_at"] = Time, ["added_at"] = Time,
        });

        void Video(string id, string title, string episode) => Put("library", "videos", id, new()
        {
            ["title_id"] = title, ["episode_id"] = episode, ["state"] = "ready", ["size_bytes"] = 1, ["audio"] = "[]", ["subtitles"] = "[]",
        });

        void Put(string bucket, string table, string row, JsonObject data)
        {
            data["created_at"] = Time;
            data["updated_at"] = Time;
            sync.Put(bucket, table, row, data.ToJsonString());
        }
    }

    /// <summary>A text in several languages is JSON inside the row's JSON.</summary>
    static string Text(string english) => $"{{\"en\":\"{JsonEncodedText.Encode(english)}\"}}";
}
