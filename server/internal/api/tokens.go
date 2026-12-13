package api

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"net/http"
	"strings"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

type apiTokenInfo struct {
	ID         uuid.UUID  `json:"id" format:"uuid"`
	Name       string     `json:"name"`
	CreatedAt  time.Time  `json:"createdAt"`
	LastUsedAt *time.Time `json:"lastUsedAt,omitempty"`
	ExpiresAt  *time.Time `json:"expiresAt,omitempty"`
}

type listAPITokensOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         struct {
		Items []apiTokenInfo `json:"items" nullable:"false"`
	}
}

type createAPITokenInput struct {
	Body struct {
		Name string `json:"name" minLength:"1" maxLength:"80"`
	}
}

type createAPITokenOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         struct {
		Info  apiTokenInfo `json:"info"`
		Token string       `json:"token" doc:"Bearer credential returned only on creation."`
	}
}

type apiTokenIDInput struct {
	ID uuid.UUID `path:"id" format:"uuid"`
}

func tokenProfile(ctx context.Context, db *store.Store) (uuid.UUID, error) {
	p, ok := PrincipalFromContext(ctx)
	if !ok || p.TokenKind != model.TokenKindSession {
		return uuid.Nil, huma.Error403Forbidden("an app session is required")
	}
	if db == nil {
		return uuid.Nil, huma.Error503ServiceUnavailable("token storage is unavailable")
	}
	return p.ProfileID, nil
}

func registerAPITokenRoutes(api huma.API, db *store.Store) {
	const path = "/v1/me/tokens"
	huma.Register(api, huma.Operation{
		OperationID: "listAPITokens", Method: http.MethodGet, Path: path,
		Summary: "List the signed-in profile's API tokens", Tags: []string{"auth"},
		Security: bearerSecurity, Errors: []int{401, 403, 503},
	}, func(ctx context.Context, _ *struct{}) (*listAPITokensOutput, error) {
		profileID, err := tokenProfile(ctx, db)
		if err != nil {
			return nil, err
		}
		rows, err := db.Queries().ListProfileAPITokens(ctx, profileID)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("could not list API tokens")
		}
		out := &listAPITokensOutput{CacheControl: "no-store"}
		out.Body.Items = make([]apiTokenInfo, 0, len(rows))
		for _, row := range rows {
			out.Body.Items = append(out.Body.Items, apiTokenInfo{ID: row.ID, Name: row.Name, CreatedAt: row.CreatedAt, LastUsedAt: row.LastUsedAt, ExpiresAt: row.ExpiresAt})
		}
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "createAPIToken", Method: http.MethodPost, Path: path,
		Summary: "Create an API token for the signed-in profile", Tags: []string{"auth"},
		DefaultStatus: http.StatusCreated, MaxBodyBytes: 4096,
		Security: bearerSecurity, Errors: []int{400, 401, 403, 503},
	}, func(ctx context.Context, input *createAPITokenInput) (*createAPITokenOutput, error) {
		profileID, err := tokenProfile(ctx, db)
		if err != nil {
			return nil, err
		}
		name := strings.TrimSpace(input.Body.Name)
		if name == "" {
			return nil, huma.Error400BadRequest("token name is required")
		}
		var secret [32]byte
		rand.Read(secret[:])
		token := "quay_" + base64.RawURLEncoding.EncodeToString(secret[:])
		digest := sha256.Sum256([]byte(token))
		row, err := db.Queries().CreateToken(ctx, sqlcgen.CreateTokenParams{
			ProfileID: profileID, Kind: model.TokenKindAPI, Name: name, Hash: digest[:],
		})
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("could not create API token")
		}
		out := &createAPITokenOutput{CacheControl: "no-store"}
		out.Body.Info = apiTokenInfo{ID: row.ID, Name: row.Name, CreatedAt: row.CreatedAt}
		out.Body.Token = token
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "revokeAPIToken", Method: http.MethodDelete, Path: path + "/{id}",
		Summary: "Revoke one of the signed-in profile's API tokens", Tags: []string{"auth"},
		DefaultStatus: http.StatusNoContent, Security: bearerSecurity, Errors: []int{401, 403, 404, 503},
	}, func(ctx context.Context, input *apiTokenIDInput) (*struct{}, error) {
		profileID, err := tokenProfile(ctx, db)
		if err != nil {
			return nil, err
		}
		count, err := db.Queries().RevokeProfileAPIToken(ctx, sqlcgen.RevokeProfileAPITokenParams{ID: input.ID, ProfileID: profileID})
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("could not revoke API token")
		}
		if count == 0 {
			return nil, huma.Error404NotFound("API token not found")
		}
		return nil, nil
	})
}
