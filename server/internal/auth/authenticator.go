package auth

import (
	"context"
	"crypto/sha256"
	"fmt"
	"time"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/store"
)

const tokenTouchInterval = 15 * time.Minute

// HashToken computes the SHA-256 digest stored in tokens.hash.
func HashToken(rawToken string) []byte {
	sum := sha256.Sum256([]byte(rawToken))
	return sum[:]
}

// TokenAuthenticator resolves opaque session and quay_ API bearer tokens
// against PostgreSQL's tokens table. Missing or expired tokens return
// api.ErrInvalidToken; database failures are returned unwrapped so HTTP
// middleware replies with 503 rather than triggering client sign-outs.
type TokenAuthenticator struct {
	store *store.Store
}

// NewTokenAuthenticator creates a database-backed bearer token authenticator.
func NewTokenAuthenticator(s *store.Store) *TokenAuthenticator {
	return &TokenAuthenticator{store: s}
}

// Authenticate validates bearerToken and returns its owning profile principal.
func (a *TokenAuthenticator) Authenticate(ctx context.Context, bearerToken string) (api.Principal, error) {
	if a == nil || a.store == nil {
		return api.Principal{}, fmt.Errorf("token authenticator store not configured")
	}

	row, err := a.store.Queries().GetAuthPrincipalByTokenHash(ctx, HashToken(bearerToken))
	if err != nil {
		if store.IsNotFound(err) {
			return api.Principal{}, api.ErrInvalidToken
		}
		return api.Principal{}, fmt.Errorf("lookup token: %w", err)
	}

	// Throttle last_used_at writes to avoid WAL/PowerSync amplification on every request.
	if row.LastUsedAt == nil || time.Since(*row.LastUsedAt) >= tokenTouchInterval {
		_ = a.store.Queries().TouchTokenLastUsed(ctx, row.TokenID)
	}

	return api.Principal{
		TokenID:        row.TokenID,
		TokenKind:      row.Kind,
		ProfileID:      row.ProfileID,
		Username:       row.Username,
		DisplayName:    row.DisplayName,
		AvatarURL:      row.AvatarUrl,
		AvatarBlurHash: row.AvatarBlurHash,
	}, nil
}
