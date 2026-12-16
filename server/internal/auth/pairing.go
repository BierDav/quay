package auth

import (
	"context"
	"crypto/rand"
	"errors"
	"net/netip"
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
	// maxOpenPairings bounds the rows anyone can make without signing in, and maxClientPairings those one address
	// can; a household's TVs behind one address need only a few.
	maxOpenPairings   = 500
	maxClientPairings = 5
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

// Start opens a pairing for a TV at client. The caps on open pairings, in all and from one address, are checked
// and kept under one lock, so concurrent starts on any replica can't exceed them.
func (p *Pairing) Start(ctx context.Context, deviceName string, client netip.Addr) (api.PairingDTO, error) {
	name := cleanDeviceName(deviceName)
	clientIP := client.String()
	pollToken := randomSecret()
	var result api.PairingDTO
	err := p.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockPairingKey(ctx, "quay.pairing.start"); err != nil {
			return err
		}
		if err := q.DeleteExpiredPairings(ctx); err != nil {
			return err
		}
		if err := q.DeleteStalePairingMisses(ctx); err != nil {
			return err
		}
		open, err := q.CountOpenPairings(ctx, clientIP)
		if err != nil {
			return err
		}
		if open.Total >= maxOpenPairings || open.FromClient >= maxClientPairings {
			return api.ErrPairingLimited
		}
		// A clash with an open code is rare (a few hundred out of 2^40); draw again a few times.
		for range 5 {
			code := randomPairingCode()
			row, err := q.CreatePairing(ctx, sqlcgen.CreatePairingParams{
				DeviceCodeHash: HashToken(pollToken), UserCode: code, DeviceName: &name, ClientIp: &clientIP,
				ExpiresAt: time.Now().Add(pairingTTL),
			})
			if store.IsNotFound(err) {
				continue
			}
			if err != nil {
				return err
			}
			shown := formatPairingCode(code)
			result = api.PairingDTO{
				Code:            shown,
				PollToken:       pollToken,
				VerificationURL: p.publicURL + "/pair?" + url.Values{"code": {shown}}.Encode(),
				ExpiresAt:       row.ExpiresAt,
				Interval:        pairingInterval,
			}
			return nil
		}
		return errors.New("could not draw a free pairing code")
	})
	return result, err
}

// Poll reports a pairing's state. The pairing is read and acted on under its row lock, so an approval or denial
// lands wholly before or after a poll; an answered pairing is deleted as the poll reports it, so a session is issued
// once.
func (p *Pairing) Poll(ctx context.Context, pollToken string) (api.PairingPollDTO, error) {
	if len(pollToken) != pollTokenLength || !unreserved(pollToken) {
		return api.PairingPollDTO{Status: api.PairingExpired}, nil
	}
	var result api.PairingPollDTO
	err := p.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		row, err := q.LockPairingByPollToken(ctx, HashToken(pollToken))
		switch {
		case store.IsNotFound(err):
			result.Status = api.PairingExpired
			return nil
		case err != nil:
			return err
		case !row.Live:
			result.Status = api.PairingExpired
			return nil
		case row.DeniedAt != nil:
			result.Status = api.PairingDenied
			return q.DeletePairing(ctx, row.ID)
		case row.ConfirmedAt == nil || row.ProfileID == nil:
			result.Status = api.PairingPending
			return nil
		}
		if deleteErr := q.DeletePairing(ctx, row.ID); deleteErr != nil {
			return deleteErr
		}
		name := defaultTVName
		if row.DeviceName != nil {
			name = *row.DeviceName
		}
		session, err := createSession(ctx, q, *row.ProfileID, name)
		if err != nil {
			return err
		}
		result = api.PairingPollDTO{Status: api.PairingApproved, Session: &session}
		return nil
	})
	return result, err
}

// answered runs op for code on behalf of profileID, holding that profile's lock from checking its budget of
// unknown codes to recording a miss, so concurrent requests can't all slip under the budget. op reports whether a
// TV was waiting for the code; a code that does not exist counts against the budget, so trying codes until one hits
// a stranger's TV stops after a handful.
func (p *Pairing) answered(
	ctx context.Context, profileID uuid.UUID, code string,
	op func(context.Context, *sqlcgen.Queries, string) (bool, error),
) error {
	var outcome error
	err := p.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockPairingKey(ctx, "quay.pairing.profile."+profileID.String()); err != nil {
			return err
		}
		misses, err := q.PairingMisses(ctx, profileID)
		if err != nil {
			return err
		}
		if misses >= maxPairingMisses {
			outcome = api.ErrPairingLimited
			return nil
		}
		found := false
		if normalized := normalizePairingCode(code); normalized != "" {
			if found, err = op(ctx, q, normalized); err != nil {
				return err
			}
		}
		if found {
			return nil
		}
		// The miss is committed along with the transaction; the caller still learns the code was not found.
		outcome = api.ErrPairingNotFound
		return q.RecordPairingMiss(ctx, profileID)
	})
	if err != nil {
		return err
	}
	return outcome
}

// Lookup returns the TV waiting for code.
func (p *Pairing) Lookup(ctx context.Context, profileID uuid.UUID, code string) (api.PairingRequestDTO, error) {
	var request api.PairingRequestDTO
	err := p.answered(ctx, profileID, code, func(ctx context.Context, q *sqlcgen.Queries, code string) (bool, error) {
		row, err := q.GetOpenPairing(ctx, code)
		if store.IsNotFound(err) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		name := defaultTVName
		if row.DeviceName != nil {
			name = *row.DeviceName
		}
		request = api.PairingRequestDTO{Code: formatPairingCode(row.UserCode), DeviceName: name, ExpiresAt: row.ExpiresAt}
		return true, nil
	})
	return request, err
}

// Approve signs the TV waiting for code in to profileID. The TV collects the session with its next poll, before
// the pairing's original deadline.
func (p *Pairing) Approve(ctx context.Context, profileID uuid.UUID, code string) error {
	return p.answered(ctx, profileID, code, func(ctx context.Context, q *sqlcgen.Queries, code string) (bool, error) {
		n, err := q.ApprovePairing(ctx, sqlcgen.ApprovePairingParams{UserCode: code, ProfileID: &profileID})
		return n > 0, err
	})
}

// Deny turns the TV waiting for code away.
func (p *Pairing) Deny(ctx context.Context, profileID uuid.UUID, code string) error {
	return p.answered(ctx, profileID, code, func(ctx context.Context, q *sqlcgen.Queries, code string) (bool, error) {
		n, err := q.DenyPairing(ctx, code)
		return n > 0, err
	})
}
