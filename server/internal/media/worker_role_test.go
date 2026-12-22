package media

import (
	"context"
	"errors"
	"log/slog"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// barrierStorage reports each source a worker opens, then holds the worker
// there until release closes, and fails the job.
type barrierStorage struct {
	uploadStorage
	name    string
	opened  chan<- string
	release <-chan struct{}
	removes *atomic.Int64
}

// Remove counts the worker's attempts to clean media and never succeeds, so
// the cleanup row stays for every worker that would act on it.
func (s barrierStorage) Remove(context.Context, string, bool) error {
	s.removes.Add(1)
	return errors.New("test remove")
}

func (s barrierStorage) OpenSource(ctx context.Context, key string) (*url.URL, error) {
	select {
	case s.opened <- s.name + " " + key:
	default:
	}
	select {
	case <-s.release:
	case <-ctx.Done():
	}
	return nil, errors.New("test source")
}

// stuckArchive counts the archive tier's attempts to delete a pack it never deletes.
type stuckArchive struct {
	Archive
	deletes atomic.Int64
}

func (a *stuckArchive) Delete(context.Context, string) error {
	a.deletes.Add(1)
	return errors.New("test archive keeps its files")
}

// TestWorkerRolesPackageTogether runs two workers on one database, one with
// every tier and one that only packages: both fill their two packaging slots at the
// same time, and only the first runs the archive tier.
func TestWorkerRolesPackageTogether(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	logger := slog.New(slog.DiscardHandler)

	for n := range int32(4) {
		title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: model.TitleKindMovie, TmdbID: 7000 + n, OriginalTitle: "Film", OriginalLanguage: "en",
			Genres: model.LocalizedTextList{},
		})
		if err != nil {
			t.Fatal(err)
		}
		if _, err = db.Pool().Exec(ctx, `INSERT INTO videos (title_id, state, size_bytes, file_name)
			VALUES ($1, 'queued', 1000, 'film.mkv')`, title.ID); err != nil {
			t.Fatal(err)
		}
	}
	// Each pass of the media cleanup tries to remove this prefix.
	if _, err := db.Pool().Exec(ctx, `INSERT INTO media_cleanup (object_key, prefix) VALUES ('stuck', true)`); err != nil {
		t.Fatal(err)
	}
	// Each pass of the archive tier tries to delete this pack from Drive.
	if _, err := db.Pool().Exec(ctx, `INSERT INTO archive_cleanup (archive_file_id) VALUES ('stuck')`); err != nil {
		t.Fatal(err)
	}

	opened := make(chan string, 4)
	release := make(chan struct{})
	type replica struct {
		archive *stuckArchive
		removes *atomic.Int64
		stop    context.CancelFunc
		done    chan struct{}
	}
	replicas := make([]*replica, 2)
	for i, name := range []string{"all", "package"} {
		workerCtx, stop := context.WithCancel(context.WithoutCancel(ctx))
		r := &replica{archive: &stuckArchive{}, removes: new(atomic.Int64), stop: stop, done: make(chan struct{})}
		replicas[i] = r
		service := &Service{
			DB: db, Storage: barrierStorage{name: name, opened: opened, release: release, removes: r.removes},
			Archive: r.archive, PackageOnly: name == "package",
		}
		scratch := t.TempDir()
		go func() {
			defer close(r.done)
			service.RunWorker(workerCtx, scratch, logger)
		}()
	}
	t.Cleanup(func() {
		for _, r := range replicas {
			r.stop()
			<-r.done
		}
	})
	all, packager := replicas[0], replicas[1]

	// Hold all four slots at the storage barrier to verify both roles can
	// fill either slot from the shared queue without opening a source twice.
	keys := make(map[string]bool)
	counts := make(map[string]int)
	deadline := time.After(10 * time.Second)
	for range 4 {
		select {
		case got := <-opened:
			name, key, ok := strings.Cut(got, " ")
			if !ok || keys[key] {
				t.Fatalf("invalid or duplicate source %q", got)
			}
			keys[key] = true
			counts[name]++
		case <-deadline:
			t.Fatalf("timed out waiting for four simultaneous claims: %v", counts)
		}
	}
	if counts["all"] != 2 || counts["package"] != 2 {
		t.Fatalf("want two claims per worker, got %v", counts)
	}
	close(release)

	for deadline := time.Now().Add(10 * time.Second); all.archive.deletes.Load() == 0 || all.removes.Load() == 0; time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("timed out waiting for the worker with every tier to run the archive tier")
		}
	}
	if n := packager.archive.deletes.Load(); n != 0 {
		t.Fatalf("the packaging-only worker ran the archive tier %d times", n)
	}
	// A restore writes back into an evicted prefix once its cleanup row is
	// gone, so only one worker may act on those rows.
	if all.removes.Load() == 0 {
		t.Fatal("the worker with every tier never cleaned media")
	}
	if n := packager.removes.Load(); n != 0 {
		t.Fatalf("the packaging-only worker cleaned media %d times", n)
	}

	var attempted int
	if err := db.Pool().QueryRow(ctx, `SELECT count(*) FROM videos WHERE attempts >= 1`).Scan(&attempted); err != nil {
		t.Fatal(err)
	}
	if attempted != 4 {
		t.Fatalf("%d videos were attempted, want 4", attempted)
	}
}
