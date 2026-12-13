package api

import (
	"context"
	"errors"
	"net/http"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/tmdb"
)

type resolveEpisodeInput struct {
	Body struct {
		IMDbID  string `json:"imdbId" pattern:"^tt[0-9]{7,16}$"`
		Season  int32  `json:"seasonNumber" minimum:"0"`
		Episode int32  `json:"episodeNumber" minimum:"0"`
	}
}

type resolveEpisodeOutput struct {
	Body struct {
		TitleID   uuid.UUID `json:"titleId" format:"uuid"`
		EpisodeID uuid.UUID `json:"episodeId" format:"uuid"`
	}
}

func registerEpisodeRoutes(api huma.API, episodes *catalog.Episodes) {
	huma.Register(api, huma.Operation{
		OperationID: "resolveShowEpisode", Method: http.MethodPost, Path: "/v1/catalog/episodes/resolve",
		Summary: "Resolve or import a show episode by IMDb show ID and episode number",
		Tags:    []string{"catalog"}, Security: bearerSecurity, Errors: []int{400, 401, 404, 503},
	}, func(ctx context.Context, input *resolveEpisodeInput) (*resolveEpisodeOutput, error) {
		if episodes == nil {
			return nil, huma.Error503ServiceUnavailable("episode metadata is unavailable")
		}
		slot, err := episodes.Resolve(ctx, input.Body.IMDbID, input.Body.Season, input.Body.Episode)
		switch {
		case errors.Is(err, catalog.ErrEpisodeInput):
			return nil, huma.Error400BadRequest("invalid show identifier or episode number")
		case errors.Is(err, tmdb.ErrNotFound):
			return nil, huma.Error404NotFound("show episode not found")
		case err != nil:
			return nil, huma.Error503ServiceUnavailable("episode metadata is unavailable")
		}
		out := &resolveEpisodeOutput{}
		out.Body.TitleID = slot.TitleID
		out.Body.EpisodeID = slot.EpisodeID
		return out, nil
	})
}
