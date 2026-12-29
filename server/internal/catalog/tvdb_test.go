package catalog_test

import (
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/storetest"
	"github.com/BierDav/quay/server/internal/tmdb"
	"github.com/BierDav/quay/server/internal/tvdb"
)

// serve answers each path with its JSON, or with the one of the path and language.
func serve(t *testing.T, replies map[string]string) string {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reply, ok := replies[r.URL.Path+" "+r.URL.Query().Get("language")]
		if !ok {
			reply, ok = replies[r.URL.Path]
		}
		if !ok {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(reply))
	}))
	t.Cleanup(srv.Close)
	return srv.URL
}

// What TMDB and TheTVDB had of Match in Paradise while its third and fourth
// episode were downloaded.
func TestTheTVDBFillsTheGapsOfTMDB(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	replies := map[string]string{
		"/find/tt0000060": `{"tv_results":[{"id":60}]}`,
		"/tv/60": `{"id":60,"name":"Match","original_name":"Match","status":"Returning Series","external_ids":{"tvdb_id":600},
			"last_episode_to_air":{"air_date":"2026-12-14"},"seasons":[{"season_number":0,"episode_count":9},{"season_number":3,"episode_count":3},{"season_number":4,"episode_count":2}]}`,
		// TheTVDB numbers this season differently.
		"/tv/60/season/3":       `{"season_number":3,"episodes":[{"episode_number":1,"name":"Episode 1","air_date":"2026-01-05"},{"episode_number":2,"name":"Episode 2","air_date":"2026-01-12"},{"episode_number":3,"name":"Episode 3","air_date":"2026-01-19"}]}`,
		"/tv/60/season/3 de-DE": `{"season_number":3,"episodes":[{"episode_number":1,"name":"Folge 1","air_date":"2026-01-05"},{"episode_number":2,"name":"Folge 2","air_date":"2026-01-12"},{"episode_number":3,"name":"Folge 3","air_date":"2026-01-19"}]}`,
		"/tv/60/season/4": `{"season_number":4,"episodes":[
			{"episode_number":1,"name":"Episode 1","overview":"TMDB's","air_date":"2026-12-14","runtime":46},{"episode_number":2,"name":"Two","air_date":"2026-12-14"}]}`,
		"/tv/60/season/4 de-DE": `{"season_number":4,"episodes":[
			{"episode_number":1,"name":"Folge 1","air_date":"2026-12-14","runtime":46},{"episode_number":2,"name":"Folge 2","air_date":"2026-12-14"}]}`,
		"/tv/60/images": `{"logos":[]}`,
	}
	season3 := `{"seasonNumber":3,"number":1,"aired":"2025-12-29","name":"Wrong"},{"seasonNumber":3,"number":2,"aired":"2026-01-05","name":"Wrong"},
		{"seasonNumber":3,"number":3,"aired":"2026-01-12","name":"Wrong"},{"seasonNumber":3,"number":4,"aired":"2026-01-19","name":"Wrong"},`
	others := map[string]string{
		"/login": `{"data":{"token":"t"}}`,
		"/series/600/episodes/official/deu": `{"data":{"episodes":[` + season3 + `
			{"seasonNumber":4,"number":1,"aired":"2026-12-14","runtime":52,"name":"Startschuss","overview":"Es geht los."},
			{"seasonNumber":4,"number":2,"aired":"2026-12-21","runtime":50,"name":"Alle mit allen?!"},
			{"seasonNumber":4,"number":3,"aired":"2026-12-28","runtime":53,"name":"Neuer Hottie"},
			{"seasonNumber":4,"number":4,"aired":"2027-01-04","runtime":54,"name":"TBA"},
			{"seasonNumber":4,"number":5,"aired":null,"name":"TBA"},
			{"seasonNumber":5,"number":1,"aired":"2027-12-13","name":"Neustart"}]}}`,
	}
	others["/series/600/episodes/official/eng"] = strings.NewReplacer(`"name":"Wrong"`, `"name":null`, `"name":"Startschuss","overview":"Es geht los."`, `"name":null`,
		`"name":"Alle mit allen?!"`, `"name":null`, `"name":"Neuer Hottie"`, `"name":null`, `"name":"TBA"`, `"name":null`,
		`"name":"Neustart"`, `"name":null`).Replace(others["/series/600/episodes/official/deu"])
	tmdbURL := serve(t, replies)
	episodes := &catalog.Episodes{DB: s, TMDB: tmdb.NewWithBaseURL("tok", tmdbURL), TVDB: tvdb.NewWithBaseURL("key", serve(t, others))}

	slot, err := episodes.Resolve(ctx, "tt0000060", 4, 3)
	if err != nil {
		t.Fatalf("an episode only TheTVDB lists: %v", err)
	}
	if _, err = episodes.Resolve(ctx, "tt0000060", 6, 1); !errors.Is(err, tmdb.ErrNotFound) {
		t.Errorf("a season nobody lists: %v", err)
	}
	if _, err = episodes.SyncShowSeasons(ctx, slot.TitleID); err != nil {
		t.Fatal(err)
	}

	type episode struct {
		Season, Number int32
		En, De         string
		Overview       model.LocalizedText
		Aired          string
		Runtime        int32
	}
	list := func() map[[2]int32]episode {
		t.Helper()
		rows, err := s.Pool().Query(ctx, `SELECT s.number, e.number, coalesce(e.name->>'en', ''), coalesce(e.name->>'de', ''), e.overview, coalesce(e.air_date::text, ''), coalesce(e.runtime_minutes, 0)
			FROM episodes e JOIN seasons s ON s.id = e.season_id WHERE e.title_id = $1`, slot.TitleID)
		if err != nil {
			t.Fatal(err)
		}
		defer rows.Close()
		got := map[[2]int32]episode{}
		for rows.Next() {
			var e episode
			if err := rows.Scan(&e.Season, &e.Number, &e.En, &e.De, &e.Overview, &e.Aired, &e.Runtime); err != nil {
				t.Fatal(err)
			}
			got[[2]int32{e.Season, e.Number}] = e
		}
		return got
	}
	got := list()
	want := []episode{
		{4, 1, "Episode 1", "Startschuss", model.LocalizedText{En: "TMDB's", De: "Es geht los."}, "2026-12-14", 46},
		{4, 2, "Two", "Alle mit allen?!", model.LocalizedText{}, "2026-12-14", 50},
		{4, 3, "Episode 3", "Neuer Hottie", model.LocalizedText{}, "2026-12-28", 53},
		{4, 4, "Episode 4", "Folge 4", model.LocalizedText{}, "2027-01-04", 54},
		{5, 1, "Episode 1", "Neustart", model.LocalizedText{}, "2027-12-13", 0},
	}
	for _, w := range want {
		if g := got[[2]int32{w.Season, w.Number}]; g != w {
			t.Errorf("S%dE%d = %+v, want %+v", w.Season, w.Number, g, w)
		}
	}
	// Season 3 keeps TMDB's three, and an episode without a date is not one yet.
	if len(got) != len(want)+3 || got[[2]int32{3, 1}].De != "Folge 1" {
		t.Errorf("episodes = %+v", got)
	}

	// Another look at the same data writes nothing, and neither does one while TheTVDB is down after a restart.
	written := func() (at time.Time) {
		t.Helper()
		if err := s.Pool().QueryRow(ctx, "SELECT max(updated_at) FROM episodes").Scan(&at); err != nil {
			t.Fatal(err)
		}
		return at
	}
	before := written()
	for _, source := range []*tvdb.Client{episodes.TVDB, tvdb.NewWithBaseURL("key", serve(t, nil))} {
		episodes.TVDB = source
		if _, err := episodes.SyncShowSeasons(ctx, slot.TitleID); err != nil {
			t.Fatal(err)
		}
		if after := written(); !after.Equal(before) {
			t.Errorf("unchanged episodes were written at %v: %+v", after, list())
		}
	}
}

