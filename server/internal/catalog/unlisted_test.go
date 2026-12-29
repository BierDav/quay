package catalog_test

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/storetest"
	"github.com/BierDav/quay/server/internal/tmdb"
)

// TMDB listed two episodes of a running season while the third and fourth were
// out, so a downloader had nowhere to put them.
func TestResolveTakesAnEpisodeTMDBDoesNotListYet(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	var status atomic.Value
	status.Store("Returning Series")
	var caughtUp atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		german := r.URL.Query().Get("language") == "de-DE"
		reply := ""
		switch r.URL.Path {
		case "/find/tt0000050":
			reply = `{"tv_results":[{"id":50}]}`
		case "/tv/50":
			reply = `{"id":50,"name":"Running","original_name":"Running","status":"` + status.Load().(string) +
				`","seasons":[{"season_number":3,"episode_count":1},{"season_number":4,"episode_count":2},{"season_number":5,"episode_count":0}]}`
		case "/tv/50/season/3":
			reply = `{"season_number":3,"episodes":[{"episode_number":1,"name":"One"}]}`
		case "/tv/50/season/4":
			reply = `{"season_number":4,"episodes":[{"episode_number":1,"name":"One"},{"episode_number":2,"name":"Two"}]}`
			if caughtUp.Load() {
				reply = `{"season_number":4,"episodes":[{"episode_number":4,"name":"Reunion","air_date":"2026-12-21"}]}`
				if german {
					reply = `{"season_number":4,"episodes":[{"episode_number":4,"name":"Wiedersehen"}]}`
				}
			}
		case "/tv/50/images":
			reply = `{"logos":[]}`
		default:
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(reply))
	}))
	t.Cleanup(srv.Close)
	episodes := &catalog.Episodes{DB: s, TMDB: tmdb.NewWithBaseURL("tok", srv.URL)}

	name := func(slot any) model.LocalizedText {
		t.Helper()
		var name model.LocalizedText
		if err := s.Pool().QueryRow(ctx, "SELECT name FROM episodes WHERE id = $1", slot).Scan(&name); err != nil {
			t.Fatal(err)
		}
		return name
	}

	slot, err := episodes.Resolve(ctx, "tt0000050", 4, 4)
	if err != nil {
		t.Fatalf("an episode of the running season: %v", err)
	}
	if got, want := name(slot.EpisodeID), (model.LocalizedText{En: "Episode 4", De: "Folge 4"}); got != want {
		t.Errorf("name = %+v, want %+v", got, want)
	}

	// Once TMDB lists it, the same episode gets its name.
	caughtUp.Store(true)
	if _, err = episodes.SyncShowSeasons(ctx, slot.TitleID); err != nil {
		t.Fatal(err)
	}
	if got, want := name(slot.EpisodeID), (model.LocalizedText{En: "Reunion", De: "Wiedersehen"}); got != want {
		t.Errorf("name after TMDB listed it = %+v, want %+v", got, want)
	}
	caughtUp.Store(false)

	// A season that is over is complete, and so is a show.
	if _, err = episodes.Resolve(ctx, "tt0000050", 3, 9); !errors.Is(err, tmdb.ErrNotFound) {
		t.Errorf("an unknown episode of an earlier season: %v", err)
	}
	status.Store("Ended")
	if _, err = episodes.Resolve(ctx, "tt0000050", 4, 5); !errors.Is(err, tmdb.ErrNotFound) {
		t.Errorf("an unknown episode of a show that ended: %v", err)
	}
}
