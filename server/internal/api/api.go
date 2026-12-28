// Package api wires Quay's HTTP routes using Huma v2 over Go's standard net/http
// ServeMux, generating the OpenAPI 3.1 contract directly from typed handlers.
package api

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"math"
	"net/http"
	"net/netip"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/danielgtaylor/huma/v2"
	"github.com/danielgtaylor/huma/v2/adapters/humago"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgconn"

	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/connect"
	"github.com/BierDav/quay/server/internal/home"
	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/skipdb"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/watchsync"
)

// ErrInvalidToken is returned by Authenticator implementations when a bearer
// token is unknown, revoked, or expired. All other errors are treated as
// transient backend failures (HTTP 503) so database failovers never cause
// clients to sign out or purge offline downloads.
var ErrInvalidToken = errors.New("invalid or expired token")

const maxClientClockSkew = 5 * time.Minute

// Authenticator resolves a bearer token into an authenticated Profile.
type Authenticator interface {
	Authenticate(ctx context.Context, bearerToken string) (Principal, error)
}

// Principal identifies the profile making an authenticated API request.
type Principal struct {
	TokenID     uuid.UUID
	TokenKind   model.TokenKind
	ProfileID   uuid.UUID
	Username    string
	DisplayName *string
	AvatarURL   *string
	// AvatarBlurHash previews AvatarURL, once the server has computed it.
	AvatarBlurHash *string
}

type principalContextKey struct{}

// WithPrincipal attaches an authenticated Principal to ctx.
func WithPrincipal(ctx context.Context, p Principal) context.Context {
	return context.WithValue(ctx, principalContextKey{}, p)
}

// PrincipalFromContext retrieves the authenticated Principal from ctx.
func PrincipalFromContext(ctx context.Context) (Principal, bool) {
	p, ok := ctx.Value(principalContextKey{}).(Principal)
	return p, ok
}

// Dependencies holds the collaborators needed to serve Quay's HTTP API.
// In schema-only mode (`quay openapi`), Store and Auth may be nil.
type Dependencies struct {
	Store  *store.Store
	Auth   Authenticator
	SignIn SignInService
	// Pairing signs TVs in from another device; nil answers its routes with 503.
	Pairing   PairingService
	WatchSync *watchsync.Service
	Media     *media.Service
	Episodes  *catalog.Episodes
	Home      *home.Service
	// Connect relays Quay Connect between a profile's devices; nil answers its routes with 503.
	Connect    *connect.Hub
	Processing *media.ProcessingFeed
	// ConnectRecheck is how often an open Connect event stream checks its token again, ending the stream once
	// the token is revoked or expired; 0 means 5 minutes.
	ConnectRecheck time.Duration
	Version        string
	// TrustedProxies are the reverse proxies (the cluster's ingress) whose X-Forwarded-For names the client; with
	// none, the connection's peer is the client.
	TrustedProxies []netip.Prefix
	// Web serves the browser app for every path no API route claims; nil serves nothing there.
	Web http.Handler
	// ClientTelemetry is where the apps report bugs, metrics and replays; nil has them report nowhere.
	ClientTelemetry *ClientTelemetry
	// SkipDB sends skips set by hand to SkipDB; nil without a key for it.
	SkipDB *skipdb.Contributor
}

// New constructs the stdlib HTTP handler and the backing Huma API instance.
func New(deps Dependencies) (http.Handler, huma.API) {
	mux := http.NewServeMux()
	version := deps.Version
	if version == "" {
		version = "0.1.0-dev"
	}

	cfg := huma.DefaultConfig("Quay", version)
	cfg.Components.Schemas = huma.NewMapRegistry("#/components/schemas/", schemaNamer)
	cfg.Info.Description = "Private media server API generated directly from Go handlers. " +
		"Every /v1 operation requires a bearer token (app session or quay_ API token) unless explicitly marked public."
	cfg.Info.License = &huma.License{Name: "MIT", Identifier: "MIT"}
	cfg.Components.SecuritySchemes = map[string]*huma.SecurityScheme{
		"bearer": {
			Type:        "http",
			Scheme:      "bearer",
			Description: "An app session token or a quay_ API token.",
		},
	}

	api := humago.New(mux, cfg)
	api.UseMiddleware(clientIPMiddleware(deps.TrustedProxies))
	api.UseMiddleware(bearerAuthMiddleware(api, deps.Auth))

	registerSystemRoutes(api, deps)
	registerClientConfigRoutes(api, version, deps.ClientTelemetry, deps.SkipDB != nil)
	registerSignInRoutes(api, deps.SignIn)
	registerPairingRoutes(api, deps.Pairing)
	registerProfileRoutes(api, deps)
	registerAPITokenRoutes(api, deps.Store)
	registerWatchSyncRoutes(api, deps.WatchSync)
	registerTitleRoutes(api, deps)
	registerCatalogRoutes(api, deps)
	registerTrailerRoutes(api, deps)
	registerReviewRoutes(api, deps)
	registerHomeRoutes(api, deps)
	registerEpisodeRoutes(api, deps)
	registerMediaRoutes(api, deps.Media)
	registerMarkerRoutes(api, deps.Media, deps.SkipDB)
	registerPlaybackRoutes(api, deps.Media)
	registerProgressRoutes(api, deps)
	registerSyncRoutes(api, deps)
	registerConnectRoutes(api, deps.Connect)
	mux.Handle("GET "+connectEventsPath, connectEventsHandler(deps.Auth, deps.Connect, deps.ConnectRecheck))
	mux.Handle("GET "+connectSocketPath, connectSocketHandler(deps.Auth, deps.Connect, deps.Processing, deps.ConnectRecheck))
	if deps.Web != nil {
		// A method-less "/" is less specific than every API pattern, so it never conflicts with them.
		mux.Handle("/", deps.Web)
	}

	// RFC 9457 defines "about:blank" as the implicit default for ErrorModel.type.
	// Clearing the OpenAPI default avoids Kotlin multiplatform codegen bugs on
	// string/uri fields that also declare a default value.
	if em := api.OpenAPI().Components.Schemas.Map()["ErrorModel"]; em != nil {
		if tp, ok := em.Properties["type"]; ok && tp != nil {
			tp.Default = nil
		}
	}

	return mux, api
}

