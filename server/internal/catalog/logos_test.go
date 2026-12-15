package catalog_test

import (
	"net/http"
	"net/http/httptest"
	"os"
	"testing"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
	"github.com/BierDav/quay/server/internal/tmdb"
)

func TestMain(m *testing.M) {
	os.Exit(storetest.RunWithSharedCluster(m))
}

func fakeTMDB(t *testing.T) *tmdb.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/movie/10":
			_, _ = w.Write([]byte(`{"id":10,"title":"Logo Movie","original_title":"Logo Movie","release_date":"2024-01-01"}`))
		case "/movie/10/images", "/tv/20/images":
			_, _ = w.Write([]byte(`{"logos":[{"file_path":"/de.png","iso_639_1":"de"},{"file_path":"/en.png","iso_639_1":"en"}]}`))
		case "/tv/30/images":
			_, _ = w.Write([]byte(`{"logos":[]}`))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(srv.Close)
	return tmdb.NewWithBaseURL("tok", srv.URL)
}

func TestImportStoresTitleLogo(t *testing.T) {
	s := storetest.OpenTestStore(t)
	episodes := &catalog.Episodes{DB: s, TMDB: fakeTMDB(t)}

	id, err := episodes.ImportTMDBTitle(t.Context(), model.TitleKindMovie, 10)
	if err != nil {
		t.Fatalf("ImportTMDBTitle() error = %v", err)
	}
	title, err := s.Queries().GetTitleByID(t.Context(), id)
	if err != nil {
		t.Fatalf("GetTitleByID() error = %v", err)
	}
	if want := (model.LocalizedText{En: "/en.png", De: "/de.png"}); title.Logo != want {
		t.Errorf("logo = %+v, want %+v", title.Logo, want)
	}
}

func TestBackfillLogosFillsTitlesImportedWithoutOne(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	q := s.Queries()
	withLogo, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 20, OriginalTitle: "Old Show", Name: model.LocalizedText{En: "Old Show"},
		Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle() error = %v", err)
	}
	noLogo, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 30, OriginalTitle: "Plain Show", Name: model.LocalizedText{En: "Plain Show"},
		Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle() error = %v", err)
	}

	episodes := &catalog.Episodes{DB: s, TMDB: fakeTMDB(t)}
	updated, err := episodes.BackfillLogos(ctx)
	if err != nil || updated != 1 {
		t.Fatalf("BackfillLogos() = (%d, %v), want (1, nil)", updated, err)
	}
	filled, err := q.GetTitleByID(ctx, withLogo.ID)
	if err != nil {
		t.Fatalf("GetTitleByID() error = %v", err)
	}
	if want := (model.LocalizedText{En: "/en.png", De: "/de.png"}); filled.Logo != want {
		t.Errorf("backfilled logo = %+v, want %+v", filled.Logo, want)
	}
	plain, err := q.GetTitleByID(ctx, noLogo.ID)
	if err != nil {
		t.Fatalf("GetTitleByID() error = %v", err)
	}
	if plain.Logo != (model.LocalizedText{}) {
		t.Errorf("title without a TMDB logo got %+v", plain.Logo)
	}
}

func TestReimportKeepsSavedLogoWhenLookupFails(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	params := sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 40, OriginalTitle: "Kept", Name: model.LocalizedText{En: "Kept"},
		Genres: model.LocalizedTextList{}, Logo: model.LocalizedText{En: "/en.png", De: "/de.png"},
	}
	first, err := s.Queries().UpsertTitle(ctx, params)
	if err != nil {
		t.Fatalf("UpsertTitle() error = %v", err)
	}
	params.Logo = model.LocalizedText{En: "/new-en.png"}
	again, err := s.Queries().UpsertTitle(ctx, params)
	if err != nil {
		t.Fatalf("UpsertTitle() error = %v", err)
	}
	if want := (model.LocalizedText{En: "/new-en.png", De: "/de.png"}); again.Logo != want || again.ID != first.ID {
		t.Errorf("logo after partial lookup = %+v, want %+v", again.Logo, want)
	}
	params.Logo = model.LocalizedText{}
	again, err = s.Queries().UpsertTitle(ctx, params)
	if err != nil {
		t.Fatalf("UpsertTitle() error = %v", err)
	}
	if want := (model.LocalizedText{En: "/new-en.png", De: "/de.png"}); again.Logo != want {
		t.Errorf("logo after failed lookup = %+v, want %+v", again.Logo, want)
	}
}
