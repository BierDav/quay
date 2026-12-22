package auth_test

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/config"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestPhoneSignInExchangesOnlyOneCodeAndRevokesSession(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	identity := newTestIssuer(t)
	signIn, err := auth.NewSignIn(ctx, config.Server{
		OIDCIssuer: identity, OIDCClientID: "test-client", OIDCClientSecret: "test-secret", OIDCRole: "media",
		PublicURL: "https://quay.example.test", SyncEndpoint: "https://sync.example.test",
		JWTKey: base64.RawURLEncoding.EncodeToString(make([]byte, ed25519.SeedSize)),
	}, s)
	if err != nil {
		t.Fatal(err)
	}
	router, _ := api.New(api.Dependencies{Store: s, Auth: auth.NewTokenAuthenticator(s), SignIn: signIn})

	verifier := strings.Repeat("X", 43)
	digest := sha256.Sum256([]byte(verifier))
	login := "/auth/login?" + url.Values{
		"redirect_uri":   {"quay://auth"},
		"code_challenge": {base64.RawURLEncoding.EncodeToString(digest[:])},
	}.Encode()
	start := request(t, router, http.MethodGet, login, "", "", http.StatusFound)
	loginURL, err := url.Parse(start.Header().Get("Location"))
	if err != nil {
		t.Fatal(err)
	}
	nonce := loginURL.Query().Get("nonce")
	callback := "/auth/callback?" + url.Values{
		"state": {loginURL.Query().Get("state")},
		"code":  {nonce},
	}.Encode()
	finish := request(t, router, http.MethodGet, callback, "", "", http.StatusFound)
	request(t, router, http.MethodGet, callback, "", "", http.StatusBadRequest)
	appURL, err := url.Parse(finish.Header().Get("Location"))
	if err != nil || appURL.Scheme != "quay" || appURL.Host != "auth" {
		t.Fatalf("invalid phone redirect: %v", err)
	}

	code := appURL.Query().Get("code")
	exchangeBody := func(verifier string) string {
		body, marshalErr := json.Marshal(map[string]string{"code": code, "codeVerifier": verifier})
		if marshalErr != nil {
			t.Fatal(marshalErr)
		}
		return string(body)
	}
	request(t, router, http.MethodPost, "/v1/auth/token", "", exchangeBody(strings.Repeat("Y", 43)), http.StatusBadRequest)
	exchange := request(t, router, http.MethodPost, "/v1/auth/token", "", exchangeBody(verifier), http.StatusOK)
	request(t, router, http.MethodPost, "/v1/auth/token", "", exchangeBody(verifier), http.StatusBadRequest)
	var session api.SessionDTO
	if err := json.Unmarshal(exchange.Body.Bytes(), &session); err != nil || session.Profile.Username != "test-viewer" {
		t.Fatalf("unexpected session profile: %v", err)
	}
	if session.Profile.AvatarURL == nil || *session.Profile.AvatarURL != testAvatarURL {
		t.Fatalf("session profile is missing its OIDC avatar")
	}
	me := request(t, router, http.MethodGet, "/v1/me", session.Token, "", http.StatusOK)
	var profile api.ProfileDTO
	if err := json.Unmarshal(me.Body.Bytes(), &profile); err != nil || profile.AvatarURL == nil ||
		*profile.AvatarURL != testAvatarURL {
		t.Fatalf("authenticated profile is missing its OIDC avatar: %v", err)
	}
	if profile.AvatarBlurHash != nil {
		t.Fatalf("unexpected avatar preview before one was computed: %s", *profile.AvatarBlurHash)
	}
	const hash = "L6Pj0^jE.AyE_3t7t7R**0o#DgR4"
	if _, err := s.Pool().Exec(t.Context(),
		"INSERT INTO profile_image_placeholders (profile_id, path, blurhash) VALUES ($1, $2, $3), ($1, 'https://identity.example.test/old.png', 'old')",
		session.Profile.ID, testAvatarURL, hash); err != nil {
		t.Fatal(err)
	}
	me = request(t, router, http.MethodGet, "/v1/me", session.Token, "", http.StatusOK)
	if err := json.Unmarshal(me.Body.Bytes(), &profile); err != nil || profile.AvatarBlurHash == nil ||
		*profile.AvatarBlurHash != hash {
		t.Fatalf("authenticated profile is missing its avatar preview: %v", err)
	}
	verifySyncJWT(t, router, session)
	request(t, router, http.MethodDelete, "/v1/auth/session", session.Token, "", http.StatusNoContent)
	request(t, router, http.MethodGet, "/v1/me", session.Token, "", http.StatusUnauthorized)
}

