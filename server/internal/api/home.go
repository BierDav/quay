package api

import (
	"context"
	"errors"
	"net/http"
	"sync"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/home"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/tmdb"
)

// HomeRowDTO is one row of the home feed.
type HomeRowDTO struct {
	Title  string           `json:"title" doc:"Row heading."`
	Style  string           `json:"style" enum:"poster,landscape,top10,spotlight" doc:"How the row is drawn."`
	Source string           `json:"source" doc:"Catalog source; pass it to listCatalogSource to page through the whole list."`
	Items  []CatalogItemDTO `json:"items" nullable:"false" doc:"The first titles of the row."`
}

// HeroItemDTO is one featured title of the home carousel.
type HeroItemDTO struct {
	CatalogItemDTO
	Tagline             string     `json:"tagline,omitempty" doc:"Localized tagline."`
	Logo                *string    `json:"logo,omitempty" doc:"TMDB title logo path."`
	Genres              []string   `json:"genres" nullable:"false" doc:"Genre names."`
	RottenTomatoes      *int32     `json:"rottenTomatoes,omitempty" minimum:"0" maximum:"100" doc:"Tomatometer percentage."`
	AgeRating           *string    `json:"ageRating,omitempty" doc:"Age rating as certified for the viewer's region, such as 12, FSK 16 or PG."`
	MinimumAge          *int32     `json:"minimumAge,omitempty" minimum:"0" doc:"Youngest age the age rating admits, when it names one."`
	TitleID             *uuid.UUID `json:"titleId,omitempty" format:"uuid" doc:"Quay title, when the title is in the library."`
	PreviewVideoID      *uuid.UUID `json:"previewVideoId,omitempty" format:"uuid" doc:"Video to play as a muted preview."`
	PreviewStartSeconds float64    `json:"previewStartSeconds" doc:"Where the preview starts, in seconds."`
}

