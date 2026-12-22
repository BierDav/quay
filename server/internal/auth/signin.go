package auth

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/coreos/go-oidc/v3/oidc"
	"github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
	"github.com/google/uuid"
	"golang.org/x/oauth2"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/config"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	phoneRedirect = "quay://auth"
	syncAudience  = "quay-sync"
	sessionTTL    = 60 * 24 * time.Hour
	syncTokenTTL  = 15 * time.Minute
	oidcStateTTL  = 10 * time.Minute
	loginCodeTTL  = 2 * time.Minute
	secretSize    = 32
)

// SignIn implements confidential OIDC sign-in and issues Quay and PowerSync credentials.
type SignIn struct {
	store        *store.Store
	provider     *oidc.Provider
	oauth        oauth2.Config
	role         string
	syncEndpoint string
	signer       jose.Signer
	key          api.JWK
	// webRedirect is the browser app's sign-in return address: the server's own root page.
	webRedirect string
}

// NewSignIn discovers the OIDC provider and prepares the sync JWT signer.
func NewSignIn(ctx context.Context, cfg config.Server, s *store.Store) (*SignIn, error) {
	httpClient := &http.Client{Timeout: 15 * time.Second}
	provider, err := oidc.NewProvider(oidc.ClientContext(ctx, httpClient), cfg.OIDCIssuer)
	if err != nil {
		return nil, fmt.Errorf("discover OIDC provider: %w", err)
	}

	seed, err := base64.RawURLEncoding.DecodeString(cfg.JWTKey)
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("QUAY_JWT_KEY must be a base64url Ed25519 seed")
	}
	privateKey := ed25519.NewKeyFromSeed(seed)
	publicKey := privateKey.Public().(ed25519.PublicKey)
	sum := sha256.Sum256(publicKey)
	keyID := base64.RawURLEncoding.EncodeToString(sum[:])
	signer, err := jose.NewSigner(
		jose.SigningKey{Algorithm: jose.EdDSA, Key: privateKey},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", keyID),
	)
	if err != nil {
		return nil, fmt.Errorf("initialize sync JWT signer: %w", err)
	}

	endpoint := provider.Endpoint()
	endpoint.AuthStyle = oauth2.AuthStyleInHeader
	return &SignIn{
		store:    s,
		provider: provider,
		oauth: oauth2.Config{
			ClientID:     cfg.OIDCClientID,
			ClientSecret: cfg.OIDCClientSecret,
			Endpoint:     endpoint,
			RedirectURL:  strings.TrimRight(cfg.PublicURL, "/") + "/auth/callback",
			Scopes:       []string{oidc.ScopeOpenID, "profile", "roles"},
		},
		role:         cfg.OIDCRole,
		syncEndpoint: cfg.SyncEndpoint,
		webRedirect:  strings.TrimRight(cfg.PublicURL, "/") + "/",
		signer:       signer,
		key: api.JWK{
			KeyType: "OKP", Curve: "Ed25519", Use: "sig", ID: keyID, Alg: string(jose.EdDSA),
			X: base64.RawURLEncoding.EncodeToString(publicKey),
		},
	}, nil
}

func randomSecret() string {
	// Go's crypto/rand.Read either fills the buffer or terminates the process.
	var raw [secretSize]byte
	rand.Read(raw[:])
	return base64.RawURLEncoding.EncodeToString(raw[:])
}

func unreserved(value string) bool {
	for _, c := range value {
		if !strings.ContainsRune("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~", c) {
			return false
		}
	}
	return true
}

func (s *SignIn) allowedRedirectURI(raw string) bool {
	if raw == phoneRedirect || raw == s.webRedirect {
		return true
	}
	u, err := url.Parse(raw)
	if err != nil {
		return false
	}
	return u.Scheme == "http" && u.Hostname() == "127.0.0.1" && u.Port() != "" && u.Path == "/auth" && u.RawQuery == "" && u.Fragment == ""
}

