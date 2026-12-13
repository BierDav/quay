package store_test

import (
	"context"
	"errors"
	"os"
	"testing"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgconn"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestMain(m *testing.M) {
	os.Exit(storetest.RunWithSharedCluster(m))
}

func TestStoreVerticalSliceAndInvariants(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	displayName := "Test Viewer"
	profile, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "sub-123",
		Username:    "viewer",
		DisplayName: &displayName,
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	if profile.ID == uuid.Nil {
		t.Fatal("expected generated UUIDv7 profile ID")
	}

	imdbID := "tt0133093"
	year := int32(1999)
	runtime := int32(136)
	status := "Released"
	title, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindMovie,
		TmdbID:           603,
		ImdbID:           &imdbID,
		OriginalTitle:    "The Matrix",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "The Matrix", De: "Matrix"},
		Overview:         model.LocalizedText{En: "A computer hacker learns the truth."},
		Tagline:          model.LocalizedText{En: "Free your mind."},
		Genres:           model.LocalizedTextList{{En: "Science Fiction", De: "Science-Fiction"}},
		Year:             &year,
		RuntimeMinutes:   &runtime,
		Poster:           model.LocalizedText{En: "/poster.jpg"},
		Logo:             model.LocalizedText{},
		Status:           &status,
	})
	if err != nil {
		t.Fatalf("UpsertTitle: %v", err)
	}

	// Verify film progress UNIQUE NULLS NOT DISTINCT upserts cleanly when episode_id IS NULL.
	dur := 8160.0
	watchedFalse := false
	watchedTrue := true
	slotID := model.ProgressSlotID(profile.ID, title.ID, nil)
	p1, err := s.Queries().UpsertProgress(ctx, sqlcgen.UpsertProgressParams{
		ID:              slotID,
		ProfileID:       profile.ID,
		TitleID:         title.ID,
		EpisodeID:       nil,
		PositionSeconds: 120.5,
		DurationSeconds: &dur,
		Watched:         &watchedFalse,
	})
	if err != nil {
		t.Fatalf("UpsertProgress (first): %v", err)
	}

	p2, err := s.Queries().UpsertProgress(ctx, sqlcgen.UpsertProgressParams{
		ID:              slotID,
		ProfileID:       profile.ID,
		TitleID:         title.ID,
		EpisodeID:       nil,
		PositionSeconds: 7800.0,
		DurationSeconds: &dur,
		Watched:         &watchedTrue,
	})
	if err != nil {
		t.Fatalf("UpsertProgress (update): %v", err)
	}
	if p1.ID != slotID || p1.ID != p2.ID {
		t.Fatalf("expected NULLS NOT DISTINCT upsert to update canonical slot row: %s vs %s vs %s", slotID, p1.ID, p2.ID)
	}
	if !p2.UpdatedAt.After(p1.UpdatedAt) {
		t.Fatalf("expected UpsertProgress updated_at to advance strictly: p1=%v p2=%v", p1.UpdatedAt, p2.UpdatedAt)
	}
	if !p2.Watched || p2.PositionSeconds != 7800.0 {
		t.Fatalf("unexpected updated progress: %+v", p2)
	}

	// Verify partial unique index enforces at most one ready video per film slot.
	_, err = s.Pool().Exec(ctx,
		`INSERT INTO videos (title_id, state, size_bytes) VALUES ($1, 'ready', 1024)`,
		title.ID,
	)
	if err != nil {
		t.Fatalf("insert first ready video: %v", err)
	}
	_, err = s.Pool().Exec(ctx,
		`INSERT INTO videos (title_id, state, size_bytes) VALUES ($1, 'ready', 2048)`,
		title.ID,
	)
	if err == nil {
		t.Fatal("expected partial unique index to reject second ready video for same film slot")
	}

	// Verify deleting a title with a video is refused (0 rows affected).
	deleted, err := s.Queries().DeleteTitleIfEmpty(ctx, title.ID)
	if err != nil {
		t.Fatalf("DeleteTitleIfEmpty: %v", err)
	}
	if deleted != 0 {
		t.Fatalf("expected title with video not to be deleted, got %d rows", deleted)
	}

	// Verify ListTitles reports available_count = 1 and slot_count = 1.
	listed, err := s.Queries().ListTitles(ctx, sqlcgen.ListTitlesParams{PageLimit: 10})
	if err != nil {
		t.Fatalf("ListTitles: %v", err)
	}
	if len(listed) != 1 || listed[0].AvailableCount != 1 || listed[0].SlotCount != 1 {
		t.Fatalf("unexpected ListTitles result: %+v", listed)
	}

	// Verify InTx rolls back on error.
	sentinel := errors.New("abort tx")
	err = s.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if _, upsertErr := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
			OidcSubject: "sub-rollback",
			Username:    "rolledback",
		}); upsertErr != nil {
			return upsertErr
		}
		return sentinel
	})
	if !errors.Is(err, sentinel) {
		t.Fatalf("InTx error = %v, want %v", err, sentinel)
	}
	if _, err := s.Queries().GetProfileBySubject(ctx, "sub-rollback"); !store.IsNotFound(err) {
		t.Fatalf("expected rolled-back profile not to exist, got err=%v", err)
	}
}

