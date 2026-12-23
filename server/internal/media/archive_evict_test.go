package media

import (
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// TestRestoreSparesRecentlyPlayedPackages covers the cache thrashing seen on
// 2026-12-17: with room for one package, the episode being played and the
// next one restored for it evicted each other in turn.
func TestRestoreSparesRecentlyPlayedPackages(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))

	// Archived packages of 1000 bytes each, with no S3 prefix, so eviction
	// only changes rows.
	archived := func(n int32, played *time.Time, evicted bool) uuid.UUID {
		t.Helper()
		title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: model.TitleKindMovie, TmdbID: 9000 + n, OriginalTitle: "Film", OriginalLanguage: "en",
			Genres: model.LocalizedTextList{},
		})
		if err != nil {
			t.Fatal(err)
		}
		var id uuid.UUID
		if err = db.Pool().QueryRow(ctx, `INSERT INTO videos (title_id, state, size_bytes, package_bytes, file_name)
			VALUES ($1, 'ready', 1000, 1000, 'film.mkv') RETURNING id`, title.ID).Scan(&id); err != nil {
			t.Fatal(err)
		}
		var evictedAt *time.Time
		if evicted {
			at := time.Now().Add(-time.Hour)
			evictedAt = &at
		}
		if _, err = db.Pool().Exec(ctx, `INSERT INTO video_archives
			(video_id, archive_file_id, size_bytes, archived_at, last_played_at, evicted_at)
			VALUES ($1, $2, 1000, now() - interval '1 day', $3, $4)`, id, id.String(), played, evictedAt); err != nil {
			t.Fatal(err)
		}
		return id
	}
	isEvicted := func(id uuid.UUID) bool {
		t.Helper()
		var evicted bool
		if err := db.Pool().QueryRow(ctx, `SELECT evicted_at IS NOT NULL FROM video_archives WHERE video_id = $1`,
			id).Scan(&evicted); err != nil {
			t.Fatal(err)
		}
		return evicted
	}

	long := time.Now().Add(-3 * time.Hour)
	recent := time.Now().Add(-time.Minute)
	now := time.Now()
	old := archived(1, &long, false)       // played hours ago
	playing := archived(2, &recent, false) // someone watches it
	next := archived(3, &now, true)        // evicted; restored as the next episode
	service := &Service{DB: db, Limit: 2500}
	spare := time.Now().Add(-restoreSparesPlayed)

	// Restoring the next episode evicts the package played hours ago.
	fits, err := service.evictFor(ctx, 1000, next, spare, logger)
	if err != nil || !fits {
		t.Fatalf("restore of the next episode: fits %v, error %v", fits, err)
	}
	if !isEvicted(old) || isEvicted(playing) {
		t.Fatalf("evicted: old %v, playing %v; want only old", isEvicted(old), isEvicted(playing))
	}

	// With the next episode back, playing again finds no room without
	// evicting it (or the one being played): it plays from the archive.
	if _, err = db.Pool().Exec(ctx, `UPDATE video_archives SET evicted_at = NULL WHERE video_id = $1`, next); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `UPDATE video_archives SET last_played_at = now(), evicted_at = now()
		WHERE video_id = $1`, playing); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `UPDATE video_archives SET evicted_at = NULL WHERE video_id = $1`, old); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `UPDATE video_archives SET last_played_at = now() WHERE video_id = $1`, old); err != nil {
		t.Fatal(err)
	}
	fits, err = service.evictFor(ctx, 1000, playing, spare, logger)
	if err != nil || fits {
		t.Fatalf("restore over recently played packages: fits %v, error %v; want no room", fits, err)
	}
	if isEvicted(next) || isEvicted(old) {
		t.Fatal("a restore evicted a package played within restoreSparesPlayed")
	}

	// The storage limit itself still evicts the least recently played.
	service.Limit = 1500
	if _, err = service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil {
		t.Fatal(err)
	}
	if !isEvicted(next) || isEvicted(old) {
		t.Fatalf("over the limit: evicted next %v, old %v; want next (played first)", isEvicted(next), isEvicted(old))
	}

	// The cache limit counts packages alone, not the room an upload needs.
	service.Limit, service.CacheLimit = 10_000, 1500
	title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 9010, OriginalTitle: "Film", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `INSERT INTO videos (title_id, state, size_bytes, file_name)
		VALUES ($1, 'uploading', 3000, 'large.mkv')`, title.ID); err != nil {
		t.Fatal(err)
	}
	if _, err = service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil || isEvicted(old) {
		t.Fatalf("an upload within the storage limit emptied the cache: %v", err)
	}
	if fits, err = service.evictFor(ctx, 1000, next, spare, logger); err != nil || fits {
		t.Fatalf("restore past the cache limit: fits %v, error %v; want no room", fits, err)
	}
	if _, err = db.Pool().Exec(ctx, `UPDATE video_archives SET evicted_at = NULL WHERE video_id = $1`, next); err != nil {
		t.Fatal(err)
	}
	if _, err = service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil {
		t.Fatal(err)
	}
	if !isEvicted(next) || isEvicted(old) {
		t.Fatalf("over the cache limit: evicted next %v, old %v; want next (played first)", isEvicted(next), isEvicted(old))
	}

	// A film larger than the cache takes nothing else with it.
	var large uuid.UUID
	if err = db.Pool().QueryRow(ctx, `UPDATE videos SET state = 'ready', package_bytes = 2000
		WHERE title_id = $1 RETURNING id`, title.ID).Scan(&large); err != nil {
		t.Fatal(err)
	}
	if _, err = service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil || isEvicted(old) {
		t.Fatalf("a large film emptied the cache before it was archived: %v", err)
	}
	if _, err = q.InsertVideoArchive(ctx, sqlcgen.InsertVideoArchiveParams{VideoID: large, ArchiveFileID: "large", SizeBytes: 2000}); err != nil {
		t.Fatal(err)
	}
	if _, err = service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil {
		t.Fatal(err)
	}
	if !isEvicted(large) || isEvicted(old) {
		t.Fatalf("with a film larger than the cache: evicted it %v, old %v; want only the film", isEvicted(large), isEvicted(old))
	}
}
