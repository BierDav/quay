package auth_test

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

type pairingFixture struct {
	t      *testing.T
	store  *store.Store
	router http.Handler
}

func newPairingFixture(t *testing.T) pairingFixture {
	t.Helper()
	s := storetest.OpenTestStore(t)
	router, _ := api.New(api.Dependencies{
		Store: s, Auth: auth.NewTokenAuthenticator(s), Pairing: auth.NewPairing(s, "https://quay.example.test/"),
	})
	return pairingFixture{t: t, store: s, router: router}
}

// profileToken creates a profile and a token of kind for it.
func (f pairingFixture) profileToken(subject string, kind model.TokenKind) (uuid.UUID, string) {
	f.t.Helper()
	ctx := f.t.Context()
	profile, err := f.store.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: subject, Username: subject})
	if err != nil {
		f.t.Fatal(err)
	}
	token := "quay_test_" + subject + "_" + string(kind)
	if _, err := f.store.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: profile.ID, Kind: kind, Name: "test", Hash: auth.HashToken(token),
	}); err != nil {
		f.t.Fatal(err)
	}
	return profile.ID, token
}

func (f pairingFixture) start(name string) api.PairingDTO {
	f.t.Helper()
	body, _ := json.Marshal(map[string]string{"deviceName": name})
	w := request(f.t, f.router, http.MethodPost, "/v1/auth/pairings", "", string(body), http.StatusCreated)
	var pairing api.PairingDTO
	if err := json.Unmarshal(w.Body.Bytes(), &pairing); err != nil {
		f.t.Fatal(err)
	}
	return pairing
}

func (f pairingFixture) poll(pollToken string) api.PairingPollDTO {
	f.t.Helper()
	body, _ := json.Marshal(map[string]string{"pollToken": pollToken})
	w := request(f.t, f.router, http.MethodPost, "/v1/auth/pairings/poll", "", string(body), http.StatusOK)
	if w.Header().Get("Cache-Control") != "no-store" {
		f.t.Fatal("poll response may be cached")
	}
	var status api.PairingPollDTO
	if err := json.Unmarshal(w.Body.Bytes(), &status); err != nil {
		f.t.Fatal(err)
	}
	return status
}

func codeBody(code string) string {
	body, _ := json.Marshal(map[string]string{"code": code})
	return string(body)
}

func TestTVPairingSignsInOnceAfterApproval(t *testing.T) {
	f := newPairingFixture(t)
	profileID, session := f.profileToken("viewer", model.TokenKindSession)
	_, apiToken := f.profileToken("downloader", model.TokenKindAPI)

	pairing := f.start("  Living room\tTV\n")
	if !regexp.MustCompile(`^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$`).MatchString(pairing.Code) {
		t.Fatalf("code %q is not XXXX-XXXX in the unambiguous alphabet", pairing.Code)
	}
	if len(pairing.PollToken) != 43 || strings.Contains(pairing.VerificationURL, pairing.PollToken) {
		t.Fatal("poll token is not a 43-character secret kept out of the URL")
	}
	want := "https://quay.example.test/pair?" + url.Values{"code": {pairing.Code}}.Encode()
	if pairing.VerificationURL != want {
		t.Fatalf("verification URL = %q, want %q", pairing.VerificationURL, want)
	}
	if ttl := time.Until(pairing.ExpiresAt); ttl < 9*time.Minute || ttl > 11*time.Minute || pairing.Interval <= 0 {
		t.Fatalf("pairing lives %s and polls every %ds", ttl, pairing.Interval)
	}
	if got := f.poll(pairing.PollToken); got.Status != api.PairingPending || got.Session != nil {
		t.Fatalf("fresh pairing polls as %+v", got)
	}

	typed := strings.ToLower(strings.ReplaceAll(pairing.Code, "-", " "))
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/lookup", "", codeBody(typed), http.StatusUnauthorized)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", "", codeBody(typed), http.StatusUnauthorized)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", apiToken, codeBody(typed), http.StatusForbidden)

	lookup := request(t, f.router, http.MethodPost, "/v1/auth/pairings/lookup", session, codeBody(typed), http.StatusOK)
	var waiting api.PairingRequestDTO
	if err := json.Unmarshal(lookup.Body.Bytes(), &waiting); err != nil {
		t.Fatal(err)
	}
	if waiting.Code != pairing.Code || waiting.DeviceName != "Living room TV" {
		t.Fatalf("lookup = %+v", waiting)
	}

	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", session, codeBody(typed), http.StatusNoContent)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", session, codeBody(pairing.Code), http.StatusNotFound)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/lookup", session, codeBody(pairing.Code), http.StatusNotFound)

	approved := f.poll(pairing.PollToken)
	if approved.Status != api.PairingApproved || approved.Session == nil || approved.Session.Profile.ID != profileID {
		t.Fatalf("approved pairing polls as %+v", approved)
	}
	me := request(t, f.router, http.MethodGet, "/v1/me", approved.Session.Token, "", http.StatusOK)
	var profile api.ProfileDTO
	if err := json.Unmarshal(me.Body.Bytes(), &profile); err != nil || profile.ID != profileID {
		t.Fatalf("TV session is not the approving profile: %v", err)
	}
	// A TV session is an app session: it can fetch sync credentials and sign out.
	principal, err := auth.NewTokenAuthenticator(f.store).Authenticate(t.Context(), approved.Session.Token)
	if err != nil || principal.TokenKind != model.TokenKindSession {
		t.Fatalf("TV token is not a session: %v", err)
	}
	if again := f.poll(pairing.PollToken); again.Status != api.PairingExpired || again.Session != nil {
		t.Fatalf("second poll after approval = %+v, want expired without a session", again)
	}
	if bogus := f.poll(strings.Repeat("A", 43)); bogus.Status != api.PairingExpired {
		t.Fatalf("unknown poll token = %+v", bogus)
	}
}

