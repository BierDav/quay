package api

import (
	"context"
	"errors"
	"net/http"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"
)

var (
	// ErrSignInState indicates the one-time request could not be validated.
	ErrSignInState = errors.New("invalid or expired sign-in request")
	// ErrSignInAccess indicates the account or token cannot use this operation.
	ErrSignInAccess = errors.New("this account cannot sign in to Quay")
)

// SignInService implements the browser flow and session and sync token lifecycle.
type SignInService interface {
	Begin(context.Context, string, string, string) (string, error)
	Callback(context.Context, string, string) (string, error)
	Exchange(context.Context, string, string) (SessionDTO, error)
	Revoke(context.Context, uuid.UUID) error
	SyncToken(uuid.UUID) (SyncTokenDTO, error)
	Keys() JWKS
}

// SessionDTO is returned after a successful one-time login-code exchange.
type SessionDTO struct {
	Token   string     `json:"token"`
	Profile ProfileDTO `json:"profile"`
}

// SyncTokenDTO contains the credentials the PowerSync client needs to connect.
type SyncTokenDTO struct {
	Endpoint string `json:"endpoint"`
	Token    string `json:"token"`
}

// JWKS contains the public sync JWT verification keys.
type JWKS struct {
	Keys []JWK `json:"keys"`
}

// JWK is an Ed25519 public key in JWK format.
type JWK struct {
	KeyType string `json:"kty"`
	Curve   string `json:"crv"`
	Use     string `json:"use"`
	ID      string `json:"kid"`
	Alg     string `json:"alg"`
	X       string `json:"x"`
}

type loginInput struct {
	RedirectURI   string `query:"redirect_uri"`
	CodeChallenge string `query:"code_challenge" minLength:"43" maxLength:"43"`
	Prompt        string `query:"prompt" enum:"login" doc:"login asks the identity provider to sign in afresh, so another account than the one it remembers can be added as a profile."`
}

type callbackInput struct {
	State string `query:"state" maxLength:"128"`
	Code  string `query:"code" maxLength:"4096"`
}

type redirectOutput struct {
	Location     string `header:"Location"`
	CacheControl string `header:"Cache-Control"`
	Referrer     string `header:"Referrer-Policy"`
}

type sessionInput struct {
	Body struct {
		Code     string `json:"code" minLength:"43" maxLength:"43"`
		Verifier string `json:"codeVerifier" minLength:"43" maxLength:"128"`
	}
}

type sessionOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         SessionDTO
}

type syncTokenOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         SyncTokenDTO
}

type jwksOutput struct {
	Body JWKS
}

func signInError(err error) error {
	switch {
	case errors.Is(err, ErrSignInState):
		return huma.Error400BadRequest(err.Error())
	case errors.Is(err, ErrSignInAccess):
		return huma.Error403Forbidden(err.Error())
	default:
		return huma.Error503ServiceUnavailable("sign-in service unavailable")
	}
}

func registerSignInRoutes(api huma.API, service SignInService) {
	huma.Register(api, huma.Operation{
		OperationID: "startLogin", Method: http.MethodGet, Path: "/auth/login",
		Tags: []string{"auth"}, Summary: "Start a phone sign-in in the browser",
		DefaultStatus: http.StatusFound, Errors: []int{400, 503},
	}, func(ctx context.Context, in *loginInput) (*redirectOutput, error) {
		if service == nil {
			return nil, signInError(nil)
		}
		target, err := service.Begin(ctx, in.RedirectURI, in.CodeChallenge, in.Prompt)
		if err != nil {
			return nil, signInError(err)
		}
		return &redirectOutput{Location: target, CacheControl: "no-store", Referrer: "no-referrer"}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "finishLogin", Method: http.MethodGet, Path: "/auth/callback",
		Tags: []string{"auth"}, Summary: "Return an OIDC sign-in to the phone",
		DefaultStatus: http.StatusFound, Errors: []int{400, 403, 503},
	}, func(ctx context.Context, in *callbackInput) (*redirectOutput, error) {
		if service == nil {
			return nil, signInError(nil)
		}
		target, err := service.Callback(ctx, in.State, in.Code)
		if errors.Is(err, ErrSignInAccess) {
			if target == "" {
				target = "quay://auth?error=access_denied"
			}
		} else if err != nil {
			return nil, signInError(err)
		}
		return &redirectOutput{Location: target, CacheControl: "no-store", Referrer: "no-referrer"}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "exchangeLoginCode", Method: http.MethodPost, Path: "/v1/auth/token",
		Tags: []string{"auth"}, Summary: "Exchange a one-time phone login code",
		Errors: []int{400, 503},
	}, func(ctx context.Context, in *sessionInput) (*sessionOutput, error) {
		if service == nil {
			return nil, signInError(nil)
		}
		session, err := service.Exchange(ctx, in.Body.Code, in.Body.Verifier)
		if err != nil {
			return nil, signInError(err)
		}
		return &sessionOutput{CacheControl: "no-store", Body: session}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "revokeSession", Method: http.MethodDelete, Path: "/v1/auth/session",
		Tags: []string{"auth"}, Summary: "Revoke the current phone session",
		Security: bearerSecurity, DefaultStatus: http.StatusNoContent, Errors: []int{401, 403, 503},
	}, func(ctx context.Context, _ *struct{}) (*struct{}, error) {
		principal, _ := PrincipalFromContext(ctx)
		if principal.TokenKind != "session" {
			return nil, signInError(ErrSignInAccess)
		}
		if service == nil {
			return nil, signInError(nil)
		}
		if err := service.Revoke(ctx, principal.TokenID); err != nil {
			return nil, signInError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "issueSyncToken", Method: http.MethodPost, Path: "/v1/auth/sync-token",
		Tags: []string{"auth"}, Summary: "Obtain short-lived credentials for PowerSync",
		Security: bearerSecurity, Errors: []int{401, 403, 503},
	}, func(ctx context.Context, _ *struct{}) (*syncTokenOutput, error) {
		principal, _ := PrincipalFromContext(ctx)
		if principal.TokenKind != "session" {
			return nil, signInError(ErrSignInAccess)
		}
		if service == nil {
			return nil, signInError(nil)
		}
		token, err := service.SyncToken(principal.ProfileID)
		if err != nil {
			return nil, signInError(err)
		}
		return &syncTokenOutput{CacheControl: "no-store", Body: token}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "getSigningKeys", Method: http.MethodGet, Path: "/.well-known/jwks.json",
		Tags: []string{"auth"}, Summary: "Get the public keys for verifying PowerSync tokens",
		Errors: []int{503},
	}, func(_ context.Context, _ *struct{}) (*jwksOutput, error) {
		if service == nil {
			return nil, signInError(nil)
		}
		return &jwksOutput{Body: service.Keys()}, nil
	})
}
