package media

import (
	"bytes"
	"context"
	"io"
	"io/fs"
	"log/slog"
	"maps"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// evictStorage holds objects in memory. Like S3 through minio, Get only
// stats an object, and its first Read fetches it, so a file removed between
// the two fails on Read. beforeRemove and afterGet let a test run an
// eviction at those points.
type evictStorage struct {
	Storage
	mu           sync.Mutex
	objects      map[string][]byte
	afterGet     func(key string)
	beforeRemove func(key string)
}

func (s *evictStorage) Get(_ context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	s.mu.Lock()
	data, ok := s.objects[key]
	s.mu.Unlock()
	if !ok {
		return nil, 0, time.Time{}, fs.ErrNotExist
	}
	if s.afterGet != nil {
		s.afterGet(key)
	}
	return &lazyObject{storage: s, key: key, size: int64(len(data))}, int64(len(data)), time.Time{}, nil
}

func (s *evictStorage) Remove(_ context.Context, key string, prefix bool) error {
	if s.beforeRemove != nil {
		s.beforeRemove(key)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for object := range s.objects {
		if object == key || (prefix && strings.HasPrefix(object, key+"/")) {
			delete(s.objects, object)
		}
	}
	return nil
}

type lazyObject struct {
	storage *evictStorage
	key     string
	size    int64
	pos     int64
	body    *bytes.Reader
}

func (o *lazyObject) Read(p []byte) (int, error) {
	if o.body == nil {
		o.storage.mu.Lock()
		data, ok := o.storage.objects[o.key]
		o.storage.mu.Unlock()
		if !ok {
			return 0, fs.ErrNotExist
		}
		o.body = bytes.NewReader(data)
		if _, err := o.body.Seek(o.pos, io.SeekStart); err != nil {
			return 0, err
		}
	}
	n, err := o.body.Read(p)
	o.pos += int64(n)
	return n, err
}

func (o *lazyObject) Seek(offset int64, whence int) (int64, error) {
	switch whence {
	case io.SeekCurrent:
		offset += o.pos
	case io.SeekEnd:
		offset += o.size
	}
	if o.pos != offset {
		o.body = nil // the next Read fetches again, from here
	}
	o.pos = offset
	return offset, nil
}

func (*lazyObject) Close() error { return nil }

type packArchive struct {
	Archive
	pack []byte
}

func (a packArchive) Range(_ context.Context, _ string, offset, length int64) (io.ReadCloser, error) {
	return io.NopCloser(bytes.NewReader(a.pack[offset : offset+length])), nil
}

type evictFixture struct {
	db      *store.Store
	service *Service
	storage *evictStorage
	video   sqlcgen.Video
	key     string
	segment []byte
}

const evictSegment = "segment-main-000001.m4s"

// newEvictFixture stores one archived package, played a day ago, whose one
// segment is in S3 and in the archive, under a limit that evicts it.
func newEvictFixture(t *testing.T) *evictFixture {
	t.Helper()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	segment := bytes.Repeat([]byte("quay"), 3000) // longer than openedObjectBytes
	title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 9100, OriginalTitle: "Film", OriginalLanguage: "en",
		Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	var id uuid.UUID
	if err = db.Pool().QueryRow(ctx, `INSERT INTO videos (title_id, state, size_bytes, package_bytes, file_name, s3_prefix)
		VALUES ($1, 'ready', 1000, 1000, 'film.mkv', 'videos/' || gen_random_uuid() || '/package') RETURNING id`,
		title.ID).Scan(&id); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `INSERT INTO video_archives (video_id, archive_file_id, size_bytes, archived_at)
		VALUES ($1, 'pack', $2, now() - interval '1 day')`, id, len(segment)); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Pool().Exec(ctx, `INSERT INTO video_archive_entries (video_id, name, byte_offset, size_bytes)
		VALUES ($1, $2, 0, $3)`, id, evictSegment, len(segment)); err != nil {
		t.Fatal(err)
	}
	video, err := q.GetVideo(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	key := *video.S3Prefix + "/" + evictSegment
	storage := &evictStorage{objects: map[string][]byte{key: segment}}
	return &evictFixture{
		db: db, storage: storage, video: video, key: key, segment: segment,
		service: &Service{DB: db, Storage: storage, Limit: 500, Archive: packArchive{pack: segment}},
	}
}

func (f *evictFixture) evicted(t *testing.T) bool {
	t.Helper()
	var at *time.Time
	if err := f.db.Pool().QueryRow(t.Context(), `SELECT evicted_at FROM video_archives WHERE video_id = $1`, f.video.ID).Scan(&at); err != nil {
		t.Fatal(err)
	}
	return at != nil
}

// serve answers a request for the segment as the stream handler does, with
// start where the response begins. afterOpen runs between the open and the
// response.
func (f *evictFixture) serve(t *testing.T, header http.Header, start StreamStart, afterOpen func()) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/stream/token/"+evictSegment, nil)
	maps.Copy(request.Header, header)
	response := httptest.NewRecorder()
	file, modified, err := f.service.openStreamFile(t.Context(), f.video, evictSegment, start)
	if err != nil {
		response.WriteHeader(http.StatusServiceUnavailable)
		return response
	}
	defer func() { _ = file.Close() }()
	if afterOpen != nil {
		afterOpen()
	}
	// As the stream handler does: without a Content-Type, ServeContent would
	// sniff the file's start wherever .m4s has no registered type.
	response.Header().Set("Content-Type", "video/iso.segment")
	http.ServeContent(response, request, evictSegment, modified, file)
	return response
}

// TestEvictionNeverServesAnEmptySegment covers the empty 200 responses seen
// in production: the evict tier removed a package's S3 files before marking
// it evicted, and a segment read in between got a 200 with no body.
func TestEvictionNeverServesAnEmptySegment(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	f := newEvictFixture(t)
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))

	// The package must count as evicted before its files go, so readers
	// that look it up from then on read the archive.
	var removedWhileHot bool
	f.storage.beforeRemove = func(string) { removedWhileHot = !f.evicted(t) }

	// A reader that found the file in S3 just before the eviction reads it
	// once the eviction removed it.
	f.storage.afterGet = func(string) {
		f.storage.afterGet = nil
		if _, evictErr := f.service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); evictErr != nil {
			t.Error(evictErr)
		}
		f.service.cleanMedia(ctx, logger)
	}
	response := f.serve(t, nil, nil, nil)
	if removedWhileHot {
		t.Error("eviction removed the package's S3 files before marking it evicted")
	}
	if !f.evicted(t) {
		t.Fatal("the package was not evicted")
	}
	if response.Code == http.StatusOK && !bytes.Equal(response.Body.Bytes(), f.segment) {
		t.Fatalf("segment read during eviction: 200 with %d of %d bytes", response.Body.Len(), len(f.segment))
	}
	if response.Code != http.StatusOK {
		t.Fatalf("segment read during eviction: status %d; want it from the archive", response.Code)
	}

	// A range read of a file still in S3 is served whole, past the bytes
	// read ahead.
	f.storage.objects[f.key] = f.segment
	if _, err := f.db.Queries().MarkVideoRestored(ctx, f.video.ID); err != nil {
		t.Fatal(err)
	}
	from := func(at int64) StreamStart { return func(int64, time.Time) int64 { return at } }
	response = f.serve(t, http.Header{"Range": {"bytes=100-"}}, from(100), nil)
	if response.Code != http.StatusPartialContent || !bytes.Equal(response.Body.Bytes(), f.segment[100:]) {
		t.Fatalf("range read: status %d, %d bytes; want 206 with %d", response.Code, response.Body.Len(), len(f.segment)-100)
	}

	// A file removed once opened is still served whole from where the
	// response starts: a stale If-Range serves the whole file from 0, and a
	// suffix range starts past the bytes read ahead.
	modified := time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC).Format(http.TimeFormat)
	remove := func() { _ = f.storage.Remove(ctx, f.key, false) }
	cases := []struct {
		name   string
		header http.Header
		start  int64
		code   int
		body   []byte
	}{
		{"stale If-Range", http.Header{"Range": {"bytes=8192-"}, "If-Range": {modified}}, 0, http.StatusOK, f.segment},
		{"suffix range", http.Header{"Range": {"bytes=-5000"}}, int64(len(f.segment) - 5000), http.StatusPartialContent, f.segment[len(f.segment)-5000:]},
	}
	for _, c := range cases {
		f.storage.objects[f.key] = f.segment
		response = f.serve(t, c.header, from(c.start), remove)
		if response.Code != c.code || !bytes.Equal(response.Body.Bytes(), c.body) {
			t.Errorf("%s: status %d, %d bytes; want %d with %d", c.name, response.Code, response.Body.Len(), c.code, len(c.body))
		}
	}
}

