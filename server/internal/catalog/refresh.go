package catalog

import (
	"context"
	"log/slog"
	"time"
)

// RunRefresh keeps the library's metadata fresh until ctx ends: new episodes of running shows appear by themselves,
// and nothing gets older than TMDB's terms allow.
func (s *Episodes) RunRefresh(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	for {
		if updated, failed, err := s.Refresh(ctx); err != nil {
			logger.Warn("could not list the titles to refresh", "err", err)
		} else if updated+failed > 0 {
			logger.Info("titles refreshed", "updated", updated, "failed", failed)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// Refresh fetches the titles again whose metadata is due: a day old for shows that go on, a month for the rest. One
// that fails is due again next time.
func (s *Episodes) Refresh(ctx context.Context) (updated, failed int, err error) {
	titles, err := s.DB.Queries().ListTitlesToRefresh(ctx)
	if err != nil {
		return 0, 0, err
	}
	for _, title := range titles {
		if ctx.Err() != nil {
			break
		}
		if _, err := s.ImportTMDBTitle(ctx, title.Kind, title.TmdbID); err != nil {
			failed++
			continue
		}
		updated++
	}
	return updated, failed, nil
}