// schemaNamer is Huma's default, with Connect's types prefixed (ConnectDevice, not Device), so the generated
// clients' models say what they belong to.
func schemaNamer(t reflect.Type, hint string) string {
	name := huma.DefaultSchemaNamer(t, hint)
	base := t
	for base.Kind() == reflect.Pointer || base.Kind() == reflect.Slice {
		base = base.Elem()
	}
	if strings.HasSuffix(base.PkgPath(), "/internal/connect") && !strings.HasPrefix(name, "Connect") {
		return "Connect" + name
	}
	return name
}

func bearerAuthMiddleware(api huma.API, auth Authenticator) func(ctx huma.Context, next func(huma.Context)) {
	return func(ctx huma.Context, next func(huma.Context)) {
		op := ctx.Operation()
		if op == nil || len(op.Security) == 0 {
			next(ctx)
			return
		}
		if _, ok := PrincipalFromContext(ctx.Context()); ok {
			next(ctx)
			return
		}

		token, ok := parseBearerToken(ctx.Header("Authorization"))
		if !ok {
			ctx.SetHeader("WWW-Authenticate", "Bearer")
			_ = huma.WriteErr(api, ctx, http.StatusUnauthorized, "missing or invalid bearer token")
			return
		}
		if auth == nil {
			_ = huma.WriteErr(api, ctx, http.StatusServiceUnavailable, "authentication backend not configured")
			return
		}
		principal, err := auth.Authenticate(ctx.Context(), token)
		if err != nil {
			if errors.Is(err, ErrInvalidToken) {
				ctx.SetHeader("WWW-Authenticate", "Bearer")
				_ = huma.WriteErr(api, ctx, http.StatusUnauthorized, "invalid or expired token")
				return
			}
			_ = huma.WriteErr(api, ctx, http.StatusServiceUnavailable, "authentication backend unavailable")
			return
		}
		next(huma.WithContext(ctx, WithPrincipal(ctx.Context(), principal)))
	}
}

// parseBearerToken parses an RFC 9110 case-insensitive Bearer authorization header.
func parseBearerToken(header string) (string, bool) {
	scheme, rest, found := strings.Cut(strings.TrimSpace(header), " ")
	if !found || !strings.EqualFold(scheme, "Bearer") {
		return "", false
	}
	token := strings.TrimSpace(rest)
	if token == "" || strings.ContainsAny(token, " \t\r\n") {
		return "", false
	}
	return token, true
}

var bearerSecurity = []map[string][]string{{"bearer": {}}}

// --- System routes ---

type healthOutput struct {
	Body struct {
		Status string `json:"status" example:"ok" doc:"Service health status."`
	}
}

func registerSystemRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "getLivez",
		Method:      http.MethodGet,
		Path:        "/livez",
		Summary:     "Process liveness probe (never checks external dependencies)",
		Tags:        []string{"system"},
	}, func(_ context.Context, _ *struct{}) (*healthOutput, error) {
		out := &healthOutput{}
		out.Body.Status = "ok"
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "getReadyz",
		Method:      http.MethodGet,
		Path:        "/readyz",
		Summary:     "Database readiness probe",
		Tags:        []string{"system"},
	}, func(ctx context.Context, _ *struct{}) (*healthOutput, error) {
		if deps.Store != nil {
			if err := deps.Store.Ping(ctx); err != nil {
				return nil, huma.Error503ServiceUnavailable("database unreachable", err)
			}
		}
		out := &healthOutput{}
		out.Body.Status = "ok"
		return out, nil
	})
}

// --- Profile routes ---

// ProfileDTO represents a signed-in user profile.
type ProfileDTO struct {
	ID             uuid.UUID `json:"id" format:"uuid" doc:"Profile UUIDv7."`
	Username       string    `json:"username" doc:"Display handle from the OIDC provider."`
	DisplayName    *string   `json:"displayName,omitempty" doc:"Optional human display name."`
	AvatarURL      *string   `json:"avatarUrl,omitempty" doc:"HTTPS profile photo URL from the OIDC provider."`
	AvatarBlurHash *string   `json:"avatarBlurHash,omitempty" doc:"BlurHash of the profile photo, once the server has computed it."`
}