func verifySyncJWT(t *testing.T, router http.Handler, session api.SessionDTO) {
	t.Helper()
	response := request(t, router, http.MethodPost, "/v1/auth/sync-token", session.Token, "", http.StatusOK)
	var sync api.SyncTokenDTO
	if err := json.Unmarshal(response.Body.Bytes(), &sync); err != nil {
		t.Fatal(err)
	}
	keys := request(t, router, http.MethodGet, "/.well-known/jwks.json", "", "", http.StatusOK)
	var jwks jose.JSONWebKeySet
	if err := json.Unmarshal(keys.Body.Bytes(), &jwks); err != nil || len(jwks.Keys) != 1 {
		t.Fatalf("invalid advertised key: %v", err)
	}
	token, err := jwt.ParseSigned(sync.Token, []jose.SignatureAlgorithm{jose.EdDSA})
	if err != nil {
		t.Fatal(err)
	}
	var claims jwt.Claims
	if err := token.Claims(jwks.Keys[0].Key, &claims); err != nil {
		t.Fatal(err)
	}
	if err := claims.Validate(jwt.Expected{
		Subject: session.Profile.ID.String(), AnyAudience: jwt.Audience{"quay-sync"},
	}); err != nil {
		t.Fatal(err)
	}
}

func request(
	t *testing.T, router http.Handler, method, path, token, body string, status int,
) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequestWithContext(t.Context(), method, path, strings.NewReader(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if body != "" {
		req.Header.Set("Content-Type", "application/json")
	}
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	if w.Code != status {
		t.Fatalf("%s %s: got status %d, want %d", method, req.URL.Path, w.Code, status)
	}
	return w
}

const testAvatarURL = "https://identity.example.test/profile-photo.png"

func newTestIssuer(t *testing.T) string {
	t.Helper()
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	signer, err := jose.NewSigner(
		jose.SigningKey{Algorithm: jose.EdDSA, Key: private}, (&jose.SignerOptions{}).WithHeader("kid", "test"),
	)
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s := httptest.NewServer(mux)
	t.Cleanup(s.Close)
	mux.HandleFunc("/.well-known/openid-configuration", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, map[string]any{
			"issuer": s.URL, "authorization_endpoint": s.URL + "/authorize", "token_endpoint": s.URL + "/token",
			"jwks_uri": s.URL + "/keys", "userinfo_endpoint": s.URL + "/userinfo",
			"id_token_signing_alg_values_supported": []string{"EdDSA"},
		})
	})
	mux.HandleFunc("/keys", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: public, KeyID: "test", Algorithm: "EdDSA"}}})
	})
	mux.HandleFunc("/token", func(w http.ResponseWriter, r *http.Request) {
		token, signErr := jwt.Signed(signer).Claims(jwt.Claims{
			Issuer: s.URL, Subject: "test-oidc-subject", Audience: jwt.Audience{"test-client"},
			Expiry: jwt.NewNumericDate(time.Now().Add(time.Minute)),
		}).Claims(map[string]any{"nonce": r.FormValue("code")}).Serialize()
		if signErr != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		writeJSON(w, map[string]string{"id_token": token, "access_token": "fixture", "token_type": "Bearer"})
	})
	mux.HandleFunc("/userinfo", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, map[string]any{
			"sub": "test-oidc-subject", "username": "test-viewer", "roles": []string{"media"},
			"picture": testAvatarURL,
		})
	})
	return s.URL
}

func writeJSON(w http.ResponseWriter, value any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(value)
}

func TestWebSignInReturnsToTheServerRoot(t *testing.T) {
	cases := []struct {
		name, role, want string
	}{
		{name: "member", role: "media", want: "code"},
		{name: "not a member", role: "admin", want: "error"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := storetest.OpenTestStore(t)
			ctx := t.Context()
			signIn, err := auth.NewSignIn(ctx, config.Server{
				OIDCIssuer: newTestIssuer(t), OIDCClientID: "test-client", OIDCClientSecret: "test-secret",
				OIDCRole: tc.role, PublicURL: "https://quay.example.test", SyncEndpoint: "https://sync.example.test",
				JWTKey: base64.RawURLEncoding.EncodeToString(make([]byte, ed25519.SeedSize)),
			}, s)
			if err != nil {
				t.Fatal(err)
			}
			router, _ := api.New(api.Dependencies{Store: s, Auth: auth.NewTokenAuthenticator(s), SignIn: signIn})
			digest := sha256.Sum256([]byte(strings.Repeat("X", 43)))
			challenge := base64.RawURLEncoding.EncodeToString(digest[:])

			for _, other := range []string{"https://quay.example.test/elsewhere", "https://evil.example.test/"} {
				request(t, router, http.MethodGet, "/auth/login?"+url.Values{
					"redirect_uri": {other}, "code_challenge": {challenge},
				}.Encode(), "", "", http.StatusBadRequest)
			}

			start := request(t, router, http.MethodGet, "/auth/login?"+url.Values{
				"redirect_uri": {"https://quay.example.test/"}, "code_challenge": {challenge},
			}.Encode(), "", "", http.StatusFound)
			loginURL, err := url.Parse(start.Header().Get("Location"))
			if err != nil {
				t.Fatal(err)
			}
			finish := request(t, router, http.MethodGet, "/auth/callback?"+url.Values{
				"state": {loginURL.Query().Get("state")}, "code": {loginURL.Query().Get("nonce")},
			}.Encode(), "", "", http.StatusFound)
			back, err := url.Parse(finish.Header().Get("Location"))
			if err != nil {
				t.Fatal(err)
			}
			if back.Scheme != "https" || back.Host != "quay.example.test" || back.Path != "/" || back.Query().Get(tc.want) == "" {
				t.Fatalf("callback redirected to %q, want the server root with %s", back, tc.want)
			}
		})
	}
}

