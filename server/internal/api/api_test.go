package api_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestMain(m *testing.M) {
	os.Exit(storetest.RunWithSharedCluster(m))
}

type failingAuth struct {
	err error
}

func (a failingAuth) Authenticate(_ context.Context, _ string) (api.Principal, error) {
	return api.Principal{}, a.err
}

func TestOpenAPIGenerationContainsCorePaths(t *testing.T) {
	t.Parallel()

	_, humaAPI := api.New(api.Dependencies{Version: "test"})
	spec := humaAPI.OpenAPI()
	for _, p := range []string{"/livez", "/readyz", "/v1/me", "/v1/titles", "/v1/titles/{titleId}", "/v1/progress", "/v1/sync/upload"} {
		if _, ok := spec.Paths[p]; !ok {
			t.Errorf("expected path %q in generated OpenAPI spec", p)
		}
	}
}

func TestAuthMiddlewareDistinguishesInvalidTokenFromBackendFailure(t *testing.T) {
	t.Parallel()

	t.Run("missing or invalid token returns 401 with WWW-Authenticate", func(t *testing.T) {
		t.Parallel()
		handler, _ := api.New(api.Dependencies{
			Auth:    failingAuth{err: api.ErrInvalidToken},
			Version: "test",
		})
		ctx := t.Context()

		for _, header := range []string{"", "Bearer   ", "Basic abc", "bearer wrong-token"} {
			req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/me", nil)
			if header != "" {
				req.Header.Set("Authorization", header)
			}
			rec := httptest.NewRecorder()
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusUnauthorized {
				t.Errorf("header %q: got %d, want 401", header, rec.Code)
			}
			if rec.Header().Get("WWW-Authenticate") != "Bearer" {
				t.Errorf("header %q: missing WWW-Authenticate: Bearer header", header)
			}
		}
	})

	t.Run("transient backend error returns 503 instead of 401", func(t *testing.T) {
		t.Parallel()
		handler, _ := api.New(api.Dependencies{
			Auth:    failingAuth{err: errors.New("postgres connection reset")},
			Version: "test",
		})
		ctx := t.Context()

		req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/me", nil)
		req.Header.Set("Authorization", "Bearer valid-looking-token")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusServiceUnavailable {
			t.Fatalf("got %d, want 503 (body=%s)", rec.Code, rec.Body.String())
		}
	})
}

