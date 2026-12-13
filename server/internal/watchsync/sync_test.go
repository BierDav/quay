package watchsync

import (
	"bytes"
	"context"
	"encoding/base64"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestMain(m *testing.M) {
	os.Exit(storetest.RunWithSharedCluster(m))
}

func TestSyncStagesRemoteHistoryAndConvergesAfterCatalogueImport(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	q := s.Queries()
	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "fixture-owner", Username: "owner"})
	require(t, err)
	other, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "fixture-other", Username: "other"})
	require(t, err)

	source := &fixtureRemote{}
	sync, err := New(s, base64.RawURLEncoding.EncodeToString(make([]byte, 32)), slog.New(slog.NewTextHandler(io.Discard, nil)))
	require(t, err)
	sync.factory = func(credentials) (remote, error) { return source, nil }
	require(t, sync.Link(ctx, profile.ID, "fixture@example.test", "fixture-password"))
	otherStatus, err := sync.Status(ctx, other.ID)
	require(t, err)
	if otherStatus.Linked {
		t.Fatal("account link escaped its own profile")
	}
	var sealed []byte
	require(t, s.Pool().QueryRow(ctx, "SELECT credentials FROM sto_accounts WHERE profile_id = $1", profile.ID).Scan(&sealed))
	if bytes.Contains(sealed, []byte("fixture-password")) || bytes.Contains(sealed, []byte("fixture@example.test")) {
		t.Fatal("credentials stored in plaintext")
	}
	run := func() {
		t.Helper()
		_, resetErr := s.Pool().Exec(ctx, "UPDATE sto_accounts SET last_attempt_at = NULL WHERE profile_id = $1", profile.ID)
		require(t, resetErr)
		require(t, sync.Sync(ctx))
	}
	run()
	if len(source.sent) != 0 {
		t.Fatalf("watch marks sent before catalogue import: %v", source.sent)
	}

	title, season, first, second := uuid.New(), uuid.New(), uuid.New(), uuid.New()
	_, err = s.Pool().Exec(ctx, "INSERT INTO titles (id, kind, tmdb_id, imdb_id, original_title) VALUES ($1,'show',67,'tt0000067','Fixture')", title)
	require(t, err)
	_, err = s.Pool().Exec(ctx, "INSERT INTO seasons (id, title_id, number) VALUES ($1,$2,1)", season, title)
	require(t, err)
	_, err = s.Pool().Exec(ctx, "INSERT INTO episodes (id, season_id, title_id, number) VALUES ($1,$3,$4,1),($2,$3,$4,2)", first, second, season, title)
	require(t, err)

	firstID := model.ProgressSlotID(profile.ID, title, &first)
	secondID := model.ProgressSlotID(profile.ID, title, &second)
	otherID := model.ProgressSlotID(other.ID, title, &second)
	_, err = s.Pool().Exec(ctx, `
		INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, duration_seconds, watched)
		VALUES ($1,$4,$6,$7,38,120,false),($2,$4,$6,$8,119,120,true),($3,$5,$6,$8,12,120,false)
	`, firstID, secondID, otherID, profile.ID, other.ID, title, first, second)
	require(t, err)

	run()
	check := func(id, owner uuid.UUID, watched bool, position float64) {
		t.Helper()
		p, readErr := q.GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: id, ProfileID: owner})
		require(t, readErr)
		if p.Watched != watched || p.PositionSeconds != position || p.DurationSeconds == nil || *p.DurationSeconds != 120 {
			t.Fatalf("unexpected progress: watched=%t, position=%v, duration=%v", p.Watched, p.PositionSeconds, p.DurationSeconds)
		}
	}
	check(firstID, profile.ID, true, 38)
	check(otherID, other.ID, false, 12)
	if expected := []episode{{slug: "fixture", season: 1, number: 2}}; !slices.Equal(source.sent, expected) {
		t.Fatalf("sent %v, want %v", source.sent, expected)
	}

	_, err = s.Pool().Exec(ctx, "UPDATE progress SET watched = false WHERE id = $1", firstID)
	require(t, err)
	run()
	check(firstID, profile.ID, false, 38)
	if len(source.sent) != 1 {
		t.Fatalf("sync retried an acknowledged export: %v", source.sent)
	}
	require(t, sync.Unlink(ctx, profile.ID))
	status, err := sync.Status(ctx, profile.ID)
	require(t, err)
	if status.Linked {
		t.Fatal("unlinked credentials are still active")
	}
	check(firstID, profile.ID, false, 38)
}