func TestCompositeSlotForeignKeysRejectMismatchedEpisodeTitle(t *testing.T) {
	t.Parallel()

	s := storetest.OpenTestStore(t)
	ctx := t.Context()

	prof, err := s.Queries().UpsertProfile(ctx, sqlcgen.UpsertProfileParams{
		OidcSubject: "sub-slot",
		Username:    "slotuser",
	})
	if err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}

	showA, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindShow,
		TmdbID:           1396,
		OriginalTitle:    "Show A",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Show A"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle showA: %v", err)
	}
	showB, err := s.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind:             model.TitleKindShow,
		TmdbID:           1399,
		OriginalTitle:    "Show B",
		OriginalLanguage: "en",
		Name:             model.LocalizedText{En: "Show B"},
		Overview:         model.LocalizedText{},
		Tagline:          model.LocalizedText{},
		Genres:           model.LocalizedTextList{},
		Poster:           model.LocalizedText{},
		Logo:             model.LocalizedText{},
	})
	if err != nil {
		t.Fatalf("UpsertTitle showB: %v", err)
	}

	var seasonBID, epBID uuid.UUID
	if err = s.Pool().QueryRow(ctx,
		`INSERT INTO seasons (title_id, number) VALUES ($1, 1) RETURNING id`, showB.ID,
	).Scan(&seasonBID); err != nil {
		t.Fatalf("insert seasonB: %v", err)
	}
	if err = s.Pool().QueryRow(ctx,
		`INSERT INTO episodes (season_id, title_id, number) VALUES ($1, $2, 1) RETURNING id`, seasonBID, showB.ID,
	).Scan(&epBID); err != nil {
		t.Fatalf("insert epB: %v", err)
	}

	// Pairing showA's title_id with showB's episode_id must fail composite FK on videos and progress.
	_, err = s.Pool().Exec(ctx,
		`INSERT INTO videos (title_id, episode_id, state, size_bytes) VALUES ($1, $2, 'ready', 1024)`,
		showA.ID, epBID,
	)
	var pgErr *pgconn.PgError
	if !errors.As(err, &pgErr) || pgErr.Code != "23503" {
		t.Fatalf("expected 23503 on mismatched video slot, got %v", err)
	}

	watchedFalse := false
	_, err = s.Queries().UpsertProgress(ctx, sqlcgen.UpsertProgressParams{
		ID:              model.ProgressSlotID(prof.ID, showA.ID, &epBID),
		ProfileID:       prof.ID,
		TitleID:         showA.ID,
		EpisodeID:       &epBID,
		PositionSeconds: 10,
		Watched:         &watchedFalse,
	})
	if !errors.As(err, &pgErr) || pgErr.Code != "23503" {
		t.Fatalf("expected 23503 on mismatched progress slot, got %v", err)
	}
}