func TestHTTPVerticalSliceWithDBTokenAuthAndSyncRoundTrip(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	display := "Alice"
	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-alice",
		Username:    "alice",
		DisplayName: &display,
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}

	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_test_token_123"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "test-runner",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	expiredToken := "quay_expired_token"
	past := time.Now().UTC().Add(-time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindSession,
		Name:      "expired",
		Hash:      auth.HashToken(expiredToken),
		ExpiresAt: &past,
	}); err != nil {
		t.Fatalf("CreateToken expired: %v", err)
	}

	movie, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           550,
		OriginalTitle:    "Fight Club",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Fight Club", De: "Fight Club"},
		Overview:         model.LocalizedText{En: "An insomniac office worker."},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{{En: "Drama"}},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle movie: %v", err)
	}

	show, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindShow,
		TmdbID:           1396,
		OriginalTitle:    "Breaking Bad",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Breaking Bad"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle show: %v", err)
	}
	var seasonID, episodeID uuid.UUID
	if err = s.Pool().QueryRow(ctx, `INSERT INTO seasons (title_id, number) VALUES ($1, 1) RETURNING id`, show.ID).Scan(&seasonID); err != nil {
		t.Fatalf("insert season: %v", err)
	}
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 1) RETURNING id`, seasonID, show.ID).Scan(&episodeID); err != nil {
		t.Fatalf("insert episode: %v", err)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	// 1. Public liveness & readiness probes
	for _, probe := range []string{"/livez", "/readyz"} {
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, probe, nil)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", probe, rec.Code)
		}
	}

	// 2. Expired DB token returns 401; case-insensitive bearer scheme with live DB token returns 200
	req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/me", nil)
	req.Header.Set("Authorization", "Bearer "+expiredToken)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("expired token = %d, want 401", rec.Code)
	}

	req = httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/me", nil)
	req.Header.Set("Authorization", "bearer "+rawToken)
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("case-insensitive bearer /v1/me = %d, body=%s", rec.Code, rec.Body.String())
	}

	// 3. Disallowed tables (profiles, markers) and nil opId return 422
	for _, tbl := range []string{"profiles", "markers"} {
		body := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"` + tbl + `","id":"` + uuid.NewString() + `","data":{"position_seconds":1}}]}`
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec = httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("table %s: got %d, want 422 (body=%s)", tbl, rec.Code, rec.Body.String())
		}
	}

	nilOpBody := `{"operations":[{"opId":"00000000-0000-0000-0000-000000000000","op":"PUT","table":"progress","id":"` + uuid.NewString() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":1,"watched":false}}]}`
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(nilOpBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnprocessableEntity {
		t.Fatalf("nil opId: got %d, want 422 (body=%s)", rec.Code, rec.Body.String())
	}

	// 4. Sync PUT preserves client op.ID, numeric values, duration, and watched flag
	clientProgressID := model.ProgressSlotID(prof.ID, movie.ID, nil)
	t1 := time.Now().UTC().Add(-2 * time.Minute).Truncate(time.Millisecond)
	putBody := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + clientProgressID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":305.5,"duration_seconds":8160.0,"watched":false,"updated_at":"` + t1.Format(time.RFC3339Nano) + `"}}]}`
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(putBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("sync PUT = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	stored, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID:        clientProgressID,
		ProfileID: prof.ID,
	})
	if err != nil {
		t.Fatalf("expected server row to retain client op.ID %s: %v", clientProgressID, err)
	}
	if stored.PositionSeconds != 305.5 || stored.DurationSeconds == nil || *stored.DurationSeconds != 8160.0 || stored.Watched {
		t.Fatalf("unexpected stored progress after PUT: %+v", stored)
	}

	// 5. Subsequent whole-slot PUT updates position/watched without wiping duration_seconds when omitted
	t2 := time.Now().UTC().Add(-1 * time.Minute).Truncate(time.Millisecond)
	updatePutBody := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + clientProgressID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":612.25,"watched":false,"updated_at":"` + t2.Format(time.RFC3339Nano) + `"}}]}`
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(updatePutBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("sync update PUT = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	stored, err = s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID:        clientProgressID,
		ProfileID: prof.ID,
	})
	if err != nil {
		t.Fatalf("GetProgressByID after update PUT: %v", err)
	}
	if stored.PositionSeconds != 612.25 || stored.DurationSeconds == nil || *stored.DurationSeconds != 8160.0 {
		t.Fatalf("update PUT lost duration or failed to update position: %+v", stored)
	}

	// 6. Stale replay with older updated_at must NOT overwrite newer progress
	tOld := t1.Add(-5 * time.Minute)
	staleBody := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + clientProgressID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":10.0,"duration_seconds":8160.0,"watched":false,"updated_at":"` + tOld.Format(time.RFC3339Nano) + `"}}]}`
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(staleBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("stale sync PUT = %d, want 204", rec.Code)
	}
	stored, err = s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID:        clientProgressID,
		ProfileID: prof.ID,
	})
	if err != nil {
		t.Fatalf("GetProgressByID after stale replay: %v", err)
	}
	if stored.PositionSeconds != 612.25 {
		t.Fatalf("stale replay overwrote newer position: got %v, want 612.25", stored.PositionSeconds)
	}

	// 7. Mixed valid + invalid batch rolls back BOTH the write AND its opId atomically with 422
	rollbackID := model.ProgressSlotID(prof.ID, show.ID, &episodeID)
	rollbackOpID := uuid.NewString()
	tRollback := time.Now().UTC().Add(-30 * time.Second).Truncate(time.Millisecond)
	validOp := `{"opId":"` + rollbackOpID + `","op":"PUT","table":"progress","id":"` + rollbackID.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + episodeID.String() + `","position_seconds":90,"watched":false,"updated_at":"` + tRollback.Format(time.RFC3339Nano) + `"}}`
	invalidShowSlotID := model.ProgressSlotID(prof.ID, show.ID, nil)
	mixedBody := `{"operations":[` +
		validOp + `,` +
		`{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + invalidShowSlotID.String() + `","data":{"title_id":"` + show.ID.String() + `","position_seconds":50,"watched":false,"updated_at":"` + tRollback.Format(time.RFC3339Nano) + `"}}` +
		`]}`
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(mixedBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnprocessableEntity {
		t.Fatalf("mixed valid/invalid batch = %d, want 422 (body=%s)", rec.Code, rec.Body.String())
	}
	if _, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: rollbackID, ProfileID: prof.ID}); err == nil {
		t.Fatal("expected first valid op in failed batch to roll back atomically")
	}
	// Re-submitting the valid op alone with the same opId must succeed because the failed batch rolled back sync_applied_ops too.
	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(`{"operations":[`+validOp+`]}`))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("retry valid op after rollback = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}
	if _, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: rollbackID, ProfileID: prof.ID}); err != nil {
		t.Fatalf("expected valid op to commit after prior batch rolled back: %v", err)
	}

	// 8. Invalid slot (movie with episode_id, nonexistent title), missing updated_at, and non-numeric values return 422
	missingTitleID := uuid.New()
	invalidPayloads := []string{
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + model.ProgressSlotID(prof.ID, movie.ID, &episodeID).String() + `","data":{"title_id":"` + movie.ID.String() + `","episode_id":"` + episodeID.String() + `","position_seconds":10,"watched":false,"updated_at":"` + tRollback.Format(time.RFC3339Nano) + `"}}]}`,
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + model.ProgressSlotID(prof.ID, missingTitleID, nil).String() + `","data":{"title_id":"` + missingTitleID.String() + `","position_seconds":10,"watched":false,"updated_at":"` + tRollback.Format(time.RFC3339Nano) + `"}}]}`,
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + clientProgressID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":"not-a-number","watched":false,"updated_at":"` + tRollback.Format(time.RFC3339Nano) + `"}}]}`,
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + clientProgressID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":10,"watched":false}}]}`,
	}
	for i, payload := range invalidPayloads {
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec = httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("invalid payload #%d = %d, want 422 (body=%s)", i, rec.Code, rec.Body.String())
		}
	}

	// 9. Lossy partial sync PATCH and untimestamped sync DELETE are both disallowed (422)
	// and leave the existing progress row untouched.
	disallowedOps := []string{
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PATCH","table":"progress","id":"` + clientProgressID.String() + `","data":{"position_seconds":10,"updated_at":"` + t2.Add(time.Minute).Format(time.RFC3339Nano) + `"}}]}`,
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"DELETE","table":"progress","id":"` + clientProgressID.String() + `"}]}`,
	}
	for i, body := range disallowedOps {
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec = httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("disallowed sync op #%d = %d, want 422 (body=%s)", i, rec.Code, rec.Body.String())
		}
	}
	if rowAfterDisallowed, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: clientProgressID, ProfileID: prof.ID}); err != nil || rowAfterDisallowed.PositionSeconds != 612.25 {
		t.Fatalf("disallowed sync PATCH/DELETE mutated progress row: row=%+v err=%v", rowAfterDisallowed, err)
	}

	// 10. Direct PUT /v1/progress preserves watched=true and durationSeconds when omitted on subsequent update
	firstDirect := `[{"titleId":"` + movie.ID.String() + `","positionSeconds":7900,"durationSeconds":8160,"watched":true}]`
	req = httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress", strings.NewReader(firstDirect))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("first PUT /v1/progress = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	secondDirect := `[{"titleId":"` + movie.ID.String() + `","positionSeconds":120}]`
	req = httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress", strings.NewReader(secondDirect))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("second PUT /v1/progress = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	req = httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/progress", nil)
	req.Header.Set("Authorization", "Bearer "+rawToken)
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /v1/progress = %d, body=%s", rec.Code, rec.Body.String())
	}
	var progressResp struct {
		Items []api.ProgressDTO `json:"items"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &progressResp); err != nil {
		t.Fatalf("decode /v1/progress: %v", err)
	}
	var movieProgress *api.ProgressDTO
	for i := range progressResp.Items {
		if progressResp.Items[i].TitleID == movie.ID && progressResp.Items[i].EpisodeID == nil {
			movieProgress = &progressResp.Items[i]
			break
		}
	}
	if movieProgress == nil || !movieProgress.Watched || movieProgress.DurationSeconds == nil || *movieProgress.DurationSeconds != 8160 {
		t.Fatalf("PUT /v1/progress failed to preserve watched/duration: %+v", progressResp.Items)
	}
}