func TestTVPairingDenialAndExpiry(t *testing.T) {
	f := newPairingFixture(t)
	_, session := f.profileToken("viewer", model.TokenKindSession)

	denied := f.start("")
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/deny", session, codeBody(denied.Code), http.StatusNoContent)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", session, codeBody(denied.Code), http.StatusNotFound)
	if got := f.poll(denied.PollToken); got.Status != api.PairingDenied {
		t.Fatalf("denied pairing polls as %+v", got)
	}
	if got := f.poll(denied.PollToken); got.Status != api.PairingExpired {
		t.Fatalf("denial is reported more than once: %+v", got)
	}

	late := f.start("Bedroom")
	if _, err := f.store.Pool().Exec(t.Context(),
		"UPDATE pairings SET expires_at = now() - interval '1 second'"); err != nil {
		t.Fatal(err)
	}
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", session, codeBody(late.Code), http.StatusNotFound)
	if got := f.poll(late.PollToken); got.Status != api.PairingExpired {
		t.Fatalf("expired pairing polls as %+v", got)
	}
	// Starting another pairing sweeps expired ones.
	f.start("Kitchen")
	var rows int
	if err := f.store.Pool().QueryRow(t.Context(), "SELECT count(*) FROM pairings").Scan(&rows); err != nil || rows != 1 {
		t.Fatalf("pairings left after cleanup = %d (%v), want 1", rows, err)
	}
}

func TestTVPairingStopsGuessingCodes(t *testing.T) {
	f := newPairingFixture(t)
	_, guesser := f.profileToken("guesser", model.TokenKindSession)
	_, owner := f.profileToken("owner", model.TokenKindSession)
	pairing := f.start("Living room")

	for i := range 10 {
		code := "ZZZZ-ZZZ" + string("23456789AB"[i])
		if code == pairing.Code {
			code = "ZZZZ-ZZZZ"
		}
		request(t, f.router, http.MethodPost, "/v1/auth/pairings/lookup", guesser, codeBody(code), http.StatusNotFound)
	}
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/lookup", guesser, codeBody(pairing.Code), http.StatusTooManyRequests)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", guesser, codeBody(pairing.Code), http.StatusTooManyRequests)
	// Another profile's budget is its own; malformed codes are rejected before any lookup.
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", owner, codeBody("not a code!"), http.StatusNotFound)
	request(t, f.router, http.MethodPost, "/v1/auth/pairings/approve", owner, codeBody(pairing.Code), http.StatusNoContent)
	if got := f.poll(pairing.PollToken); got.Status != api.PairingApproved {
		t.Fatalf("owner's approval polls as %+v", got)
	}
}

