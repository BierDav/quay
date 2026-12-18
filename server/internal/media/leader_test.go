package media

import (
	"context"
	"errors"
	"log/slog"
	"net/url"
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

// TestWorkerReplicasPackageTogetherAndOneLeads runs two workers on one
// database: both package a queued video at the same time, and only the one
// holding the leader lock runs the archive tiers, until it stops and the
// other takes over.
func TestWorkerReplicasPackageTogetherAndOneLeads(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	logger := slog.New(slog.DiscardHandler)

	for n := range int32(2) {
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
	// Each pass of the archive tier tries to delete this pack from Drive.
	if _, err := db.Pool().Exec(ctx, `INSERT INTO archive_cleanup (archive_file_id) VALUES ('stuck')`); err != nil {
		t.Fatal(err)
	}

	opened := make(chan string, 2)
	release := make(chan struct{})
	type replica struct {
		archive *stuckArchive
		stop    context.CancelFunc
		done    chan struct{}
	}
	replicas := make([]*replica, 2)
	for i, name := range []string{"a", "b"} {
		workerCtx, stop := context.WithCancel(context.WithoutCancel(ctx))
		r := &replica{archive: &stuckArchive{}, stop: stop, done: make(chan struct{})}
		replicas[i] = r
		service := &Service{DB: db, Storage: barrierStorage{name: name, opened: opened, release: release}, Archive: r.archive}
		scratch := t.TempDir()
		go func() {
			defer close(r.done)
			service.runWorker(workerCtx, scratch, 20*time.Millisecond, logger)
		}()
	}
	t.Cleanup(func() {
		for _, r := range replicas {
			r.stop()
			<-r.done
		}
	})

	// Each worker packages one video at a time, so two sources open at
	// once are two workers packaging side by side.
	var first, second string
	for _, got := range []*string{&first, &second} {
		select {
		case *got = <-opened:
		case <-time.After(10 * time.Second):
			t.Fatalf("only %q started packaging; want both workers packaging at once", first)
		}
	}
	if first[:1] == second[:1] || first[2:] == second[2:] {
		t.Fatalf("packaging %q and %q; want two workers on two videos", first, second)
	}
	close(release)

	waitFor := func(what string, done func() bool) {
		t.Helper()
		for deadline := time.Now().Add(10 * time.Second); !done(); time.Sleep(10 * time.Millisecond) {
			if time.Now().After(deadline) {
				t.Fatalf("timed out waiting for %s", what)
			}
		}
	}
	waitFor("a worker to lead", func() bool {
		return replicas[0].archive.deletes.Load() > 0 || replicas[1].archive.deletes.Load() > 0
	})
	leader, follower := replicas[0], replicas[1]
	if follower.archive.deletes.Load() > 0 {
		leader, follower = follower, leader
	}
	// The follower tries the lock every 20 ms meanwhile.
	time.Sleep(300 * time.Millisecond)
	if n := follower.archive.deletes.Load(); n != 0 {
		t.Fatalf("both workers ran the archive tier (the follower %d times)", n)
	}

	leader.stop()
	<-leader.done
	led := leader.archive.deletes.Load()
	waitFor("the other worker to take over", func() bool { return follower.archive.deletes.Load() > 0 })
	if n := leader.archive.deletes.Load(); n != led {
		t.Fatalf("the stopped leader ran the archive tier %d more times", n-led)
	}

	var attempted int
	if err := db.Pool().QueryRow(ctx, `SELECT count(*) FROM videos WHERE attempts >= 1`).Scan(&attempted); err != nil {
		t.Fatal(err)
	}
	if attempted != 2 {
		t.Fatalf("%d videos were attempted, want 2", attempted)
	}
}
