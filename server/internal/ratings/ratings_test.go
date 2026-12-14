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

	client := ratings.New(srv.URL, "Quay/test")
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