func TestTVPairingBoundsOpenPairings(t *testing.T) {
	f := newPairingFixture(t)
	if _, err := f.store.Pool().Exec(t.Context(), `
		INSERT INTO pairings (device_code_hash, user_code, expires_at)
		SELECT sha256(i::text::bytea), 'FILL' || lpad(i::text, 4, '0'), now() + interval '5 minutes'
		FROM generate_series(1, 500) AS i`); err != nil {
		t.Fatal(err)
	}
	request(t, f.router, http.MethodPost, "/v1/auth/pairings", "", `{}`, http.StatusTooManyRequests)
}

// post makes a request from the client at remote and returns its status and body.
func (f pairingFixture) post(path, remote, token, body string) (int, []byte) {
	req := httptest.NewRequestWithContext(context.Background(), http.MethodPost, path, strings.NewReader(body))
	req.RemoteAddr = remote
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	f.router.ServeHTTP(w, req)
	return w.Code, w.Body.Bytes()
}

func TestTVPairingLimitsOpenPairingsPerClient(t *testing.T) {
	f := newPairingFixture(t)
	if _, err := f.store.Pool().Exec(t.Context(), `
		INSERT INTO pairings (device_code_hash, user_code, client_ip, expires_at)
		SELECT sha256(i::text::bytea), 'FILL' || lpad(i::text, 4, '0'), '203.0.113.9', now() + interval '5 minutes'
		FROM generate_series(1, 5) AS i`); err != nil {
		t.Fatal(err)
	}
	if status, _ := f.post("/v1/auth/pairings", "203.0.113.9:4000", "", `{}`); status != http.StatusTooManyRequests {
		t.Fatalf("sixth open pairing from one address: status %d, want 429", status)
	}
	if status, _ := f.post("/v1/auth/pairings", "203.0.113.10:4000", "", `{}`); status != http.StatusCreated {
		t.Fatalf("pairing from another address: status %d, want 201", status)
	}
}

func TestTVPairingCapHoldsUnderConcurrentStarts(t *testing.T) {
	f := newPairingFixture(t)
	if _, err := f.store.Pool().Exec(t.Context(), `
		INSERT INTO pairings (device_code_hash, user_code, expires_at)
		SELECT sha256(i::text::bytea), 'FILL' || lpad(i::text, 4, '0'), now() + interval '5 minutes'
		FROM generate_series(1, 495) AS i`); err != nil {
		t.Fatal(err)
	}
	statuses := make([]int, 20)
	var wg sync.WaitGroup
	for i := range statuses {
		wg.Go(func() {
			statuses[i], _ = f.post("/v1/auth/pairings", fmt.Sprintf("198.51.100.%d:4000", i+1), "", `{}`)
		})
	}
	wg.Wait()
	created := 0
	for _, status := range statuses {
		switch status {
		case http.StatusCreated:
			created++
		case http.StatusTooManyRequests:
		default:
			t.Fatalf("concurrent start: status %d", status)
		}
	}
	var open int
	if err := f.store.Pool().QueryRow(t.Context(), "SELECT count(*) FROM pairings").Scan(&open); err != nil {
		t.Fatal(err)
	}
	if created != 5 || open != 500 {
		t.Fatalf("%d starts succeeded and %d pairings are open; want 5 and 500", created, open)
	}
}

func TestTVPairingRateLimitsPollsPerClient(t *testing.T) {
	f := newPairingFixture(t)
	pairing := f.start("Living room")
	body, _ := json.Marshal(map[string]string{"pollToken": pairing.PollToken})
	limited := 0
	for range 15 {
		if status, _ := f.post("/v1/auth/pairings/poll", "198.51.100.1:4000", "", string(body)); status == http.StatusTooManyRequests {
			limited++
		}
	}
	if limited == 0 {
		t.Fatal("fifteen polls in a burst were all answered")
	}
	if status, _ := f.post("/v1/auth/pairings/poll", "198.51.100.2:4000", "", string(body)); status != http.StatusOK {
		t.Fatalf("poll from another address: status %d, want 200", status)
	}
}

