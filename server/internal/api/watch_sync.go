package api

import (
	"context"
	"errors"
	"net/http"

	"github.com/danielgtaylor/huma/v2"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/watchsync"
)

const watchSyncPath = "/v1/me/watch-sync"

type watchSyncLinkInput struct {
	Body struct {
		Email    string `json:"email" doc:"SerienStream login email."`
		Password string `json:"password" format:"password" doc:"SerienStream login password."`
	}
}

type watchSyncStatusOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         watchsync.LinkStatus
}

func watchSyncPrincipal(ctx context.Context, service *watchsync.Service) (Principal, error) {
	p, _ := PrincipalFromContext(ctx)
	if p.TokenKind != model.TokenKindSession {
		return Principal{}, huma.Error403Forbidden("an app session is required")
	}
	if service == nil {
		return Principal{}, huma.Error503ServiceUnavailable("watch sync is unavailable")
	}
	return p, nil
}

func registerWatchSyncRoutes(api huma.API, service *watchsync.Service) {
	huma.Register(api, huma.Operation{
		OperationID: "getWatchSyncStatus", Method: http.MethodGet, Path: watchSyncPath,
		Summary: "Get the signed-in profile's SerienStream link and sync status",
		Tags:    []string{"auth"}, Security: bearerSecurity, Errors: []int{401, 403, 503},
	}, func(ctx context.Context, _ *struct{}) (*watchSyncStatusOutput, error) {
		profile, err := watchSyncPrincipal(ctx, service)
		if err != nil {
			return nil, err
		}
		status, err := service.Status(ctx, profile.ProfileID)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("watch sync is unavailable")
		}
		return &watchSyncStatusOutput{CacheControl: "no-store", Body: status}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "linkWatchSyncAccount", Method: http.MethodPut, Path: watchSyncPath,
		Summary: "Connect a SerienStream account to the signed-in profile",
		Tags:    []string{"auth"}, Security: bearerSecurity, DefaultStatus: http.StatusNoContent,
		MaxBodyBytes: 4096, Errors: []int{400, 401, 403, 502, 503},
	}, func(ctx context.Context, input *watchSyncLinkInput) (*struct{}, error) {
		profile, err := watchSyncPrincipal(ctx, service)
		if err != nil {
			return nil, err
		}
		err = service.Link(ctx, profile.ProfileID, input.Body.Email, input.Body.Password)
		switch {
		case errors.Is(err, watchsync.ErrCredentials):
			return nil, huma.Error400BadRequest("SerienStream did not accept the credentials")
		case errors.Is(err, watchsync.ErrProvider):
			return nil, huma.Error502BadGateway("SerienStream is unavailable")
		case err != nil:
			return nil, huma.Error503ServiceUnavailable("could not save the SerienStream link")
		default:
			return nil, nil
		}
	})

	huma.Register(api, huma.Operation{
		OperationID: "unlinkWatchSyncAccount", Method: http.MethodDelete, Path: watchSyncPath,
		Summary: "Disconnect the signed-in profile's SerienStream account",
		Tags:    []string{"auth"}, Security: bearerSecurity, DefaultStatus: http.StatusNoContent,
		Errors: []int{401, 403, 503},
	}, func(ctx context.Context, _ *struct{}) (*struct{}, error) {
		profile, err := watchSyncPrincipal(ctx, service)
		if err != nil {
			return nil, err
		}
		if err := service.Unlink(ctx, profile.ProfileID); err != nil {
			return nil, huma.Error503ServiceUnavailable("could not remove the SerienStream link")
		}
		return nil, nil
	})
}
