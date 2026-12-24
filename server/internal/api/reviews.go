package api

import (
	"context"
	"net/http"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
)

// TitleReviewDTO is one review of a title.
type TitleReviewDTO struct {
	ID        string    `json:"id" doc:"The review's TMDB ID."`
	Author    string    `json:"author" doc:"Name of the TMDB member who wrote it."`
	Rating    *float64  `json:"rating,omitempty" minimum:"0" maximum:"10" doc:"The author's own rating out of 10, when they gave one."`
	CreatedAt time.Time `json:"createdAt" format:"date-time" doc:"When it was written."`
	Text      string    `json:"text" doc:"The review as written by a stranger: show it as plain text, never as Markdown or HTML."`
	Spoilers  bool      `json:"spoilers" doc:"Whether the author mentions spoilers; apps hide the text until the reader opens it."`
	URL       string    `json:"url" format:"uri" doc:"The review on TMDB."`
}

type titleReviewsInput struct {
	TitleID  uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
	Language string    `query:"lang" default:"en-US" doc:"TMDB language tag; reviews in it come before the English ones."`
}

type titleReviewsOutput struct {
	Body struct {
		Items []TitleReviewDTO `json:"items" nullable:"false" doc:"The newest reviews, at most 20; empty when nobody wrote one."`
	}
}

// registerReviewRoutes lists what TMDB members wrote about a title. Nothing of it is stored.
func registerReviewRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "listTitleReviews",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/titles/{titleId}/reviews",
		Summary:     "List TMDB members' reviews of a title",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
		Errors:      []int{401, 404, 503},
	}, func(ctx context.Context, input *titleReviewsInput) (*titleReviewsOutput, error) {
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
		reviews, err := deps.Episodes.TMDB.Reviews(ctx, mediaType, title.TmdbID, input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("TMDB reviews failed", err)
		}
		out := &titleReviewsOutput{}
		out.Body.Items = make([]TitleReviewDTO, 0, len(reviews))
		for _, r := range reviews {
			out.Body.Items = append(out.Body.Items, TitleReviewDTO{
				ID: r.ID, Author: r.Author, Rating: r.Rating, CreatedAt: r.CreatedAt, Text: r.Text,
				Spoilers: r.Spoilers, URL: r.URL(),
			})
		}
		return out, nil
	})
}
