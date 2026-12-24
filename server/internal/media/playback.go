package media

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"path"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	streamLifetime = 12 * time.Hour
	// A token holds the video, profile and token IDs, its expiry, and a tag of
	// the package it was issued for.
	streamClaimsSize = 3*16 + 8 + 16
)

// ErrStreamUnauthorized indicates that a playback URL is invalid or expired.
var ErrStreamUnauthorized = errors.New("invalid playback token")

// errStreamReplaced fails a playback URL issued for another package of its
// video than the one it plays now, so it never mixes two packages' files.
var errStreamReplaced = fmt.Errorf("the playback URL's package was replaced: %w", pgx.ErrNoRows)

// PlaybackStart is where a player opens a video.
type PlaybackStart struct {
	// StreamURL is the private URL of the master playlist.
	StreamURL string
	// PositionSeconds is the profile's saved position.
	PositionSeconds float64
	// DurationSeconds is how long the whole video is, when known.
	DurationSeconds *float64
	// Live is set while the package is still being made: its playlists grow
	// until they end, and only what they list can be played.
	Live bool
	// PackageID names the package the stream plays (the packaging attempt that
	// made it): files cached of another package must not be mixed with it.
	PackageID string
}

// Playback creates a private playback URL and returns the profile's saved position.
func (s *Service) Playback(ctx context.Context, videoID, profileID, tokenID uuid.UUID) (PlaybackStart, error) {
	if len(s.StreamKey) < 32 || s.PublicURL == "" {
		return PlaybackStart{}, errors.New("playback is not configured")
	}
	v, live, err := s.playableVideo(ctx, videoID)
	if err != nil {
		return PlaybackStart{}, err
	}
	if s.Archive != nil && !live {
		if playErr := s.markPlayed(ctx, v); playErr != nil {
			return PlaybackStart{}, playErr
		}
	}
	progress, err := s.DB.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID: model.ProgressSlotID(profileID, v.TitleID, v.EpisodeID), ProfileID: profileID,
	})
	if err != nil && !store.IsNotFound(err) {
		return PlaybackStart{}, err
	}
	var claims [streamClaimsSize]byte
	copy(claims[0:16], videoID[:])
	copy(claims[16:32], profileID[:])
	copy(claims[32:48], tokenID[:])
	binary.BigEndian.PutUint64(claims[48:56], uint64(time.Now().Add(streamLifetime).Unix())) //nolint:gosec // Current Unix time and expiry are positive.
	packageTag := streamPackageTag(*v.S3Prefix)
	copy(claims[56:], packageTag[:])
	token := base64.RawURLEncoding.EncodeToString(append(claims[:], s.streamMAC(claims[:])...))
	return PlaybackStart{
		StreamURL:       strings.TrimRight(s.PublicURL, "/") + "/stream/" + token + "/master.m3u8",
		PositionSeconds: progress.PositionSeconds, DurationSeconds: v.DurationSeconds, Live: live,
		PackageID: path.Base(*v.S3Prefix),
	}, nil
}

// StreamStart says where a response for a file of size bytes, last modified
// at modified, begins: the offset of its first body byte.
type StreamStart func(size int64, modified time.Time) int64