func TestProfileSettingsReplaceAutoplayForTheCallersProfileOnly(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	profile := func(name string) sqlcgen.Profile {
		t.Helper()
		p, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "oidc-" + name, Username: name})
		if err != nil {
			t.Fatalf("UpsertProfile: %v", err)
		}
		return p
	}
	alice, bob := profile("alice"), profile("bob")
	if !alice.AutoplayNext {
		t.Fatal("autoplay is off for a new profile, want on")
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	token := "quay_settings_test_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err := s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: alice.ID, Kind: model.TokenKindSession, Name: "test", Hash: auth.HashToken(token), ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}
	handler, _ := api.New(api.Dependencies{Store: s, Auth: auth.NewTokenAuthenticator(s), Version: "test"})
	put := func(token, body string) int {
		req := httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/me/settings", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec.Code
	}

	if code := put("unknown", `{"autoplayNext":false}`); code != http.StatusUnauthorized {
		t.Fatalf("unknown token = %d, want 401", code)
	}
	if code := put(token, `{"autoplayNext":false}`); code != http.StatusNoContent {
		t.Fatalf("PUT settings = %d, want 204", code)
	}
	// Signing in again refreshes the profile's name and photo, and leaves its settings.
	if profile("alice").AutoplayNext {
		t.Fatal("alice's autoplay is still on")
	}
	if !profile("bob").AutoplayNext || bob.ID == alice.ID {
		t.Fatal("bob's autoplay changed with alice's")
	}
	if code := put(token, `{"autoplayNext":true}`); code != http.StatusNoContent || !profile("alice").AutoplayNext {
		t.Fatalf("turning it on again = %d", code)
	}
	if alice.SkipTools {
		t.Fatal("the skip tools are on for a new profile, want off")
	}
	if code := put(token, `{"skipTools":true}`); code != http.StatusNoContent || !profile("alice").SkipTools {
		t.Fatalf("turning the skip tools on = %d", code)
	}
	if code := put(token, `{"autoplayNext":false}`); code != http.StatusNoContent || !profile("alice").SkipTools {
		t.Fatalf("a setting left out changed: %d", code)
	}
	if !alice.ShareUsage {
		t.Fatal("a new profile shares no usage data, want it on until turned off")
	}
	if code := put(token, `{"shareUsage":false}`); code != http.StatusNoContent || profile("alice").ShareUsage || !profile("bob").ShareUsage {
		t.Fatalf("turning usage data off for alice alone = %d", code)
	}
}

func TestProgressSlotIDMatchesGoldenVectors(t *testing.T) {
	t.Parallel()

	profileID := uuid.MustParse("01950000-0000-7000-8000-000000000002")
	titleID := uuid.MustParse("01950000-0000-7000-8000-000000000001")
	episodeID := uuid.MustParse("01950000-0000-7000-8000-000000000004")

	movieSlotID := model.ProgressSlotID(profileID, titleID, nil)
	if got, want := movieSlotID.String(), "1c09add6-dcf9-5a63-b3e6-8c0132d1c478"; got != want {
		t.Fatalf("movie ProgressSlotID = %s, want %s", got, want)
	}

	episodeSlotID := model.ProgressSlotID(profileID, titleID, &episodeID)
	if got, want := episodeSlotID.String(), "3b9428af-cdac-5254-aac3-5ea6453c672c"; got != want {
		t.Fatalf("episode ProgressSlotID = %s, want %s", got, want)
	}
}