func TestTVPairingMissBudgetHoldsUnderConcurrentGuesses(t *testing.T) {
	f := newPairingFixture(t)
	_, guesser := f.profileToken("guesser", model.TokenKindSession)
	statuses := make([]int, 30)
	var wg sync.WaitGroup
	for i := range statuses {
		wg.Go(func() {
			code := fmt.Sprintf("ZZZZ-%04d", 2222+i)
			code = strings.NewReplacer("0", "A", "1", "B").Replace(code)
			statuses[i], _ = f.post("/v1/auth/pairings/lookup", "198.51.100.1:4000", guesser, codeBody(code))
		})
	}
	wg.Wait()
	counts := map[int]int{}
	for _, status := range statuses {
		counts[status]++
	}
	if counts[http.StatusNotFound] != 10 || counts[http.StatusTooManyRequests] != 20 {
		t.Fatalf("concurrent guesses got %v; want 10 not found and 20 too many", counts)
	}
}

// An answer racing a poll lands wholly before or after it: the TV never sees a just-answered pairing as expired.
func TestTVPairingAnswersRacingPollsAreNeverLost(t *testing.T) {
	f := newPairingFixture(t)
	_, session := f.profileToken("viewer", model.TokenKindSession)
	polls := 0
	for round := range 20 {
		approve := round%2 == 0
		status, raw := f.post("/v1/auth/pairings", fmt.Sprintf("203.0.113.%d:4000", round+1), "", `{}`)
		var pairing api.PairingDTO
		if err := json.Unmarshal(raw, &pairing); status != http.StatusCreated || err != nil {
			t.Fatalf("round %d: start status %d (%v)", round, status, err)
		}
		body, _ := json.Marshal(map[string]string{"pollToken": pairing.PollToken})
		answered := make(chan struct{})
		go func() {
			defer close(answered)
			path := "/v1/auth/pairings/deny"
			if approve {
				path = "/v1/auth/pairings/approve"
			}
			if status, _ := f.post(path, "198.51.100.9:4000", session, codeBody(pairing.Code)); status != http.StatusNoContent {
				t.Errorf("round %d: answer status %d", round, status)
			}
		}()
		var last api.PairingPollDTO
		for done := false; !done; polls++ {
			select {
			case <-answered:
				done = true
			default:
			}
			// A fresh address per poll keeps this test clear of the per-client poll limit, however long the answer takes.
			address := fmt.Sprintf("10.%d.%d.%d:4000", byte(polls>>16), byte(polls>>8), byte(polls))
			status, raw := f.post("/v1/auth/pairings/poll", address, "", string(body))
			if status != http.StatusOK {
				t.Fatalf("round %d: poll status %d", round, status)
			}
			if err := json.Unmarshal(raw, &last); err != nil {
				t.Fatal(err)
			}
			if last.Status != api.PairingPending {
				<-answered
				break
			}
			if done {
				t.Fatalf("round %d: still pending after the answer", round)
			}
		}
		want := api.PairingDenied
		if approve {
			want = api.PairingApproved
		}
		if last.Status != want {
			t.Fatalf("round %d: poll after answer = %s, want %s", round, last.Status, want)
		}
	}
}

// Behind trusted proxies the client is the last untrusted X-Forwarded-For hop, across every field of the header.
func TestTVPairingLimitsClientsBehindTrustedProxies(t *testing.T) {
	s := storetest.OpenTestStore(t)
	router, _ := api.New(api.Dependencies{
		Store: s, Auth: auth.NewTokenAuthenticator(s), Pairing: auth.NewPairing(s, "https://quay.example.test"),
		TrustedProxies: []netip.Prefix{netip.MustParsePrefix("10.240.0.0/16")},
	})
	poll := func(fields ...string) int {
		req := httptest.NewRequestWithContext(context.Background(), http.MethodPost, "/v1/auth/pairings/poll",
			strings.NewReader(`{"pollToken":"`+strings.Repeat("A", 43)+`"}`))
		req.RemoteAddr = "10.240.0.5:443"
		req.Header.Set("Content-Type", "application/json")
		for _, field := range fields {
			req.Header.Add("X-Forwarded-For", field)
		}
		w := httptest.NewRecorder()
		router.ServeHTTP(w, req)
		return w.Code
	}
	limited := 0
	for range 15 {
		// The client's own field claims a fresh address every time; the ingress appends the real one.
		if poll(fmt.Sprintf("192.0.2.%d", limited+1), "198.51.100.1") == http.StatusTooManyRequests {
			limited++
		}
	}
	if limited == 0 {
		t.Fatal("a client behind the ingress escaped the limit by claiming other addresses")
	}
	if status := poll("198.51.100.2"); status != http.StatusOK {
		t.Fatalf("another client behind the ingress: status %d, want 200", status)
	}
}