// Begin persists a PKCE challenge and returns the browser authorization URL. A prompt of "login" asks the identity
// provider to sign in afresh rather than reuse the account it remembers, so another one can be added as a profile.
func (s *SignIn) Begin(ctx context.Context, redirectURI, challenge, prompt string) (string, error) {
	if !s.allowedRedirectURI(redirectURI) {
		return "", api.ErrSignInState
	}
	if decoded, err := base64.RawURLEncoding.Strict().DecodeString(challenge); err != nil || len(decoded) != sha256.Size {
		return "", api.ErrSignInState
	}
	state, nonce := randomSecret(), randomSecret()
	if err := s.store.Queries().DeleteExpiredOIDCStates(ctx); err != nil {
		return "", err
	}
	if err := s.store.Queries().CreateOIDCState(ctx, sqlcgen.CreateOIDCStateParams{
		State: state, Nonce: nonce, CodeChallenge: challenge,
		RedirectUri: redirectURI, ExpiresAt: time.Now().Add(oidcStateTTL),
	}); err != nil {
		return "", err
	}
	if prompt == "login" {
		return s.oauth.AuthCodeURL(state, oidc.Nonce(nonce), oauth2.SetAuthURLParam("prompt", "login")), nil
	}
	return s.oauth.AuthCodeURL(state, oidc.Nonce(nonce)), nil
}

type accountClaims struct {
	Name              string   `json:"name"`
	Username          string   `json:"username"`
	PreferredUsername string   `json:"preferred_username"`
	Picture           string   `json:"picture"`
	Roles             []string `json:"roles"`
}

// Callback authenticates the OIDC account and creates a single-use app login code.
func (s *SignIn) Callback(ctx context.Context, state, code string) (string, error) {
	if state == "" || code == "" {
		return "", api.ErrSignInState
	}
	pending, err := s.store.Queries().ConsumeOIDCState(ctx, state)
	if err != nil {
		if store.IsNotFound(err) {
			return "", api.ErrSignInState
		}
		return "", err
	}
	subject, claims, err := s.verifyAccount(ctx, code, pending.Nonce)
	if errors.Is(err, api.ErrSignInAccess) && pending.RedirectUri != "" {
		// Each app hears of the denial where it waits for the sign-in: the phone at quay://auth, the browser app at
		// the server root, and the Mac at its own page on 127.0.0.1.
		return pending.RedirectUri + "?" + url.Values{"error": {"access_denied"}}.Encode(), err
	}
	if err != nil {
		return "", err
	}

	phoneCode := randomSecret()
	err = s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		username := claims.Username
		if username == "" {
			username = claims.PreferredUsername
		}
		if username == "" {
			username = claims.Name
		}
		if username == "" {
			username = "Quay user"
		}
		profile, upsertErr := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
			OidcSubject: subject, Username: username,
			DisplayName: optionalName(claims.Name), AvatarUrl: avatarURL(claims.Picture),
		})
		if upsertErr != nil {
			return upsertErr
		}
		return q.CreateOIDCState(ctx, sqlcgen.CreateOIDCStateParams{
			State: randomSecret(), Nonce: pending.Nonce, CodeChallenge: pending.CodeChallenge,
			RedirectUri: pending.RedirectUri, ExpiresAt: time.Now().Add(loginCodeTTL),
			AuthCodeHash: HashToken(phoneCode), ProfileID: &profile.ID,
		})
	})
	if err != nil {
		return "", err
	}
	redirectBase := pending.RedirectUri
	if redirectBase == "" {
		redirectBase = phoneRedirect
	}
	return redirectBase + "?" + url.Values{"code": {phoneCode}}.Encode(), nil
}

