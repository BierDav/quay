package api_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/home"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/ratings"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
)

type stubHomeQueries struct {
	heroes []sqlcgen.ListHeroCandidatesRow
}

func (s stubHomeQueries) ListProfileTitleSignals(context.Context, uuid.UUID) ([]sqlcgen.ListProfileTitleSignalsRow, error) {
	return nil, nil
}

func (s stubHomeQueries) ListHeroCandidates(context.Context) ([]sqlcgen.ListHeroCandidatesRow, error) {
	return s.heroes, nil
}

type staticAuth struct {
	principal api.Principal
}

func (a staticAuth) Authenticate(_ context.Context, token string) (api.Principal, error) {
	if token != "tok" {
		return api.Principal{}, api.ErrInvalidToken
	}
	return a.principal, nil
}

func TestHomeAndCatalogSourceRoutes(t *testing.T) {
	t.Parallel()
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if strings.HasSuffix(r.URL.Path, "/images") {
			_ = json.NewEncoder(w).Encode(map[string]any{"logos": []any{}})
			return
		}
		if strings.HasSuffix(r.URL.Path, "/release_dates") {
			_ = json.NewEncoder(w).Encode(map[string]any{"results": []map[string]any{
				{"iso_3166_1": "AT", "release_dates": []map[string]any{{"certification": "12", "type": 3}}},
			}})
			return
		}
		items := make([]map[string]any, 0, 8)
		for i := 1; i <= 8; i++ {
			items = append(items, map[string]any{
				"id": 200 + i, "media_type": "movie", "title": "Film", "overview": "Plot",
				"poster_path": "/p.jpg", "backdrop_path": "/b.jpg", "release_date": "2024-02-01",
			})
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"page": 1, "total_pages": 3, "results": items})
	}))
	t.Cleanup(tmdbSrv.Close)

	rtSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/sparql-results+json")
		_ = json.NewEncoder(w).Encode(map[string]any{"results": map[string]any{"bindings": []any{}}})
	}))
	t.Cleanup(rtSrv.Close)

	auth := staticAuth{principal: api.Principal{ProfileID: uuid.New(), TokenID: uuid.New()}}
	handler, _ := api.New(api.Dependencies{
		Auth: auth,
		Home: &home.Service{
			Queries: stubHomeQueries{},
			TMDB:    tmdb.NewWithBaseURL("tok", tmdbSrv.URL),
			Ratings: ratings.New(rtSrv.URL, rtSrv.URL, "Quay/test"),
			Now:     func() time.Time { return time.Date(2026, 12, 14, 0, 0, 0, 0, time.UTC) },
		},
		Version: "test",
	})

	doGet := func(path string) *httptest.ResponseRecorder {
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer tok")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	if rec := doGet("/v1/home/feed?page=0"); rec.Code != http.StatusOK {
		t.Fatalf("GET /v1/home/feed = %d: %s", rec.Code, rec.Body.String())
	} else {
		var body struct {
			Rows     []api.HomeRowDTO `json:"rows"`
			NextPage *int             `json:"nextPage"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil || len(body.Rows) == 0 || body.NextPage == nil {
			t.Fatalf("unexpected feed payload: %s (err=%v)", rec.Body.String(), err)
		}
	}

	if rec := doGet("/v1/home/hero"); rec.Code != http.StatusOK {
		t.Fatalf("GET /v1/home/hero = %d: %s", rec.Code, rec.Body.String())
	} else {
		var body struct {
			Items []api.HeroItemDTO `json:"items"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil || len(body.Items) == 0 {
			t.Fatalf("unexpected hero payload: %s (err=%v)", rec.Body.String(), err)
		}
		if body.Items[0].Kind != model.TitleKindMovie {
			t.Errorf("expected movie kind, got %q", body.Items[0].Kind)
		}
		if it := body.Items[0]; it.AgeRating == nil || *it.AgeRating != "12" || it.MinimumAge == nil || *it.MinimumAge != 12 {
			t.Errorf("expected Austria's 12 as the age rating, got %v / %v", it.AgeRating, it.MinimumAge)
		}
	}

	if rec := doGet("/v1/catalog/list?source=trending/movie/week&page=1"); rec.Code != http.StatusOK {
		t.Fatalf("GET /v1/catalog/list = %d: %s", rec.Code, rec.Body.String())
	}
	if rec := doGet("/v1/catalog/list?source=bogus/source"); rec.Code != http.StatusBadRequest {
		t.Fatalf("GET /v1/catalog/list invalid source = %d, want 400", rec.Code)
	}
}
