package media

import (
	"bytes"
	"context"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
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

// TestEvictionNeverServesAnEmptySegment covers the empty 200 responses seen
// in production: the evict tier removed a package's S3 files before marking
// it evicted, and a segment read in between got a 200 with no body.
func TestEvictionNeverServesAnEmptySegment(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))

	const name = "segment-main-000001.m4s"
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
		VALUES ($1, $2, 0, $3)`, id, name, len(segment)); err != nil {
		t.Fatal(err)
	}
	video, err := q.GetVideo(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	storage := &evictStorage{objects: map[string][]byte{*video.S3Prefix + "/" + name: segment}}
	service := &Service{DB: db, Storage: storage, Limit: 500, Archive: packArchive{pack: segment}}

	evicted := func() bool {
		t.Helper()
		var at *time.Time
		if scanErr := db.Pool().QueryRow(ctx, `SELECT evicted_at FROM video_archives WHERE video_id = $1`, id).Scan(&at); scanErr != nil {
			t.Fatal(scanErr)
		}
		return at != nil
	}
	// serve answers a request for the segment as the stream handler does.
	serve := func(rangeHeader string, start int64) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequestWithContext(ctx, http.MethodGet, "/stream/token/"+name, nil)
		if rangeHeader != "" {
			request.Header.Set("Range", rangeHeader)
		}
		response := httptest.NewRecorder()
		file, modified, openErr := service.openStreamFile(ctx, video, name, start)
		if openErr != nil {
			response.WriteHeader(http.StatusServiceUnavailable)
			return response
		}
		defer func() { _ = file.Close() }()
		http.ServeContent(response, request, name, modified, file)
		return response
	}

	// The package must count as evicted before its files go, so readers
	// that look it up from then on read the archive.
	var removedWhileHot bool
	storage.beforeRemove = func(string) { removedWhileHot = !evicted() }

	// A reader that found the file in S3 just before the eviction reads it
	// once the eviction removed it.
	storage.afterGet = func(string) {
		storage.afterGet = nil
		if _, evictErr := service.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); evictErr != nil {
			t.Error(evictErr)
		}
	}
	response := serve("", 0)
	if removedWhileHot {
		t.Error("eviction removed the package's S3 files before marking it evicted")
	}
	if !evicted() {
		t.Fatal("the package was not evicted")
	}
	if response.Code == http.StatusOK && !bytes.Equal(response.Body.Bytes(), segment) {
		t.Fatalf("segment read during eviction: 200 with %d of %d bytes", response.Body.Len(), len(segment))
	}
	if response.Code != http.StatusOK {
		t.Fatalf("segment read during eviction: status %d; want it from the archive", response.Code)
	}

	// A range read of a file still in S3 is served whole, past the bytes
	// read ahead.
	storage.objects[*video.S3Prefix+"/"+name] = segment
	if _, err = q.MarkVideoRestored(ctx, id); err != nil {
		t.Fatal(err)
	}
	response = serve("bytes=100-", 100)
	if response.Code != http.StatusPartialContent || !bytes.Equal(response.Body.Bytes(), segment[100:]) {
		t.Fatalf("range read: status %d, %d bytes; want 206 with %d", response.Code, response.Body.Len(), len(segment)-100)
	}
}
