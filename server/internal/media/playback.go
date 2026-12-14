package media

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	streamLifetime   = 12 * time.Hour
	streamClaimsSize = 3*16 + 8
)

// ErrStreamUnauthorized indicates that a playback URL is invalid or expired.
var ErrStreamUnauthorized = errors.New("invalid playback token")

// Playback creates a private playback URL and returns the profile's saved position.
func (s *Service) Playback(ctx context.Context, videoID, profileID, tokenID uuid.UUID) (string, float64, error) {
	if len(s.StreamKey) < 32 || s.PublicURL == "" {
		return "", 0, errors.New("playback is not configured")
	}
	v, err := s.readyVideo(ctx, videoID)
	if err != nil {
		return "", 0, err
	}
	if s.Archive != nil {
		if playErr := s.markPlayed(ctx, v); playErr != nil {
			return "", 0, playErr
		}
	}
	progress, err := s.DB.Queries().GetProgressByID(ctx, sqlcgen.GetProgressByIDParams{
		ID: model.ProgressSlotID(profileID, v.TitleID, v.EpisodeID), ProfileID: profileID,
	})
	if err != nil && !store.IsNotFound(err) {
		return "", 0, err
	}
	var claims [streamClaimsSize]byte
	copy(claims[0:16], videoID[:])
	copy(claims[16:32], profileID[:])
	copy(claims[32:48], tokenID[:])
	binary.BigEndian.PutUint64(claims[48:], uint64(time.Now().Add(streamLifetime).Unix())) //nolint:gosec // Current Unix time and expiry are positive.
	token := base64.RawURLEncoding.EncodeToString(append(claims[:], s.streamMAC(claims[:])...))
	return strings.TrimRight(s.PublicURL, "/") + "/stream/" + token + "/master.m3u8", progress.PositionSeconds, nil
}

// OpenStream authenticates a playback URL and opens one file of its package,
// from S3 or, while the package is evicted, from the archive. start is where
// the response will begin (the start of a byte range request).
func (s *Service) OpenStream(ctx context.Context, token, name string, start int64) (io.ReadSeekCloser, time.Time, error) {
	v, err := s.streamVideo(ctx, token)
	if err != nil {
		return nil, time.Time{}, err
	}
	return s.openStreamFile(ctx, v, name, start)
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
	return s.readyVideo(ctx, uuid.UUID(raw[0:16]))
}

func (s *Service) readyVideo(ctx context.Context, id uuid.UUID) (sqlcgen.Video, error) {
	v, err := s.DB.Queries().GetVideo(ctx, id)
	if err == nil && (v.State != model.VideoStateReady || v.S3Prefix == nil || *v.S3Prefix == "") {
		return sqlcgen.Video{}, pgx.ErrNoRows
	}
	return v, err
}

func (s *Service) streamMAC(claims []byte) []byte {
	mac := hmac.New(sha256.New, s.StreamKey)
	_, _ = mac.Write(claims)
	return mac.Sum(nil)
}