// OpenStream authenticates a playback URL and opens one file of its package,
// from S3 or, while the package is evicted, from the archive, or one of its
// thumbnails. start says where the response will begin; nil means at 0.
func (s *Service) OpenStream(ctx context.Context, token, name string, start StreamStart) (io.ReadSeekCloser, time.Time, error) {
	v, err := s.streamVideo(ctx, token)
	if err != nil {
		return nil, time.Time{}, err
	}
	if thumbnailFile.MatchString(name) {
		// Beside the package, so they are there while it is evicted.
		object, _, modified, openErr := s.openObject(ctx, thumbnailPrefix(*v.S3Prefix)+"/"+name, start)
		return object, modified, openErr
	}
	if v.State != model.VideoStateReady && *v.S3Prefix == fragmentPrefix(v.ID) && strings.HasSuffix(name, ".m3u8") {
		object, err := s.openFragmentPlaylist(ctx, v.ID, name)
		// Finalization writes the VOD playlists before removing the checkpoint.
		if !store.IsNotFound(err) {
			return object, time.Time{}, err
		}
	}
	if name == "master.m3u8" && v.State == model.VideoStateReady {
		master, masterErr := s.DB.Queries().GetMaster(ctx, sqlcgen.GetMasterParams{VideoID: v.ID, PackagePrefix: *v.S3Prefix})
		if masterErr == nil {
			return databaseMasterReader{bytes.NewReader(master)}, time.Time{}, nil
		}
		if !store.IsNotFound(masterErr) {
			return nil, time.Time{}, masterErr
		}
	}
	if s.Archive != nil && v.State == model.VideoStateReady {
		object, modified, fallbackErr := s.openFallbackFile(ctx, v, name, start)
		if fallbackErr != nil || object != nil {
			return object, modified, fallbackErr
		}
	}
	return s.openStreamFile(ctx, v, name, start)
}

// OneVideoCodec is the master playlist of the package that token opens, with
// only its renditions in codec: "hevc" or "h264". The TVs of Samsung keep the
// last picture they had when a stream changes from one to the other.
func (s *Service) OneVideoCodec(ctx context.Context, token string, master []byte, codec string) ([]byte, error) {
	read := func(name string) ([]byte, error) {
		object, _, err := s.OpenStream(ctx, token, name, nil)
		if err != nil {
			return nil, err
		}
		defer func() { _ = object.Close() }()
		return io.ReadAll(object)
	}
	return withVideoCodec(master, codec, func(playlist string) ([]string, error) {
		text, err := read(playlist)
		if err != nil {
			return nil, err
		}
		files, _ := playlistFiles(string(text))
		if len(files) == 0 {
			return nil, fs.ErrNotExist
		}
		init, err := read(files[0])
		if err != nil {
			return nil, err
		}
		tracks, err := readInitTracks(init)
		if err != nil {
			return nil, nil //nolint:nilerr // Not known. A film that plays without the question plays with it too.
		}
		return tracks.codecs, nil
	})
}

func (s *Service) streamVideo(ctx context.Context, token string) (sqlcgen.Video, error) {
	if len(s.StreamKey) < 32 || len(token) != base64.RawURLEncoding.EncodedLen(streamClaimsSize+sha256.Size) {
		return sqlcgen.Video{}, ErrStreamUnauthorized
	}
	raw, err := base64.RawURLEncoding.Strict().DecodeString(token)
	now := uint64(time.Now().Unix()) //nolint:gosec // Current Unix time is positive.
	if err != nil || len(raw) != streamClaimsSize+sha256.Size ||
		!hmac.Equal(raw[streamClaimsSize:], s.streamMAC(raw[:streamClaimsSize])) ||
		binary.BigEndian.Uint64(raw[48:56]) <= now {
		return sqlcgen.Video{}, ErrStreamUnauthorized
	}
	valid, err := s.DB.Queries().TokenStillValid(ctx, sqlcgen.TokenStillValidParams{
		ID: uuid.UUID(raw[32:48]), ProfileID: uuid.UUID(raw[16:32]),
	})
	if err != nil {
		return sqlcgen.Video{}, err
	}
	if !valid {
		return sqlcgen.Video{}, ErrStreamUnauthorized
	}
	v, _, err := s.playableVideo(ctx, uuid.UUID(raw[0:16]))
	if err != nil {
		return sqlcgen.Video{}, err
	}
	if packageTag := streamPackageTag(*v.S3Prefix); !hmac.Equal(raw[56:streamClaimsSize], packageTag[:]) {
		return sqlcgen.Video{}, errStreamReplaced
	}
	return v, nil
}