func TestTwoOfflineDevicesCreateAndEditSameSlot(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-multi-device",
		Username:    "multi",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_multi_device_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "multi-device-test",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	movie, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           603,
		OriginalTitle:    "The Matrix",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "The Matrix"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle movie: %v", err)
	}

	show, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindShow,
		TmdbID:           1399,
		OriginalTitle:    "Show Two",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Show Two"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle show: %v", err)
	}
	var seasonID, epID uuid.UUID
	if err = s.Pool().QueryRow(ctx, `INSERT INTO seasons (title_id, number) VALUES ($1, 1) RETURNING id`, show.ID).Scan(&seasonID); err != nil {
		t.Fatalf("insert season: %v", err)
	}
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 1) RETURNING id`, seasonID, show.ID).Scan(&epID); err != nil {
		t.Fatalf("insert episode: %v", err)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	postSync := func(body string) {
		t.Helper()
		req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusNoContent {
			t.Fatalf("POST /v1/sync/upload = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
		}
	}

	// Case 1: Two offline devices upload full-slot PowerSync PUT payloads (with SQLite 0/1 booleans)
	// where Device A marks watched=1 at t1 and Device B (offline with watched=0) resets position=0,
	// watched=0 (without duration) at t2 > t1. Replay in BOTH upload orders on separate slots and
	// prove bit-for-bit identical convergence (watched=false, position=0, duration=8160, created_at=tCreated).
	movieReverse, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           604,
		OriginalTitle:    "The Matrix Reloaded",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "The Matrix Reloaded"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle movieReverse: %v", err)
	}
	tCreated := time.Now().UTC().Add(-10 * time.Minute).Truncate(time.Millisecond)
	tDevA := tCreated.Add(1 * time.Minute)
	tDevBReset := tCreated.Add(3 * time.Minute)

	makeDevA := func(titleID, slotID uuid.UUID) string {
		return `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + titleID.String() + `","episode_id":null,"position_seconds":8160,"duration_seconds":8160,"watched":1,"created_at":"` + tCreated.Add(30*time.Second).Format(time.RFC3339Nano) + `","updated_at":"` + tDevA.Format(time.RFC3339Nano) + `"}}]}`
	}
	makeDevBReset := func(titleID, slotID uuid.UUID) string {
		return `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + titleID.String() + `","episode_id":null,"position_seconds":0,"duration_seconds":null,"watched":0,"created_at":"` + tCreated.Format(time.RFC3339Nano) + `","updated_at":"` + tDevBReset.Format(time.RFC3339Nano) + `"}}]}`
	}

	slotAB := model.ProgressSlotID(prof.ID, movie.ID, nil)
	postSync(makeDevA(movie.ID, slotAB))
	postSync(makeDevBReset(movie.ID, slotAB))

	slotBA := model.ProgressSlotID(prof.ID, movieReverse.ID, nil)
	postSync(makeDevBReset(movieReverse.ID, slotBA))
	postSync(makeDevA(movieReverse.ID, slotBA))

	rowAB, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotAB, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID order A->B: %v", err)
	}
	rowBA, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotBA, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID order B->A: %v", err)
	}
	for label, row := range map[string]sqlcgen.Progress{"A->B": rowAB, "B->A": rowBA} {
		if row.PositionSeconds != 0 || row.Watched || row.DurationSeconds == nil || *row.DurationSeconds != 8160 {
			t.Fatalf("order %s failed commutative watch-state reset merge: %+v", label, row)
		}
		if !row.CreatedAt.UTC().Equal(tCreated) || !row.UpdatedAt.UTC().Equal(tDevBReset) {
			t.Fatalf("order %s timestamps mismatch: created=%v updated=%v", label, row.CreatedAt, row.UpdatedAt)
		}
	}

	// Equal-timestamp tie-breaker commutativity: both orders converge identically even when updated_at matches.
	var epID2 uuid.UUID
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 2) RETURNING id`, seasonID, show.ID).Scan(&epID2); err != nil {
		t.Fatalf("insert episode 2: %v", err)
	}
	var epID3 uuid.UUID
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 3) RETURNING id`, seasonID, show.ID).Scan(&epID3); err != nil {
		t.Fatalf("insert episode 3: %v", err)
	}
	tEq := time.Now().UTC().Add(-4 * time.Minute).Truncate(time.Millisecond)
	makeTieLow := func(ep, slot uuid.UUID) string {
		return `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + ep.String() + `","position_seconds":300,"duration_seconds":2700,"watched":0,"created_at":"` + tEq.Format(time.RFC3339Nano) + `","updated_at":"` + tEq.Format(time.RFC3339Nano) + `"}}]}`
	}
	makeTieHigh := func(ep, slot uuid.UUID) string {
		return `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + ep.String() + `","position_seconds":2700,"duration_seconds":null,"watched":1,"created_at":"` + tEq.Format(time.RFC3339Nano) + `","updated_at":"` + tEq.Format(time.RFC3339Nano) + `"}}]}`
	}
	tieSlot1 := model.ProgressSlotID(prof.ID, show.ID, &epID2)
	postSync(makeTieLow(epID2, tieSlot1))
	postSync(makeTieHigh(epID2, tieSlot1))

	tieSlot2 := model.ProgressSlotID(prof.ID, show.ID, &epID3)
	postSync(makeTieHigh(epID3, tieSlot2))
	postSync(makeTieLow(epID3, tieSlot2))

	tie1, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: tieSlot1, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID tieSlot1: %v", err)
	}
	tie2, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: tieSlot2, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID tieSlot2: %v", err)
	}
	if tie1.PositionSeconds != tie2.PositionSeconds || tie1.Watched != tie2.Watched || !tie1.Watched || tie1.DurationSeconds == nil || tie2.DurationSeconds == nil || *tie1.DurationSeconds != 2700 || *tie2.DurationSeconds != 2700 {
		t.Fatalf("equal-timestamp tie diverged across upload orders: tie1=%+v tie2=%+v", tie1, tie2)
	}

	// Case 1b: 3-snapshot duration commutativity across ALL 6 upload permutations:
	// oldest (t1, dur=600), middle (t2, dur=900), newest (t3, dur=null, watched=false reset).
	// Every permutation must converge to newest watch state (t3) AND newest non-null duration (900).
	tDur1 := tCreated.Add(1 * time.Minute)
	tDur2 := tCreated.Add(2 * time.Minute)
	tDur3 := tCreated.Add(3 * time.Minute)
	perms := [][]int{
		{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0},
	}
	for permIdx, order := range perms {
		var epPerm uuid.UUID
		if err = s.Pool().QueryRow(
			ctx,
			`INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, $3) RETURNING id`,
			seasonID, show.ID, 10+permIdx,
		).Scan(&epPerm); err != nil {
			t.Fatalf("insert perm episode %d: %v", permIdx, err)
		}
		permSlot := model.ProgressSlotID(prof.ID, show.ID, &epPerm)
		snaps := []string{
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + permSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epPerm.String() + `","position_seconds":120,"duration_seconds":600,"watched":0,"created_at":"` + tDur1.Format(time.RFC3339Nano) + `","updated_at":"` + tDur1.Format(time.RFC3339Nano) + `"}}]}`,
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + permSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epPerm.String() + `","position_seconds":850,"duration_seconds":900,"watched":1,"created_at":"` + tDur2.Format(time.RFC3339Nano) + `","updated_at":"` + tDur2.Format(time.RFC3339Nano) + `"}}]}`,
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + permSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epPerm.String() + `","position_seconds":0,"duration_seconds":null,"watched":0,"created_at":"` + tDur3.Format(time.RFC3339Nano) + `","updated_at":"` + tDur3.Format(time.RFC3339Nano) + `"}}]}`,
		}
		for _, snapIdx := range order {
			postSync(snaps[snapIdx])
		}
		got, gErr := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: permSlot, ProfileID: prof.ID})
		if gErr != nil {
			t.Fatalf("GetProgressByID perm %v: %v", order, gErr)
		}
		if got.PositionSeconds != 0 || got.Watched || got.DurationSeconds == nil || *got.DurationSeconds != 900 || !got.CreatedAt.UTC().Equal(tDur1) || !got.UpdatedAt.UTC().Equal(tDur3) {
			t.Fatalf("3-snapshot permutation %v diverged: got %+v", order, got)
		}
	}

	// Case 1c: Equal (updated_at, watched, position_seconds) with distinct non-null durations (600 vs 900)
	// converges identically to 900 in both upload orders.
	var epDurTie1, epDurTie2 uuid.UUID
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 20) RETURNING id`, seasonID, show.ID).Scan(&epDurTie1); err != nil {
		t.Fatalf("insert epDurTie1: %v", err)
	}
	if err = s.Pool().QueryRow(ctx, `INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 21) RETURNING id`, seasonID, show.ID).Scan(&epDurTie2); err != nil {
		t.Fatalf("insert epDurTie2: %v", err)
	}
	makeDurSnap := func(ep, slot uuid.UUID, dur int) string {
		return fmt.Sprintf(
			`{"operations":[{"opId":"%s","op":"PUT","table":"progress","id":"%s","data":{"title_id":"%s","episode_id":"%s","position_seconds":300,"duration_seconds":%d,"watched":0,"created_at":"%s","updated_at":"%s"}}]}`,
			uuid.NewString(), slot, show.ID, ep, dur, tEq.Format(time.RFC3339Nano), tEq.Format(time.RFC3339Nano),
		)
	}
	durTieSlot1 := model.ProgressSlotID(prof.ID, show.ID, &epDurTie1)
	postSync(makeDurSnap(epDurTie1, durTieSlot1, 600))
	postSync(makeDurSnap(epDurTie1, durTieSlot1, 900))
	durTieSlot2 := model.ProgressSlotID(prof.ID, show.ID, &epDurTie2)
	postSync(makeDurSnap(epDurTie2, durTieSlot2, 900))
	postSync(makeDurSnap(epDurTie2, durTieSlot2, 600))
	dt1, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: durTieSlot1, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID durTieSlot1: %v", err)
	}
	dt2, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: durTieSlot2, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID durTieSlot2: %v", err)
	}
	if dt1.DurationSeconds == nil || dt2.DurationSeconds == nil || *dt1.DurationSeconds != 900 || *dt2.DurationSeconds != 900 {
		t.Fatalf("equal-snapshot duration tie diverged: dt1=%+v dt2=%+v", dt1, dt2)
	}

	// Case 1d: Real-client offline reset carrying a cached duration (600s, duration_updated_at=t1)
	// at reset timestamp t3 > t2 must NOT overwrite another device's newer duration (900s, t2)
	// in any upload order across all 6 permutations of {initial t1, device B t2, offline reset t3}.
	for permIdx, order := range perms {
		var epCached uuid.UUID
		if err = s.Pool().QueryRow(
			ctx,
			`INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, $3) RETURNING id`,
			seasonID, show.ID, 30+permIdx,
		).Scan(&epCached); err != nil {
			t.Fatalf("insert cached-dur perm episode %d: %v", permIdx, err)
		}
		cachedSlot := model.ProgressSlotID(prof.ID, show.ID, &epCached)
		snaps := []string{
			// Device A initial write at tDur1 (duration=600, duration_updated_at=tDur1)
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + cachedSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epCached.String() + `","position_seconds":120,"duration_seconds":600,"duration_updated_at":"` + tDur1.Format(time.RFC3339Nano) + `","watched":0,"created_at":"` + tDur1.Format(time.RFC3339Nano) + `","updated_at":"` + tDur1.Format(time.RFC3339Nano) + `"}}]}`,
			// Device B newer write at tDur2 (duration=900, duration_updated_at=tDur2)
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + cachedSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epCached.String() + `","position_seconds":850,"duration_seconds":900,"duration_updated_at":"` + tDur2.Format(time.RFC3339Nano) + `","watched":1,"created_at":"` + tDur2.Format(time.RFC3339Nano) + `","updated_at":"` + tDur2.Format(time.RFC3339Nano) + `"}}]}`,
			// Device A offline reset at tDur3 with durationSeconds=null: client preserves local display duration=600
			// while keeping duration_updated_at=tDur1 so the reset cannot clobber Device B's newer 900s duration.
			`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + cachedSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epCached.String() + `","position_seconds":0,"duration_seconds":600,"duration_updated_at":"` + tDur1.Format(time.RFC3339Nano) + `","watched":0,"created_at":"` + tDur1.Format(time.RFC3339Nano) + `","updated_at":"` + tDur3.Format(time.RFC3339Nano) + `"}}]}`,
		}
		for _, snapIdx := range order {
			postSync(snaps[snapIdx])
		}
		got, gErr := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: cachedSlot, ProfileID: prof.ID})
		if gErr != nil {
			t.Fatalf("GetProgressByID cached-dur perm %v: %v", order, gErr)
		}
		if got.PositionSeconds != 0 || got.Watched ||
			got.DurationSeconds == nil || *got.DurationSeconds != 900 ||
			got.DurationUpdatedAt == nil || !got.DurationUpdatedAt.UTC().Equal(tDur2) ||
			!got.CreatedAt.UTC().Equal(tDur1) || !got.UpdatedAt.UTC().Equal(tDur3) {
			t.Fatalf("cached-duration reset permutation %v diverged: got %+v", order, got)
		}
	}

	// Reject malformed duration_updated_at payloads with 422 (non-null timestamp without duration,
	// or duration_updated_at beyond the +5m clock-skew window).
	badDurSlot := model.ProgressSlotID(prof.ID, show.ID, &epID)
	tFarFuture := time.Now().UTC().Add(time.Hour).Format(time.RFC3339Nano)
	for label, payload := range map[string]string{
		"dur_ts_without_duration": `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + badDurSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epID.String() + `","position_seconds":0,"duration_seconds":null,"duration_updated_at":"` + tDur1.Format(time.RFC3339Nano) + `","watched":0,"updated_at":"` + tDur1.Format(time.RFC3339Nano) + `"}}]}`,
		"dur_ts_far_future":       `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + badDurSlot.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epID.String() + `","position_seconds":0,"duration_seconds":600,"duration_updated_at":"` + tFarFuture + `","watched":0,"updated_at":"` + tDur1.Format(time.RFC3339Nano) + `"}}]}`,
	} {
		req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("%s sync PUT = %d, want 422 (body=%s)", label, rec.Code, rec.Body.String())
		}
	}

	// Case 2: Noncanonical row IDs on sync PUT are rejected with 422 so clients can never
	// diverge onto split row identities for the same (profile, title, episode) slot.
	epCanonicalID := model.ProgressSlotID(prof.ID, show.ID, &epID)
	nonCanonicalID := uuid.Must(uuid.NewV7())
	tEp1 := time.Now().UTC().Add(-5 * time.Minute).Truncate(time.Millisecond)
	tEp2 := tEp1.Add(1 * time.Minute)

	postSync(`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + epCanonicalID.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epID.String() + `","position_seconds":120,"duration_seconds":2700,"watched":false,"updated_at":"` + tEp1.Format(time.RFC3339Nano) + `"}}]}`)

	nonCanonicalBody := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + nonCanonicalID.String() + `","data":{"title_id":"` + show.ID.String() + `","episode_id":"` + epID.String() + `","position_seconds":915,"watched":false,"updated_at":"` + tEp2.Format(time.RFC3339Nano) + `"}}]}`
	req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(nonCanonicalBody))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusUnprocessableEntity {
		t.Fatalf("noncanonical sync PUT = %d, want 422 (body=%s)", rec.Code, rec.Body.String())
	}

	epStored, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID:        epCanonicalID,
		ProfileID: prof.ID,
	})
	if err != nil {
		t.Fatalf("GetProgressByID episode slot: %v", err)
	}
	if epStored.PositionSeconds != 120 || epStored.DurationSeconds == nil || *epStored.DurationSeconds != 2700 {
		t.Fatalf("rejected noncanonical PUT modified canonical row: %+v", epStored)
	}
}

