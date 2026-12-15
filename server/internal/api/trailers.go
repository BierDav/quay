package api

import (
	"context"
	"net/http"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
)

type titleTrailerInput struct {
	TitleID  uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
	Language string    `query:"lang" default:"en-US" doc:"Preferred TMDB language tag."`
}

type titleTrailerOutput struct {
	Body struct {
		YoutubeID string `json:"youtubeId" doc:"YouTube video ID of the trailer."`
		Name      string `json:"name" doc:"The trailer's name on TMDB."`
	}
}

// registerTrailerRoutes names a title's trailer. Clients stream it from YouTube themselves; the server never
// touches the video.
func registerTrailerRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "getTitleTrailer",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/titles/{titleId}/trailer",
		Summary:     "Find a title's YouTube trailer",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
		Errors:      []int{401, 404, 503},
	}, func(ctx context.Context, input *titleTrailerInput) (*titleTrailerOutput, error) {
		if deps.Store == nil || deps.Episodes == nil || deps.Episodes.TMDB == nil {
			return nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
		}
		title, err := deps.Store.Queries().GetTitleByID(ctx, input.TitleID)
		if err != nil {
			if store.IsNotFound(err) {
				return nil, huma.Error404NotFound("title not found")
			}
			return nil, huma.Error500InternalServerError("failed to load title", err)
		}
		mediaType := "movie"
		if title.Kind == model.TitleKindShow {
			mediaType = "tv"
		}
		video, ok, err := deps.Episodes.TMDB.Trailer(ctx, mediaType, title.TmdbID, input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("TMDB videos failed", err)
		}
		if !ok {
			return nil, huma.Error404NotFound("title has no trailer")
		}
		out := &titleTrailerOutput{}
		out.Body.YoutubeID = video.Key
		out.Body.Name = video.Name
		return out, nil
	})
}
