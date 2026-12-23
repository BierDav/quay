package media

import (
	"context"
	"log/slog"
	"time"
)

const storageCountPoll = 30 * time.Second

// runStorageCount adds up what the parts of archived packages take, a few at a
// time: those archived just now, and once all from before it was recorded.
func (s *Service) runStorageCount(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(storageCountPoll)
	defer ticker.Stop()
	for ctx.Err() == nil {
		count, err := s.DB.Queries().FillVideoStorage(ctx)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not add up the storage of videos", "error", err)
		}
		if count > 0 && err == nil {
			continue
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
