package skipdb

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"reflect"
	"testing"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestContribute(t *testing.T) {
	t.Parallel()
	imdb, length := "tt0903747", 3480.0404
	skip := sqlcgen.GetManualSkipRow{
		ImdbID: &imdb, Season: 1, Episode: 2, IsEpisode: true, DurationSeconds: &length, StartSeconds: 61.5, EndSeconds: 91.25,
	}
	film := skip
	film.IsEpisode = false
	unnamed := skip
	unnamed.ImdbID = nil
	for _, tc := range []struct {
		name     string
		skip     sqlcgen.GetManualSkipRow
		code     int
		body     string
		want     Status
		rejected string
		failed   bool
	}{
		{"published at once", skip, http.StatusCreated, `{"status":"approved"}`, StatusApproved, "", false},
		{"queued for review", film, http.StatusCreated, `{"status":"pending"}`, StatusPending, "", false},
		{"there already", skip, http.StatusConflict, `{"status":"already_approved"}`, StatusApproved, "", false},
		{"refused", skip, http.StatusUnprocessableEntity, `{"error":"intro too long (max 5 min)"}`, "", "intro too long (max 5 min)", false},
		{"bad key", skip, http.StatusUnauthorized, `{"error":"Authentication required."}`, "", "", true},
		{"down", skip, http.StatusBadGateway, `<html>`, "", "", true},
		{"no IMDb ID", unnamed, 0, "", "", "", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var got map[string]any
				if err := json.NewDecoder(r.Body).Decode(&got); err != nil {
					t.Error(err)
				}
				want := map[string]any{
					"imdb_id": imdb, "segment_type": "intro", "start_ms": 61500.0, "end_ms": 91250.0, "duration_ms": 3480040.0,
				}
				if tc.skip.IsEpisode {
					want["season"], want["episode"] = 1.0, 2.0
				}
				if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer skdb_test" || !reflect.DeepEqual(got, want) {
					t.Errorf("unexpected submission: %s %v", r.Method, got)
				}
				w.WriteHeader(tc.code)
				_, _ = w.Write([]byte(tc.body))
			}))
			defer server.Close()
			contributor := NewContributor("skdb_test")
			contributor.endpoint = server.URL
			got, err := contributor.Contribute(t.Context(), model.MarkerKindIntro, tc.skip)
			var rejected *RejectedError
			if errors.As(err, &rejected) != (tc.rejected != "") || (rejected != nil && rejected.Reason != tc.rejected) {
				t.Fatalf("got %v, want SkipDB's reason %q", err, tc.rejected)
			}
			if got != tc.want || (err != nil) != (tc.failed || tc.rejected != "") {
				t.Fatalf("got %q, %v", got, err)
			}
		})
	}
	if NewContributor("") != nil {
		t.Fatal("contributes without a key")
	}
}