// streamPackageTag names the package at prefix in a playback token.
func streamPackageTag(prefix string) [16]byte {
	sum := sha256.Sum256([]byte(prefix))
	return [16]byte(sum[:16])
}

// playableVideo returns a ready video, or one whose package is published as it
// is made (live) once some of it can play. A live video has the prefix of the
// attempt making it, which is its prefix once it is ready, and the duration
// of the whole video from the probe.
// The video and its progress are read in one query, so the switch to ready
// (which deletes the progress) is seen whole or not at all.
func (s *Service) playableVideo(ctx context.Context, id uuid.UUID) (sqlcgen.Video, bool, error) {
	row, err := s.DB.Queries().GetPlayableVideo(ctx, id)
	if err != nil {
		return sqlcgen.Video{}, false, err
	}
	v := row.Video
	if v.State == model.VideoStateReady && v.S3Prefix != nil && *v.S3Prefix != "" {
		return v, false, nil
	}
	if row.Fragmented && (v.State == model.VideoStateUploading || v.State == model.VideoStatePackaging) && row.PlayableSeconds != nil && *row.PlayableSeconds > 0 {
		prefix := fragmentPrefix(id)
		v.S3Prefix, v.DurationSeconds = &prefix, row.LiveDurationSeconds
		return v, true, nil
	}
	// A complete, seekable source can also publish a growing playlist.
	// LivePackaging describes input handling during upload, not output readiness.
	if (v.State == model.VideoStatePackaging ||
		(v.State == model.VideoStateUploading && v.LivePackaging != nil && *v.LivePackaging)) &&
		v.PackagingID != nil &&
		row.PlayableSeconds != nil && *row.PlayableSeconds > 0 {
		prefix := videoPrefix(id) + "/" + v.PackagingID.String()
		v.S3Prefix, v.DurationSeconds = &prefix, row.LiveDurationSeconds
		return v, true, nil
	}
	return sqlcgen.Video{}, false, pgx.ErrNoRows
}

func (s *Service) streamMAC(claims []byte) []byte {
	mac := hmac.New(sha256.New, s.StreamKey)
	_, _ = mac.Write(claims)
	return mac.Sum(nil)
}

// fragmentPlaylistReader serves the committed checkpoint through the same range handler as stored playlists.
type fragmentPlaylistReader struct{ *bytes.Reader }

func (fragmentPlaylistReader) Close() error { return nil }

func (s *Service) openFragmentPlaylist(ctx context.Context, id uuid.UUID, name string) (io.ReadSeekCloser, error) {
	upload, err := s.DB.Queries().GetFragmentUpload(ctx, id)
	if err != nil {
		return nil, err
	}
	var checkpoint fragmentCheckpoint
	if err := json.Unmarshal(upload.Checkpoint, &checkpoint); err != nil {
		return nil, err
	}
	// The small rendition is offered once it is complete. A player that changed
	// to it before would stop where it ends. Nor may it come and go: the Android
	// app drops what it has loaded when a master playlist loses a rendition.
	text := withoutFallback(checkpoint.Master)
	if name != "master.m3u8" {
		playlist, ok := checkpoint.Media[name]
		if !ok {
			return nil, fs.ErrNotExist
		}
		// Players know it from an upload that an earlier version began.
		if name == "fallback.m3u8" && checkpoint.FallbackDeferred {
			progress, err := s.DB.Queries().GetFragmentFallback(ctx, id)
			if err != nil {
				return nil, err
			}
			var made fragmentFallback
			if err := json.Unmarshal(progress, &made); err != nil {
				return nil, err
			}
			playlist = made.Playlist
		}
		// A complete upload ends, but a worker still adds to its small rendition.
		text = playlist.render(checkpoint.Finished != nil && name != "fallback.m3u8")
	}
	return fragmentPlaylistReader{bytes.NewReader([]byte(text))}, nil
}