type getMeOutput struct {
	Body ProfileDTO
}

type putProfileSettingsInput struct {
	Body struct {
		AutoplayNext *bool `json:"autoplayNext,omitempty" doc:"Whether the next episode starts by itself in a show's credits."`
		SkipTools    *bool `json:"skipTools,omitempty" doc:"Whether the player shows the tools that create skips and contribute them to SkipDB."`
		ShareUsage   *bool `json:"shareUsage,omitempty" doc:"Whether the apps report how this profile uses Quay, where the server collects that."`
	}
}

func registerProfileRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "getMe",
		Method:      http.MethodGet,
		Path:        "/v1/me",
		Summary:     "Return the signed-in profile",
		Tags:        []string{"auth"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, _ *struct{}) (*getMeOutput, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		return &getMeOutput{
			Body: ProfileDTO{
				ID:             p.ProfileID,
				Username:       p.Username,
				DisplayName:    p.DisplayName,
				AvatarURL:      p.AvatarURL,
				AvatarBlurHash: p.AvatarBlurHash,
			},
		}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID:   "putProfileSettings",
		Method:        http.MethodPut,
		Path:          "/v1/me/settings",
		Summary:       "Change the signed-in profile's settings, which sync to all its devices",
		Description:   "A setting left out stays as it is.",
		Tags:          []string{"auth"},
		DefaultStatus: http.StatusNoContent,
		Security:      bearerSecurity,
	}, func(ctx context.Context, input *putProfileSettingsInput) (*struct{}, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		if err := deps.Store.Queries().SetProfileSettings(ctx, sqlcgen.SetProfileSettingsParams{
			ID:           p.ProfileID,
			AutoplayNext: input.Body.AutoplayNext,
			SkipTools:    input.Body.SkipTools,
			ShareUsage:   input.Body.ShareUsage,
		}); err != nil {
			return nil, huma.Error500InternalServerError("failed to save the profile's settings", err)
		}
		return nil, nil
	})
}

// --- Catalogue routes ---

// ImagesDTO holds TMDB image paths for a title.
type ImagesDTO struct {
	Poster   model.LocalizedText `json:"poster" doc:"Localized poster paths."`
	Backdrop *string             `json:"backdrop,omitempty" doc:"Backdrop path."`
	Logo     model.LocalizedText `json:"logo" doc:"Localized logo paths."`
}

// TitleSummaryDTO represents a title in list views.
type TitleSummaryDTO struct {
	ID             uuid.UUID           `json:"id" format:"uuid" doc:"Title UUIDv7."`
	Kind           model.TitleKind     `json:"kind" enum:"movie,show" doc:"Movie or show."`
	Name           model.LocalizedText `json:"name" doc:"Localized title names."`
	OriginalTitle  string              `json:"originalTitle" doc:"Original title from TMDB."`
	Year           *int32              `json:"year,omitempty" doc:"Release year."`
	Images         ImagesDTO           `json:"images" doc:"TMDB artwork paths."`
	AvailableCount int32               `json:"availableCount" doc:"Number of slots with a ready video."`
	SlotCount      int32               `json:"slotCount" doc:"Total playable slots (1 for films, episode count for shows)."`
}

// TitleDetailDTO represents a full title record.
type TitleDetailDTO struct {
	TitleSummaryDTO
	TmdbID         int32                   `json:"tmdbId" doc:"TMDB numeric identifier."`
	ImdbID         *string                 `json:"imdbId,omitempty" doc:"IMDb identifier (tt...)."`
	Overview       model.LocalizedText     `json:"overview" doc:"Localized plot synopsis."`
	Tagline        model.LocalizedText     `json:"tagline" doc:"Localized tagline."`
	Genres         model.LocalizedTextList `json:"genres" nullable:"false" doc:"Localized genre list."`
	RuntimeMinutes *int32                  `json:"runtimeMinutes,omitempty" doc:"Runtime in minutes."`
	Status         *string                 `json:"status,omitempty" doc:"TMDB release status."`
}

type listTitlesInput struct {
	Kind      string `query:"kind" enum:",movie,show" doc:"Optional filter by title kind."`
	Available bool   `query:"available" doc:"When true, only return titles with at least one ready video."`
	Cursor    string `query:"cursor" doc:"Opaque pagination cursor returned by a previous page."`
	Limit     int32  `query:"limit" default:"50" minimum:"1" maximum:"200" doc:"Maximum items to return."`
}

type listTitlesOutput struct {
	Body struct {
		Items      []TitleSummaryDTO `json:"items" nullable:"false" doc:"Matching titles, newest added first."`
		NextCursor *string           `json:"nextCursor,omitempty" doc:"Opaque cursor for fetching the next page."`
	}
}

type getTitleInput struct {
	TitleID uuid.UUID `path:"titleId" format:"uuid" doc:"Title UUID."`
}

type getTitleOutput struct {
	Body TitleDetailDTO
}

func registerTitleRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "listTitles",
		Method:      http.MethodGet,
		Path:        "/v1/titles",
		Summary:     "List titles in the library",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *listTitlesInput) (*listTitlesOutput, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		var kindPtr *string
		if input.Kind != "" {
			kindPtr = &input.Kind
		}
		var availPtr *bool
		if input.Available {
			v := true
			availPtr = &v
		}
		cursorTS, cursorID, err := decodeTimestampCursor(input.Cursor)
		if err != nil {
			return nil, err
		}
		rows, err := deps.Store.Queries().ListTitles(ctx, sqlcgen.ListTitlesParams{
			Kind:          kindPtr,
			AvailableOnly: availPtr,
			CursorTs:      cursorTS,
			CursorID:      cursorID,
			PageLimit:     input.Limit + 1,
		})
		if err != nil {
			return nil, huma.Error500InternalServerError("failed to list titles", err)
		}
		var nextCursor *string
		if len(rows) > int(input.Limit) {
			rows = rows[:input.Limit]
			last := rows[len(rows)-1]
			c := encodeTimestampCursor(last.AddedAt, last.ID)
			nextCursor = &c
		}
		items := make([]TitleSummaryDTO, 0, len(rows))
		for _, r := range rows {
			items = append(items, TitleSummaryDTO{
				ID:            r.ID,
				Kind:          r.Kind,
				Name:          r.Name,
				OriginalTitle: r.OriginalTitle,
				Year:          r.Year,
				Images: ImagesDTO{
					Poster:   r.Poster,
					Backdrop: r.Backdrop,
					Logo:     r.Logo,
				},
				AvailableCount: r.AvailableCount,
				SlotCount:      r.SlotCount,
			})
		}
		out := &listTitlesOutput{}
		out.Body.Items = items
		out.Body.NextCursor = nextCursor
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "getTitle",
		Method:      http.MethodGet,
		Path:        "/v1/titles/{titleId}",
		Summary:     "Get a single title by ID",
		Tags:        []string{"catalog"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *getTitleInput) (*getTitleOutput, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		r, err := deps.Store.Queries().GetTitleByID(ctx, input.TitleID)
		if err != nil {
			if store.IsNotFound(err) {
				return nil, huma.Error404NotFound("title not found")
			}
			return nil, huma.Error500InternalServerError("failed to load title", err)
		}
		return &getTitleOutput{
			Body: TitleDetailDTO{
				TitleSummaryDTO: TitleSummaryDTO{
					ID:            r.ID,
					Kind:          r.Kind,
					Name:          r.Name,
					OriginalTitle: r.OriginalTitle,
					Year:          r.Year,
					Images: ImagesDTO{
						Poster:   r.Poster,
						Backdrop: r.Backdrop,
						Logo:     r.Logo,
					},
					AvailableCount: r.AvailableCount,
					SlotCount:      r.SlotCount,
				},
				TmdbID:         r.TmdbID,
				ImdbID:         r.ImdbID,
				Overview:       r.Overview,
				Tagline:        r.Tagline,
				Genres:         r.Genres,
				RuntimeMinutes: r.RuntimeMinutes,
				Status:         r.Status,
			},
		}, nil
	})
}

// --- Progress routes ---

// ProgressDTO represents a profile's watch state for a film or episode slot.
type ProgressDTO struct {
	TitleID         uuid.UUID  `json:"titleId" format:"uuid" doc:"Title UUID."`
	EpisodeID       *uuid.UUID `json:"episodeId,omitempty" format:"uuid" doc:"Episode UUID for shows; omitted for films."`
	TmdbID          int32      `json:"tmdbId" doc:"TMDB ID for external watch-history sync."`
	SeasonNumber    *int32     `json:"seasonNumber,omitempty" doc:"Season number for episode progress."`
	EpisodeNumber   *int32     `json:"episodeNumber,omitempty" doc:"Episode number for episode progress."`
	PositionSeconds float64    `json:"positionSeconds" doc:"Playback position in seconds."`
	DurationSeconds *float64   `json:"durationSeconds,omitempty" doc:"Total duration in seconds."`
	Watched         bool       `json:"watched" doc:"True when slot counts as watched."`
	UpdatedAt       time.Time  `json:"updatedAt" doc:"Last update timestamp."`
}

// ProgressUpdateDTO is one slot update sent to PUT /v1/progress.
type ProgressUpdateDTO struct {
	TitleID         uuid.UUID  `json:"titleId" format:"uuid" doc:"Title UUID."`
	EpisodeID       *uuid.UUID `json:"episodeId,omitempty" format:"uuid" doc:"Episode UUID for shows."`
	PositionSeconds float64    `json:"positionSeconds" minimum:"0" doc:"Playback position in seconds."`
	DurationSeconds *float64   `json:"durationSeconds,omitempty" minimum:"0" doc:"Duration in seconds."`
	Watched         *bool      `json:"watched,omitempty" doc:"Explicit watched flag; preserves existing watched state or marks watched at 90% when omitted."`
}

type listProgressInput struct {
	Since  time.Time `query:"since" doc:"Only return progress updated after this timestamp."`
	Cursor string    `query:"cursor" doc:"Opaque pagination cursor returned by a previous page."`
	Limit  int32     `query:"limit" default:"50" minimum:"1" maximum:"200" doc:"Maximum items to return."`
}

type listProgressOutput struct {
	Body struct {
		Items      []ProgressDTO `json:"items" nullable:"false" doc:"Progress entries for the signed-in profile."`
		NextCursor *string       `json:"nextCursor,omitempty" doc:"Opaque cursor for fetching the next page."`
	}
}