func TestConcurrentFirstProgressWritesConvergeWithoutConflict(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-first-write-race",
		Username:    "racer",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_first_write_race_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "race-test",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	movie, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           157336,
		OriginalTitle:    "Interstellar",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Interstellar"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle movie: %v", err)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	const workers = 16
	slotID := model.ProgressSlotID(prof.ID, movie.ID, nil)
	start := make(chan struct{})
	errCh := make(chan error, workers)
	var wg sync.WaitGroup

	baseTime := time.Now().UTC().Add(-1 * time.Minute).Truncate(time.Millisecond)
	for i := range workers {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			<-start
			var req *http.Request
			if idx%2 == 0 {
				body := fmt.Sprintf(`[{"titleId":"%s","positionSeconds":%d,"durationSeconds":10140}]`, movie.ID, 100+idx)
				req = httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress", strings.NewReader(body))
			} else {
				ts := baseTime.Add(time.Duration(idx) * time.Second).Format(time.RFC3339Nano)
				body := fmt.Sprintf(
					`{"operations":[{"opId":"%s","op":"PUT","table":"progress","id":"%s","data":{"title_id":"%s","position_seconds":%d,"duration_seconds":10140,"watched":false,"updated_at":"%s"}}]}`,
					uuid.NewString(), slotID, movie.ID, 200+idx, ts,
				)
				req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
			}
			req.Header.Set("Authorization", "Bearer "+rawToken)
			req.Header.Set("Content-Type", "application/json")
			rec := httptest.NewRecorder()
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusNoContent {
				errCh <- fmt.Errorf("worker %d got HTTP %d (want 204): %s", idx, rec.Code, rec.Body.String())
			}
		}(i)
	}

	close(start)
	wg.Wait()
	close(errCh)

	for raceErr := range errCh {
		t.Error(raceErr)
	}

	stored, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID:        slotID,
		ProfileID: prof.ID,
	})
	if err != nil {
		t.Fatalf("GetProgressByID after concurrent first writes: %v", err)
	}
	if stored.DurationSeconds == nil || *stored.DurationSeconds != 10140 {
		t.Fatalf("unexpected row after concurrent first writes: %+v", stored)
	}
}

