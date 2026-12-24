package api_test

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
	"github.com/BierDav/quay/server/internal/tmdb"
)

func TestTitleReviews(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	tmdbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/movie/7/reviews":
			_, _ = w.Write([]byte(`{"total_pages":1,"results":[{"id":"a1","author":"Ben",
				"author_details":{"username":"ben","rating":8.5},"content":"Spoiler: <script>it snows</script>",
				"created_at":"2023-12-24T18:00:00.000Z"}]}`))
		case "/tv/7/reviews":
			_, _ = w.Write([]byte(`{"total_pages":0,"results":[]}`))
		default:
			w.WriteHeader(http.StatusBadGateway)
		}
	}))
	t.Cleanup(tmdbSrv.Close)

	db := storetest.OpenTestStore(t)
	add := func(kind model.TitleKind, tmdbID int32) string {
		title, err := db.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: kind, TmdbID: tmdbID, OriginalTitle: "Title", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
		})
		if err != nil {
			t.Fatal(err)
		}
		return title.ID.String()
	}
	film, show, unreadable := add(model.TitleKindMovie, 7), add(model.TitleKindShow, 7), add(model.TitleKindMovie, 8)
	handler, _ := api.New(api.Dependencies{
		Store:    db,
		Auth:     staticAuth{principal: api.Principal{ProfileID: uuid.New()}},
		Episodes: &catalog.Episodes{DB: db, TMDB: tmdb.NewWithBaseURL("tok", tmdbSrv.URL)},
		Version:  "test",
	})
	get := func(title, token string) *httptest.ResponseRecorder {
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/catalog/titles/"+title+"/reviews?lang=de-DE", nil)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	rec := get(film, "tok")
	var body struct {
		Items []api.TitleReviewDTO `json:"items"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil || rec.Code != http.StatusOK || len(body.Items) != 1 {
		t.Fatalf("film: got %d: %s (err=%v)", rec.Code, rec.Body.String(), err)
	}
	review := body.Items[0]
	if review.Author != "Ben" || review.Rating == nil || *review.Rating != 8.5 || !review.Spoilers ||
		review.Text != "Spoiler: <script>it snows</script>" || review.URL != "https://www.themoviedb.org/review/a1" {
		t.Errorf("unexpected review: %+v", review)
	}
	if rec := get(show, "tok"); rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"items":[]`) {
		t.Errorf("show without reviews: got %d: %s", rec.Code, rec.Body.String())
	}
	for name, tc := range map[string]struct {
		title, token string
		code         int
	}{
		"TMDB fails":    {unreadable, "tok", http.StatusServiceUnavailable},
		"unknown title": {uuid.NewString(), "tok", http.StatusNotFound},
		"signed out":    {film, "", http.StatusUnauthorized},
	} {
		if rec := get(tc.title, tc.token); rec.Code != tc.code {
			t.Errorf("%s: got %d, want %d: %s", name, rec.Code, tc.code, rec.Body.String())
		}
	}
}