type putProgressInput struct {
	Body []ProgressUpdateDTO `maxItems:"500" nullable:"false" doc:"Batch of watch progress updates."`
}

func registerProgressRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID: "listProgress",
		Method:      http.MethodGet,
		Path:        "/v1/progress",
		Summary:     "List watch progress for the signed-in profile",
		Tags:        []string{"progress"},
		Security:    bearerSecurity,
	}, func(ctx context.Context, input *listProgressInput) (*listProgressOutput, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		var sincePtr *time.Time
		if !input.Since.IsZero() {
			s := input.Since
			sincePtr = &s
		}
		cursorTS, cursorID, err := decodeTimestampCursor(input.Cursor)
		if err != nil {
			return nil, err
		}
		rows, err := deps.Store.Queries().ListProgressByProfile(ctx, sqlcgen.ListProgressByProfileParams{
			ProfileID: p.ProfileID,
			Since:     sincePtr,
			CursorTs:  cursorTS,
			CursorID:  cursorID,
			PageLimit: input.Limit + 1,
		})
		if err != nil {
			return nil, huma.Error500InternalServerError("failed to list progress", err)
		}
		var nextCursor *string
		if len(rows) > int(input.Limit) {
			rows = rows[:input.Limit]
			last := rows[len(rows)-1]
			c := encodeTimestampCursor(last.UpdatedAt, last.ID)
			nextCursor = &c
		}
		items := make([]ProgressDTO, 0, len(rows))
		for _, r := range rows {
			items = append(items, ProgressDTO{
				TitleID:         r.TitleID,
				EpisodeID:       r.EpisodeID,
				TmdbID:          r.TmdbID,
				SeasonNumber:    r.SeasonNumber,
				EpisodeNumber:   r.EpisodeNumber,
				PositionSeconds: r.PositionSeconds,
				DurationSeconds: r.DurationSeconds,
				Watched:         r.Watched,
				UpdatedAt:       r.UpdatedAt,
			})
		}
		out := &listProgressOutput{}
		out.Body.Items = items
		out.Body.NextCursor = nextCursor
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID:   "putProgress",
		Method:        http.MethodPut,
		Path:          "/v1/progress",
		Summary:       "Report playback progress or mark slots watched",
		Tags:          []string{"progress"},
		Security:      bearerSecurity,
		DefaultStatus: http.StatusNoContent,
	}, func(ctx context.Context, input *putProgressInput) (*struct{}, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		err := deps.Store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
			slotIDs := make([]uuid.UUID, len(input.Body))
			for i, item := range input.Body {
				if err := validateNonNegativeFinite("positionSeconds", item.PositionSeconds); err != nil {
					return err
				}
				if item.DurationSeconds != nil {
					if err := validateNonNegativeFinite("durationSeconds", *item.DurationSeconds); err != nil {
						return err
					}
				}
				if err := validateProgressSlot(ctx, q, item.TitleID, item.EpisodeID); err != nil {
					return err
				}
				slotIDs[i] = model.ProgressSlotID(p.ProfileID, item.TitleID, item.EpisodeID)
			}

			if err := lockProgressSlots(ctx, q, slotIDs); err != nil {
				return err
			}

			for i, item := range input.Body {
				if _, err := q.UpsertProgress(ctx, sqlcgen.UpsertProgressParams{
					ID:              slotIDs[i],
					ProfileID:       p.ProfileID,
					TitleID:         item.TitleID,
					EpisodeID:       item.EpisodeID,
					PositionSeconds: item.PositionSeconds,
					DurationSeconds: item.DurationSeconds,
					Watched:         item.Watched,
				}); err != nil {
					return mapPGWriteError(err)
				}
			}
			return nil
		})
		if err != nil {
			var statusErr huma.StatusError
			if errors.As(err, &statusErr) {
				return nil, err
			}
			return nil, huma.Error500InternalServerError("failed to save progress", err)
		}
		return nil, nil
	})
}

// --- PowerSync upload queue route ---

// SyncOperationDTO represents one queued client write from PowerSync's ps_crud table.
type SyncOperationDTO struct {
	OpID  uuid.UUID      `json:"opId" format:"uuid" doc:"Stable client operation UUID used to deduplicate retried uploads."`
	Op    string         `json:"op" enum:"PUT" doc:"CRUD operation type (whole-slot PUT snapshots only; progress slots are updated and reset as complete LWW snapshots rather than lossy partial PATCHes or untimestamped DELETEs)."`
	Table string         `json:"table" doc:"Target synced table name (currently progress only)."`
	ID    uuid.UUID      `json:"id" format:"uuid" doc:"Canonical deterministic UUIDv5 row ID for progress slots (ProgressSlotID)."`
	Data  map[string]any `json:"data,omitempty" doc:"Full column snapshot for the PUT operation."`
}

type uploadSyncInput struct {
	Body struct {
		Operations []SyncOperationDTO `json:"operations" minItems:"1" maxItems:"1000" nullable:"false" doc:"Ordered batch of CRUD operations from a single PowerSync client transaction."`
	}
}

