package home_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/home"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/ratings"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
)

func TestParseSource(t *testing.T) {
	t.Parallel()
	valid := []string{
		"trending/all/day",
		"trending/tv/week",
		"chart/movie/top_rated",
		"chart/tv/on_the_air",
		"recs/movie/27205",
		"similar/tv/1396",
		"discover/movie?sort_by=vote_average.desc&with_genres=878",
		"person/525",
	}
	for _, raw := range valid {
		src, err := home.ParseSource(raw)
		if err != nil {
			t.Errorf("ParseSource(%q) unexpected error: %v", raw, err)
			continue
		}
		if src.String() != raw {
			t.Errorf("ParseSource(%q).String() = %q", raw, src.String())
		}
	}

	invalid := []string{
		"",
		"trending",
		"trending/person/day",
		"trending/tv/month",
		"chart/movie/bogus",
		"recs/movie/0",
		"recs/movie/abc",
		"discover/all?with_genres=28",
		"discover/movie?api_key=evil",
		"person/123?extra=1",
		"castof/movie/123",
	}
	for _, raw := range invalid {
		if _, err := home.ParseSource(raw); err == nil {
			t.Errorf("ParseSource(%q) expected error, got nil", raw)
		}
	}
}

func TestPlanIsDeepPersonalizedAndDiverse(t *testing.T) {
	t.Parallel()
	now := time.Date(2026, 12, 14, 10, 0, 0, 0, time.UTC)
	sig := home.BuildSignals([]home.SignalRow{
		{
			Kind: model.TitleKindShow, TmdbID: 1396, Name: "Breaking Bad",
			Genres: []string{"Drama", "Crime"}, Rating: 1, LastWatchedAt: now.Add(-2 * time.Hour),
		},
		{
			Kind: model.TitleKindMovie, TmdbID: 27205, Name: "Inception",
			Genres: []string{"Science Fiction", "Action"}, Watchlisted: true,
		},
		{
			Kind: model.TitleKindMovie, TmdbID: 99, Name: "Bad Film",
			Genres: []string{"Horror"}, Rating: -1,
		},
	})
	if !sig.Disliked["movie/99"] || !sig.Hidden["movie/99"] {
		t.Fatalf("disliked movie should be hidden and marked disliked")
	}

	planA := home.Plan(sig, "profile-1", now)
	planB := home.Plan(sig, "profile-1", now)
	planTomorrow := home.Plan(sig, "profile-1", now.AddDate(0, 0, 1))

	if len(planA) < 120 {
		t.Fatalf("expected nearly endless plan (>=120 rows), got %d", len(planA))
	}
	if len(planA) != len(planB) {
		t.Fatalf("same profile and day should produce identical plan length")
	}
	for i := range planA {
		if planA[i].Title != planB[i].Title || planA[i].Source.String() != planB[i].Source.String() {
			t.Fatalf("plan not deterministic at index %d", i)
		}
	}
	diffs := 0
	for i := range min(len(planA), len(planTomorrow)) {
		if planA[i].Title != planTomorrow[i].Title {
			diffs++
		}
	}
	if diffs == 0 {
		t.Errorf("expected plan tail to rotate across days")
	}
	styles := map[home.Style]int{}
	for _, s := range planA[:12] {
		styles[s.Style]++
	}
	for _, want := range []home.Style{home.StylePoster, home.StyleLandscape, home.StyleTop10, home.StyleSpotlight} {
		if styles[want] == 0 {
			t.Errorf("opening rows missing visual style %q", want)
		}
	}
}

type fakeQueries struct {
	signals []sqlcgen.ListProfileTitleSignalsRow
	heroes  []sqlcgen.ListHeroCandidatesRow
}

func (f fakeQueries) ListProfileTitleSignals(context.Context, uuid.UUID) ([]sqlcgen.ListProfileTitleSignalsRow, error) {
	return f.signals, nil
}

func (f fakeQueries) ListHeroCandidates(context.Context) ([]sqlcgen.ListHeroCandidatesRow, error) {
	return f.heroes, nil
}

