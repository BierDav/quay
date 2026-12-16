package api

import (
	"context"
	"errors"
	"net/http"
	"net/netip"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
)

var (
	// ErrPairingNotFound means the code is unknown, expired, or already answered.
	ErrPairingNotFound = errors.New("this code is not valid; check it on the TV and try again")
	// ErrPairingLimited means too many pairings are open, or a profile tried too many unknown codes.
	ErrPairingLimited = errors.New("too many attempts; wait a few minutes and try again")
)

// PairingStatus is what a TV learns when it polls its pairing.
type PairingStatus string

// Pairing statuses.
const (
	PairingPending  PairingStatus = "pending"
	PairingApproved PairingStatus = "approved"
	PairingDenied   PairingStatus = "denied"
	PairingExpired  PairingStatus = "expired"
)

// PairingService signs a TV in from another device: the TV starts a pairing and polls it, and a signed-in
// profile approves or denies its code.
type PairingService interface {
	// Start opens a pairing for the TV at client, which may have only a few open at once.
	Start(ctx context.Context, deviceName string, client netip.Addr) (PairingDTO, error)
	Poll(ctx context.Context, pollToken string) (PairingPollDTO, error)
	Lookup(ctx context.Context, profileID uuid.UUID, code string) (PairingRequestDTO, error)
	Approve(ctx context.Context, profileID uuid.UUID, code string) error
	Deny(ctx context.Context, profileID uuid.UUID, code string) error
}

// PairingDTO is a started pairing, as the TV shows it.
type PairingDTO struct {
	Code            string    `json:"code" doc:"The code to show on the TV, as XXXX-XXXX."`
	PollToken       string    `json:"pollToken" doc:"Secret the TV polls with; never shown or put in a URL."`
	VerificationURL string    `json:"verificationUrl" doc:"Page that approves this code, for a QR code."`
	ExpiresAt       time.Time `json:"expiresAt"`
	Interval        int       `json:"interval" doc:"Seconds to wait between polls."`
}

// PairingPollDTO is a pairing's state; an approved one carries its session exactly once.
type PairingPollDTO struct {
	Status  PairingStatus `json:"status" enum:"pending,approved,denied,expired"`
	Session *SessionDTO   `json:"session,omitempty" doc:"The TV's new session, only with approved."`
}

// PairingRequestDTO describes a code waiting for approval.
type PairingRequestDTO struct {
	Code       string    `json:"code" doc:"The code, as XXXX-XXXX."`
	DeviceName string    `json:"deviceName" doc:"What the TV calls itself."`
	ExpiresAt  time.Time `json:"expiresAt"`
}

type startPairingInput struct {
	Body struct {
		DeviceName string `json:"deviceName,omitempty" maxLength:"60" doc:"What the TV calls itself, shown when approving."`
	}
}

type startPairingOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         PairingDTO
}

type pollPairingInput struct {
	Body struct {
		PollToken string `json:"pollToken" minLength:"43" maxLength:"43"`
	}
}

type pollPairingOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         PairingPollDTO
}

type pairingCodeInput struct {
	Body struct {
		Code string `json:"code" minLength:"8" maxLength:"16" doc:"The code shown on the TV; case, spaces and dashes are ignored."`
	}
}

type pairingRequestOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         PairingRequestDTO
}

func pairingError(err error) error {
	switch {
	case errors.Is(err, ErrPairingNotFound):
		return huma.Error404NotFound(err.Error())
	case errors.Is(err, ErrPairingLimited):
		return huma.Error429TooManyRequests(err.Error())
	default:
		return huma.Error503ServiceUnavailable("pairing service unavailable")
	}
}

// pairingProfile is the profile approving or denying: only an app session may, not an API token.
func pairingProfile(ctx context.Context, service PairingService) (uuid.UUID, error) {
	p, ok := PrincipalFromContext(ctx)
	if !ok || p.TokenKind != model.TokenKindSession {
		return uuid.Nil, huma.Error403Forbidden("an app session is required")
	}
	if service == nil {
		return uuid.Nil, pairingError(nil)
	}
	return p.ProfileID, nil
}