func TestConcurrentProgressWritesPreserveOmittedFields(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-concurrent",
		Username:    "concurrent",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_concurrent_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "concurrent-test",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	movie, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           550,
		OriginalTitle:    "Concurrent Film",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Concurrent Film"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle: %v", err)
	}

	slotID := model.ProgressSlotID(prof.ID, movie.ID, nil)
	watchedFalse := false
	if _, err = s.Queries().UpsertProgress(ctx, sqlcgen.UpsertProgressParams{
		ID:              slotID,
		ProfileID:       prof.ID,
		TitleID:         movie.ID,
		PositionSeconds: 10,
		Watched:         &watchedFalse,
	}); err != nil {
		t.Fatalf("seed UpsertProgress: %v", err)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	waitForLockWaiter := func() {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for time.Now().Before(deadline) {
			var waiting int
			qErr := s.Pool().QueryRow(ctx, `
				SELECT count(*)
				FROM pg_stat_activity
				WHERE datname = current_database()
				  AND wait_event_type = 'Lock'
				  AND pid <> pg_backend_pid()
			`).Scan(&waiting)
			if qErr == nil && waiting > 0 {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatal("timed out waiting for concurrent progress write to block on row lock")
	}

	// 1. Concurrent PUT /v1/progress omitting watched/duration must preserve an in-flight
	// transaction's watched=true and duration_seconds=8160.
	tx, err := s.Pool().Begin(ctx)
	if err != nil {
		t.Fatalf("Begin tx 1: %v", err)
	}
	if _, err = tx.Exec(ctx, `UPDATE progress SET watched = true, duration_seconds = 8160, duration_updated_at = now() WHERE id = $1`, slotID); err != nil {
		_ = tx.Rollback(ctx)
		t.Fatalf("tx 1 update: %v", err)
	}

	donePut := make(chan int, 1)
	go func() {
		req := httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress",
			strings.NewReader(`[{"titleId":"`+movie.ID.String()+`","positionSeconds":500}]`))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		donePut <- rec.Code
	}()

	waitForLockWaiter()
	if err = tx.Commit(ctx); err != nil {
		t.Fatalf("commit tx 1: %v", err)
	}
	if code := <-donePut; code != http.StatusNoContent {
		t.Fatalf("concurrent PUT /v1/progress = %d, want 204", code)
	}

	afterPut, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotID, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID after concurrent PUT: %v", err)
	}
	if afterPut.PositionSeconds != 500 || !afterPut.Watched || afterPut.DurationSeconds == nil || *afterPut.DurationSeconds != 8160 {
		t.Fatalf("concurrent PUT /v1/progress clobbered omitted fields: %+v", afterPut)
	}

	// 2. Concurrent sync PUT omitting duration_seconds (with a newer updated_at)
	// must preserve an in-flight transaction's updated duration_seconds=9000.
	tx2, err := s.Pool().Begin(ctx)
	if err != nil {
		t.Fatalf("Begin tx 2: %v", err)
	}
	t1 := time.Now().UTC().Add(10 * time.Second).Truncate(time.Millisecond)
	t2 := t1.Add(10 * time.Second)
	if _, err = tx2.Exec(ctx, `UPDATE progress SET watched = true, duration_seconds = 9000, duration_updated_at = $2, updated_at = $2 WHERE id = $1`, slotID, t1); err != nil {
		_ = tx2.Rollback(ctx)
		t.Fatalf("tx 2 update: %v", err)
	}

	doneSyncPut := make(chan int, 1)
	go func() {
		body := `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":750,"watched":true,"updated_at":"` + t2.Format(time.RFC3339Nano) + `"}}]}`
		req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		doneSyncPut <- rec.Code
	}()

	waitForLockWaiter()
	if err = tx2.Commit(ctx); err != nil {
		t.Fatalf("commit tx 2: %v", err)
	}
	if code := <-doneSyncPut; code != http.StatusNoContent {
		t.Fatalf("concurrent sync PUT = %d, want 204", code)
	}

	afterSyncPut, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotID, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID after concurrent sync PUT: %v", err)
	}
	if afterSyncPut.PositionSeconds != 750 || !afterSyncPut.Watched || afterSyncPut.DurationSeconds == nil || *afterSyncPut.DurationSeconds != 9000 {
		t.Fatalf("concurrent sync PUT clobbered omitted duration: %+v", afterSyncPut)
	}
}

