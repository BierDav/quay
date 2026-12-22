package api

import (
	"context"
	"encoding/base64"
	"errors"
	"log/slog"
	"mime"
	"net/http"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/danielgtaylor/huma/v2"
	"github.com/danielgtaylor/huma/v2/adapters/humago"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const uploadContentType = "application/offset+octet-stream"

const tusVersion = "1.0.0"

type createUploadInput struct {
	Length   int64  `header:"Upload-Length" required:"true" minimum:"1"`
	Metadata string `header:"Upload-Metadata" required:"true" maxLength:"4096" doc:"Base64-encoded titleId and filename, with optional episodeId and clientKey."`
}

type tusOptionsOutput struct {
	Version    string `header:"Tus-Version"`
	Extensions string `header:"Tus-Extension"`
	MaxSize    int64  `header:"Tus-Max-Size"`
}

type videoIDInput struct {
	ID uuid.UUID `path:"id" format:"uuid"`
}

type appendUploadInput struct {
	ID     uuid.UUID `path:"id" format:"uuid"`
	Offset int64     `header:"Upload-Offset" required:"true" minimum:"0"`
	Length int64     `header:"Content-Length" required:"true" minimum:"0"`
}

// UploadHeaders describes the durable state of a resumable upload.
type UploadHeaders struct {
	Metadata     string `header:"Upload-Metadata"`
	CacheControl string `header:"Cache-Control"`
	Offset       int64  `header:"Upload-Offset" doc:"Number of bytes durably stored."`
	Length       int64  `header:"Upload-Length" doc:"Total size of the source file in bytes."`
	State        string `header:"Upload-State" doc:"Current video state."`
}

type videoDTO struct {
	ID              uuid.UUID        `json:"id" format:"uuid"`
	TitleID         uuid.UUID        `json:"titleId" format:"uuid"`
	EpisodeID       *uuid.UUID       `json:"episodeId,omitempty" format:"uuid"`
	State           model.VideoState `json:"state" enum:"uploading,queued,packaging,ready,failed"`
	Size            int64            `json:"size"`
	ReceivedBytes   int64            `json:"receivedBytes"`
	DurationSeconds *float64         `json:"durationSeconds,omitempty"`
	Error           *string          `json:"error,omitempty"`
}

type videoOutput struct {
	Body videoDTO
}

type introInput struct {
	ID   uuid.UUID `path:"id" format:"uuid"`
	Body media.IntroInterval
}

type createUploadOutput struct {
	Location string `header:"Location"`
}

func videoResponse(v sqlcgen.Video) videoDTO {
	return videoDTO{
		ID: v.ID, TitleID: v.TitleID, EpisodeID: v.EpisodeID, State: v.State,
		Size: v.SizeBytes, ReceivedBytes: v.ReceivedBytes, DurationSeconds: v.DurationSeconds, Error: v.Error,
	}
}

func videoUploadHeaders(v sqlcgen.Video) UploadHeaders {
	return UploadHeaders{CacheControl: "no-store", Offset: v.ReceivedBytes, Length: v.SizeBytes, State: string(v.State)}
}

func requireMedia(ctx context.Context, service *media.Service) (Principal, error) {
	p, ok := PrincipalFromContext(ctx)
	if !ok {
		return Principal{}, huma.Error401Unauthorized("authentication required")
	}
	if service == nil {
		return Principal{}, huma.Error503ServiceUnavailable("media storage is unavailable")
	}
	return p, nil
}

func mediaError(err error) huma.StatusError {
	switch {
	case store.IsNotFound(err):
		return huma.Error404NotFound("video or catalogue slot not found")
	case errors.Is(err, media.ErrUploadInput):
		return huma.Error400BadRequest("invalid upload slot, size, offset or chunk")
	case errors.Is(err, media.ErrIntroRange):
		return huma.Error400BadRequest(err.Error())
	case errors.Is(err, media.ErrUploadConflict):
		return huma.Error409Conflict("upload state changed or slot already has a pending upload")
	case errors.Is(err, media.ErrStorageLimit):
		return huma.Error507InsufficientStorage("media storage limit reached")
	default:
		// The client only sees 503; say why here. On 2026-12-17 it was S3
		// part uploads timing out on a volume server behind a full uplink.
		if !errors.Is(err, context.Canceled) { // Else the client went away.
			slog.Error("media operation failed", "error", err)
		}
		return huma.Error503ServiceUnavailable("media operation unavailable")
	}
}

// tusUpload checks the protocol version before a request can modify an upload.
func tusUpload(api huma.API) func(huma.Context, func(huma.Context)) {
	return func(ctx huma.Context, next func(huma.Context)) {
		ctx.SetHeader("Tus-Resumable", tusVersion)
		if ctx.Header("Tus-Resumable") != tusVersion {
			ctx.SetHeader("Tus-Version", tusVersion)
			_ = huma.WriteErr(api, ctx, http.StatusPreconditionFailed, "Tus-Resumable must be 1.0.0")
			return
		}
		next(ctx)
	}
}

func parseUploadMetadata(raw string) (map[string]string, error) {
	if len(raw) > 4096 {
		return nil, media.ErrUploadInput
	}
	fields := make(map[string]string)
	for _, item := range strings.Split(raw, ",") {
		key, encoded, _ := strings.Cut(item, " ")
		_, duplicate := fields[key]
		if key == "" || duplicate || strings.ContainsAny(key, "\t\r\n") {
			return nil, media.ErrUploadInput
		}
		value, err := base64.StdEncoding.Strict().DecodeString(encoded)
		if err != nil {
			return nil, media.ErrUploadInput
		}
		fields[key] = string(value)
	}
	return fields, nil
}

func registerMediaRoutes(api huma.API, service *media.Service) {
	protocol := tusUpload(api)
	huma.Register(api, huma.Operation{
		OperationID: "uploadOptions", Method: http.MethodOptions, Path: "/v1/uploads",
		Summary: "Discover supported tus upload capabilities", Tags: []string{"videos"},
		DefaultStatus: http.StatusNoContent,
	}, func(context.Context, *struct{}) (*tusOptionsOutput, error) {
		return &tusOptionsOutput{Version: tusVersion, Extensions: "creation", MaxSize: media.MaxUploadSize}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "createUpload", Method: http.MethodPost, Path: "/v1/uploads",
		Summary: "Create or resume a video upload", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusCreated,
		Errors:        []int{400, 401, 404, 409, 412, 413, 503, 507},
		Middlewares:   huma.Middlewares{protocol},
	}, func(ctx context.Context, input *createUploadInput) (*createUploadOutput, error) {
		p, err := requireMedia(ctx, service)
		if err != nil {
			return nil, err
		}
		if input.Length > media.MaxUploadSize {
			return nil, huma.Error413RequestEntityTooLarge("upload exceeds Tus-Max-Size")
		}
		metadata, err := parseUploadMetadata(input.Metadata)
		if err != nil {
			return nil, mediaError(err)
		}
		title, err := uuid.Parse(metadata["titleId"])
		if err != nil || !utf8.ValidString(metadata["filename"]) {
			return nil, mediaError(media.ErrUploadInput)
		}
		var episode *uuid.UUID
		if raw := metadata["episodeId"]; raw != "" {
			id, parseErr := uuid.Parse(raw)
			if parseErr != nil {
				return nil, mediaError(media.ErrUploadInput)
			}
			episode = &id
		}
		var key *string
		if raw := metadata["clientKey"]; raw != "" {
			key = &raw
		}
		format := metadata["quayFormat"]
		if format != "" && format != media.FragmentUploadFormat {
			return nil, mediaError(media.ErrUploadInput)
		}
		policy, specified := metadata["quayIfExists"]
		if specified && policy != "skip" && policy != "replace" {
			return nil, mediaError(media.ErrUploadInput)
		}
		v, err := service.Create(ctx, media.UploadRequest{
			TitleID: title, EpisodeID: episode, ProfileID: p.ProfileID,
			FileName: metadata["filename"], Size: input.Length, Key: key, Metadata: input.Metadata,
			Fragmented: format == media.FragmentUploadFormat, OnlyIfMissing: policy == "skip",
		})
		if errors.Is(err, media.ErrSlotBusy) {
			return nil, huma.ErrorWithHeaders(huma.Error409Conflict("another upload is active"), http.Header{
				"Quay-Upload-Result": {"slot-busy"}, "Retry-After": {"60"},
			})
		}
		if errors.Is(err, media.ErrAlreadyReady) {
			// Distinguish an occupied slot from a tus protocol version error.
			return nil, huma.ErrorWithHeaders(huma.Error412PreconditionFailed("video already available"), http.Header{"Quay-Upload-Result": {"already-ready"}})
		}
		if err != nil {
			return nil, mediaError(err)
		}
		return &createUploadOutput{Location: "/v1/uploads/" + v.ID.String()}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "getUploadOffset", Method: http.MethodHead, Path: "/v1/uploads/{id}",
		Summary: "Read the durable upload offset", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{401, 404, 412, 503},
		Middlewares: huma.Middlewares{protocol},
	}, func(ctx context.Context, input *videoIDInput) (*UploadHeaders, error) {
		p, err := requireMedia(ctx, service)
		if err != nil {
			return nil, err
		}
		v, err := service.UploadStatus(ctx, input.ID, p.ProfileID)
		if err != nil {
			return nil, mediaError(err)
		}
		headers := videoUploadHeaders(v)
		headers.Metadata, err = service.DB.Queries().GetUploadMetadata(ctx, v.ID)
		if err != nil && !store.IsNotFound(err) {
			return nil, mediaError(err)
		}
		return &headers, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "appendUpload", Method: http.MethodPatch, Path: "/v1/uploads/{id}",
		Summary: "Append bytes at the current tus upload offset", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{400, 401, 404, 409, 412, 413, 415, 503},
		RequestBody: &huma.RequestBody{Required: true, Content: map[string]*huma.MediaType{
			uploadContentType: {Schema: &huma.Schema{Type: "string", Format: "binary"}},
		}},
		Middlewares: huma.Middlewares{protocol, appendUploadStream(api, service)},
	}, func(context.Context, *appendUploadInput) (*UploadHeaders, error) {
		return nil, huma.Error500InternalServerError("upload stream handler unavailable")
	})

	huma.Register(api, huma.Operation{
		OperationID: "getVideo", Method: http.MethodGet, Path: "/v1/videos/{id}",
		Summary: "Read a video's state", Tags: []string{"videos"}, Security: bearerSecurity,
		Errors: []int{401, 404, 503},
	}, func(ctx context.Context, input *videoIDInput) (*videoOutput, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		v, err := service.DB.Queries().GetVideo(ctx, input.ID)
		if err != nil {
			return nil, mediaError(err)
		}
		return &videoOutput{Body: videoResponse(v)}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "putVideoIntro", Method: http.MethodPut, Path: "/v1/videos/{id}/intro",
		Summary: "Set an intro marker from playback", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{400, 401, 404, 503},
	}, func(ctx context.Context, input *introInput) (*struct{}, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		if err := service.SetIntro(ctx, input.ID, &input.Body); err != nil {
			return nil, mediaError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "deleteVideoIntro", Method: http.MethodDelete, Path: "/v1/videos/{id}/intro",
		Summary: "Remove a manual intro marker", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{401, 404, 503},
	}, func(ctx context.Context, input *videoIDInput) (*struct{}, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		if err := service.SetIntro(ctx, input.ID, nil); err != nil {
			return nil, mediaError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "deleteVideo", Method: http.MethodDelete, Path: "/v1/videos/{id}",
		Summary: "Delete a video from its catalogue slot", Tags: []string{"videos"}, Security: bearerSecurity,
		DefaultStatus: http.StatusNoContent, Errors: []int{401, 404, 503},
	}, func(ctx context.Context, input *videoIDInput) (*struct{}, error) {
		if _, err := requireMedia(ctx, service); err != nil {
			return nil, err
		}
		if err := service.Delete(ctx, input.ID); err != nil {
			return nil, mediaError(err)
		}
		return nil, nil
	})
}

// Read the body after the global authentication middleware, before Huma buffers it.
func appendUploadStream(api huma.API, service *media.Service) func(huma.Context, func(huma.Context)) {
	return func(ctx huma.Context, _ func(huma.Context)) {
		p, err := requireMedia(ctx.Context(), service)
		if err != nil {
			var statusErr huma.StatusError
			if errors.As(err, &statusErr) {
				_ = huma.WriteErr(api, ctx, statusErr.GetStatus(), statusErr.Error())
			}
			return
		}
		r, w := humago.Unwrap(ctx)
		contentType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if err != nil || contentType != uploadContentType {
			_ = huma.WriteErr(api, ctx, http.StatusUnsupportedMediaType, "expected "+uploadContentType)
			return
		}
		id, idErr := uuid.Parse(ctx.Param("id"))
		offset, offsetErr := strconv.ParseInt(r.Header.Get("Upload-Offset"), 10, 64)
		if idErr != nil || offsetErr != nil || offset < 0 || r.ContentLength < 0 {
			_ = huma.WriteErr(api, ctx, http.StatusBadRequest, "invalid upload ID, offset or chunk length")
			return
		}
		if r.ContentLength > media.ChunkSize {
			_ = huma.WriteErr(api, ctx, http.StatusRequestEntityTooLarge, "tus PATCH exceeds 64 MiB")
			return
		}
		body := http.MaxBytesReader(w, r.Body, r.ContentLength)
		v, err := service.Append(ctx.Context(), id, p.ProfileID, offset, r.ContentLength, body)
		if err != nil {
			statusErr := mediaError(err)
			_ = huma.WriteErr(api, ctx, statusErr.GetStatus(), statusErr.Error())
			return
		}
		ctx.SetHeader("Cache-Control", "no-store")
		ctx.SetHeader("Upload-Offset", strconv.FormatInt(v.ReceivedBytes, 10))
		ctx.SetHeader("Upload-Length", strconv.FormatInt(v.SizeBytes, 10))
		ctx.SetHeader("Upload-State", string(v.State))
		ctx.SetStatus(http.StatusNoContent)
	}
}
