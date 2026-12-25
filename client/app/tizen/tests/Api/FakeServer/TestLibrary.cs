using System.Text.Json;
using System.Text.Json.Nodes;

namespace Quay.FakeServer;

/// <summary>A film and a series as the sync service sends them, and how far Bob has watched the series elsewhere.</summary>
public static class TestLibrary
{
    // The film that the fake server's Home shows first.
    const string Film = "01950000-0000-7000-8000-000000000101", Series = "01950000-0000-7000-8000-000000000102";
    const string Alice = "01950000-0000-7000-8000-000000000001", Bob = "01950000-0000-7000-8000-000000000002";
    const string Time = "2026-12-13 04:00:00+00";

    /// <param name="artwork">Whether the titles have pictures: the app asks TMDB for them, unless the test sends it elsewhere.</param>
    public static void Fill(FakeSync.FakeSync sync, bool artwork)
    {
        Title(sync, Series, "show", 1399, "Harbour", "A town by the sea.", artwork);
        Video(sync, "01950000-0000-7000-8000-000000000201", Film, null, surround: false);
        Put(sync, "library", "seasons", "s1", new() { ["title_id"] = Series, ["number"] = 1, ["name"] = Text("Season 1"), ["overview"] = "{}" });
        string[] episodes = ["High tide", "Low tide", "Ebb"];
        for (var number = 1; number <= episodes.Length; number++)
        {
            Put(sync, "library", "episodes", $"e{number}", new()
            {
                ["season_id"] = "s1", ["title_id"] = Series, ["number"] = number, ["name"] = Text(episodes[number - 1]), ["overview"] = "{}",
                ["runtime_minutes"] = 45,
            });
            Video(sync, $"v{number}", Series, $"e{number}", surround: true);
        }
        Put(sync, "profile:bob", "progress", "p1", new()
        {
            ["profile_id"] = Bob, ["title_id"] = Series, ["episode_id"] = "e2", ["position_seconds"] = 900, ["duration_seconds"] = 2700,
            ["watched"] = 0,
        });
        // Last: Home shows its length without scrolling, so a test knows that all of it has come.
        Title(sync, Film, "movie", 603, "The Matrix", "A hacker learns the truth.", artwork);
    }

    /// <summary>As much as a household has: films, series, and one of them with three seasons of twelve episodes.</summary>
    public static void FillMany(FakeSync.FakeSync sync, int titles)
    {
        for (var i = 1; i <= titles; i++)
        {
            var id = $"01950000-0000-7000-8000-0000000{10000 + i}";
            var show = i % 3 == 0;
            Title(sync, id, show ? "show" : "movie", 5000 + i, $"{(show ? "Series" : "Film")} number {i}", $"What {i} is about, in a sentence that is long enough for two lines on the page.", artwork: true);
            if (!show) Video(sync, $"w{i}", id, null!, surround: false);
            else for (var e = 1; e <= 4; e++) Episode(sync, id, 1, e);
        }
        for (var season = 1; season <= 3; season++) for (var e = 4; e <= 12; e++) Episode(sync, Series, season, e);
    }

    static void Episode(FakeSync.FakeSync sync, string series, int season, int number)
    {
        var s = series == Series && season == 1 ? "s1" : $"{series}-s{season}";
        if (s != "s1") Put(sync, "library", "seasons", s, new() { ["title_id"] = series, ["number"] = season, ["name"] = Text($"Season {season}"), ["overview"] = "{}" });
        Put(sync, "library", "episodes", $"{s}-e{number}", new()
        {
            ["season_id"] = s, ["title_id"] = series, ["number"] = number, ["name"] = Text($"Episode {number}"), ["overview"] = Text("Somebody does something, and it has consequences for everybody in the town."), ["runtime_minutes"] = 45,
        });
        Video(sync, $"v-{s}-{number}", series, $"{s}-e{number}", surround: true);
    }

    /// <summary>The film gets a text that is much longer.</summary>
    public static void ChangeOverview(FakeSync.FakeSync sync) => Title(sync, Film, "movie", 603, "The Matrix",
        "A hacker learns the truth, and then that there is a good deal more of it than anybody would have thought.", artwork: false);

    /// <summary>The row of <paramref name="user"/>, "alice" or "bob", as the server keeps it once they chose one of their settings.</summary>
    public static void Profile(FakeSync.FakeSync sync, string user, bool autoplayNext = true, bool skipTools = false)
    {
        // Each change has its own time, by which the app knows that its choice has come back.
        var data = new JsonObject
        {
            ["username"] = user, ["display_name"] = user, ["autoplay_next"] = autoplayNext ? 1 : 0,
            ["skip_tools"] = skipTools ? 1 : 0, ["created_at"] = Time,
            ["updated_at"] = $"2026-12-13 04:00:{Interlocked.Increment(ref _changes):00}+00",
        };
        sync.Put("profile:" + user, "profiles", user == "bob" ? Bob : Alice, data.ToJsonString());
    }

    static int _changes;

    static void Title(FakeSync.FakeSync sync, string id, string kind, int tmdb, string name, string overview, bool artwork) => Put(sync, "library", "titles", id, new()
    {
        ["kind"] = kind, ["tmdb_id"] = tmdb, ["original_title"] = name, ["name"] = Text(name), ["overview"] = Text(overview),
        ["original_language"] = "en", ["tagline"] = "{}", ["genres"] = "[" + Text("Drama") + "]", ["year"] = 2026, ["runtime_minutes"] = 136,
        ["poster"] = artwork ? Text($"/{kind}.png") : "{}", ["backdrop"] = artwork ? $"/{kind}.png" : null, ["logo"] = "{}",
        ["fetched_at"] = Time, ["added_at"] = Time,
    });

    static void Video(FakeSync.FakeSync sync, string id, string title, string episode, bool surround) => Put(sync, "library", "videos", id, new()
    {
        ["title_id"] = title, ["episode_id"] = episode, ["state"] = "ready", ["size_bytes"] = 1, ["subtitles"] = "[]",
        ["audio"] = surround ? """[{"language":"eng","codec":"aac","group":"stereo","channels":2},{"language":"eng","codec":"eac3","group":"surround","channels":6}]""" : "[]",
    });

    static void Put(FakeSync.FakeSync sync, string bucket, string table, string row, JsonObject data)
    {
        data["created_at"] = Time;
        data["updated_at"] = Time;
        sync.Put(bucket, table, row, data.ToJsonString());
    }

    /// <summary>A text in several languages is JSON inside the row's JSON.</summary>
    static string Text(string english) => $"{{\"en\":\"{JsonEncodedText.Encode(english)}\"}}";
}