func TestEvictedSegmentChecksS3OnlyDuringRestore(t *testing.T) {
	t.Parallel()
	f := newEvictFixture(t)
	ctx := t.Context()
	if _, err := f.db.Pool().Exec(ctx, "UPDATE video_archives SET evicted_at = now() WHERE video_id = $1", f.video.ID); err != nil {
		t.Fatal(err)
	}

	// Eviction marks the package before asynchronous cleanup removes its files.
	var checkedS3 bool
	f.storage.afterGet = func(string) { checkedS3 = true }
	response := f.serve(t, nil, nil, nil)
	if response.Code != http.StatusOK || !bytes.Equal(response.Body.Bytes(), f.segment) || checkedS3 {
		t.Fatalf("evicted segment: status %d, body bytes %d, checked S3 %t", response.Code, response.Body.Len(), checkedS3)
	}

	if err := f.db.Queries().MarkRestoreStarted(ctx, f.video.ID); err != nil {
		t.Fatal(err)
	}
	response = f.serve(t, nil, nil, nil)
	if response.Code != http.StatusOK || !bytes.Equal(response.Body.Bytes(), f.segment) || !checkedS3 {
		t.Fatalf("restoring segment: status %d, body bytes %d, checked S3 %t", response.Code, response.Body.Len(), checkedS3)
	}
}