type homeFeedInput struct {
	Page     int    `query:"page" minimum:"0" maximum:"1000" default:"0" doc:"Zero-based feed page."`
	Language string `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type homeFeedOutput struct {
	Body struct {
		Rows     []HomeRowDTO `json:"rows" nullable:"false" doc:"Rows of this page; may be empty while more pages follow."`
		NextPage *int         `json:"nextPage,omitempty" doc:"Next page to request, absent at the end of the feed."`
	}
}

type homeHeroInput struct {
	Language string `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type homeHeroOutput struct {
	Body struct {
		Items []HeroItemDTO `json:"items" nullable:"false" doc:"Featured titles."`
	}
}

type catalogSourceInput struct {
	Source   string `query:"source" minLength:"1" maxLength:"400" doc:"Catalog source from a home row."`
	Page     int32  `query:"page" minimum:"1" maximum:"500" default:"1" doc:"One-based page."`
	Language string `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type catalogSourceOutput struct {
	Body struct {
		Items      []CatalogItemDTO `json:"items" nullable:"false" doc:"Titles on this page."`
		Page       int32            `json:"page" doc:"This page."`
		TotalPages int32            `json:"totalPages" doc:"Number of pages available."`
	}
}

type titleRatingsInput struct {
	TitleID  uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
	Language string    `query:"lang" default:"en-US" doc:"TMDB language tag; a region in it picks whose age rating comes first."`
}

type titleRatingsOutput struct {
	Body struct {
		RottenTomatoes *int32  `json:"rottenTomatoes,omitempty" minimum:"0" maximum:"100" doc:"Tomatometer percentage."`
		AgeRating      *string `json:"ageRating,omitempty" doc:"Age rating as certified for the viewer's region, such as 12, FSK 16 or PG."`
		MinimumAge     *int32  `json:"minimumAge,omitempty" minimum:"0" doc:"Youngest age the age rating admits, when it names one."`
	}
}

func registerHomeRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "listHomeFeed",
		Method:      http.MethodGet,
		Path:        "/v1/home/feed",
		Summary:     "List a page of personalized home rows",
		Description: "The feed is nearly endless: keep requesting nextPage while the user scrolls.",
		Tags:        []string{"home"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *homeFeedInput) (*homeFeedOutput, error) {
		profile, err := homeProfile(ctx, deps)
		if err != nil {
			return nil, err
		}
		rows, more, err := deps.Home.Feed(ctx, profile, input.Language, input.Page)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("failed to build the home feed", err)
		}
		out := &homeFeedOutput{}
		out.Body.Rows = make([]HomeRowDTO, 0, len(rows))
		var artwork []CatalogItemDTO
		for _, r := range rows {
			items := mapCatalogItems(r.Items)
			out.Body.Rows = append(out.Body.Rows, HomeRowDTO{
				Title: r.Title, Style: string(r.Style), Source: r.Source, Items: items,
			})
			artwork = append(artwork, items...)
		}
		rememberArtwork(ctx, deps, artwork)
		if more {
			next := input.Page + 1
			out.Body.NextPage = &next
		}
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "listHomeHero",
		Method:      http.MethodGet,
		Path:        "/v1/home/hero",
		Summary:     "List featured titles for the home carousel",
		Tags:        []string{"home"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *homeHeroInput) (*homeHeroOutput, error) {
		profile, err := homeProfile(ctx, deps)
		if err != nil {
			return nil, err
		}
		items, err := deps.Home.Hero(ctx, profile, input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("failed to load featured titles", err)
		}
		out := &homeHeroOutput{}
		out.Body.Items = make([]HeroItemDTO, 0, len(items))
		artwork := make([]CatalogItemDTO, 0, len(items))
		for _, it := range items {
			hero := mapHeroItem(it)
			out.Body.Items = append(out.Body.Items, hero)
			artwork = append(artwork, hero.CatalogItemDTO)
		}
		rememberArtwork(ctx, deps, artwork)
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "listCatalogSource",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/list",
		Summary:     "Page through the whole list behind a home row",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
		Errors:      []int{400, 401, 503},
	}, func(ctx context.Context, input *catalogSourceInput) (*catalogSourceOutput, error) {
		profile, err := homeProfile(ctx, deps)
		if err != nil {
			return nil, err
		}
		page, err := deps.Home.List(ctx, profile, input.Source, input.Language, input.Page)
		if err != nil {
			if errors.Is(err, home.ErrInvalidSource) {
				return nil, huma.Error400BadRequest("unknown catalog source")
			}
			return nil, huma.Error503ServiceUnavailable("failed to load the catalog list", err)
		}
		out := &catalogSourceOutput{}
		out.Body.Items = mapCatalogItems(page.Results)
		rememberArtwork(ctx, deps, out.Body.Items)
		out.Body.Page = max(page.Page, input.Page)
		out.Body.TotalPages = page.TotalPages
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "getTitleRatings",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/titles/{titleId}/ratings",
		Summary:     "Get critic scores and the age rating of a title",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
		Errors:      []int{401, 404, 503},
	}, func(ctx context.Context, input *titleRatingsInput) (*titleRatingsOutput, error) {
		if deps.Store == nil || deps.Home == nil {
			return nil, huma.Error503ServiceUnavailable("ratings are unavailable")
		}
		title, err := deps.Store.Queries().GetTitleByID(ctx, input.TitleID)
		if err != nil {
			if store.IsNotFound(err) {
				return nil, huma.Error404NotFound("title not found")
			}
			return nil, huma.Error500InternalServerError("failed to load title", err)
		}
		// Both are best effort: a title without either simply shows neither.
		var score *int
		var cert *tmdb.Certification
		var wg sync.WaitGroup
		wg.Go(func() { score, _ = deps.Home.Tomatometer(ctx, title.Kind, title.TmdbID) })
		if deps.Home.TMDB != nil {
			wg.Go(func() {
				// Optional, so a slow TMDB never holds back the critic score for long.
				certCtx, cancel := context.WithTimeout(ctx, ageRatingBudget)
				defer cancel()
				cert, _ = deps.Home.AgeRating(certCtx, title.Kind, title.TmdbID, input.Language)
			})
		}
		wg.Wait()
		out := &titleRatingsOutput{}
		if score != nil {
			v := int32(*score) //nolint:gosec // Percentages fit in int32.
			out.Body.RottenTomatoes = &v
		}
		out.Body.AgeRating, out.Body.MinimumAge = ageRatingFields(cert)
		return out, nil
	})
}

// ageRatingBudget bounds the age-rating lookup on the ratings endpoint, like the hero's own decoration budget.
const ageRatingBudget = 4 * time.Second

func homeProfile(ctx context.Context, deps Dependencies) (uuid.UUID, error) {
	if deps.Home == nil || deps.Home.TMDB == nil {
		return uuid.Nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
	}
	p, ok := PrincipalFromContext(ctx)
	if !ok {
		return uuid.Nil, huma.Error401Unauthorized("authentication required")
	}
	return p.ProfileID, nil
}

func mapHeroItem(it home.HeroItem) HeroItemDTO {
	dto := HeroItemDTO{
		CatalogItemDTO: CatalogItemDTO{
			TmdbID: it.TmdbID, Kind: model.TitleKindMovie, Name: it.Name, OriginalTitle: it.OriginalTitle,
			Overview: it.Overview, Year: it.Year, VoteAverage: it.VoteAverage,
		},
		Tagline: it.Tagline, Genres: it.Genres, TitleID: it.TitleID, PreviewVideoID: it.PreviewVideoID,
		PreviewStartSeconds: it.PreviewStartSeconds,
	}
	if it.Media == "tv" {
		dto.Kind = model.TitleKindShow
	}
	if dto.Genres == nil {
		dto.Genres = []string{}
	}
	if it.Poster != "" {
		p := it.Poster
		dto.Poster = &p
	}
	if it.Backdrop != "" {
		b := it.Backdrop
		dto.Backdrop = &b
	}
	if it.Logo != "" {
		l := it.Logo
		dto.Logo = &l
	}
	if it.RottenTomatoes != nil {
		v := int32(*it.RottenTomatoes) //nolint:gosec // Percentages fit in int32.
		dto.RottenTomatoes = &v
	}
	dto.AgeRating, dto.MinimumAge = ageRatingFields(it.AgeRating)
	return dto
}

// ageRatingFields maps an age rating to its label and minimum age as the API returns them; nil for none.
func ageRatingFields(cert *tmdb.Certification) (label *string, minimumAge *int32) {
	if cert == nil {
		return nil, nil
	}
	l := cert.Label
	if cert.MinimumAge != nil {
		v := int32(*cert.MinimumAge) //nolint:gosec // Ages fit in int32.
		minimumAge = &v
	}
	return &l, minimumAge
}
