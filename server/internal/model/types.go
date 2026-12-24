// Package model defines domain value types shared between the PostgreSQL store
// (via sqlc type overrides) and the HTTP API layer.
package model

// LocalizedText stores text keyed by BCP 47 / ISO 639-1 language codes (de, en).
// Clients select their preferred language and fall back to the other language
// or the title's original_title.
type LocalizedText struct {
	De string `json:"de,omitempty" doc:"German localization, if available."`
	En string `json:"en,omitempty" doc:"English localization, if available."`
}

// LocalizedTextList is an ordered slice of localized labels (for example genres).
type LocalizedTextList []LocalizedText

// TitleKind distinguishes feature films from episodic shows.
type TitleKind string

const (
	// TitleKindMovie represents a standalone film.
	TitleKindMovie TitleKind = "movie"
	// TitleKindShow represents an episodic series.
	TitleKindShow TitleKind = "show"
)

// VideoState represents the lifecycle state of an uploaded or packaged video.
type VideoState string

const (
	// VideoStateUploading indicates a resumable upload is in progress.
	VideoStateUploading VideoState = "uploading"
	// VideoStateQueued indicates upload finished and awaits a worker.
	VideoStateQueued VideoState = "queued"
	// VideoStatePackaging indicates a worker is currently remuxing to HLS.
	VideoStatePackaging VideoState = "packaging"
	// VideoStateReady indicates the HLS package is stored in S3 and playable.
	VideoStateReady VideoState = "ready"
	// VideoStateFailed indicates packaging exhausted retries.
	VideoStateFailed VideoState = "failed"
)

// VideoInfo captures stream-level video metadata extracted by ffprobe.
type VideoInfo struct {
	Codec  string `json:"codec" doc:"Video codec identifier (e.g. h264, hevc)."`
	Width  int    `json:"width" doc:"Video width in pixels."`
	Height int    `json:"height" doc:"Video height in pixels."`
	HDR    bool   `json:"hdr,omitempty" doc:"True when the packaged picture is HDR."`
	// HDRFormat is what players of the package get, not what its source had.
	HDRFormat *string `json:"hdrFormat,omitempty" enum:"hdr10,hlg,dolby_vision" doc:"Kind of HDR; set along with hdr."`
}

// The kinds of HDR a package can have.
const (
	HDR10          = "hdr10"
	HDRHLG         = "hlg"
	HDRDolbyVision = "dolby_vision"
)

// VideoStorage is how many bytes the parts of a stored package take.
type VideoStorage struct {
	// Video is the full picture (with the sound, in packages that keep a single track in its files).
	Video     int64 `json:"video" doc:"Bytes of the full picture."`
	Small     int64 `json:"small" doc:"Bytes of the smaller rendition for weak connections."`
	Stereo    int64 `json:"stereo" doc:"Bytes of the stereo tracks."`
	Surround  int64 `json:"surround" doc:"Bytes of the surround tracks."`
	Subtitles int64 `json:"subtitles" doc:"Bytes of the subtitles."`
}

// VideoCrop is the picture inside black bars burned into a source video
// (letterbox or pillarbox), in the source's pixels. Packaging keeps only this
// rectangle.
type VideoCrop struct {
	X      int `json:"x" minimum:"0" doc:"Left edge of the picture in pixels."`
	Y      int `json:"y" minimum:"0" doc:"Top edge of the picture in pixels."`
	Width  int `json:"width" minimum:"1" doc:"Width of the picture in pixels."`
	Height int `json:"height" minimum:"1" doc:"Height of the picture in pixels."`
}

// Track describes an audio or subtitle rendition inside a packaged HLS stream.
type Track struct {
	Language string  `json:"language" doc:"ISO 639-2 language code, or 'und' if unknown."`
	Name     *string `json:"name,omitempty" doc:"Human-readable track label."`
	Codec    string  `json:"codec,omitempty" doc:"Codec name (e.g. aac, ac3, eac3, webvtt)."`
	Group    *string `json:"group,omitempty" enum:"stereo,surround" doc:"Audio rendition group. A track with more than two channels has an entry in each. Missing for packages from before surround sound was kept, which only have stereo."`
	Channels *int    `json:"channels,omitempty" doc:"Audio channel count."`
	Atmos    bool    `json:"atmos,omitempty" doc:"True when the track carries Dolby Atmos."`
	Default  bool    `json:"default,omitempty" doc:"True if selected by default."`
	Forced   bool    `json:"forced,omitempty" doc:"True for forced subtitle tracks."`
	OCR      bool    `json:"ocr,omitempty" doc:"True when subtitles were converted via OCR."`
}

// TrackList is an ordered list of audio or subtitle tracks.
type TrackList []Track

// MarkerKind classifies skip intervals inside a video.
type MarkerKind string

const (
	// MarkerKindIntro marks the opening sequence.
	MarkerKindIntro MarkerKind = "intro"
	// MarkerKindRecap marks a previous-episode recap.
	MarkerKindRecap MarkerKind = "recap"
	// MarkerKindOutro marks closing credits.
	MarkerKindOutro MarkerKind = "outro"
	// MarkerKindPreview marks a next-episode preview.
	MarkerKindPreview MarkerKind = "preview"
)

// RunsToEnd reports whether a skip of this kind may last until the video ends.
// An intro or a recap leads into the programme, so it has to end before.
func (k MarkerKind) RunsToEnd() bool {
	return k == MarkerKindOutro || k == MarkerKindPreview
}

// MarkerSource identifies whether a skip marker came from SkipDB or manual entry.
type MarkerSource string

const (
	// MarkerSourceSkipDB marks a community-supplied SkipDB segment.
	MarkerSourceSkipDB MarkerSource = "skipdb"
	// MarkerSourceManual marks a user-edited segment that sync never overwrites.
	MarkerSourceManual MarkerSource = "manual"
)

// CreditKind classifies a person's role on a title or episode.
type CreditKind string

const (
	// CreditKindCast marks billed cast members.
	CreditKindCast CreditKind = "cast"
	// CreditKindGuest marks episode guest stars.
	CreditKindGuest CreditKind = "guest"
	// CreditKindDirector marks directors.
	CreditKindDirector CreditKind = "director"
	// CreditKindWriter marks writers.
	CreditKindWriter CreditKind = "writer"
)

// TokenKind distinguishes interactive app sessions from automation API tokens.
type TokenKind string

const (
	// TokenKindSession marks an app device session.
	TokenKindSession TokenKind = "session"
	// TokenKindAPI marks a long-lived quay_ API token (for example for a downloader).
	TokenKindAPI TokenKind = "api"
)
