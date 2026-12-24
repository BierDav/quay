package api

import (
	"context"
	"errors"
	"log/slog"
	"net/http"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/skipdb"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

type markerIDInput struct {
	ID   uuid.UUID        `path:"id" format:"uuid"`
	Kind model.MarkerKind `path:"kind" enum:"intro,recap,outro,preview"`
}

type putMarkerInput struct {
	ID   uuid.UUID        `path:"id" format:"uuid"`
	Kind model.MarkerKind `path:"kind" enum:"intro,recap,outro,preview"`
	Body media.MarkerInterval
}

type introInput struct {
	ID   uuid.UUID `path:"id" format:"uuid"`
	Body media.MarkerInterval
}

type contributionOutput struct {
	Body struct {
		Status skipdb.Status `json:"status" enum:"approved,pending" doc:"Whether everyone gets the skip now, or once a moderator approved it."`
	}
}

// registerMarkerRoutes serves the skips set by hand in the player.
func registerMarkerRoutes(api huma.API, service *media.Service, contributor *skipdb.Contributor) {
	set := func(ctx context.Context, id uuid.UUID, kind model.MarkerKind, interval *media.MarkerInterval) (*struct{}, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		if err := service.SetMarker(ctx, id, kind, interval); err != nil {
			return nil, mediaError(err)
		}
		return nil, nil
	}
	huma.Register(api, huma.Operation{
		OperationID: "putVideoMarker", Method: http.MethodPut, Path: "/v1/videos/{id}/markers/{kind}",
		Summary: "Set a skip by hand, instead of SkipDB's", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{400, 401, 404, 422, 503},
	}, func(ctx context.Context, input *putMarkerInput) (*struct{}, error) {
		return set(ctx, input.ID, input.Kind, &input.Body)
	})
	huma.Register(api, huma.Operation{
		OperationID: "deleteVideoMarker", Method: http.MethodDelete, Path: "/v1/videos/{id}/markers/{kind}",
		Summary: "Remove a skip set by hand", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{401, 404, 422, 503},
	}, func(ctx context.Context, input *markerIDInput) (*struct{}, error) {
		return set(ctx, input.ID, input.Kind, nil)
	})
	huma.Register(api, huma.Operation{
		OperationID: "contributeVideoMarker", Method: http.MethodPost, Path: "/v1/videos/{id}/markers/{kind}/contribution",
		Summary: "Contribute a skip set by hand to SkipDB", Tags: []string{"videos"}, Security: bearerSecurity,
		Description: "SkipDB publishes it under the ODbL 1.0. The error's detail says why SkipDB refused one.",
		Errors:      []int{401, 404, 409, 422, 502, 503},
	}, func(ctx context.Context, input *markerIDInput) (*contributionOutput, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		if contributor == nil {
			return nil, huma.Error409Conflict("this server has no SkipDB key")
		}
		skip, err := service.DB.Queries().GetManualSkip(ctx, sqlcgen.GetManualSkipParams{VideoID: input.ID, Kind: input.Kind})
		if err != nil {
			return nil, mediaError(err)
		}
		status, err := contributor.Contribute(ctx, input.Kind, skip)
		var rejected *skipdb.RejectedError
		switch {
		case errors.As(err, &rejected), errors.Is(err, skipdb.ErrNotListed):
			return nil, huma.Error422UnprocessableEntity(err.Error())
		case err != nil:
			slog.Warn("could not contribute a skip to SkipDB", "video_id", input.ID, "kind", input.Kind, "error", err)
			return nil, huma.Error502BadGateway("SkipDB is unavailable")
		}
		out := &contributionOutput{}
		out.Body.Status = status
		return out, nil
	})

	// For apps from before there were other kinds to set.
	huma.Register(api, huma.Operation{
		OperationID: "putVideoIntro", Method: http.MethodPut, Path: "/v1/videos/{id}/intro", Deprecated: true,
		Summary: "Set an intro marker from playback", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{400, 401, 404, 503},
	}, func(ctx context.Context, input *introInput) (*struct{}, error) {
		return set(ctx, input.ID, model.MarkerKindIntro, &input.Body)
	})
	huma.Register(api, huma.Operation{
		OperationID: "deleteVideoIntro", Method: http.MethodDelete, Path: "/v1/videos/{id}/intro", Deprecated: true,
		Summary: "Remove a manual intro marker", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{401, 404, 503},
	}, func(ctx context.Context, input *videoIDInput) (*struct{}, error) {
		return set(ctx, input.ID, model.MarkerKindIntro, nil)
	})
}