func TestOnlineProgressWriteMonotonicAfterClockSkewedSync(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-skew",
		Username:    "skew",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_skew_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "skew-test",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	movie, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           27205,
		OriginalTitle:    "Inception",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Inception"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle: %v", err)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	slotID := model.ProgressSlotID(prof.ID, movie.ID, nil)
	tSkewedWithinClamp := time.Now().UTC().Add(2 * time.Minute).Truncate(time.Millisecond)
	tOlderFuture := tSkewedWithinClamp.Add(-1 * time.Minute)
	tSkewedAboveClamp := time.Now().UTC().Add(time.Hour).Truncate(time.Millisecond)

	// 1. Clock-skewed offline device uploads progress timestamped 2 minutes ahead of server time.
	req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload",
		strings.NewReader(`{"operations":[{"opId":"`+uuid.NewString()+`","op":"PUT","table":"progress","id":"`+slotID.String()+`","data":{"title_id":"`+movie.ID.String()+`","position_seconds":300,"duration_seconds":8880,"watched":false,"updated_at":"`+tSkewedWithinClamp.Format(time.RFC3339Nano)+`"}}]}`))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("skewed sync PUT = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	// 2. Online PUT /v1/progress arrives immediately; updated_at must move strictly forward.
	req = httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress",
		strings.NewReader(`[{"titleId":"`+movie.ID.String()+`","positionSeconds":600}]`))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("online PUT /v1/progress = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	afterOnline, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotID, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID after online PUT: %v", err)
	}
	if !afterOnline.UpdatedAt.After(tSkewedWithinClamp) {
		t.Fatalf("online PUT moved updated_at backward or failed to advance: got %v, want > %v", afterOnline.UpdatedAt, tSkewedWithinClamp)
	}

	// 3. Neither an older future-skewed sync op (+1m) nor a replay at the original +2m timestamp
	// may overwrite the online write even under fresh opIds.
	replays := []string{
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":50,"watched":false,"updated_at":"` + tOlderFuture.Format(time.RFC3339Nano) + `"}}]}`,
		`{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":300,"watched":false,"updated_at":"` + tSkewedWithinClamp.Format(time.RFC3339Nano) + `"}}]}`,
	}
	for i, payload := range replays {
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec = httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusNoContent {
			t.Fatalf("replay #%d = %d, want 204", i, rec.Code)
		}
	}

	afterWithinClamp, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotID, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID after within-clamp replays: %v", err)
	}
	if afterWithinClamp.PositionSeconds != 600 {
		t.Fatalf("skewed sync replay overwrote online PUT: got position %v, want 600", afterWithinClamp.PositionSeconds)
	}

	// 4. Regression for missing and far-future (> +5m) timestamps:
	// Both are rejected with 422 rather than normalized to server arrival time, so two distinct
	// far-future writes can never swap winners when upload order reverses, and the existing
	// progress state remains untouched.
	tSkewedAboveClampLater := tSkewedAboveClamp.Add(time.Hour)
	for label, payload := range map[string]string{
		"missing_updated_at": `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":700,"watched":false}}]}`,
		"far_future_60m":     `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":700,"watched":false,"updated_at":"` + tSkewedAboveClamp.Format(time.RFC3339Nano) + `"}}]}`,
		"far_future_120m":    `{"operations":[{"opId":"` + uuid.NewString() + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":750,"watched":true,"updated_at":"` + tSkewedAboveClampLater.Format(time.RFC3339Nano) + `"}}]}`,
	} {
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec = httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("%s sync PUT = %d, want 422 (body=%s)", label, rec.Code, rec.Body.String())
		}
	}

	// 5. Retrying an exact previously-committed opId (e.g. lost 204 response) after an intervening
	// online PUT /v1/progress is deduplicated idempotently via sync_applied_ops.
	dedupOpID := uuid.NewString()
	tWithinWindow := time.Now().UTC().Add(3 * time.Minute).Truncate(time.Millisecond)
	dedupPayload := `{"operations":[{"opId":"` + dedupOpID + `","op":"PUT","table":"progress","id":"` + slotID.String() + `","data":{"title_id":"` + movie.ID.String() + `","position_seconds":700,"watched":false,"updated_at":"` + tWithinWindow.Format(time.RFC3339Nano) + `"}}]}`

	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(dedupPayload))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("first dedup sync PUT = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	req = httptest.NewRequestWithContext(ctx, http.MethodPut, "/v1/progress",
		strings.NewReader(`[{"titleId":"`+movie.ID.String()+`","positionSeconds":950}]`))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("intervening online PUT /v1/progress = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	req = httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(dedupPayload))
	req.Header.Set("Authorization", "Bearer "+rawToken)
	req.Header.Set("Content-Type", "application/json")
	rec = httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("retry of committed sync PUT = %d, want 204 (body=%s)", rec.Code, rec.Body.String())
	}

	finalRow, err := s.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{ID: slotID, ProfileID: prof.ID})
	if err != nil {
		t.Fatalf("GetProgressByID after dedup retry: %v", err)
	}
	if finalRow.PositionSeconds != 950 {
		t.Fatalf("retried sync op overwrote intervening online PUT: got position %v, want 950", finalRow.PositionSeconds)
	}
}

