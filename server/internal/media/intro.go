package media

import (
	"context"
	"errors"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// ErrIntroRange indicates that the intro falls outside the video.
var ErrIntroRange = errors.New("intro times must be within the video and the end must follow the start")

// SetIntro stores a manual marker, or removes it to allow automatic markers.
func (s *Service) SetIntro(ctx context.Context, id uuid.UUID, interval *IntroInterval) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, err := q.LockVideo(ctx, id)
		if err != nil {
			return err
		}
		if video.State != model.VideoStateReady {
			return pgx.ErrNoRows
		}
		if interval == nil {
			return q.RemoveIntroBySource(ctx, sqlcgen.RemoveIntroBySourceParams{VideoID: id, Source: model.MarkerSourceManual})
		}
		if video.DurationSeconds == nil ||
			!(interval.StartSeconds >= 0 && interval.EndSeconds > interval.StartSeconds &&
				interval.EndSeconds < *video.DurationSeconds) {
			return ErrIntroRange
		}
		return q.UpsertManualIntro(ctx, sqlcgen.UpsertManualIntroParams{
			VideoID: id, StartSeconds: interval.StartSeconds, EndSeconds: interval.EndSeconds,
		})
	})
}

// IntroInterval gives the intro bounds in seconds from the start of the video.
type IntroInterval struct {
	StartSeconds float64 `json:"startSeconds" minimum:"0"`
	EndSeconds   float64 `json:"endSeconds" exclusiveMinimum:"0"`
}
