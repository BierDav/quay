package api

import (
	"context"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
)

// CatalogItemDTO is a TMDB movie or TV show returned by search, trending, or recommendations.
type CatalogItemDTO struct {
	TmdbID        int32           `json:"tmdbId" doc:"TMDB numeric identifier."`
	Kind          model.TitleKind `json:"kind" enum:"movie,show" doc:"Movie or show."`
	Name          string          `json:"name" doc:"Localized display title."`
	OriginalTitle string          `json:"originalTitle" doc:"Original title from TMDB."`
	Overview      string          `json:"overview" doc:"Plot synopsis."`
	Year          *int32          `json:"year,omitempty" doc:"Release or first-air year."`
	Poster        *string         `json:"poster,omitempty" doc:"TMDB poster path."`
	Backdrop      *string         `json:"backdrop,omitempty" doc:"TMDB backdrop path."`
	VoteAverage   float64         `json:"voteAverage" doc:"TMDB community rating (0-10)."`
}

type catalogItemsOutput struct {
	Body struct {
		Items []CatalogItemDTO `json:"items" nullable:"false" doc:"Matching catalog items."`
	}
}

type searchCatalogInput struct {
	Query    string `query:"q" minLength:"1" maxLength:"200" doc:"Search query."`
	Language string `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type trendingCatalogInput struct {
	Language string `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type titleRecommendationsInput struct {
	TitleID  uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
	Language string    `query:"lang" default:"en-US" doc:"TMDB language tag."`
}

type syncSeasonsInput struct {
	TitleID uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
}

type syncSeasonsOutput struct {
	Body struct {
		EpisodeCount int `json:"episodeCount" doc:"Number of episodes synced from TMDB."`
	}
}

type importTMDBInput struct {
	Body struct {
		Kind   model.TitleKind `json:"kind" enum:"movie,show" doc:"Movie or show."`
		TmdbID int32           `json:"tmdbId" minimum:"1" doc:"TMDB numeric identifier."`
	}
}

type importTMDBOutput struct {
	Body struct {
		TitleID uuid.UUID `json:"titleId" format:"uuid" doc:"Imported or existing Quay title UUID."`
	}
}

type putTitlePreferenceInput struct {
	TitleID uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
	Body    struct {
		Watchlisted bool   `json:"watchlisted" doc:"Whether the title is in the user's watchlist."`
		Watched     bool   `json:"watched" doc:"Whether the user marked the title as watched."`
		Rating      *int16 `json:"rating,omitempty" minimum:"-1" maximum:"1" doc:"1 for like, -1 for dislike, omitted for neutral."`
	}
}

type titlePreferenceOutput struct {
	Body struct {
		TitleID     uuid.UUID `json:"titleId" format:"uuid"`
		Watchlisted bool      `json:"watchlisted"`
		Watched     bool      `json:"watched"`
		Rating      *int16    `json:"rating,omitempty"`
	}
}

func registerCatalogRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "searchCatalog",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/search",
		Summary:     "Search all movies and TV shows via TMDB",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *searchCatalogInput) (*catalogItemsOutput, error) {
		if deps.Episodes == nil || deps.Episodes.TMDB == nil {
			return nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
		}
		items, err := deps.Episodes.TMDB.SearchMulti(ctx, strings.TrimSpace(input.Query), input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("TMDB search failed", err)
		}
		out := &catalogItemsOutput{}
		out.Body.Items = mapCatalogItems(items)
		rememberArtwork(ctx, deps, out.Body.Items)
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "listTrendingCatalog",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/trending",
		Summary:     "List weekly trending movies and TV shows via TMDB",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *trendingCatalogInput) (*catalogItemsOutput, error) {
		if deps.Episodes == nil || deps.Episodes.TMDB == nil {
			return nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
		}
		items, err := deps.Episodes.TMDB.Trending(ctx, input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("TMDB trending failed", err)
		}
		out := &catalogItemsOutput{}
		out.Body.Items = mapCatalogItems(items)
		rememberArtwork(ctx, deps, out.Body.Items)
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "listTitleRecommendations",
		Method:      http.MethodGet,
		Path:        "/v1/catalog/titles/{titleId}/recommendations",
		Summary:     "List TMDB recommendations for a title",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *titleRecommendationsInput) (*catalogItemsOutput, error) {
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
		items, err := deps.Episodes.TMDB.Recommendations(ctx, mediaType, title.TmdbID, input.Language)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("TMDB recommendations failed", err)
		}
		out := &catalogItemsOutput{}
		out.Body.Items = mapCatalogItems(items)
		rememberArtwork(ctx, deps, out.Body.Items)
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "syncShowSeasons",
		Method:      http.MethodPost,
		Path:        "/v1/catalog/titles/{titleId}/sync-seasons",
		Summary:     "Sync all TMDB seasons and episodes for a show",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *syncSeasonsInput) (*syncSeasonsOutput, error) {
		if deps.Episodes == nil {
			return nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
		}
		count, err := deps.Episodes.SyncShowSeasons(ctx, input.TitleID)
		if err != nil {
			if store.IsNotFound(err) {
				return nil, huma.Error404NotFound("title not found")
			}
			return nil, huma.Error503ServiceUnavailable("failed to sync seasons", err)
		}
		out := &syncSeasonsOutput{}
		out.Body.EpisodeCount = count
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "importTMDBTitle",
		Method:      http.MethodPost,
		Path:        "/v1/catalog/import",
		Summary:     "Import a TMDB movie or show into Quay's catalog",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *importTMDBInput) (*importTMDBOutput, error) {
		if deps.Episodes == nil {
			return nil, huma.Error503ServiceUnavailable("TMDB catalog is unavailable")
		}
		id, err := deps.Episodes.ImportTMDBTitle(ctx, input.Body.Kind, input.Body.TmdbID)
		if err != nil {
			return nil, huma.Error503ServiceUnavailable("failed to import TMDB title", err)
		}
		out := &importTMDBOutput{}
		out.Body.TitleID = id
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "putTitlePreference",
		Method:      http.MethodPut,
		Path:        "/v1/preferences/{titleId}",
		Summary:     "Update watchlist, watched, and rating state for a title",
		Tags:        []string{"progress"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *putTitlePreferenceInput) (*titlePreferenceOutput, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		var rating *int64
		if input.Body.Rating != nil {
			v := int64(*input.Body.Rating)
			rating = &v
		}
		rowID := uuid.NewSHA1(uuid.NameSpaceOID, []byte("quay:pref:"+p.ProfileID.String()+":"+input.TitleID.String()))
		row, err := deps.Store.Queries().UpsertTitlePreference(ctx, sqlcgen.UpsertTitlePreferenceParams{
			ID:          rowID,
			ProfileID:   p.ProfileID,
			TitleID:     input.TitleID,
			Watchlisted: input.Body.Watchlisted,
			Watched:     input.Body.Watched,
			Rating:      rating,
		})
		if err != nil {
			return nil, huma.Error500InternalServerError("failed to save preference", err)
		}
		out := &titlePreferenceOutput{}
		out.Body.TitleID = row.TitleID
		out.Body.Watchlisted = row.Watchlisted
		out.Body.Watched = row.Watched
		if row.Rating != nil {
			switch *row.Rating {
			case -1:
				v := int16(-1)
				out.Body.Rating = &v
			case 1:
				v := int16(1)
				out.Body.Rating = &v
			}
		}
		return out, nil
	})
}