// allowedSyncTables defines the strict server allow-list of tables clients may
// mutate offline via PowerSync's upload queue. Shared mutations (titles, videos,
// manual skip markers) go through online-only HTTP endpoints.
var allowedSyncTables = map[string]bool{
	"progress": true,
}

func registerSyncRoutes(api huma.API, deps Dependencies) {
	huma.Register(api, huma.Operation{
		OperationID:   "uploadSyncTransaction",
		Method:        http.MethodPost,
		Path:          "/v1/sync/upload",
		Summary:       "Apply a queued PowerSync client transaction",
		Description:   "Applies an atomic batch of offline-capable writes from PowerSync's ps_crud queue. Only profile-owned `progress` whole-slot `PUT` snapshots targeting canonical deterministic slot IDs are allowed; profile_id is always forced from the authenticated bearer token, each operation is deduplicated by opId, and concurrent writes merge commutatively by updated_at.",
		Tags:          []string{"sync"},
		Security:      bearerSecurity,
		DefaultStatus: http.StatusNoContent,
	}, func(ctx context.Context, input *uploadSyncInput) (*struct{}, error) {
		if deps.Store == nil {
			return nil, huma.Error503ServiceUnavailable("database not configured")
		}
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		slotIDs := make([]uuid.UUID, 0, len(input.Body.Operations))
		for _, op := range input.Body.Operations {
			if op.OpID == uuid.Nil {
				return nil, huma.Error422UnprocessableEntity("sync operation requires non-nil opId")
			}
			if !allowedSyncTables[op.Table] {
				return nil, huma.Error422UnprocessableEntity("table is not writable via sync upload: " + op.Table)
			}
			if op.Op != "PUT" {
				return nil, huma.Error422UnprocessableEntity("unsupported sync operation: " + op.Op)
			}
			slotIDs = append(slotIDs, op.ID)
		}

		err := deps.Store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
			if err := lockProgressSlots(ctx, q, slotIDs); err != nil {
				return err
			}
			for _, op := range input.Body.Operations {
				if err := applySyncOp(ctx, q, p.ProfileID, op); err != nil {
					return err
				}
			}
			return nil
		})
		if err != nil {
			var statusErr huma.StatusError
			if errors.As(err, &statusErr) {
				return nil, err
			}
			return nil, huma.Error500InternalServerError("failed to apply sync transaction", err)
		}
		return nil, nil
	})
}

func lockProgressSlots(ctx context.Context, q *sqlcgen.Queries, slotIDs []uuid.UUID) error {
	if len(slotIDs) == 0 {
		return nil
	}
	ordered := slices.Clone(slotIDs)
	slices.SortFunc(ordered, func(a, b uuid.UUID) int {
		return bytes.Compare(a[:], b[:])
	})
	ordered = slices.Compact(ordered)
	for _, slotID := range ordered {
		if err := q.LockProgressSlot(ctx, slotID); err != nil {
			return err
		}
	}
	return nil
}

func applySyncOp(
	ctx context.Context,
	q *sqlcgen.Queries,
	profileID uuid.UUID,
	op SyncOperationDTO,
) error {
	if op.OpID == uuid.Nil {
		return huma.Error422UnprocessableEntity("sync operation requires non-nil opId")
	}
	if op.Table != "progress" {
		return huma.Error422UnprocessableEntity("table is not writable via sync upload: " + op.Table)
	}
	if op.Op != "PUT" {
		return huma.Error422UnprocessableEntity("unsupported sync operation: " + op.Op)
	}

	inserted, err := q.RecordSyncOpApplied(ctx, sqlcgen.RecordSyncOpAppliedParams{
		ProfileID: profileID,
		OpID:      op.OpID,
	})
	if err != nil {
		return mapPGWriteError(err)
	}
	if inserted == 0 {
		// Operation was already committed in an earlier upload (for example when a 204
		// response was lost on the network); skip idempotently so retries cannot
		// re-apply an already-processed snapshot or overwrite newer online writes.
		return nil
	}

	return applyProgressPut(ctx, q, profileID, op)
}

func applyProgressPut(
	ctx context.Context,
	q *sqlcgen.Queries,
	profileID uuid.UUID,
	op SyncOperationDTO,
) error {
	if len(op.Data) == 0 {
		return huma.Error422UnprocessableEntity("progress PUT requires data payload")
	}

	titleID, err := parseRequiredUUID(op.Data, "title_id")
	if err != nil {
		return err
	}
	episodeID, err := parseOptionalUUID(op.Data, "episode_id")
	if err != nil {
		return err
	}
	pos, hasPos, err := parseOptionalFloat(op.Data, "position_seconds")
	if err != nil {
		return err
	}
	if !hasPos || pos == nil {
		return huma.Error422UnprocessableEntity("progress PUT requires position_seconds")
	}
	if err = validateNonNegativeFinite("position_seconds", *pos); err != nil {
		return err
	}

	dur, _, err := parseOptionalFloat(op.Data, "duration_seconds")
	if err != nil {
		return err
	}
	if dur != nil {
		if err = validateNonNegativeFinite("duration_seconds", *dur); err != nil {
			return err
		}
	}

	watched, hasWatched, err := parseOptionalBool(op.Data, "watched")
	if err != nil {
		return err
	}
	if !hasWatched {
		return huma.Error422UnprocessableEntity("progress PUT requires watched")
	}

	updatedAt, err := parseRequiredTimestamp(op.Data, "updated_at")
	if err != nil {
		return err
	}
	durUpdatedAt, err := parseOptionalDurationUpdatedAt(op.Data, dur, updatedAt)
	if err != nil {
		return err
	}
	createdAt, err := parseOptionalCreatedAt(op.Data, updatedAt)
	if err != nil {
		return err
	}

	if err = validateProgressSlot(ctx, q, titleID, episodeID); err != nil {
		return err
	}

	expectedID := model.ProgressSlotID(profileID, titleID, episodeID)
	if op.ID != expectedID {
		return huma.Error422UnprocessableEntity("progress PUT id must equal canonical deterministic slot ID")
	}

	if err = q.UpsertProgressWithID(ctx, sqlcgen.UpsertProgressWithIDParams{
		ID:                expectedID,
		ProfileID:         profileID,
		TitleID:           titleID,
		EpisodeID:         episodeID,
		PositionSeconds:   *pos,
		DurationSeconds:   dur,
		DurationUpdatedAt: durUpdatedAt,
		Watched:           watched,
		CreatedAt:         createdAt,
		UpdatedAt:         updatedAt,
	}); err != nil {
		return mapPGWriteError(err)
	}
	return nil
}

