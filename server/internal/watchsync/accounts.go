package watchsync

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net/mail"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

var (
	// ErrCredentials indicates an invalid account identifier or password.
	ErrCredentials = errors.New("SerienStream did not accept the credentials")
	// ErrProvider indicates an unavailable or unexpected provider response.
	ErrProvider = errors.New("SerienStream is unavailable")
)

// LinkStatus describes a connection without returning credentials.
type LinkStatus struct {
	Linked        bool       `json:"linked"`
	LastSyncAt    *time.Time `json:"lastSyncAt,omitempty"`
	SyncSucceeded *bool      `json:"syncSucceeded,omitempty"`
}

type credentials struct {
	Email    string
	Password string
}

// Service manages per-profile links and works through the due sync queue.
type Service struct {
	store   *store.Store
	cipher  cipher.AEAD
	logger  *slog.Logger
	factory func(credentials) (remote, error)
}

// New prepares the watch sync service. The key must be shared by the API and worker.
func New(s *store.Store, key string, logger *slog.Logger) (*Service, error) {
	decoded, err := base64.RawURLEncoding.DecodeString(key)
	if err != nil || len(decoded) != 32 {
		return nil, errors.New("QUAY_STO_CREDENTIAL_KEY must be an unpadded base64url 32-byte key")
	}
	block, err := aes.NewCipher(decoded)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCMWithRandomNonce(block)
	if err != nil {
		return nil, err
	}
	return &Service{
		store: s, cipher: aead, logger: logger,
		factory: func(c credentials) (remote, error) {
			return newWebClient(serienStreamOrigin, c.Email, c.Password, 2*time.Second)
		},
	}, nil
}

// Status reports whether the given profile has a connected account.
func (s *Service) Status(ctx context.Context, profileID uuid.UUID) (LinkStatus, error) {
	row, err := s.store.Queries().GetStoLink(ctx, profileID)
	if store.IsNotFound(err) {
		return LinkStatus{}, nil
	}
	if err != nil {
		return LinkStatus{}, err
	}
	return LinkStatus{Linked: true, LastSyncAt: row.FinishedAt, SyncSucceeded: row.Succeeded}, nil
}

// Link verifies and encrypts the credentials before replacing the profile's link.
func (s *Service) Link(ctx context.Context, profileID uuid.UUID, email, password string) error {
	email = strings.TrimSpace(email)
	parsed, err := mail.ParseAddress(email)
	if err != nil || parsed.Address != email || len(email) > 254 || password == "" || len(password) > 1024 {
		return ErrCredentials
	}
	creds := credentials{Email: email, Password: password}
	client, err := s.factory(creds)
	if err != nil {
		return err
	}
	if loginErr := client.login(ctx); loginErr != nil {
		var status *httpStatus
		if errors.Is(loginErr, errSession) || (errors.As(loginErr, &status) && status.code == 422) {
			return ErrCredentials
		}
		return ErrProvider
	}

	id := uuid.New()
	plain := []byte(email + "\x00" + password)
	//nolint:gosec // NewGCMWithRandomNonce creates and appends the nonce internally.
	sealed := s.cipher.Seal(nil, nil, plain, credentialContext(profileID, id))
	return s.changeLink(ctx, profileID, &sqlcgen.LinkStoAccountParams{ID: id, ProfileID: profileID, Credentials: sealed})
}

// Unlink removes the account credentials and pending history for the given profile.
func (s *Service) Unlink(ctx context.Context, profileID uuid.UUID) error {
	return s.changeLink(ctx, profileID, nil)
}

func (s *Service) changeLink(ctx context.Context, profileID uuid.UUID, next *sqlcgen.LinkStoAccountParams) error {
	return s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockStoProfile(ctx, profileID); err != nil {
			return err
		}
		if err := q.UnlinkStoAccount(ctx, profileID); err != nil {
			return err
		}
		if next == nil {
			return nil
		}
		return q.LinkStoAccount(ctx, *next)
	})
}

func credentialContext(profileID, linkID uuid.UUID) []byte {
	return []byte(profileID.String() + ":" + linkID.String())
}

// Run processes due profiles periodically until shutdown.
func (s *Service) Run(ctx context.Context) {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		if err := s.Sync(ctx); err != nil && ctx.Err() == nil {
			s.logger.Warn("SerienStream watch sync failed", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// Sync runs one bounded pass for each due profile. A failed account does not stop the rest.
func (s *Service) Sync(ctx context.Context) error {
	q := s.store.Queries()
	accounts, err := q.ListStoAccountsDue(ctx)
	if err != nil {
		return err
	}
	var failures []error
	for _, id := range accounts {
		link, claimErr := q.ClaimStoAccount(ctx, id)
		if store.IsNotFound(claimErr) {
			continue
		}
		if claimErr != nil {
			return claimErr
		}
		passCtx, cancel := context.WithTimeout(ctx, 8*time.Minute)
		syncErr := s.syncAccount(passCtx, link)
		cancel()

		ok := syncErr == nil
		if finishErr := q.FinishStoAccount(ctx, sqlcgen.FinishStoAccountParams{ID: id, Succeeded: &ok}); finishErr != nil {
			return finishErr
		}
		if syncErr != nil {
			failures = append(failures, syncErr)
		}
	}
	return errors.Join(failures...)
}

func (s *Service) syncAccount(ctx context.Context, link sqlcgen.ClaimStoAccountRow) error {
	plain, err := s.cipher.Open(nil, nil, link.Credentials, credentialContext(link.ProfileID, link.ID))
	if err != nil {
		return errors.New("could not decrypt SerienStream credentials")
	}
	email, password, ok := bytes.Cut(plain, []byte{0})
	if !ok {
		return errors.New("invalid encrypted SerienStream credential format")
	}
	client, err := s.factory(credentials{Email: string(email), Password: string(password)})
	if err != nil {
		return err
	}
	pass := accountSync{store: s.store, remote: client, accountID: link.ID, profileID: link.ProfileID}
	observed, err := pass.readHistory(ctx)
	if err != nil {
		return err
	}
	if mapErr := pass.identifyShows(ctx); mapErr != nil {
		return mapErr
	}
	applied, err := pass.applyHistory(ctx)
	if err != nil {
		return err
	}
	sent, err := pass.sendHistory(ctx)
	s.logger.Info("SerienStream watch sync", "read", observed, "applied", applied, "sent", sent)
	if err != nil {
		return fmt.Errorf("export history: %w", err)
	}
	return nil
}
