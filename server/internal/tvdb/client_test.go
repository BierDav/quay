package tvdb_test

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/BierDav/quay/server/internal/tvdb"
)

func TestEpisodes(t *testing.T) {
	t.Parallel()
	var logins atomic.Int32
	var down atomic.Bool
	full := strings.TrimSuffix(strings.Repeat(`{"seasonNumber":1,"number":1,"name":null},`, 500), ",")
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if down.Load() {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		if r.URL.Path == "/login" {
			_, _ = fmt.Fprintf(w, `{"data":{"token":"t%d"}}`, logins.Add(1))
			return
		}
		// The first token has expired.
		if r.Header.Get("Authorization") != "Bearer t2" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch r.URL.String() {
		case "/search/remoteid/tt1":
			_, _ = w.Write([]byte(`{"data":[{"movie":{"id":3}},{"series":{"id":7}}]}`))
		case "/search/remoteid/tt2":
			_, _ = w.Write([]byte(`{"data":null}`))
		case "/series/7/episodes/official/eng?page=0", "/series/7/episodes/official/deu?page=0":
			_, _ = w.Write([]byte(`{"data":{"episodes":[` + full + `]}}`))
		case "/series/7/episodes/official/eng?page=1":
			_, _ = w.Write([]byte(`{"data":{"episodes":[{"seasonNumber":2,"number":3,"aired":"2026-12-28","runtime":53,"name":null,"overview":null}]}}`))
		case "/series/7/episodes/official/deu?page=1":
			_, _ = w.Write([]byte(`{"data":{"episodes":[{"seasonNumber":2,"number":3,"aired":"2026-12-28","runtime":53,"name":"Drama"}]}}`))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(srv.Close)
	client := tvdb.NewWithBaseURL("key", srv.URL)

	if _, err := client.Episodes(t.Context(), 7, ""); err == nil {
		t.Fatal("a token refused right after signing in is no error")
	}
	for _, id := range []int32{7, 0} {
		episodes, err := client.Episodes(t.Context(), id, "tt1")
		if err != nil {
			t.Fatal(err)
		}
		if len(episodes) != 501 {
			t.Fatalf("got %d episodes of two pages, want 501", len(episodes))
		}
		got := episodes[500]
		if got.Season != 2 || got.Number != 3 || got.AirDate != "2026-12-28" || *got.Runtime != 53 || got.De.Name != "Drama" || got.En.Name != "" {
			t.Errorf("episode = %+v", got)
		}
	}
	for _, show := range []struct {
		id   int32
		imdb string
	}{{0, "tt2"}, {9, ""}, {0, ""}} {
		if episodes, err := client.Episodes(t.Context(), show.id, show.imdb); err != nil || len(episodes) != 0 {
			t.Errorf("Episodes(%d, %q) = %v, %v, want none", show.id, show.imdb, episodes, err)
		}
	}

	down.Store(true)
	if _, err := client.Episodes(t.Context(), 8, ""); err == nil {
		t.Error("no error while TheTVDB is down")
	}
}
