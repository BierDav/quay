package api

import (
	"context"
	"errors"
	"io/fs"
	"net/http"
	"path"
	"regexp"
	"strconv"
	"strings"

	"github.com/danielgtaylor/huma/v2"
	"github.com/danielgtaylor/huma/v2/adapters/humago"

	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/store"
)

type playbackOutput struct {
	Body struct {
		StreamURL       string   `json:"streamUrl" format:"uri"`
		PositionSeconds float64  `json:"positionSeconds"`
		DurationSeconds *float64 `json:"durationSeconds,omitempty" doc:"How long the whole video is, when known; while live, longer than what plays yet."`
		Live            bool     `json:"live,omitempty" doc:"The package is still being made: its EVENT playlists grow until they end, and only what they list plays."`
		PackageID       string   `json:"packageId,omitempty" doc:"The package the stream plays. Files cached of another package of the video must not be mixed with it."`
	}
}

type streamInput struct {
	Token string `path:"token" doc:"Playback token from the authenticated playback operation."`
	File  string `path:"file" doc:"Relative HLS package filename."`
}

var streamFilePattern = regexp.MustCompile("^[a-zA-Z0-9_-]+[.](m3u8|mp4|m4s|vtt)$")

func registerPlaybackRoutes(api huma.API, service *media.Service) {
	huma.Register(api, huma.Operation{
		OperationID: "startPlayback", Method: http.MethodPost, Path: "/v1/videos/{id}/playback",
		Summary: "Start private video playback", Tags: []string{"videos"}, Security: bearerSecurity,
		Errors: []int{401, 404, 503},
	}, func(ctx context.Context, input *videoIDInput) (*playbackOutput, error) {
		p, err := requireMedia(ctx, service)
		if err != nil {
			return nil, err
		}
		start, err := service.Playback(ctx, input.ID, p.ProfileID, p.TokenID)
		if err != nil {
			return nil, mediaError(err)
		}
		out := &playbackOutput{}
		out.Body.StreamURL = start.StreamURL
		out.Body.PositionSeconds = start.PositionSeconds
		out.Body.DurationSeconds = start.DurationSeconds
		out.Body.Live = start.Live
		out.Body.PackageID = start.PackageID
		return out, nil
	})

	content := map[string]*huma.MediaType{}
	for _, mediaType := range []string{"application/vnd.apple.mpegurl", "video/mp4", "video/iso.segment", "text/vtt"} {
		content[mediaType] = &huma.MediaType{Schema: &huma.Schema{Type: "string", Format: "binary"}}
	}
	huma.Register(api, huma.Operation{
		OperationID: "getStreamFile", Method: http.MethodGet, Path: "/stream/{token}/{file}",
		Summary: "Read a private HLS playlist or segment", Tags: []string{"videos"},
		Description:   "Requires the expiring playback token issued by startPlayback. Supports byte ranges.",
		DefaultStatus: http.StatusOK, Errors: []int{401, 404, 416, 503},
		Responses: map[string]*huma.Response{
			"200": {Description: "Entire HLS object", Content: content},
			"206": {Description: "Requested byte range", Content: content},
		},
		Middlewares: huma.Middlewares{serveStreamFile(api, service)},
	}, func(context.Context, *streamInput) (*struct{}, error) {
		return nil, huma.Error500InternalServerError("stream handler unavailable")
	})
}

// rangeStart is where a "bytes=N-..." request begins, or 0.
func rangeStart(header string) int64 {
	value, ok := strings.CutPrefix(header, "bytes=")
	first, _, found := strings.Cut(value, "-")
	start, err := strconv.ParseInt(first, 10, 64)
	if !ok || !found || err != nil || start < 0 {
		return 0
	}
	return start
}

func serveStreamFile(api huma.API, service *media.Service) func(huma.Context, func(huma.Context)) {
	return func(ctx huma.Context, _ func(huma.Context)) {
		r, w := humago.Unwrap(ctx)
		w.Header().Set("Cache-Control", "private, no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		if service == nil {
			_ = huma.WriteErr(api, ctx, http.StatusServiceUnavailable, "media storage is unavailable")
			return
		}
		file := ctx.Param("file")
		if !streamFilePattern.MatchString(file) {
			_ = huma.WriteErr(api, ctx, http.StatusNotFound, "stream file not found")
			return
		}
		object, modified, err := service.OpenStream(r.Context(), ctx.Param("token"), file, rangeStart(r.Header.Get("Range")))
		if err != nil {
			switch {
			case errors.Is(err, media.ErrStreamUnauthorized):
				_ = huma.WriteErr(api, ctx, http.StatusUnauthorized, "invalid or expired playback token")
			case store.IsNotFound(err):
				_ = huma.WriteErr(api, ctx, http.StatusNotFound, "video is unavailable")
			case errors.Is(err, fs.ErrNotExist):
				_ = huma.WriteErr(api, ctx, http.StatusNotFound, "stream file not found")
			default:
				_ = huma.WriteErr(api, ctx, http.StatusServiceUnavailable, "stream file is unavailable")
			}
			return
		}
		defer func() { _ = object.Close() }()
		contentType := map[string]string{
			".m3u8": "application/vnd.apple.mpegurl", ".mp4": "video/mp4", ".m4s": "video/iso.segment", ".vtt": "text/vtt",
		}[path.Ext(file)]
		w.Header().Set("Content-Type", contentType)
		w.Header().Set("X-Content-Type-Options", "nosniff")
		http.ServeContent(w, r, file, modified, object)
	}
}