func (*fixtureRemote) login(context.Context) error { return nil }

type fixtureRemote struct {
	sent []episode
}

func (*fixtureRemote) history(_ context.Context, path string) ([]episode, string, error) {
	if path == firstPage {
		return []episode{{slug: "fixture", season: 1, number: 1}}, firstPage + "?cursor=next", nil
	}
	return nil, "", nil
}

func (*fixtureRemote) imdb(context.Context, string) (*string, error) {
	imdb := "tt0000067"
	return &imdb, nil
}

func (*fixtureRemote) suggestions(context.Context, string) ([]string, error) {
	return []string{"fixture"}, nil
}

func (f *fixtureRemote) markWatched(_ context.Context, e episode) error {
	f.sent = append(f.sent, e)
	return nil
}

func TestClientLogsInAndSetsWatchedWithoutToggling(t *testing.T) {
	const sessionCookie = "fixture_session"
	const csrf = "fixture_csrf"
	mux := http.NewServeMux()
	mux.HandleFunc("GET /login", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `<form><input name="_token" value="`+csrf+`"></form>`)
	})
	mux.HandleFunc("POST /login", func(w http.ResponseWriter, r *http.Request) {
		if r.FormValue("_token") != csrf || r.FormValue("email") != "fixture@example.test" || r.FormValue("password") != "fixture" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		http.SetCookie(w, &http.Cookie{Name: sessionCookie, Value: "active", Path: "/", Secure: true, HttpOnly: true, SameSite: http.SameSiteLaxMode})
		http.Redirect(w, r, "/account", http.StatusFound)
	})
	account := func(w http.ResponseWriter, r *http.Request) bool {
		cookie, err := r.Cookie(sessionCookie)
		if err != nil || cookie.Value != "active" {
			http.Redirect(w, r, "/login", http.StatusFound)
			return false
		}
		_, _ = fmt.Fprint(w, `<meta name="csrf-token" content="`+csrf+`"><form action="/logout"></form>`)
		return true
	}
	mux.HandleFunc("GET /account", func(w http.ResponseWriter, r *http.Request) { account(w, r) })
	mux.HandleFunc("GET /account/watch-history", func(w http.ResponseWriter, r *http.Request) {
		if account(w, r) {
			_, _ = fmt.Fprint(w, `<a href="/serie/fixture/staffel-1/episode-1">First</a>
				<a href="/serie/fixture/staffel-1/episode-1">First again</a>
				<a class="page-link" rel="next" href="?cursor=p2">Next</a>`)
		}
	})
	mux.HandleFunc("GET /serie/fixture/staffel-1/episode-2", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `<div id="series-desc-episode-420"></div><div id="desc-16"></div>`)
	})
	mux.HandleFunc("POST /api/episodes/watched", func(w http.ResponseWriter, r *http.Request) {
		data, err := io.ReadAll(r.Body)
		const expected = `{"episode_id":16,"episode_no":2,"season_no":1,"seen":true,"series_id":420}`
		if err != nil || string(data) != expected || r.Header.Get("X-CSRF-TOKEN") != csrf {
			w.WriteHeader(http.StatusUnprocessableEntity)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"seen":true}`)
	})
	server := httptest.NewTLSServer(mux)
	defer server.Close()
	client, err := newWebClient(server.URL, "fixture@example.test", "fixture", 0)
	require(t, err)
	client.http.Transport = server.Client().Transport
	history, next, err := client.history(t.Context(), firstPage)
	require(t, err)
	if len(history) != 1 || next != firstPage+"?cursor=p2" {
		t.Fatalf("invalid history page: %v, next %q", history, next)
	}
	require(t, client.markWatched(t.Context(), episode{slug: "fixture", season: 1, number: 2}))
}

func require(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