func encodeTimestampCursor(ts time.Time, id uuid.UUID) string {
	raw := ts.UTC().Format(time.RFC3339Nano) + "|" + id.String()
	return base64.RawURLEncoding.EncodeToString([]byte(raw))
}

func decodeTimestampCursor(cursor string) (*time.Time, *uuid.UUID, error) {
	if cursor == "" {
		return nil, nil, nil
	}
	decoded, err := base64.RawURLEncoding.DecodeString(cursor)
	if err != nil {
		return nil, nil, huma.Error422UnprocessableEntity("invalid pagination cursor")
	}
	tsStr, idStr, ok := strings.Cut(string(decoded), "|")
	if !ok {
		return nil, nil, huma.Error422UnprocessableEntity("invalid pagination cursor")
	}
	ts, err := time.Parse(time.RFC3339Nano, tsStr)
	if err != nil {
		return nil, nil, huma.Error422UnprocessableEntity("invalid pagination cursor")
	}
	id, err := uuid.Parse(idStr)
	if err != nil {
		return nil, nil, huma.Error422UnprocessableEntity("invalid pagination cursor")
	}
	utc := ts.UTC()
	return &utc, &id, nil
}

func validateProgressSlot(ctx context.Context, q *sqlcgen.Queries, titleID uuid.UUID, episodeID *uuid.UUID) error {
	kind, err := q.GetTitleKind(ctx, titleID)
	if err != nil {
		if store.IsNotFound(err) {
			return huma.Error422UnprocessableEntity("referenced title does not exist")
		}
		return err
	}
	switch kind {
	case model.TitleKindMovie:
		if episodeID != nil {
			return huma.Error422UnprocessableEntity("movie progress must not specify episode_id")
		}
	case model.TitleKindShow:
		if episodeID == nil {
			return huma.Error422UnprocessableEntity("show progress requires episode_id")
		}
	default:
		return huma.Error422UnprocessableEntity("unsupported title kind: " + string(kind))
	}
	return nil
}

func validateNonNegativeFinite(field string, v float64) error {
	if math.IsNaN(v) || math.IsInf(v, 0) || v < 0 {
		return huma.Error422UnprocessableEntity(fmt.Sprintf("%s must be a finite non-negative number", field))
	}
	return nil
}

func parseRequiredUUID(data map[string]any, key string) (uuid.UUID, error) {
	raw, ok := data[key]
	if !ok || raw == nil {
		return uuid.Nil, huma.Error422UnprocessableEntity(fmt.Sprintf("missing required UUID field %q", key))
	}
	s, ok := raw.(string)
	if !ok {
		return uuid.Nil, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be a UUID string", key))
	}
	parsed, err := uuid.Parse(s)
	if err != nil {
		return uuid.Nil, huma.Error422UnprocessableEntity(fmt.Sprintf("invalid UUID for field %q", key))
	}
	return parsed, nil
}

func parseOptionalUUID(data map[string]any, key string) (*uuid.UUID, error) {
	raw, present := data[key]
	if !present || raw == nil {
		return nil, nil
	}
	s, ok := raw.(string)
	if !ok {
		return nil, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be a UUID string or null", key))
	}
	if s == "" {
		return nil, nil
	}
	parsed, err := uuid.Parse(s)
	if err != nil {
		return nil, huma.Error422UnprocessableEntity(fmt.Sprintf("invalid UUID for field %q", key))
	}
	return &parsed, nil
}

func parseOptionalFloat(data map[string]any, key string) (*float64, bool, error) {
	raw, present := data[key]
	if !present {
		return nil, false, nil
	}
	if raw == nil {
		return nil, true, nil
	}
	switch v := raw.(type) {
	case float64:
		return &v, true, nil
	case int:
		f := float64(v)
		return &f, true, nil
	case int64:
		f := float64(v)
		return &f, true, nil
	case string:
		// Accept stringified numbers from legacy SQLite adapters while still rejecting garbage.
		f, err := strconv.ParseFloat(strings.TrimSpace(v), 64)
		if err != nil {
			return nil, true, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be numeric", key))
		}
		return &f, true, nil
	default:
		return nil, true, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be numeric", key))
	}
}