func TestRefreshTakesTheTitlesThatAreDue(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	show := func(id, status string) string {
		return `{"id":` + id + `,"name":"Show","original_name":"Show","status":"` + status + `","external_ids":{"imdb_id":"tt00000` + id + `"},"seasons":[{"season_number":1,"episode_count":1}]}`
	}
	season := `{"season_number":1,"episodes":[{"episode_number":1,"name":"One"}]}`
	replies := map[string]string{
		"/tv/70": show("70", "Returning Series"), "/tv/70/season/1": season,
		"/tv/71": show("71", "Ended"), "/tv/71/season/1": season,
	}
	episodes := &catalog.Episodes{DB: s, TMDB: tmdb.NewWithBaseURL("tok", serve(t, replies))}
	age := func(id uuid.UUID, days int) {
		t.Helper()
		if _, err := s.Pool().Exec(ctx, "UPDATE titles SET fetched_at = now() - make_interval(days => $2) WHERE id = $1", id, days); err != nil {
			t.Fatal(err)
		}
	}
	var ids []uuid.UUID
	for _, id := range []int32{70, 71} {
		title, err := episodes.ImportTMDBTitle(ctx, model.TitleKindShow, id)
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, title)
	}
	for _, step := range []struct{ days, updated int }{{0, 0}, {2, 1}, {31, 2}} {
		for _, id := range ids {
			age(id, step.days)
		}
		if updated, failed, err := episodes.Refresh(ctx, slog.New(slog.DiscardHandler)); err != nil || failed != 0 || updated != step.updated {
			t.Errorf("after %d days: Refresh() = %d, %d, %v, want %d", step.days, updated, failed, err, step.updated)
		}
		if updated, _, err := episodes.Refresh(ctx, slog.New(slog.DiscardHandler)); err != nil || updated != 0 {
			t.Errorf("a second time after %d days: %d, %v", step.days, updated, err)
		}
	}
	// A show stored without its IMDb ID gets it, so a downloader finds the show by it.
	if _, err := s.Pool().Exec(ctx, "UPDATE titles SET imdb_id = NULL, fetched_at = now() - interval '31 days'"); err != nil {
		t.Fatal(err)
	}
	if _, _, err := episodes.Refresh(ctx, slog.New(slog.DiscardHandler)); err != nil {
		t.Fatal(err)
	}
	for i, imdbID := range []string{"tt0000070", "tt0000071"} {
		if slot, err := episodes.Resolve(ctx, imdbID, 1, 1); err != nil || slot.TitleID != ids[i] {
			t.Errorf("Resolve(%s) = %+v, %v, want title %s", imdbID, slot, err, ids[i])
		}
	}
	// A season that fails leaves its show due.
	age(ids[0], 2)
	replies["/tv/70/season/1"] = "not JSON"
	for range 2 {
		if updated, failed, err := episodes.Refresh(ctx, slog.New(slog.DiscardHandler)); err != nil || updated != 0 || failed != 1 {
			t.Errorf("with a failing season: Refresh() = %d, %d, %v, want 0, 1", updated, failed, err)
		}
	}
}