// TestEvictionQueuesRemovalWithTheMark covers an eviction interrupted after
// its mark: the removal is queued in the same transaction, so the files go
// even then, and the package is not restored into its prefix before.
func TestEvictionQueuesRemovalWithTheMark(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	f := newEvictFixture(t)
	q := f.db.Queries()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))

	candidate, err := q.FindEvictionCandidate(ctx, sqlcgen.FindEvictionCandidateParams{Keep: uuid.Nil, PlayedBefore: time.Now()})
	if err != nil {
		t.Fatal(err)
	}
	// A candidate whose package was replaced since it was chosen is left.
	for _, stale := range []sqlcgen.FindEvictionCandidateRow{
		{ID: candidate.ID, S3Prefix: new(*candidate.S3Prefix + "-old"), ArchiveFileID: candidate.ArchiveFileID},
		{ID: candidate.ID, S3Prefix: candidate.S3Prefix, ArchiveFileID: "old-pack"},
	} {
		if evicted, evictErr := f.service.evict(ctx, stale); evictErr != nil || evicted {
			t.Fatalf("evict(%+v) = %v, %v; want false", stale, evicted, evictErr)
		}
	}
	if f.evicted(t) {
		t.Fatal("a stale candidate was evicted")
	}

	if evicted, evictErr := f.service.evict(ctx, candidate); evictErr != nil || !evicted {
		t.Fatalf("evict = %v, %v; want true", evicted, evictErr)
	}
	if evicted, evictErr := f.service.evict(ctx, candidate); evictErr != nil || evicted {
		t.Fatalf("second evict = %v, %v; want false", evicted, evictErr)
	}
	if _, ok := f.storage.objects[f.key]; !ok {
		t.Fatal("evict removed the files itself; want them queued")
	}
	cleanup, err := q.ListMediaCleanup(ctx)
	if err != nil || len(cleanup) != 1 || cleanup[0].ObjectKey != *f.video.S3Prefix || !cleanup[0].Prefix {
		t.Fatalf("media cleanup = %+v, %v; want the package prefix", cleanup, err)
	}

	if err = q.MarkVideoPlayed(ctx, f.video.ID); err != nil {
		t.Fatal(err)
	}
	if _, err = q.FindRestoreRequest(ctx); !store.IsNotFound(err) {
		t.Fatalf("restore requested before its prefix was removed: %v", err)
	}
	f.service.cleanMedia(ctx, logger)
	if _, ok := f.storage.objects[f.key]; ok {
		t.Fatal("media cleanup kept the evicted files")
	}
	if request, findErr := q.FindRestoreRequest(ctx); findErr != nil || request.VideoID != f.video.ID {
		t.Fatalf("restore request = %v, %v; want the evicted package", request.VideoID, findErr)
	}
}