func (s *SignIn) verifyAccount(ctx context.Context, code, nonce string) (string, accountClaims, error) {
	ctx = oidc.ClientContext(ctx, &http.Client{Timeout: 15 * time.Second})
	token, err := s.oauth.Exchange(ctx, code)
	if err != nil {
		slog.WarnContext(ctx, "OIDC authorization code exchange failed")
		return "", accountClaims{}, api.ErrSignInState
	}
	rawID, ok := token.Extra("id_token").(string)
	if !ok {
		return "", accountClaims{}, api.ErrSignInState
	}
	idToken, err := s.provider.VerifierContext(ctx, &oidc.Config{ClientID: s.oauth.ClientID}).Verify(ctx, rawID)
	if err != nil || idToken.Nonce != nonce || idToken.Subject == "" {
		slog.WarnContext(ctx, "OIDC ID token verification failed")
		return "", accountClaims{}, api.ErrSignInState
	}

	user, err := s.provider.UserInfo(ctx, oauth2.StaticTokenSource(token))
	if err != nil {
		slog.WarnContext(ctx, "OIDC userinfo request failed")
		return "", accountClaims{}, err
	}
	if user.Subject != idToken.Subject {
		return "", accountClaims{}, api.ErrSignInState
	}
	var claims accountClaims
	if err := user.Claims(&claims); err != nil {
		return "", accountClaims{}, err
	}
	if claims.Picture == "" {
		var profile struct {
			Picture string `json:"picture"`
		}
		if idToken.Claims(&profile) == nil {
			claims.Picture = profile.Picture
		}
	}
	for _, role := range claims.Roles {
		if role == s.role {
			return idToken.Subject, claims, nil
		}
	}
	return "", accountClaims{}, api.ErrSignInAccess
}

func optionalName(value string) *string {
	if value == "" {
		return nil
	}
	return &value
}

func avatarURL(value string) *string {
	u, err := url.Parse(value)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil {
		return nil
	}
	return &value
}

// Exchange atomically consumes an app code and creates its session.
func (s *SignIn) Exchange(ctx context.Context, code, verifier string) (api.SessionDTO, error) {
	if len(code) != 43 || len(verifier) < 43 || len(verifier) > 128 ||
		!unreserved(code) || !unreserved(verifier) {
		return api.SessionDTO{}, api.ErrSignInState
	}
	sum := sha256.Sum256([]byte(verifier))
	var response api.SessionDTO
	err := s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		profileID, err := q.ConsumeLoginCode(ctx, sqlcgen.ConsumeLoginCodeParams{
			AuthCodeHash: HashToken(code), CodeChallenge: base64.RawURLEncoding.EncodeToString(sum[:]),
		})
		if store.IsNotFound(err) || (err == nil && profileID == nil) {
			return api.ErrSignInState
		}
		if err != nil {
			return err
		}
		response, err = createSession(ctx, q, *profileID, "Quay app")
		return err
	})
	return response, err
}

// createSession issues a new app session token for profileID, named after the device it is for.
func createSession(ctx context.Context, q *sqlcgen.Queries, profileID uuid.UUID, name string) (api.SessionDTO, error) {
	profile, err := q.GetProfileByID(ctx, profileID)
	if err != nil {
		return api.SessionDTO{}, err
	}
	rawToken := "quay_session_" + randomSecret()
	expiresAt := time.Now().Add(sessionTTL)
	if _, err := q.CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: profileID, Kind: model.TokenKindSession, Name: name,
		Hash: HashToken(rawToken), ExpiresAt: &expiresAt,
	}); err != nil {
		return api.SessionDTO{}, err
	}
	return api.SessionDTO{Token: rawToken, Profile: api.ProfileDTO{
		ID: profile.ID, Username: profile.Username, DisplayName: profile.DisplayName, AvatarURL: profile.AvatarUrl,
	}}, nil
}

// Revoke deletes the current app session.
func (s *SignIn) Revoke(ctx context.Context, id uuid.UUID) error {
	return s.store.Queries().RevokeSession(ctx, id)
}

// SyncToken issues a short-lived, profile-scoped PowerSync JWT.
func (s *SignIn) SyncToken(id uuid.UUID) (api.SyncTokenDTO, error) {
	now := time.Now()
	token, err := jwt.Signed(s.signer).Claims(jwt.Claims{
		Subject: id.String(), Audience: jwt.Audience{syncAudience},
		IssuedAt: jwt.NewNumericDate(now), Expiry: jwt.NewNumericDate(now.Add(syncTokenTTL)),
	}).Serialize()
	return api.SyncTokenDTO{Endpoint: s.syncEndpoint, Token: token}, err
}

// Keys returns the public key for verifying PowerSync JWTs.
func (s *SignIn) Keys() api.JWKS {
	return api.JWKS{Keys: []api.JWK{s.key}}
}
