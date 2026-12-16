package ratings_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/BierDav/quay/server/internal/ratings"
)

func TestParsePercent(t *testing.T) {
	t.Parallel()
	cases := []struct {
		in   string
		want int
		ok   bool
	}{
		{"87%", 87, true},
		{" 100 % ", 100, true},
		{"0%", 0, true},
		{"73", 73, true},
		{"101%", 0, false},
		{"-5%", 0, false},
		{"8.5/10", 0, false},
		{"", 0, false},
	}
	for _, tc := range cases {
		got, ok := ratings.ParsePercent(tc.in)
		if got != tc.want || ok != tc.ok {
			t.Errorf("ParsePercent(%q) = (%d, %v), want (%d, %v)", tc.in, got, ok, tc.want, tc.ok)
		}
	}
}

func TestTomatometerBatchesFiltersAndCaches(t *testing.T) {
	t.Parallel()
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if err := r.ParseForm(); err != nil {
			http.Error(w, "bad form", http.StatusBadRequest)
			return
		}
		q := r.FormValue("query")
		w.Header().Set("Content-Type", "application/sparql-results+json")
		type val struct {
			Value string `json:"value"`
		}
		var bindings []map[string]val
		switch {
		case strings.Contains(q, "P4947"):
			bindings = []map[string]val{
				// Older score superseded by newer date.
				{"id": {"27205"}, "score": {"82%"}, "method": {"http://www.wikidata.org/entity/Q108403393"}, "date": {"2020-01-01"}},
				{"id": {"27205"}, "score": {"87%"}, "method": {"http://www.wikidata.org/entity/Q108403393"}, "date": {"2024-01-01"}},
				// Audience score must be ignored.
				{"id": {"27205"}, "score": {"91%"}, "method": {"http://www.wikidata.org/entity/Q999999999"}, "date": {"2025-01-01"}},
				// Bare percentage without method is accepted.
				{"id": {"157336"}, "score": {"73%"}},
			}
		case strings.Contains(q, "P4983"):
			bindings = []map[string]val{
				{"id": {"1399"}, "score": {"89%"}},
			}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"results": map[string]any{"bindings": bindings},
		})
	}))
	t.Cleanup(srv.Close)

	client := ratings.New(srv.URL, srv.URL, "Quay/test")
	keys := []ratings.Key{
		{Kind: ratings.Movie, ID: 27205},
		{Kind: ratings.Movie, ID: 157336},
		{Kind: ratings.Movie, ID: 999999}, // miss
		{Kind: ratings.TV, ID: 1399},
	}
	got, err := client.Tomatometer(context.Background(), keys)
	if err != nil {
		t.Fatalf("Tomatometer() error = %v", err)
	}
	if calls.Load() != 2 {
		t.Fatalf("expected 2 SPARQL queries (one per kind), got %d", calls.Load())
	}
	if got[ratings.Key{Kind: ratings.Movie, ID: 27205}] != 87 {
		t.Errorf("movie 27205 score = %d, want 87", got[ratings.Key{Kind: ratings.Movie, ID: 27205}])
	}
	if got[ratings.Key{Kind: ratings.Movie, ID: 157336}] != 73 {
		t.Errorf("movie 157336 score = %d, want 73", got[ratings.Key{Kind: ratings.Movie, ID: 157336}])
	}
	if got[ratings.Key{Kind: ratings.TV, ID: 1399}] != 89 {
		t.Errorf("tv 1399 score = %d, want 89", got[ratings.Key{Kind: ratings.TV, ID: 1399}])
	}
	if _, ok := got[ratings.Key{Kind: ratings.Movie, ID: 999999}]; ok {
		t.Errorf("expected miss key 999999 to be absent")
	}

	// Second call hits cache (including cached miss) and issues zero HTTP calls.
	got2, err := client.Tomatometer(context.Background(), keys)
	if err != nil {
		t.Fatalf("second Tomatometer() error = %v", err)
	}
	if calls.Load() != 2 {
		t.Fatalf("expected cached call to make no new requests, got %d total", calls.Load())
	}
	if len(got2) != len(got) {
		t.Fatalf("cached result size %d != %d", len(got2), len(got))
	}
}

func TestPageScore(t *testing.T) {
	t.Parallel()
	page := func(rating string) []byte {
		return []byte(`<html><script type="application/ld+json">{"@type":"Movie","aggregateRating":` + rating + `}</script></html>`)
	}
	cases := []struct {
		name string
		html []byte
		want int
		ok   bool
	}{
		{"string value", page(`{"name":"Tomatometer","ratingValue":"78","reviewCount":215}`), 78, true},
		{"number value", page(`{"name":"Tomatometer","ratingValue":94}`), 94, true},
		{"no reviews yet", page(`{"name":"Tomatometer","ratingValue":null}`), 0, false},
		{"other rating", page(`{"name":"Popcornmeter","ratingValue":"91"}`), 0, false},
		{"no json-ld", []byte(`<html></html>`), 0, false},
	}
	for _, tc := range cases {
		got, ok := ratings.PageScore(tc.html)
		if got != tc.want || ok != tc.ok {
			t.Errorf("%s: PageScore() = (%d, %v), want (%d, %v)", tc.name, got, ok, tc.want, tc.ok)
		}
	}
}

func TestTomatometerPrefersRottenTomatoesPage(t *testing.T) {
	t.Parallel()
	var pages atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/m/dune_part_three":
			_, _ = w.Write([]byte(`<script type="application/ld+json">{"aggregateRating":{"name":"Tomatometer","ratingValue":"78"}}</script>`))
			return
		case "/m/gone":
			http.NotFound(w, r)
			return
		case "/m/busy":
			pages.Add(1)
			http.Error(w, "busy", http.StatusServiceUnavailable)
			return
		}
		type val struct {
			Value string `json:"value"`
		}
		bindings := []map[string]val{
			// A new release: Wikidata knows the page but records no score.
			{"id": {"1170608"}, "page": {"m/dune_part_three"}},
			// The page can't be read, so Wikidata's recorded score stands.
			{"id": {"438631"}, "page": {"m/gone"}},
			{"id": {"438631"}, "score": {"83%"}},
			// Identifiers that aren't a Rotten Tomatoes page path are never fetched.
			{"id": {"7"}, "page": {"../admin"}},
			// A page that fails is tried again on the next request.
			{"id": {"9"}, "page": {"m/busy"}},
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"results": map[string]any{"bindings": bindings}})
	}))
	t.Cleanup(srv.Close)

	client := ratings.New(srv.URL, srv.URL, "Quay/test")
	keys := []ratings.Key{
		{Kind: ratings.Movie, ID: 1170608}, {Kind: ratings.Movie, ID: 438631}, {Kind: ratings.Movie, ID: 7}, {Kind: ratings.Movie, ID: 9},
	}
	got, err := client.Tomatometer(context.Background(), keys)
	if err != nil {
		t.Fatalf("Tomatometer() error = %v", err)
	}
	want := map[ratings.Key]int{{Kind: ratings.Movie, ID: 1170608}: 78, {Kind: ratings.Movie, ID: 438631}: 83}
	if len(got) != len(want) {
		t.Fatalf("Tomatometer() = %v, want %v", got, want)
	}
	for k, v := range want {
		if got[k] != v {
			t.Errorf("Tomatometer()[%v] = %d, want %d", k, got[k], v)
		}
	}
	if _, err := client.Tomatometer(context.Background(), keys); err != nil {
		t.Fatalf("second Tomatometer() error = %v", err)
	}
	if pages.Load() != 2 {
		t.Errorf("failed page fetched %d times over two requests, want 2", pages.Load())
	}
}
