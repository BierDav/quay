package api

import (
	"bytes"
	"context"
	"errors"
	"io/fs"
	"log/slog"
	"net/http"
	"net/textproto"
	"path"
	"regexp"
	"strconv"
	"strings"
	"time"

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
	// serveStreamFile reads these, as it answers before Huma parses the input.
	Surround string `query:"surround" enum:"true,only,ac3,eac3" doc:"For the master playlist: true also lists the surround sound of the package, for players that can decode it or pass it on, over a connection that carries it. With only, no audio track that has surround sound is listed in stereo too, for players that would pick that. With ac3 or eac3, that goes for packages whose surround sound is all in this codec, and others are listed in stereo. Without it, only stereo."`
	Video    string `query:"video" enum:"hevc,h264" doc:"For the master playlist: lists only the renditions with this codec, for players that cannot change to another one while they play. A package without any lists all it has."`
	Failover bool   `query:"failover" doc:"For the master playlist: lists the smaller rendition a second time, for AVPlayer to fail over to when a request times out."`
}

var streamFilePattern = regexp.MustCompile("^[a-zA-Z0-9_-]+[.](m3u8|mp4|m4s|vtt|jpg)$")

const slowSliceThreshold = 3 * time.Second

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
	for _, mediaType := range []string{"application/vnd.apple.mpegurl", "video/mp4", "video/iso.segment", "text/vtt", "image/jpeg"} {
		content[mediaType] = &huma.MediaType{Schema: &huma.Schema{Type: "string", Format: "binary"}}
	}
	huma.Register(api, huma.Operation{
		OperationID: "getStreamFile", Method: http.MethodGet, Path: "/stream/{token}/{file}",
		Summary: "Read a private HLS playlist or segment", Tags: []string{"videos"},
		Description: "Requires the expiring playback token issued by startPlayback. Supports byte ranges. " +
			"thumbnails.vtt, once there is one, lists the pictures for a seek bar as WebVTT cues with spatial fragments " +
			"(thumbnails-000.jpg#xywh=0,0,320,180).",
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

// streamStart returns where http.ServeContent will begin its response to r,
// once the file's size and modification time are known, so the file can be
// opened there before the response headers go out. It drops a request for
// several ranges, which ServeContent would read part by part after the
// headers, so the whole file is served instead.
func streamStart(r *http.Request) media.StreamStart {
	header := r.Header.Get("Range")
	if strings.Contains(header, ",") {
		r.Header.Del("Range")
		header = ""
	}
	return func(size int64, modified time.Time) int64 {
		spec, ok := strings.CutPrefix(header, "bytes=")
		first, last, found := strings.Cut(spec, "-")
		if !ok || !found {
			return 0 // the whole file, or 416
		}
		// ServeContent sets no ETag, so only an If-Range date equal to
		// modified keeps the range; otherwise it serves the whole file.
		if ifRange := r.Header.Get("If-Range"); ifRange != "" {
			at, err := http.ParseTime(ifRange)
			if err != nil || modified.IsZero() || at.Unix() != modified.Unix() {
				return 0
			}
		}
		first, last = textproto.TrimString(first), textproto.TrimString(last)
		if first == "" { // the last bytes of the file
			suffix, err := strconv.ParseInt(last, 10, 64)
			if err != nil || suffix < 0 {
				return 0
			}
			return size - min(suffix, size)
		}
		start, err := strconv.ParseInt(first, 10, 64)
		if err != nil || start < 0 {
			return 0
		}
		return start
	}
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
		started := time.Now()
		object, modified, err := service.OpenStream(r.Context(), ctx.Param("token"), file, streamStart(r))
		opened := time.Since(started)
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
			".jpg": "image/jpeg",
		}[path.Ext(file)]
		if contentType == "image/jpeg" {
			// Never another picture under this URL, which is as private as its token.
			w.Header().Set("Cache-Control", "private, max-age=43200")
		}
		w.Header().Set("Content-Type", contentType)
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Server-Timing", "quay-open;dur="+strconv.FormatInt(opened.Milliseconds(), 10))
		if file == "master.m3u8" {
			master, readErr := media.MasterFor(object, media.Sound(ctx.Query("surround")), ctx.Query("failover") == "true")
			if codec := ctx.Query("video"); codec != "" && readErr == nil {
				master, readErr = service.OneVideoCodec(r.Context(), ctx.Param("token"), master, codec)
			}
			if readErr != nil {
				_ = huma.WriteErr(api, ctx, http.StatusServiceUnavailable, "stream file is unavailable")
				return
			}
			http.ServeContent(w, r, file, modified, bytes.NewReader(master))
			return
		}
		if path.Ext(file) != ".m4s" {
			http.ServeContent(w, r, file, modified, object)
			return
		}
		response := &sliceResponse{ResponseWriter: w}
		http.ServeContent(response, r, file, modified, object)
		elapsed := time.Since(started)
		expected, _ := strconv.ParseInt(response.Header().Get("Content-Length"), 10, 64)
		// ServeContent does not return errors from reading the object. A
		// short body can therefore be the only indication of an upstream failure.
		short := r.Method != http.MethodHead && (response.status == http.StatusOK || response.status == http.StatusPartialContent) && response.bytes < expected
		if elapsed >= slowSliceThreshold || response.writeFailed || short {
			// Stream URLs contain private credentials. Record timings and byte
			// counts without the URL, file name, or underlying error text.
			slog.Warn("slow or interrupted HLS slice", "open_ms", opened.Milliseconds(), "total_ms", elapsed.Milliseconds(),
				"status", response.status, "bytes", response.bytes, "expected_bytes", expected, "write_failed", response.writeFailed,
				"request_canceled", r.Context().Err() != nil)
		}
	}
}

type sliceResponse struct {
	http.ResponseWriter
	status      int
	bytes       int64
	writeFailed bool
}

func (w *sliceResponse) WriteHeader(status int) {
	w.status = status
	w.ResponseWriter.WriteHeader(status)
}

func (w *sliceResponse) Write(body []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	n, err := w.ResponseWriter.Write(body)
	w.bytes += int64(n)
	w.writeFailed = w.writeFailed || err != nil
	return n, err
}
