package auth

import (
	"context"
	"crypto/rand"
	"errors"
	"net/url"
	"strings"
	"time"
	"unicode"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	pairingTTL      = 10 * time.Minute
	pairingInterval = 3 // seconds between polls
	// pairingCodeAlphabet has no 0/O or 1/I. 32 symbols, so a random byte modulo 32 is unbiased, and eight of
	// them make 2^40 codes.
	pairingCodeAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
	pairingCodeLength   = 8
	// maxOpenPairings bounds the rows anyone can make without signing in.
	maxOpenPairings = 500
	// maxPairingMisses is how many unknown codes a profile may look up in ten minutes.
	maxPairingMisses = 10
	maxDeviceName    = 60
	// pollTokenLength is a randomSecret's length: 32 bytes in unpadded base64url.
	pollTokenLength = 43
	defaultTVName   = "TV"
)

// Pairing signs TVs in from another device: the TV shows a short code, a signed-in profile approves it, and the
// TV's next poll collects a session for that profile. Pairings are rows in PostgreSQL with a ten-minute expiry;
// only the SHA-256 of the poll token is stored.
type Pairing struct {
	store     *store.Store
	publicURL string
}

// NewPairing creates the pairing service; publicURL is where the approval page lives.
func NewPairing(s *store.Store, publicURL string) *Pairing {
	return &Pairing{store: s, publicURL: strings.TrimRight(publicURL, "/")}
}

func randomPairingCode() string {
	var raw [pairingCodeLength]byte
	rand.Read(raw[:])
	code := make([]byte, pairingCodeLength)
	for i, b := range raw {
		code[i] = pairingCodeAlphabet[int(b)%len(pairingCodeAlphabet)]
	}
	return string(code)
}

// normalizePairingCode turns what someone typed into the stored form, ignoring case, spaces and dashes; it
// returns "" when that cannot be a code.
func normalizePairingCode(typed string) string {
	var b strings.Builder
	for _, c := range strings.ToUpper(typed) {
		switch {
		case c == '-' || unicode.IsSpace(c):
			continue
		case strings.ContainsRune(pairingCodeAlphabet, c):
			b.WriteRune(c)
		default:
			return ""
		}
	}
	if b.Len() != pairingCodeLength {
		return ""
	}
	return b.String()
}

// formatPairingCode shows a stored code as XXXX-XXXX.
func formatPairingCode(code string) string {
	return code[:pairingCodeLength/2] + "-" + code[pairingCodeLength/2:]
}

func cleanDeviceName(name string) string {
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return ' '
		}
		return r
	}, name)
	name = strings.Join(strings.Fields(name), " ")
	if runes := []rune(name); len(runes) > maxDeviceName {
		name = string(runes[:maxDeviceName])
	}
	if name == "" {
		return defaultTVName
	}
	return name
}

// Start opens a pairing for a TV.
func (p *Pairing) Start(ctx context.Context, deviceName string) (api.PairingDTO, error) {
	q := p.store.Queries()
	if err := q.DeleteExpiredPairings(ctx); err != nil {
		return api.PairingDTO{}, err
	}
	if err := q.DeleteStalePairingMisses(ctx); err != nil {
		return api.PairingDTO{}, err
	}
	open, err := q.CountOpenPairings(ctx)
	if err != nil {
		return api.PairingDTO{}, err
	}
	if open >= maxOpenPairings {
		return api.PairingDTO{}, api.ErrPairingLimited
	}
	name := cleanDeviceName(deviceName)
	pollToken := randomSecret()
	// A clash with an open code is rare (a few hundred out of 2^40); draw again a few times.
	for range 5 {
		code := randomPairingCode()
		row, err := q.CreatePairing(ctx, sqlcgen.CreatePairingParams{
			DeviceCodeHash: HashToken(pollToken), UserCode: code, DeviceName: &name,
			ExpiresAt: time.Now().Add(pairingTTL),
		})
		if store.IsNotFound(err) {
			continue
		}
		if err != nil {
			return api.PairingDTO{}, err
		}
		shown := formatPairingCode(code)
		return api.PairingDTO{
			Code:            shown,
			PollToken:       pollToken,
			VerificationURL: p.publicURL + "/pair?" + url.Values{"code": {shown}}.Encode(),
			ExpiresAt:       row.ExpiresAt,
			Interval:        pairingInterval,
		}, nil
	}
	return api.PairingDTO{}, errors.New("could not draw a free pairing code")
}