// Per client address and replica, before any database work: a TV starts a pairing about every ten minutes and polls
// every few seconds; a household with several TVs behind one address stays well inside these.
const (
	pairingStartsPerSecond = 1.0 / 20
	pairingStartBurst      = 5
	pairingPollsPerSecond  = 2
	pairingPollBurst       = 10
)

var errPairingRateLimited = huma.Error429TooManyRequests("too many requests; slow down")

func registerPairingRoutes(api huma.API, service PairingService) {
	const path = "/v1/auth/pairings"
	starts := newIPLimiter(pairingStartsPerSecond, pairingStartBurst)
	polls := newIPLimiter(pairingPollsPerSecond, pairingPollBurst)
	huma.Register(api, huma.Operation{
		OperationID: "startPairing", Method: http.MethodPost, Path: path,
		Tags: []string{"auth"}, Summary: "Start signing in a TV from another device",
		Description:   "Public. Returns a short code and a verification URL to show, and a secret poll token.",
		DefaultStatus: http.StatusCreated, MaxBodyBytes: 1024, Errors: []int{400, 429, 503},
	}, func(ctx context.Context, in *startPairingInput) (*startPairingOutput, error) {
		if service == nil {
			return nil, pairingError(nil)
		}
		client := ClientIPFromContext(ctx)
		if !starts.allow(client) {
			return nil, errPairingRateLimited
		}
		pairing, err := service.Start(ctx, in.Body.DeviceName, client)
		if err != nil {
			return nil, pairingError(err)
		}
		return &startPairingOutput{CacheControl: "no-store", Body: pairing}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "pollPairing", Method: http.MethodPost, Path: path + "/poll",
		Tags: []string{"auth"}, Summary: "Check whether a TV's code was approved",
		Description:  "Public. An approved pairing returns its session once; after that it is expired.",
		MaxBodyBytes: 1024, Errors: []int{400, 429, 503},
	}, func(ctx context.Context, in *pollPairingInput) (*pollPairingOutput, error) {
		if service == nil {
			return nil, pairingError(nil)
		}
		if !polls.allow(ClientIPFromContext(ctx)) {
			return nil, errPairingRateLimited
		}
		status, err := service.Poll(ctx, in.Body.PollToken)
		if err != nil {
			return nil, pairingError(err)
		}
		return &pollPairingOutput{CacheControl: "no-store", Body: status}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "lookupPairing", Method: http.MethodPost, Path: path + "/lookup",
		Tags: []string{"auth"}, Summary: "Find the TV waiting for a code",
		MaxBodyBytes: 1024, Security: bearerSecurity, Errors: []int{400, 401, 403, 404, 429, 503},
	}, func(ctx context.Context, in *pairingCodeInput) (*pairingRequestOutput, error) {
		profileID, err := pairingProfile(ctx, service)
		if err != nil {
			return nil, err
		}
		request, err := service.Lookup(ctx, profileID, in.Body.Code)
		if err != nil {
			return nil, pairingError(err)
		}
		return &pairingRequestOutput{CacheControl: "no-store", Body: request}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "approvePairing", Method: http.MethodPost, Path: path + "/approve",
		Tags: []string{"auth"}, Summary: "Sign a TV in to the signed-in profile",
		MaxBodyBytes: 1024, Security: bearerSecurity, DefaultStatus: http.StatusNoContent,
		Errors: []int{400, 401, 403, 404, 429, 503},
	}, func(ctx context.Context, in *pairingCodeInput) (*struct{}, error) {
		profileID, err := pairingProfile(ctx, service)
		if err != nil {
			return nil, err
		}
		if err := service.Approve(ctx, profileID, in.Body.Code); err != nil {
			return nil, pairingError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "denyPairing", Method: http.MethodPost, Path: path + "/deny",
		Tags: []string{"auth"}, Summary: "Refuse to sign a TV in",
		MaxBodyBytes: 1024, Security: bearerSecurity, DefaultStatus: http.StatusNoContent,
		Errors: []int{400, 401, 403, 404, 429, 503},
	}, func(ctx context.Context, in *pairingCodeInput) (*struct{}, error) {
		profileID, err := pairingProfile(ctx, service)
		if err != nil {
			return nil, err
		}
		if err := service.Deny(ctx, profileID, in.Body.Code); err != nil {
			return nil, pairingError(err)
		}
		return nil, nil
	})
}