func TestAddingAProfileAsksTheProviderToSignInAfresh(t *testing.T) {
	s := storetest.OpenTestStore(t)
	ctx := t.Context()
	signIn, err := auth.NewSignIn(ctx, config.Server{
		OIDCIssuer: newTestIssuer(t), OIDCClientID: "test-client", OIDCClientSecret: "test-secret",
		OIDCRole: "media", PublicURL: "https://quay.example.test", SyncEndpoint: "https://sync.example.test",
		JWTKey: base64.RawURLEncoding.EncodeToString(make([]byte, ed25519.SeedSize)),
	}, s)
	if err != nil {
		t.Fatal(err)
	}
	router, _ := api.New(api.Dependencies{Store: s, Auth: auth.NewTokenAuthenticator(s), SignIn: signIn})
	digest := sha256.Sum256([]byte(strings.Repeat("X", 43)))
	challenge := base64.RawURLEncoding.EncodeToString(digest[:])
	login := func(extra url.Values, status int) *url.URL {
		query := url.Values{"redirect_uri": {"https://quay.example.test/"}, "code_challenge": {challenge}}
		for k, v := range extra {
			query[k] = v
		}
		response := request(t, router, http.MethodGet, "/auth/login?"+query.Encode(), "", "", status)
		target, err := url.Parse(response.Header().Get("Location"))
		if err != nil {
			t.Fatal(err)
		}
		return target
	}
	// The first sign-in lets the provider reuse the account it remembers; another profile asks it to sign in afresh.
	if got := login(nil, http.StatusFound).Query().Get("prompt"); got != "" {
		t.Fatalf("plain sign-in sent prompt=%q", got)
	}
	if got := login(url.Values{"prompt": {"login"}}, http.StatusFound).Query().Get("prompt"); got != "login" {
		t.Fatalf("adding a profile sent prompt=%q, want login", got)
	}
	login(url.Values{"prompt": {"none"}}, http.StatusUnprocessableEntity)
}

func TestDeniedSignInReturnsToTheAppThatAsked(t *testing.T) {
	for name, redirect := range map[string]string{
		"phone":       "quay://auth",
		"browser app": "https://quay.example.test/",
		"Mac":         "http://127.0.0.1:53117/auth",
	} {
		t.Run(name, func(t *testing.T) {
			s := storetest.OpenTestStore(t)
			// The account lacks the role, so the provider's sign-in ends in a denial.
			signIn, err := auth.NewSignIn(t.Context(), config.Server{
				OIDCIssuer: newTestIssuer(t), OIDCClientID: "test-client", OIDCClientSecret: "test-secret",
				OIDCRole: "admin", PublicURL: "https://quay.example.test", SyncEndpoint: "https://sync.example.test",
				JWTKey: base64.RawURLEncoding.EncodeToString(make([]byte, ed25519.SeedSize)),
			}, s)
			if err != nil {
				t.Fatal(err)
			}
			router, _ := api.New(api.Dependencies{Store: s, Auth: auth.NewTokenAuthenticator(s), SignIn: signIn})
			digest := sha256.Sum256([]byte(strings.Repeat("X", 43)))
			start := request(t, router, http.MethodGet, "/auth/login?"+url.Values{
				"redirect_uri": {redirect}, "code_challenge": {base64.RawURLEncoding.EncodeToString(digest[:])},
			}.Encode(), "", "", http.StatusFound)
			loginURL, err := url.Parse(start.Header().Get("Location"))
			if err != nil {
				t.Fatal(err)
			}
			finish := request(t, router, http.MethodGet, "/auth/callback?"+url.Values{
				"state": {loginURL.Query().Get("state")}, "code": {loginURL.Query().Get("nonce")},
			}.Encode(), "", "", http.StatusFound)
			if got, want := finish.Header().Get("Location"), redirect+"?error=access_denied"; got != want {
				t.Fatalf("denied sign-in went to %q, want %q", got, want)
			}
		})
	}
}
