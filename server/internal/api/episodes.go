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

type readyEpisodesInput struct {
	IMDbID string `query:"imdbId" required:"true" pattern:"^tt[0-9]{7,16}$"`
}

type readyEpisode struct {
	Season  int32 `json:"seasonNumber"`
	Episode int32 `json:"episodeNumber"`
}

type readyEpisodesOutput struct {
	Body struct {
		Episodes []readyEpisode `json:"episodes" nullable:"false"`
	}
}

func registerEpisodeRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "listReadyEpisodes", Method: http.MethodGet, Path: "/v1/catalog/episodes/ready",
		Summary: "List ready episodes by IMDb show ID, including archived videos",
		Tags:    []string{"catalog"}, Security: bearerSecurity, Errors: []int{401, 422, 503},
	}, func(ctx context.Context, input *readyEpisodesInput) (*readyEpisodesOutput, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		rows, err := deps.Store.Queries().ListReadyEpisodesByIMDb(ctx, &input.IMDbID)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("episode availability is unavailable")
		}
		out := &readyEpisodesOutput{}
		out.Body.Episodes = make([]readyEpisode, 0, len(rows))
		for _, row := range rows {
			out.Body.Episodes = append(out.Body.Episodes, readyEpisode{Season: row.SeasonNumber, Episode: row.EpisodeNumber})
		}
		return out, nil
	})

	episodes := deps.Episodes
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