func parseOptionalBool(data map[string]any, key string) (bool, bool, error) {
	raw, present := data[key]
	if !present {
		return false, false, nil
	}
	switch v := raw.(type) {
	case bool:
		return v, true, nil
	case float64:
		switch v {
		case 0:
			return false, true, nil
		case 1:
			return true, true, nil
		default:
			return false, true, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be boolean (0 or 1)", key))
		}
	case string:
		switch strings.ToLower(strings.TrimSpace(v)) {
		case "true", "1":
			return true, true, nil
		case "false", "0":
			return false, true, nil
		default:
			return false, true, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be boolean", key))
		}
	default:
		return false, true, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be boolean", key))
	}
}

func parseRequiredTimestamp(data map[string]any, key string) (time.Time, error) {
	raw, present := data[key]
	if !present || raw == nil {
		return time.Time{}, huma.Error422UnprocessableEntity(fmt.Sprintf("progress PUT requires %s", key))
	}
	s, ok := raw.(string)
	if !ok {
		return time.Time{}, huma.Error422UnprocessableEntity(fmt.Sprintf("field %q must be an RFC 3339 timestamp", key))
	}
	parsed, err := parseFlexibleTimestamp(s)
	if err != nil {
		return time.Time{}, huma.Error422UnprocessableEntity(fmt.Sprintf("invalid timestamp for field %q", key))
	}
	utc := parsed.UTC()
	// Reject far-future client timestamps rather than clamping them to server arrival
	// time so two distinct skewed writes can never swap winners based on upload order
	// and a misconfigured device clock cannot lock out honest updates.
	if maxAllowed := time.Now().UTC().Add(maxClientClockSkew); utc.After(maxAllowed) {
		return time.Time{}, huma.Error422UnprocessableEntity(
			fmt.Sprintf("field %q exceeds maximum allowed client clock skew (%s)", key, maxClientClockSkew),
		)
	}
	return utc, nil
}

func parseOptionalDurationUpdatedAt(data map[string]any, dur *float64, updatedAt time.Time) (*time.Time, error) {
	raw, present := data["duration_updated_at"]
	if dur == nil {
		if present && raw != nil {
			return nil, huma.Error422UnprocessableEntity(`field "duration_updated_at" requires non-null "duration_seconds"`)
		}
		return nil, nil
	}
	if !present || raw == nil {
		utc := updatedAt.UTC()
		return &utc, nil
	}
	s, ok := raw.(string)
	if !ok {
		return nil, huma.Error422UnprocessableEntity(`field "duration_updated_at" must be an RFC 3339 timestamp`)
	}
	parsed, err := parseFlexibleTimestamp(s)
	if err != nil {
		return nil, huma.Error422UnprocessableEntity(`invalid timestamp for field "duration_updated_at"`)
	}
	utc := parsed.UTC()
	if maxAllowed := time.Now().UTC().Add(maxClientClockSkew); utc.After(maxAllowed) {
		return nil, huma.Error422UnprocessableEntity(
			fmt.Sprintf(`field "duration_updated_at" exceeds maximum allowed client clock skew (%s)`, maxClientClockSkew),
		)
	}
	return &utc, nil
}

func parseOptionalCreatedAt(data map[string]any, updatedAt time.Time) (time.Time, error) {
	raw, present := data["created_at"]
	if !present || raw == nil {
		return updatedAt, nil
	}
	s, ok := raw.(string)
	if !ok {
		return time.Time{}, huma.Error422UnprocessableEntity(`field "created_at" must be an RFC 3339 timestamp`)
	}
	parsed, err := parseFlexibleTimestamp(s)
	if err != nil {
		return time.Time{}, huma.Error422UnprocessableEntity(`invalid timestamp for field "created_at"`)
	}
	utc := parsed.UTC()
	if utc.Before(updatedAt) {
		return utc, nil
	}
	return updatedAt, nil
}

func parseFlexibleTimestamp(raw string) (time.Time, error) {
	trimmed := strings.TrimSpace(raw)
	for _, layout := range []string{
		time.RFC3339Nano,
		time.RFC3339,
		"2006-01-02 15:04:05.999999999Z07:00",
		"2006-01-02 15:04:05.999999999-07",
		"2006-01-02 15:04:05-07",
	} {
		if t, err := time.Parse(layout, trimmed); err == nil {
			return t, nil
		}
	}
	return time.Time{}, fmt.Errorf("unsupported timestamp %q", raw)
}

func mapPGWriteError(err error) error {
	if err == nil {
		return nil
	}
	var pgErr *pgconn.PgError
	if errors.As(err, &pgErr) {
		switch pgErr.Code {
		case "23503": // foreign_key_violation
			return huma.Error422UnprocessableEntity("referenced entity does not exist or belongs to a different title")
		case "23514": // check_violation
			return huma.Error422UnprocessableEntity("constraint check failed: " + pgErr.ConstraintName)
		case "22P02": // invalid_text_representation
			return huma.Error422UnprocessableEntity("malformed identifier or scalar value")
		}
	}
	return err
}