func TestListProgressAndTitlesCursorPaginationAndSyncStreamQuery(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "oidc-cursor",
		Username:    "cursoruser",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	//nolint:gosec // Synthetic test fixture token, not a real credential.
	rawToken := "quay_live_cursor_token"
	future := time.Now().UTC().Add(time.Hour)
	if _, err = s.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: prof.ID,
		Kind:      model.TokenKindAPI,
		Name:      "cursor-test",
		Hash:      auth.HashToken(rawToken),
		ExpiresAt: &future,
	}); err != nil {
		t.Fatalf("CreateToken: %v", err)
	}

	var movies []sqlcgen.Title
	for i := range 3 {
		m, uErr := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind:             model.TitleKindMovie,
			TmdbID:           int32(9000 + i),
			OriginalTitle:    fmt.Sprintf("Movie %d", i),
			OriginalLanguage: "en",
			Name:             model.LocalizedText{En: fmt.Sprintf("Movie %d", i)},
			Overview:         model.LocalizedText{},
			Tagline:          model.LocalizedText{},
			Genres:           model.LocalizedTextList{},
			Poster:           model.LocalizedText{},
			Logo:             model.LocalizedText{},
		})
		if uErr != nil {
			t.Fatalf("UpsertTitle %d: %v", i, uErr)
		}
		movies = append(movies, m)
	}

	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		Version: "test",
	})

	// Two progress entries share the exact same updated_at to verify deterministic (updated_at, id) cursor tie-breaking.
	tShared := time.Now().UTC().Add(-2 * time.Minute).Truncate(time.Millisecond)
	tOldest := tShared.Add(-5 * time.Minute)
	timestamps := []time.Time{tOldest, tShared, tShared}
	for i, m := range movies {
		slotID := model.ProgressSlotID(prof.ID, m.ID, nil)
		body := fmt.Sprintf(
			`{"operations":[{"opId":"%s","op":"PUT","table":"progress","id":"%s","data":{"title_id":"%s","position_seconds":%d,"duration_seconds":3600,"watched":0,"updated_at":"%s"}}]}`,
			uuid.NewString(), slotID, m.ID, (i+1)*100, timestamps[i].Format(time.RFC3339Nano),
		)
		req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/v1/sync/upload", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+rawToken)
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusNoContent {
			t.Fatalf("seed sync PUT %d = %d, want 204 (body=%s)", i, rec.Code, rec.Body.String())
		}
	}

	// Paginate GET /v1/progress with limit=2 across 2 pages; every slot visited exactly once.
	seenProgress := make(map[uuid.UUID]bool)
	var cursor string
	pages := 0
	for {
		pages++
		path := "/v1/progress?limit=2"
		if cursor != "" {
			path += "&cursor=" + cursor
		}
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer "+rawToken)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d (body=%s)", path, rec.Code, rec.Body.String())
		}
		var resp struct {
			Items      []api.ProgressDTO `json:"items"`
			NextCursor *string           `json:"nextCursor"`
		}
		if uErr := json.Unmarshal(rec.Body.Bytes(), &resp); uErr != nil {
			t.Fatalf("decode progress page: %v", uErr)
		}
		for _, item := range resp.Items {
			if seenProgress[item.TitleID] {
				t.Fatalf("duplicate titleId %s across cursor pages", item.TitleID)
			}
			seenProgress[item.TitleID] = true
		}
		if resp.NextCursor == nil {
			break
		}
		cursor = *resp.NextCursor
		if pages > 5 {
			t.Fatal("pagination failed to terminate")
		}
	}
	if len(seenProgress) != 3 || pages != 2 {
		t.Fatalf("expected 3 progress items across 2 pages, got %d items in %d pages", len(seenProgress), pages)
	}

	// Paginate GET /v1/titles with limit=2 across 2 pages.
	seenTitles := make(map[uuid.UUID]bool)
	cursor = ""
	titlePages := 0
	for {
		titlePages++
		path := "/v1/titles?limit=2"
		if cursor != "" {
			path += "&cursor=" + cursor
		}
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer "+rawToken)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d (body=%s)", path, rec.Code, rec.Body.String())
		}
		var resp struct {
			Items      []api.TitleSummaryDTO `json:"items"`
			NextCursor *string               `json:"nextCursor"`
		}
		if uErr := json.Unmarshal(rec.Body.Bytes(), &resp); uErr != nil {
			t.Fatalf("decode titles page: %v", uErr)
		}
		for _, item := range resp.Items {
			if seenTitles[item.ID] {
				t.Fatalf("duplicate titleId %s across cursor pages", item.ID)
			}
			seenTitles[item.ID] = true
		}
		if resp.NextCursor == nil {
			break
		}
		cursor = *resp.NextCursor
	}
	if len(seenTitles) != 3 || titlePages != 2 {
		t.Fatalf("expected 3 titles across 2 pages, got %d items in %d pages", len(seenTitles), titlePages)
	}

	// Malformed cursor returns 422 on both list endpoints.
	for _, badPath := range []string{"/v1/progress?cursor=not-valid-base64!!!", "/v1/titles?cursor=not-valid"} {
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, badPath, nil)
		req.Header.Set("Authorization", "Bearer "+rawToken)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusUnprocessableEntity {
			t.Fatalf("GET %s = %d, want 422", badPath, rec.Code)
		}
	}

	// Verify the exact sync/sync-config.yaml profile progress query returns all 3 rows on PostgreSQL 18.
	rows, err := s.Pool().Query(ctx, `
		SELECT id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at, watched, created_at, updated_at
		FROM progress
		WHERE profile_id = $1
	`, prof.ID)
	if err != nil {
		t.Fatalf("sync-config progress stream query failed: %v", err)
	}
	defer rows.Close()
	streamCount := 0
	for rows.Next() {
		streamCount++
	}
	if err := rows.Err(); err != nil {
		t.Fatalf("sync-config progress stream rows.Err: %v", err)
	}
	if streamCount != 3 {
		t.Fatalf("sync-config progress stream returned %d rows, want 3", streamCount)
	}
}

func TestBrowserAppServesOnlyPathsTheAPIDoesNotClaim(t *testing.T) {
	t.Parallel()
	ui := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("browser app"))
	})
	handler, _ := api.New(api.Dependencies{Auth: failingAuth{err: api.ErrInvalidToken}, Version: "test", Web: ui})
	for target, wantUI := range map[string]bool{
		"/": true, "/quay.js": true, "/composeResources/font.ttf": true,
		"/v1/me": false, "/livez": false, "/docs": false, "/openapi.json": false,
	} {
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, target, nil))
		if gotUI := rec.Body.String() == "browser app"; gotUI != wantUI {
			t.Errorf("GET %s: served by browser app = %v, want %v (status %d)", target, gotUI, wantUI, rec.Code)
		}
	}
}
