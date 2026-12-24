package skipdb

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestFetchLiveSegments(t *testing.T) {
	t.Parallel()
	for _, isEpisode := range []bool{false, true} {
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			query := r.URL.Query()
			if r.Method != http.MethodGet || r.URL.Path != "/api/segments" || query.Get("imdb_id") != "tt0903747" || query.Get("duration") != "3508" || query.Get("adjust") != "greedy" {
				t.Errorf("unexpected lookup: %s %s", r.Method, r.URL)
			}
			if isEpisode {
				if query.Get("season") != "0" || query.Get("episode") != "1" {
					t.Errorf("missing special episode: %s", r.URL)
				}
			} else if query.Has("season") || query.Has("episode") {
				t.Errorf("unexpected episode numbers for movie: %s", r.URL)
			}
			_, _ = w.Write([]byte(`{"segments":{"intro":{"start_ms":237500,"end_ms":254500,"offset_ms":8000,"match":"shifted"},"outro":null}}`))
		}))
		got, err := fetch(t.Context(), server.Client(), server.URL+"/api/segments", lookup{imdb: "tt0903747", episode: 1, isEpisode: isEpisode, duration: 3508})
		server.Close()
		if err != nil {
			t.Fatal(err)
		}
		if intro := got["intro"]; intro == nil || intro.Start != 237500 || intro.End != 254500 || got["outro"] != nil {
			t.Fatalf("unexpected segments: %+v", got)
		}
	}
}

func TestFetchDistinguishesMissingMarkersFromFailedLookup(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name    string
		status  int
		body    string
		wantErr bool
	}{
		{"empty episode", http.StatusOK, `{"segments":{"intro":null,"outro":null}}`, false},
		{"invalid payload", http.StatusOK, `{"segments":{}}`, true},
		{"rate limited", http.StatusTooManyRequests, "{}", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			}))
			defer server.Close()
			got, err := fetch(t.Context(), server.Client(), server.URL, lookup{imdb: "tt0903747", duration: 3500})
			if (err != nil) != tc.wantErr || got["intro"] != nil || got["outro"] != nil {
				t.Fatalf("got %+v, %v", got, err)
			}
		})
	}
}

func TestMatchUsesReleaseDuration(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name       string
		segment    segment
		length     float64
		duration   int64
		toEnd      bool
		start, end float64
		ok         bool
	}{
		{"exact", segment{Start: 10000, End: 30000, Match: "exact"}, 2501000, 2501, false, 10000, 30000, true},
		{"shifted once", segment{Start: 15000, End: 35000, Offset: 5000, Match: "shifted"}, 2505000, 2505, false, 15000, 35000, true},
		{"extra logo", segment{Start: 10000, End: 30000, Offset: 20000, Match: "out-of-range"}, 2520000, 2520, false, 30000, 50000, true},
		{"PAL release", segment{Start: 10000, End: 30000, Offset: -102400, Match: "out-of-range"}, 2397600, 2398, false, 9590.4, 28771.2, true},
		{"unrelated cut", segment{Start: 10000, End: 30000, Offset: -300000, Match: "out-of-range"}, 2200000, 2200, false, 0, 0, false},
		{"unknown source runtime", segment{Start: 10000, End: 30000, Match: "agnostic"}, 2500000, 2500, false, 0, 0, false},
		{"outro runs to end", segment{Start: 2400000, End: 2500000, Match: "exact"}, 2499000, 2499, true, 2400000, 2499000, true},
		{"intro cannot run to end", segment{Start: 2400000, End: 2500000, Match: "exact"}, 2499000, 2499, false, 0, 0, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			start, end, ok := match(&tc.segment, tc.length, tc.duration, tc.toEnd)
			if abs(start-tc.start) > 0.01 || abs(end-tc.end) > 0.01 || ok != tc.ok {
				t.Fatalf("matched %v, %v, %v", start, end, ok)
			}
		})
	}
}

func abs(n float64) float64 { return max(n, -n) }
