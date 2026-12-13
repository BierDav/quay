// Package watchsync synchronizes opted-in profiles' watched episodes with SerienStream.
package watchsync

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	firstPage        = "/account/watch-history"
	pagesPerSync     = 24
	fullSyncInterval = 3 * time.Hour
)

type remote interface {
	login(context.Context) error
	history(context.Context, string) ([]episode, string, error)
	imdb(context.Context, string) (*string, error)
	suggestions(context.Context, string) ([]string, error)
	markWatched(context.Context, episode) error
}

type accountSync struct {
	store     *store.Store
	remote    remote
	accountID uuid.UUID
	profileID uuid.UUID
}

func (s *accountSync) readHistory(ctx context.Context) (int, error) {
	state, err := s.store.Queries().GetStoScan(ctx, s.accountID)
	if err != nil && !store.IsNotFound(err) {
		return 0, err
	}
	latest, next, err := s.remote.history(ctx, firstPage)
	if err != nil {
		return 0, err
	}
	if err := s.recordPage(ctx, latest, nil); err != nil {
		return 0, err
	}
	observed := len(latest)
	if state.NextPage == nil && state.CompletedAt != nil && time.Since(*state.CompletedAt) < fullSyncInterval {
		return observed, nil
	}
	if state.NextPage != nil {
		next = *state.NextPage
	}
	for i := 1; i < pagesPerSync && next != ""; i++ {
		current := next
		entries, following, err := s.remote.history(ctx, current)
		if missing(err) {
			// A stale cursor may disappear from the remote history between passes.
			return observed, s.store.Queries().SaveStoScan(ctx, sqlcgen.SaveStoScanParams{AccountID: s.accountID})
		}
		if err != nil {
			return observed, err
		}
		if following == current {
			return observed, errors.New("SerienStream repeated a history cursor")
		}
		next = following
		state := sqlcgen.SaveStoScanParams{AccountID: s.accountID, NextPage: optional(next)}
		if next == "" {
			now := time.Now()
			state.CompletedAt = &now
		}
		if err := s.recordPage(ctx, entries, &state); err != nil {
			return observed, err
		}
		observed += len(entries)
	}
	if observed == len(latest) && next == "" {
		now := time.Now()
		return observed, s.store.Queries().SaveStoScan(ctx, sqlcgen.SaveStoScanParams{AccountID: s.accountID, CompletedAt: &now})
	}
	return observed, nil
}

func optional(v string) *string {
	if v == "" {
		return nil
	}
	return &v
}

func (s *accountSync) recordPage(
	ctx context.Context, entries []episode, scan *sqlcgen.SaveStoScanParams,
) error {
	return s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		for _, e := range entries {
			if err := q.RecordStoWatched(ctx, sqlcgen.RecordStoWatchedParams{
				AccountID: s.accountID, Slug: e.slug, Season: e.season, Episode: e.number,
			}); err != nil {
				return err
			}
		}
		if scan != nil {
			return q.SaveStoScan(ctx, *scan)
		}
		return nil
	})
}

func (s *accountSync) identifyShows(ctx context.Context) error {
	q := s.store.Queries()
	slugs, err := q.ListStoSlugsToIdentify(ctx, s.accountID)
	if err != nil {
		return err
	}
	for _, slug := range slugs {
		imdb, lookupErr := s.remote.imdb(ctx, slug)
		if lookupErr != nil && !missing(lookupErr) {
			return lookupErr
		}
		if saveErr := q.RememberStoSeries(ctx, sqlcgen.RememberStoSeriesParams{Slug: slug, ImdbID: imdb}); saveErr != nil {
			return saveErr
		}
	}

	titles, err := q.ListStoTitlesToFind(ctx, s.profileID)
	if err != nil {
		return err
	}
	for _, title := range titles {
		if err := s.findShow(ctx, title); err != nil {
			return err
		}
	}
	return nil
}

func (s *accountSync) findShow(ctx context.Context, title sqlcgen.ListStoTitlesToFindRow) error {
	q := s.store.Queries()
	seen := map[string]bool{}
	for _, name := range []string{title.OriginalTitle, title.Name.De, title.Name.En} {
		if len(strings.TrimSpace(name)) < 3 {
			continue
		}
		slugs, err := s.remote.suggestions(ctx, name)
		if err != nil {
			return err
		}
		for _, slug := range slugs {
			if seen[slug] {
				continue
			}
			seen[slug] = true
			imdb, err := s.remote.imdb(ctx, slug)
			if missing(err) {
				continue
			}
			if err != nil {
				return err
			}
			if imdb != nil && *imdb == *title.ImdbID {
				return q.RememberStoSeries(ctx, sqlcgen.RememberStoSeriesParams{Slug: slug, ImdbID: imdb})
			}
		}
	}
	return q.RecordStoTitleLookup(ctx, title.ID)
}

func (s *accountSync) applyHistory(ctx context.Context) (int, error) {
	pending, err := s.store.Queries().ListStoWatchedToApply(ctx, s.accountID)
	if err != nil {
		return 0, err
	}
	for i, row := range pending {
		err := s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
			if _, err := q.LockActiveStoAccount(ctx, s.accountID); err != nil {
				return err
			}
			id := model.ProgressSlotID(s.profileID, row.TitleID, &row.EpisodeID)
			if err := q.LockProgressSlot(ctx, id); err != nil {
				return err
			}
			if err := q.ApplyStoWatched(ctx, sqlcgen.ApplyStoWatchedParams{
				ID: id, ProfileID: s.profileID, TitleID: row.TitleID, EpisodeID: &row.EpisodeID,
			}); err != nil {
				return err
			}
			return q.ConfirmStoWatchedApplied(ctx, sqlcgen.ConfirmStoWatchedAppliedParams{
				AccountID: s.accountID, Slug: row.Slug, Season: row.Season, Episode: row.Episode,
			})
		})
		if err != nil {
			return i, err
		}
	}
	return len(pending), nil
}

func (s *accountSync) sendHistory(ctx context.Context) (int, error) {
	q := s.store.Queries()
	items, err := q.ListStoWatchedToSend(ctx, s.accountID)
	if err != nil {
		return 0, err
	}
	var sent int
	for _, row := range items {
		err := s.store.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
			if _, err := q.LockActiveStoAccount(ctx, s.accountID); err != nil {
				return err
			}
			err := s.remote.markWatched(ctx, episode{slug: row.Slug, season: row.Season, number: row.Episode})
			if missing(err) {
				return q.RecordStoMissingEpisode(ctx, sqlcgen.RecordStoMissingEpisodeParams{
					AccountID: s.accountID, Slug: row.Slug, Season: row.Season, Episode: row.Episode,
				})
			}
			if err != nil {
				return fmt.Errorf("send watched state: %w", err)
			}
			if err := q.RecordStoWatched(ctx, sqlcgen.RecordStoWatchedParams{
				AccountID: s.accountID, Slug: row.Slug, Season: row.Season, Episode: row.Episode, Applied: true,
			}); err != nil {
				return err
			}
			sent++
			return nil
		})
		if err != nil {
			return sent, err
		}
	}
	return sent, nil
}
