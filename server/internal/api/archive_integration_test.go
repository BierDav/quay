package api_test

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/drive"
	"github.com/BierDav/quay/server/internal/drive/drivetest"
	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// TestArchivedPackageStreamsFromDriveAndIsRestored packages a video, archives
// it to a fake Drive, evicts it from S3, plays it from Drive, restores it
// when there is room, and deletes the archive with the video.
func TestArchivedPackageStreamsFromDriveAndIsRestored(t *testing.T) {
	t.Parallel()
	for _, executable := range []string{"ffmpeg", "ffprobe"} {
		if _, err := exec.LookPath(executable); err != nil {
			t.Skipf("%s is needed for the archive integration test", executable)
		}
	}
	ctx := t.Context()
	scratch := t.TempDir()
	input := filepath.Join(scratch, "source.mp4")
	//nolint:gosec // Fixed synthetic fixture and test-owned paths.
	if output, err := exec.CommandContext(ctx, "ffmpeg", "-v", "error",
		"-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i", "sine=frequency=440",
		"-t", "13", "-c:v", "libx264", "-g", "50", "-c:a", "aac", input).CombinedOutput(); err != nil {
		t.Fatalf("generate synthetic video: %v: %s", err, output)
	}
	data, err := os.ReadFile(input) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}

	db := storetest.OpenTestStore(t)
	q := db.Queries()
	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "archive-fixture", Username: "archive-fixture"})
	if err != nil {
		t.Fatal(err)
	}
	movie, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 2, OriginalTitle: "Archived clip", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	credential := uuid.NewString()
	if _, tokenErr := q.CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: profile.ID, Kind: model.TokenKindSession, Name: "fixture", Hash: auth.HashToken(credential),
	}); tokenErr != nil {
		t.Fatal(tokenErr)
	}

	bucket := &memoryMediaBucket{objects: make(map[string][]byte)}
	storage := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		object, _, modified, getErr := bucket.Get(r.Context(), strings.TrimPrefix(r.URL.Path, "/"))
		if getErr != nil {
			http.NotFound(w, r)
			return
		}
		defer func() { _ = object.Close() }()
		http.ServeContent(w, r, "source.mp4", modified, object)
	}))
	defer storage.Close()
	bucket.url = storage.URL
	fake := drivetest.New(t)
	archive := drive.NewWithClient(fake.Client(), fake.URL, "folder")
	service := &media.Service{
		DB: db, Storage: bucket, Limit: 1 << 30, Archive: archive,
		PublicURL: "https://quay.example.test", StreamKey: []byte(uuid.NewString()),
	}
	handler, _ := api.New(api.Dependencies{Store: db, Auth: auth.NewTokenAuthenticator(db), Media: service})
	request := func(method, path string, body io.Reader, headers map[string]string, want int) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequestWithContext(ctx, method, path, body)
		if !strings.HasPrefix(path, "/stream/") {
			req.Header.Set("Authorization", "Bearer "+credential)
		}
		for name, value := range headers {
			req.Header.Set(name, value)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != want {
			t.Fatalf("%s %s returned %d, want %d: %s", method, path, rec.Code, want, rec.Body)
		}
		return rec
	}
	startWorker := func(s *media.Service) func() {
		workerContext, stop := context.WithCancel(ctx)
		done := make(chan struct{})
		go func() {
			defer close(done)
			s.RunWorker(workerContext, scratch, slog.New(slog.NewTextHandler(testLog{t}, nil)))
		}()
		return func() { stop(); <-done }
	}
	waitFor := func(what string, check func() bool) {
		t.Helper()
		deadline := time.Now().Add(20 * time.Second)
		for !check() {
			if time.Now().After(deadline) {
				t.Fatalf("timed out waiting until %s", what)
			}
			time.Sleep(50 * time.Millisecond)
		}
	}
	type archiveState struct {
		fileID             string
		evicted, requested bool
	}
	state := func(id uuid.UUID) (archiveState, bool) {
		var s archiveState
		scanErr := db.Pool().QueryRow(ctx, `SELECT archive_file_id, evicted_at IS NOT NULL, restore_requested_at IS NOT NULL
			FROM video_archives WHERE video_id = $1`, id).Scan(&s.fileID, &s.evicted, &s.requested)
		return s, scanErr == nil
	}

	created := request(http.MethodPost, "/v1/uploads", nil, tusCreationHeaders(movie.ID, len(data), "archive-fixture"), http.StatusCreated)
	video := tusUploadVideo(t, created)
	request(http.MethodPatch, created.Header().Get("Location"), bytes.NewReader(data),
		map[string]string{"Tus-Resumable": "1.0.0", "Content-Type": "application/offset+octet-stream", "Upload-Offset": "0"}, http.StatusNoContent)

	// Packaging, then archiving: the package stays in S3 but no longer
	// counts against the limit for new uploads.
	stop := startWorker(service)
	waitFor("the package is archived", func() bool { _, ok := state(video.ID); return ok })
	stop()
	stored, err := q.GetVideo(ctx, video.ID)
	if err != nil || stored.State != model.VideoStateReady {
		t.Fatalf("video is %s: %v", stored.State, err)
	}
	prefix := *stored.S3Prefix
	original := map[string][]byte{}
	bucket.mu.Lock()
	for key, value := range bucket.objects {
		if strings.HasPrefix(key, prefix+"/") {
			original[strings.TrimPrefix(key, prefix+"/")] = value
		}
	}
	bucket.mu.Unlock()
	var segments []string
	for name := range original {
		if strings.HasSuffix(name, ".m4s") {
			segments = append(segments, name)
		}
	}
	if len(segments) < 2 {
		t.Fatalf("package has %d segments, want several", len(segments))
	}
	if reserved, reservedErr := q.ReservedMediaBytes(ctx); reservedErr != nil || reserved != 0 {
		t.Fatalf("an archived package still reserves %d bytes: %v", reserved, reservedErr)
	}
	if hot, hotErr := q.HotMediaBytes(ctx); hotErr != nil || hot.Total != stored.PackageBytes || hot.Packages != stored.PackageBytes {
		t.Fatalf("hot bytes = %+v, want the package's %d: %v", hot, stored.PackageBytes, hotErr)
	}
	archived, _ := state(video.ID)
	var pack []byte
	for _, name := range sortedKeys(original) {
		pack = append(pack, original[name]...)
	}
	if got := fake.Files()[archived.fileID]; !bytes.Equal(got, pack) {
		t.Fatalf("the Drive pack (%d bytes) is not the package's files in name order (%d bytes)", len(got), len(pack))
	}

	// Over the limit, the worker evicts the archived package from S3.
	tight := *service
	tight.Limit = 1
	stop = startWorker(&tight)
	waitFor("the package is evicted", func() bool { s, _ := state(video.ID); return s.evicted })
	// Its files go once evicted, through the media cleanup queue.
	waitFor("the evicted files are removed", func() bool { objects, _ := bucket.List(ctx, prefix); return len(objects) == 0 })
	waitFor("the master playlist is checked", func() bool {
		_, masterErr := q.GetMaster(ctx, sqlcgen.GetMasterParams{VideoID: video.ID, PackagePrefix: prefix})
		return masterErr == nil
	})
	stop()

	// Evicted, it still plays: every file comes from Drive, ranges included,
	// but the master playlist, which the worker keeps in the database.
	play := request(http.MethodPost, "/v1/videos/"+video.ID.String()+"/playback", nil, nil, http.StatusOK)
	var playback struct{ StreamURL string }
	if decodeErr := json.Unmarshal(play.Body.Bytes(), &playback); decodeErr != nil {
		t.Fatal(decodeErr)
	}
	stream, err := url.Parse(playback.StreamURL)
	if err != nil {
		t.Fatal(err)
	}
	base := strings.TrimSuffix(stream.Path, "master.m3u8")
	readsBefore := fake.Reads.Load()
	for _, name := range []string{"master.m3u8", "main.m3u8", segments[1]} {
		if got := request(http.MethodGet, base+name, nil, nil, http.StatusOK).Body.Bytes(); !bytes.Equal(got, original[name]) {
			t.Fatalf("%s from Drive differs from the package", name)
		}
	}
	readsBeforeRange := fake.Reads.Load()
	ranged := request(http.MethodGet, base+segments[0], nil, map[string]string{"Range": "bytes=10-41"}, http.StatusPartialContent)
	if !bytes.Equal(ranged.Body.Bytes(), original[segments[0]][10:42]) {
		t.Fatal("a range of an evicted segment differs from the package")
	}
	if reads := fake.Reads.Load() - readsBeforeRange; reads != 1 {
		t.Fatalf("a ranged request read Drive %d times, want once at its start", reads)
	}
	if reads := fake.Reads.Load() - readsBefore; reads != 3 {
		t.Fatalf("playing evicted files read Drive %d times, want once for each but the master playlist", reads)
	}
	request(http.MethodGet, base+"missing-000000.m4s", nil, nil, http.StatusNotFound)
	fake.HideFiles.Store(true) // a pack missing from Drive is an error, not a truncated 200
	request(http.MethodGet, base+segments[1], nil, nil, http.StatusNotFound)
	request(http.MethodGet, base+segments[1], nil, map[string]string{"Range": "bytes=100-"}, http.StatusNotFound)
	fake.HideFiles.Store(false)
	if s, _ := state(video.ID); !s.requested {
		t.Fatal("playing an evicted package did not request its restore")
	}

	// Without room, the restore is dropped and the package keeps playing from
	// Drive. What an interrupted copy left in S3 is removed with it.
	partial := prefix + "/" + segments[0]
	if err := bucket.Put(ctx, partial, bytes.NewReader([]byte("partial")), 7, ""); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Pool().Exec(ctx, "UPDATE video_archives SET restore_started_at = now() WHERE video_id = $1", video.ID); err != nil {
		t.Fatal(err)
	}

	// During a restore, a file already copied back plays from S3; one that is
	// not complete there still plays from Drive.
	if err := bucket.Put(ctx, prefix+"/"+segments[1], bytes.NewReader(original[segments[1]]), int64(len(original[segments[1]])), ""); err != nil {
		t.Fatal(err)
	}
	readsBefore = fake.Reads.Load()
	if got := request(http.MethodGet, base+segments[1], nil, nil, http.StatusOK).Body.Bytes(); !bytes.Equal(got, original[segments[1]]) {
		t.Fatal("a restored segment differs from the package")
	}
	if reads := fake.Reads.Load() - readsBefore; reads != 0 {
		t.Fatalf("a segment already restored to S3 read Drive %d times", reads)
	}
	if got := request(http.MethodGet, base+segments[0], nil, nil, http.StatusOK).Body.Bytes(); !bytes.Equal(got, original[segments[0]]) {
		t.Fatal("a segment only partly in S3 was not read from Drive")
	}
	stop = startWorker(&tight)
	waitFor("the restore without room is dropped", func() bool { s, _ := state(video.ID); return !s.requested })
	stop()
	if objects, _ := bucket.List(ctx, prefix); len(objects) != 0 {
		t.Fatalf("a dropped restore left %d objects in S3", len(objects))
	}
	if s, _ := state(video.ID); !s.evicted {
		t.Fatal("a package was restored past the storage limit")
	}

	// With room, playing restores it to S3.
	request(http.MethodPost, "/v1/videos/"+video.ID.String()+"/playback", nil, nil, http.StatusOK)
	stop = startWorker(service)
	waitFor("the package is restored", func() bool { s, _ := state(video.ID); return !s.evicted })
	stop()
	for name, want := range original {
		object, _, _, err := bucket.Get(ctx, prefix+"/"+name)
		if err != nil {
			t.Fatalf("restored package is missing %s", name)
		}
		got, _ := io.ReadAll(object)
		if !bytes.Equal(got, want) {
			t.Fatalf("restored %s differs", name)
		}
	}
	readsBefore = fake.Reads.Load()
	request(http.MethodGet, base+segments[0], nil, nil, http.StatusOK)
	if fake.Reads.Load() != readsBefore {
		t.Fatal("a restored package was read from Drive")
	}

	// Deleting the video deletes its pack from Drive.
	request(http.MethodDelete, "/v1/videos/"+video.ID.String(), nil, nil, http.StatusNoContent)
	stop = startWorker(service)
	defer stop()
	waitFor("the pack is deleted from Drive", func() bool { return len(fake.Files()) == 0 })
}

func sortedKeys(m map[string][]byte) []string {
	keys := make([]string, 0, len(m))
	for key := range m {
		keys = append(keys, key)
	}
	slices.Sort(keys)
	return keys
}

// testLog writes worker logs to the test output.
type testLog struct{ t *testing.T }

func (l testLog) Write(p []byte) (int, error) {
	l.t.Log(strings.TrimSpace(string(p)))
	return len(p), nil
}