// Poll reports a pairing's state; an approved pairing is deleted as its session is handed out, so a session is
// issued once.
func (p *Pairing) Poll(ctx context.Context, pollToken string) (api.PairingPollDTO, error) {
	if len(pollToken) != pollTokenLength || !unreserved(pollToken) {
		return api.PairingPollDTO{Status: api.PairingExpired}, nil
	}
	hash := HashToken(pollToken)
	var result api.PairingPollDTO
	err := p.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		approved, err := q.ConsumeApprovedPairing(ctx, hash)
		if err == nil && approved.ProfileID != nil {
			name := defaultTVName
			if approved.DeviceName != nil {
				name = *approved.DeviceName
			}
			session, sessionErr := createSession(ctx, q, *approved.ProfileID, name)
			if sessionErr != nil {
				return sessionErr
			}
			result = api.PairingPollDTO{Status: api.PairingApproved, Session: &session}
			return nil
		}
		if err != nil && !store.IsNotFound(err) {
			return err
		}
		denied, err := q.ConsumeDeniedPairing(ctx, hash)
		if err != nil {
			return err
		}
		if denied > 0 {
			result = api.PairingPollDTO{Status: api.PairingDenied}
			return nil
		}
		pending, err := q.PairingPending(ctx, hash)
		if err != nil {
			return err
		}
		result = api.PairingPollDTO{Status: api.PairingExpired}
		if pending {
			result.Status = api.PairingPending
		}
		return nil
	})
	return result, err
}

// answerable checks a profile's budget of unknown codes and normalizes code; a code that does not exist counts
// against the budget, so trying codes until one hits a stranger's TV stops after a handful.
func (p *Pairing) answerable(ctx context.Context, profileID uuid.UUID, code string) (string, error) {
	misses, err := p.store.Queries().PairingMisses(ctx, profileID)
	if err != nil {
		return "", err
	}
	if misses >= maxPairingMisses {
		return "", api.ErrPairingLimited
	}
	return normalizePairingCode(code), nil
}

func (p *Pairing) miss(ctx context.Context, profileID uuid.UUID) error {
	if err := p.store.Queries().RecordPairingMiss(ctx, profileID); err != nil {
		return err
	}
	return api.ErrPairingNotFound
}

// Lookup returns the TV waiting for code.
func (p *Pairing) Lookup(ctx context.Context, profileID uuid.UUID, code string) (api.PairingRequestDTO, error) {
	normalized, err := p.answerable(ctx, profileID, code)
	if err != nil {
		return api.PairingRequestDTO{}, err
	}
	if normalized == "" {
		return api.PairingRequestDTO{}, p.miss(ctx, profileID)
	}
	row, err := p.store.Queries().GetOpenPairing(ctx, normalized)
	if store.IsNotFound(err) {
		return api.PairingRequestDTO{}, p.miss(ctx, profileID)
	}
	if err != nil {
		return api.PairingRequestDTO{}, err
	}
	name := defaultTVName
	if row.DeviceName != nil {
		name = *row.DeviceName
	}
	return api.PairingRequestDTO{Code: formatPairingCode(row.UserCode), DeviceName: name, ExpiresAt: row.ExpiresAt}, nil
}

// Approve signs the TV waiting for code in to profileID.
func (p *Pairing) Approve(ctx context.Context, profileID uuid.UUID, code string) error {
	return p.answer(ctx, profileID, code, func(q *sqlcgen.Queries, code string) (int64, error) {
		return q.ApprovePairing(ctx, sqlcgen.ApprovePairingParams{UserCode: code, ProfileID: &profileID})
	})
}

// Deny turns the TV waiting for code away.
func (p *Pairing) Deny(ctx context.Context, profileID uuid.UUID, code string) error {
	return p.answer(ctx, profileID, code, func(q *sqlcgen.Queries, code string) (int64, error) {
		return q.DenyPairing(ctx, code)
	})
}

func (p *Pairing) answer(ctx context.Context, profileID uuid.UUID, code string, update func(*sqlcgen.Queries, string) (int64, error)) error {
	normalized, err := p.answerable(ctx, profileID, code)
	if err != nil {
		return err
	}
	if normalized == "" {
		return p.miss(ctx, profileID)
	}
	n, err := update(p.store.Queries(), normalized)
	if err != nil {
		return err
	}
	if n == 0 {
		return p.miss(ctx, profileID)
	}
	return nil
}