func mapCatalogItems(raw []tmdb.CatalogItem) []CatalogItemDTO {
	items := make([]CatalogItemDTO, 0, len(raw))
	for _, r := range raw {
		var kind model.TitleKind
		var name, orig, date string
		switch r.MediaType {
		case "movie":
			kind = model.TitleKindMovie
			name, orig, date = r.Title, r.OriginalTitle, r.ReleaseDate
		case "tv":
			kind = model.TitleKindShow
			name, orig, date = r.Name, r.OriginalName, r.FirstAirDate
		default:
			continue
		}
		if name == "" {
			name = orig
		}
		var year *int32
		if len(date) >= 4 {
			if y, err := catalog.ParseYear(date[:4]); err == nil {
				year = &y
			}
		}
		var poster, backdrop *string
		if r.PosterPath != "" {
			p := r.PosterPath
			poster = &p
		}
		if r.BackdropPath != "" {
			b := r.BackdropPath
			backdrop = &b
		}
		items = append(items, CatalogItemDTO{
			TmdbID:        r.ID,
			Kind:          kind,
			Name:          name,
			OriginalTitle: orig,
			Overview:      r.Overview,
			Year:          year,
			Poster:        poster,
			Backdrop:      backdrop,
			VoteAverage:   r.VoteAverage,
		})
	}
	return items
}

// Only keep paths from the authenticated profile's results. Neither a slow
// database nor the image CDN should hold up a catalog response.
func rememberArtwork(ctx context.Context, deps Dependencies, items []CatalogItemDTO) {
	principal, ok := PrincipalFromContext(ctx)
	if !ok || deps.Store == nil {
		return
	}
	paths := make([]string, 0, len(items)*2)
	for _, item := range items {
		if item.Poster != nil {
			paths = append(paths, *item.Poster)
		}
		if item.Backdrop != nil {
			paths = append(paths, *item.Backdrop)
		}
	}
	if len(paths) == 0 {
		return
	}
	go func() {
		job, cancel := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer cancel()
		if err := deps.Store.Queries().RememberCatalogImages(job, sqlcgen.RememberCatalogImagesParams{
			ProfileID: principal.ProfileID, Paths: paths,
		}); err != nil {
			slog.Warn("queue catalog artwork", "error", err)
		}
	}()
}
