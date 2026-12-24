package media

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// ErrMarkerRange indicates that a skip falls outside the video.
var ErrMarkerRange = errors.New("skip times must be within the video and the end must follow the start")

// SetMarker stores a manual marker, or removes it to allow automatic markers.
func (s *Service) SetMarker(ctx context.Context, id uuid.UUID, kind model.MarkerKind, interval *MarkerInterval) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, err := q.LockVideo(ctx, id)
		if err != nil {
			return err
		}
		if video.State != model.VideoStateReady {
			return pgx.ErrNoRows
		}
		if interval == nil {
			return q.RemoveMarkerBySource(ctx, sqlcgen.RemoveMarkerBySourceParams{VideoID: id, Kind: kind, Source: model.MarkerSourceManual})
		}
		if video.DurationSeconds == nil {
			return ErrMarkerRange
		}
		start, end, length := interval.StartSeconds, interval.EndSeconds, *video.DurationSeconds
		if kind.RunsToEnd() {
			// A player's idea of the length can differ by a frame from the probe's.
			end = min(end, length)
		} else if end >= length {
			return ErrMarkerRange
		}
		if !(start >= 0 && end > start) {
			return ErrMarkerRange
		}
		return q.UpsertManualMarker(ctx, sqlcgen.UpsertManualMarkerParams{
			VideoID: id, Kind: kind, StartSeconds: start, EndSeconds: end,
		})
	})
}

// MarkerInterval gives a skip's bounds in seconds from the start of the video.
type MarkerInterval struct {
	StartSeconds float64 `json:"startSeconds" minimum:"0"`
	EndSeconds   float64 `json:"endSeconds" exclusiveMinimum:"0"`
}