func TestServiceFeedListAndHero(t *testing.T) {
	t.Parallel()
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case strings.HasSuffix(r.URL.Path, "/images"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"logos": []map[string]any{{"file_path": "/logo.png", "iso_639_1": "en"}},
			})
		case strings.HasSuffix(r.URL.Path, "/tv/1396/content_ratings"):
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []map[string]any{
				{"iso_3166_1": "US", "rating": "TV-MA"}, {"iso_3166_1": "DE", "rating": "16"},
			}})
		case strings.HasSuffix(r.URL.Path, "/credits"):
			_ = json.NewEncoder(w).Encode(map[string]any{
				"cast": []map[string]any{{"id": 500, "name": "Bryan Cranston", "order": 0}},
				"crew": []map[string]any{},
			})
		case strings.HasSuffix(r.URL.Path, "/person/500"):
			_ = json.NewEncoder(w).Encode(map[string]any{"name": "Bryan Cranston"})
		case strings.HasSuffix(r.URL.Path, "/person/500/combined_credits"):
			items := make([]map[string]any, 0, 8)
			for i := 1; i <= 8; i++ {
				poster := "/p.jpg"
				if i == 1 {
					poster = ""
				}
				items = append(items, map[string]any{
					"id": 3000 + i, "media_type": "movie", "title": "Credit", "poster_path": poster,
					"backdrop_path": "/b.jpg", "vote_count": 100, "popularity": float64(100 - i),
				})
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"cast": items, "crew": []any{}})
		default:
			items := make([]map[string]any, 0, 10)
			for i := 1; i <= 10; i++ {
				poster := "/p.jpg"
				if i == 1 {
					poster = ""
				}
				items = append(items, map[string]any{
					"id": 1000 + i, "media_type": "tv", "name": "Show", "title": "Movie",
					"overview": "Great synopsis", "poster_path": poster, "backdrop_path": "/b.jpg",
					"first_air_date": "2024-01-01", "release_date": "2024-01-01", "genre_ids": []int{18},
				})
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"page": 1, "total_pages": 5, "results": items})
		}
	}))
	t.Cleanup(tmdbSrv.Close)

	rtSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/sparql-results+json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"results": map[string]any{
				"bindings": []map[string]any{
					{"id": map[string]string{"value": "1396"}, "score": map[string]string{"value": "96%"}},
				},
			},
		})
	}))
	t.Cleanup(rtSrv.Close)

	titleID := uuid.New()
	videoID := uuid.New()
	backdrop := "/bb-bg.jpg"
	dur := 2700.0
	year := int32(2008)
	rating := int64(1)
	svc := &home.Service{
		Queries: fakeQueries{
			signals: []sqlcgen.ListProfileTitleSignalsRow{{
				ID: titleID, Kind: model.TitleKindShow, TmdbID: 1396,
				Name: model.LocalizedText{En: "Breaking Bad"}, OriginalTitle: "Breaking Bad",
				Genres: model.LocalizedTextList{{En: "Drama"}}, Rating: &rating,
				LastWatchedAt: time.Date(2026, 12, 13, 20, 0, 0, 0, time.UTC),
			}},
			heroes: []sqlcgen.ListHeroCandidatesRow{{
				ID: titleID, Kind: model.TitleKindShow, TmdbID: 1396,
				Name: model.LocalizedText{En: "Breaking Bad"}, OriginalTitle: "Breaking Bad",
				Overview: model.LocalizedText{En: "Chemistry teacher."}, Genres: model.LocalizedTextList{{En: "Drama"}},
				Year: &year, Backdrop: &backdrop, VideoID: videoID, DurationSeconds: &dur,
			}},
		},
		TMDB:    tmdb.NewWithBaseURL("tok", tmdbSrv.URL),
		Ratings: ratings.New(rtSrv.URL, rtSrv.URL, "Quay/test"),
		Now:     func() time.Time { return time.Date(2026, 12, 14, 0, 0, 0, 0, time.UTC) },
	}

	profileID := uuid.New()
	rows, more, err := svc.Feed(context.Background(), profileID, "en-US", 0)
	if err != nil {
		t.Fatalf("Feed() error = %v", err)
	}
	if !more || len(rows) == 0 {
		t.Fatalf("expected non-empty first page with more=true, got %d rows, more=%v", len(rows), more)
	}

	listPage, err := svc.List(context.Background(), profileID, "trending/tv/day", "en-US", 1)
	if err != nil || len(listPage.Results) == 0 || listPage.TotalPages != 5 {
		t.Fatalf("List() = (%+v, %v)", listPage, err)
	}
	if listPage.Results[0].ID != 1001 {
		t.Errorf("List() dropped the first title, which has a backdrop but no poster")
	}
	credits, err := svc.List(t.Context(), profileID, "person/500", "en-US", 1)
	if err != nil || len(credits.Results) == 0 || credits.Results[0].ID != 3001 {
		t.Errorf("List() did not return the backdrop-only credit first: %+v, %v", credits, err)
	}

	heroes, err := svc.Hero(context.Background(), profileID, "en-US")
	if err != nil || len(heroes) < 2 {
		t.Fatalf("Hero() = (%d items, %v)", len(heroes), err)
	}
	if heroes[0].TitleID == nil || *heroes[0].TitleID != titleID {
		t.Fatalf("expected first hero to be library title, got %+v", heroes[0])
	}
	if heroes[0].PreviewVideoID == nil || *heroes[0].PreviewVideoID != videoID || heroes[0].PreviewStartSeconds != 540 {
		t.Errorf("unexpected preview fields: %+v", heroes[0])
	}
	if heroes[0].Logo != "/logo.png" {
		t.Errorf("expected logo /logo.png, got %q", heroes[0].Logo)
	}
	if heroes[0].RottenTomatoes == nil || *heroes[0].RottenTomatoes != 96 {
		t.Errorf("expected RottenTomatoes=96, got %v", heroes[0].RottenTomatoes)
	}
	if cert := heroes[0].AgeRating; cert == nil || cert.Region != "DE" || cert.MinimumAge == nil || *cert.MinimumAge != 16 {
		t.Errorf("expected Germany's 16 as the age rating, got %+v", cert)
	}
}

func TestCertificationRegionsLeadWithAustria(t *testing.T) {
	t.Parallel()
	cases := map[string][]string{
		"de-DE": {"AT", "DE", "US"},
		"en-US": {"AT", "DE", "US"},
		"de-AT": {"AT", "DE", "US"},
		"en":    {"AT", "DE", "US"},
		"en-GB": {"GB", "AT", "DE", "US"},
		"de-ch": {"CH", "AT", "DE", "US"},
	}
	for language, want := range cases {
		if got := home.CertificationRegions(language); !slices.Equal(got, want) {
			t.Errorf("CertificationRegions(%q) = %v, want %v", language, got, want)
		}
	}
}

func TestFeedReportsPageWideOutage(t *testing.T) {
	t.Parallel()
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	t.Cleanup(tmdbSrv.Close)

	svc := &home.Service{Queries: fakeQueries{}, TMDB: tmdb.NewWithBaseURL("tok", tmdbSrv.URL)}
	if _, _, err := svc.Feed(t.Context(), uuid.New(), "en-US", 0); err == nil {
		t.Fatal("Feed() succeeded when every catalog request failed")
	}
}
