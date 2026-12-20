package api_test

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestReadyEpisodesByIMDb(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	imdb := "tt0000007"
	title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 7, ImdbID: &imdb, OriginalTitle: "The Show", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	season, err := q.UpsertSeason(ctx, sqlcgen.UpsertSeasonParams{TitleID: title.ID, Number: 2})
	if err != nil {
		t.Fatal(err)
	}
	for index, state := range []string{"failed", "ready", "uploading", "queued", "packaging", "ready"} {
		episode, insertErr := q.UpsertEpisode(ctx, sqlcgen.UpsertEpisodeParams{TitleID: title.ID, SeasonID: season, Number: int32(index + 1)})
		if insertErr != nil {
			t.Fatal(insertErr)
		}
		var id uuid.UUID
		if err := db.Pool().QueryRow(ctx, `INSERT INTO videos (title_id, episode_id, state, size_bytes) VALUES ($1,$2,$3,1000) RETURNING id`, title.ID, episode, state).Scan(&id); err != nil {
			t.Fatal(err)
		}
		if index == 1 {
			if _, err := db.Pool().Exec(ctx, `INSERT INTO video_archives (video_id,archive_file_id,size_bytes,evicted_at) VALUES ($1,'archive',1000,now())`, id); err != nil {
				t.Fatal(err)
			}
		}
	}
	handler, _ := api.New(api.Dependencies{Store: db, Auth: staticAuth{principal: api.Principal{ProfileID: uuid.New(), TokenKind: model.TokenKindAPI}}, Version: "test"})
	for _, tc := range []struct {
		imdb, token string
		code        int
		want        []int
	}{
		{imdb, "tok", http.StatusOK, []int{2, 6}},
		{"tt0000008", "tok", http.StatusOK, []int{}},
		{"bad", "tok", http.StatusUnprocessableEntity, nil},
		{imdb, "", http.StatusUnauthorized, nil},
	} {
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/catalog/episodes/ready?imdbId="+tc.imdb, nil)
		if tc.token != "" {
			req.Header.Set("Authorization", "Bearer "+tc.token)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != tc.code {
			t.Fatalf("%s: got %d, want %d: %s", tc.imdb, rec.Code, tc.code, rec.Body.String())
		}
		if tc.code != http.StatusOK {
			continue
		}
		var body struct {
			Episodes []struct{ SeasonNumber, EpisodeNumber int }
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
		if body.Episodes == nil || len(body.Episodes) != len(tc.want) {
			t.Fatalf("unexpected episodes: %s", rec.Body.String())
		}
		for i, ep := range body.Episodes {
			if ep.SeasonNumber != 2 || ep.EpisodeNumber != tc.want[i] {
				t.Fatalf("unexpected episode: %+v", ep)
			}
		}
	}
}
