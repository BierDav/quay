package media

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"maps"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// memoryStorage keeps objects in memory and counts the playlists it stored.
type memoryStorage struct {
	Storage
	mu      sync.Mutex
	objects map[string][]byte
}

func newMemoryStorage() *memoryStorage { return &memoryStorage{objects: map[string][]byte{}} }

func (m *memoryStorage) Put(_ context.Context, key string, source io.Reader, size int64, _ string) error {
	data, err := io.ReadAll(source)
	if err != nil {
		return err
	}
	if int64(len(data)) != size {
		return io.ErrUnexpectedEOF
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.objects[key] = data
	return nil
}

type memoryObject struct{ *bytes.Reader }

func (memoryObject) Close() error { return nil }

func (m *memoryStorage) Get(_ context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	data, ok := m.objects[key]
	if !ok {
		return nil, 0, time.Time{}, fs.ErrNotExist
	}
	return memoryObject{bytes.NewReader(data)}, int64(len(data)), time.Time{}, nil
}

func (m *memoryStorage) Remove(_ context.Context, key string, prefix bool) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	for object := range m.objects {
		if object == key || (prefix && strings.HasPrefix(object, key+"/")) {
			delete(m.objects, object)
		}
	}
	return nil
}

func (m *memoryStorage) List(_ context.Context, prefix string) (map[string]int64, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	objects := make(map[string]int64)
	for key, data := range m.objects {
		if strings.HasPrefix(key, prefix+"/") {
			objects[key] = int64(len(data))
		}
	}
	return objects, nil
}

func (*memoryStorage) Abort(context.Context, string, string) error { return nil }

func (m *memoryStorage) text(key string) string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return string(m.objects[key])
}

func (m *memoryStorage) has(key string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	_, ok := m.objects[key]
	return ok
}

// liveFixture is a database with a film to upload to, and a service that
// takes uploads in chunks of 256 KiB.
type liveFixture struct {
	ctx     context.Context //nolint:containedctx // The test's context.
	db      *store.Store
	storage *memoryStorage
	service *Service
	profile uuid.UUID
	token   uuid.UUID
	title   uuid.UUID
	scratch string
	logger  *slog.Logger
}

func newLiveFixture(t *testing.T) *liveFixture {
	t.Helper()
	for _, executable := range []string{"ffmpeg", "ffprobe"} {
		if _, err := exec.LookPath(executable); err != nil {
			t.Skipf("%s is needed to package a video", executable)
		}
	}
	return newUploadFixture(t)
}

// newUploadFixture is a liveFixture for tests that only use the database.
func newUploadFixture(t *testing.T) *liveFixture {
	t.Helper()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "ferry", Username: "ferry"})
	if err != nil {
		t.Fatal(err)
	}
	token, err := q.CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: profile.ID, Kind: model.TokenKindSession, Name: "phone", Hash: []byte(uuid.NewString()),
	})
	if err != nil {
		t.Fatal(err)
	}
	film, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 1, OriginalTitle: "Film", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	storage := newMemoryStorage()
	return &liveFixture{
		ctx: ctx, db: db, storage: storage, profile: profile.ID, token: token.ID, title: film.ID, scratch: t.TempDir(),
		service: &Service{
			DB: db, Storage: storage, chunkBytes: 256 << 10,
			StreamKey: bytes.Repeat([]byte{7}, 32), PublicURL: "https://quay.example.test",
		},
		logger: slog.New(slog.NewTextHandler(testWriter{t}, &slog.HandlerOptions{Level: slog.LevelInfo})),
	}
}

type testWriter struct{ t *testing.T }

func (w testWriter) Write(p []byte) (int, error) {
	w.t.Log(strings.TrimSpace(string(p)))
	return len(p), nil
}

// makeVideo encodes a 40-second test picture with an English and a German
// tone into name, in the container its extension names: about 2.5 MB, so 9
// chunks or more.
func makeVideo(t *testing.T, name string) []byte {
	t.Helper()
	path := filepath.Join(t.TempDir(), name)
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error",
		"-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i", "sine=frequency=440",
		"-f", "lavfi", "-i", "sine=frequency=550", "-map", "0:v", "-map", "1:a", "-map", "2:a",
		"-t", "40", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "400k", "-g", "50",
		"-c:a", "aac", "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=deu", path)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("make %s: %v: %s", name, err, output)
	}
	data, err := os.ReadFile(path) //nolint:gosec // A test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func (f *liveFixture) create(t *testing.T, name string, data []byte) sqlcgen.Video {
	t.Helper()
	video, err := f.service.Create(f.ctx, UploadRequest{
		TitleID: f.title, ProfileID: f.profile, FileName: name, Size: int64(len(data)),
	})
	if err != nil {
		t.Fatal(err)
	}
	return video
}

// send appends the chunks of data from the one at offset, until end.
func (f *liveFixture) send(t *testing.T, video sqlcgen.Video, data []byte, offset, end int64, pause time.Duration) {
	t.Helper()
	chunk := f.service.chunkSize()
	for ; offset < end; offset += chunk {
		length := min(chunk, int64(len(data))-offset)
		if _, err := f.service.Append(f.ctx, video.ID, f.profile, offset, length, bytes.NewReader(data[offset:offset+length])); err != nil {
			t.Fatal(err)
		}
		time.Sleep(pause)
	}
}

func (f *liveFixture) waitFor(t *testing.T, what string, done func() bool) {
	t.Helper()
	deadline := time.Now().Add(60 * time.Second)
	for !done() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting until %s", what)
		}
		time.Sleep(100 * time.Millisecond)
	}
}

func (f *liveFixture) video(t *testing.T, id uuid.UUID) sqlcgen.Video {
	t.Helper()
	video, err := f.db.Queries().GetVideo(f.ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	return video
}

// streamText reads a file of a video through a playback URL, as a player does.
func (f *liveFixture) streamText(t *testing.T, playback PlaybackStart, name string) string {
	t.Helper()
	stream, err := url.Parse(playback.StreamURL)
	if err != nil {
		t.Fatal(err)
	}
	token := strings.Split(strings.TrimPrefix(stream.Path, "/stream/"), "/")[0]
	file, _, err := f.service.OpenStream(f.ctx, token, name, nil)
	if err != nil {
		t.Fatalf("open %s: %v", name, err)
	}
	defer func() { _ = file.Close() }()
	data, err := io.ReadAll(file)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func TestLivePackagePlaysBeforeTheUploadEnds(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	data := makeVideo(t, "film.mkv")
	chunk := f.service.chunkSize()
	if int64(len(data)) < 6*chunk {
		t.Fatalf("the video has only %d bytes", len(data))
	}
	video := f.create(t, "film.mkv", data)
	// Two chunks arrive; the rest waits.
	f.send(t, video, data, 0, 2*chunk, 0)

	workerCtx, stop := context.WithCancel(f.ctx)
	worker := make(chan struct{})
	go func() { defer close(worker); f.service.runPackaging(workerCtx, f.scratch, f.logger) }()
	defer func() { stop(); <-worker }()

	q := f.db.Queries()
	f.waitFor(t, "the start of the video can play", func() bool {
		row, err := q.GetVideoProcessing(f.ctx, video.ID)
		return err == nil && row.PlayableSeconds != nil && *row.PlayableSeconds > 0
	})
	early := f.video(t, video.ID)
	if early.State != model.VideoStateUploading || early.ReceivedBytes != 2*chunk || early.PackagingID == nil {
		t.Fatalf("while playable, the video is %s with %d bytes and attempt %v", early.State, early.ReceivedBytes, early.PackagingID)
	}
	processing, err := q.GetVideoProcessing(f.ctx, video.ID)
	if err != nil {
		t.Fatal(err)
	}
	if processing.State != model.VideoStateUploading || processing.DurationSeconds == nil || *processing.DurationSeconds < 39 {
		t.Fatalf("clients see %s with duration %v", processing.State, processing.DurationSeconds)
	}
	if *processing.PlayableSeconds >= *processing.DurationSeconds {
		t.Fatalf("%v of %v seconds play before most of the upload arrived", *processing.PlayableSeconds, *processing.DurationSeconds)
	}

	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	if !playback.Live || playback.DurationSeconds == nil || *playback.DurationSeconds < 39 || playback.PackageID != early.PackagingID.String() {
		t.Fatalf("playback of the live package: live %v, duration %v, package %q", playback.Live, playback.DurationSeconds, playback.PackageID)
	}
	// This test checks both renditions. The smaller one may start first.
	prefix := videoPrefix(video.ID) + "/" + playback.PackageID
	f.waitFor(t, "both renditions are advertised", func() bool {
		return hasBothVideoPlaylists([]byte(f.storage.text(prefix + "/master.m3u8")))
	})
	master := f.streamText(t, playback, "master.m3u8")
	main := f.streamText(t, playback, "main.m3u8")
	if !strings.Contains(main, "#EXT-X-PLAYLIST-TYPE:EVENT") || strings.Contains(main, "#EXT-X-ENDLIST") {
		t.Fatalf("the live playlist is not a growing EVENT playlist:\n%s", main)
	}
	if names := masterPlaylists(master); len(names) != 4 || !hasBothVideoPlaylists([]byte(master)) || !strings.Contains(master, `AUDIO="group_audio"`) {
		t.Fatalf("the live master playlist does not name the video and both audio tracks:\n%s", master)
	}
	if strings.Index(master, "\nfallback.m3u8\n") > strings.Index(master, "\nmain.m3u8\n") {
		t.Fatalf("the smaller variant should be listed first in the live master:\n%s", master)
	}
	// Every file a published playlist names is there to read.
	liveFiles, _ := playlistFiles(main)
	fallbackFiles, _ := playlistFiles(f.streamText(t, playback, "fallback.m3u8"))
	for _, playlist := range masterPlaylists(master) {
		files, _ := playlistFiles(f.streamText(t, playback, playlist))
		for _, name := range files {
			f.streamText(t, playback, name)
		}
	}

	// Commit more input while the upload is still open. Both renditions
	// must serve their next slice through the existing playback URL.
	f.send(t, video, data, 2*chunk, 5*chunk, 0)
	deadline := time.Now().Add(3 * time.Second)
	for _, rendition := range []struct {
		name  string
		files []string
	}{
		{name: "fallback.m3u8", files: fallbackFiles},
		{name: "main.m3u8", files: liveFiles},
	} {
		for {
			files, _ := playlistFiles(f.streamText(t, playback, rendition.name))
			if !slicesHavePrefix(files, rendition.files) {
				t.Fatalf("%s changed its published files", rendition.name)
			}
			if len(files) > len(rendition.files) {
				if f.streamText(t, playback, files[len(rendition.files)]) == "" {
					t.Fatalf("%s published an empty slice", rendition.name)
				}
				if time.Now().After(deadline) {
					t.Fatalf("the next slice in %s finished after the three-second deadline", rendition.name)
				}
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("the next slice in %s was not published within three seconds", rendition.name)
			}
			time.Sleep(50 * time.Millisecond)
		}
	}

	// Finish the upload, a chunk at a time.
	f.send(t, video, data, 5*chunk, int64(len(data)), 300*time.Millisecond)
	f.waitFor(t, "the video is ready", func() bool { return f.video(t, video.ID).State == model.VideoStateReady })
	ready := f.video(t, video.ID)
	livePrefix := videoPrefix(video.ID) + "/" + early.PackagingID.String()
	if ready.S3Prefix == nil || *ready.S3Prefix != livePrefix || ready.Attempts != 1 {
		t.Fatalf("ready at %v after %d attempts, want %s after 1", ready.S3Prefix, ready.Attempts, livePrefix)
	}
	if after, playErr := f.service.Playback(f.ctx, video.ID, f.profile, f.token); playErr != nil || after.Live || after.PackageID != early.PackagingID.String() {
		t.Fatalf("playback of the ready package: live %v, package %q, error %v", after.Live, after.PackageID, playErr)
	}
	if ready.DurationSeconds == nil || *ready.DurationSeconds < 39 || len(ready.Audio) != 2 || ready.Audio[1].Language != "deu" {
		t.Fatalf("ready video has duration %v and audio %+v", ready.DurationSeconds, ready.Audio)
	}
	final := f.storage.text(livePrefix + "/main.m3u8")
	if !strings.Contains(final, "#EXT-X-PLAYLIST-TYPE:VOD") || !strings.HasSuffix(strings.TrimSpace(final), "#EXT-X-ENDLIST") {
		t.Fatalf("the finished playlist is not VOD:\n%s", final)
	}
	finalFiles, _ := playlistFiles(final)
	if len(finalFiles) <= len(liveFiles) || !slicesHavePrefix(finalFiles, liveFiles) {
		t.Fatalf("the finished playlist %v does not go on from the live one %v", finalFiles, liveFiles)
	}
	// The upload paused after two chunks until playback started. The head
	// sample timed out, so `quay trim-bars` looks for them later.
	if after := f.video(t, video.ID); after.CropCheckedAt != nil || after.S3Prefix == nil || *after.S3Prefix != livePrefix {
		t.Fatalf("the timed-out sample was marked checked or the package swapped: prefix %v, checked %v", after.S3Prefix, after.CropCheckedAt)
	}

	// The chunks go once the package is done.
	f.service.cleanMedia(f.ctx, f.logger)
	if f.storage.has(offsetChunkKey(video.ID, 0)) {
		t.Fatal("the upload's chunks are still stored")
	}
}

func slicesHavePrefix(list, prefix []string) bool {
	if len(prefix) > len(list) {
		return false
	}
	for i := range prefix {
		if list[i] != prefix[i] {
			return false
		}
	}
	return true
}

func TestUploadWatchRefreshesBeforeDeclaringAStall(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	chunk := f.service.chunkSize()
	data := make([]byte, 3*chunk)
	video := f.create(t, "source.mkv", data)
	f.send(t, video, data, 0, chunk, 0)
	watch := &uploadWatch{db: f.db, id: video.ID, received: chunk, grew: time.Now().Add(-time.Hour), stall: time.Minute, poll: time.Millisecond}
	f.send(t, video, data, chunk, 2*chunk, 0)
	if err := watch.wait(f.ctx, chunk+1); err != nil {
		t.Fatalf("new committed bytes reported stalled: %v", err)
	}
	watch.grew = time.Now().Add(-time.Hour)
	f.send(t, video, data, 2*chunk, 3*chunk, 0)
	if err := watch.wait(f.ctx, 3*chunk); err != nil || !watch.complete || watch.err() != nil {
		t.Fatalf("completed upload failed: %v, complete %v, stored error %v", err, watch.complete, watch.err())
	}
}

func TestUploadWatchStillDetectsAnIdleUpload(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	video := f.create(t, "idle.mkv", make([]byte, 100))
	watch := &uploadWatch{db: f.db, id: video.ID, grew: time.Now().Add(-time.Hour), stall: time.Minute, poll: time.Millisecond}
	if err := watch.wait(f.ctx, 1); !errors.Is(err, errUploadStalled) || !errors.Is(watch.err(), errUploadStalled) {
		t.Fatalf("idle upload returned %v, stored %v", err, watch.err())
	}
}

func TestLivePackageWaitsForAWholeMP4WithItsIndexAtTheEnd(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	data := makeVideo(t, "film.mp4")
	if streamable(bytes.NewReader(data), int64(len(data))) {
		t.Fatal("ffmpeg wrote the MP4's index at its start")
	}
	chunk := f.service.chunkSize()
	video := f.create(t, "film.mp4", data)
	f.send(t, video, data, 0, 2*chunk, 0)

	worked, err := f.service.packageNext(f.ctx, f.scratch, f.logger)
	if !worked || err != nil {
		t.Fatalf("live packaging: worked %v, error %v", worked, err)
	}
	waiting := f.video(t, video.ID)
	if waiting.State != model.VideoStateUploading || waiting.LivePackaging == nil || *waiting.LivePackaging ||
		waiting.PackagingID != nil || waiting.Attempts != 0 {
		t.Fatalf("after the live try, the video is %s, live %v, attempt %v, attempts %d",
			waiting.State, waiting.LivePackaging, waiting.PackagingID, waiting.Attempts)
	}
	if worked, err = f.service.packageNext(f.ctx, f.scratch, f.logger); worked || err != nil {
		t.Fatalf("the upload was tried live again: %v, %v", worked, err)
	}
	if _, err = f.service.Playback(f.ctx, video.ID, f.profile, f.token); !store.IsNotFound(err) {
		t.Fatalf("an upload with nothing published plays: %v", err)
	}

	f.send(t, video, data, 2*chunk, int64(len(data)), 0)
	if state := f.video(t, video.ID).State; state != model.VideoStateQueued {
		t.Fatalf("the complete upload is %s, want queued", state)
	}
	if worked, err = f.service.packageNext(f.ctx, f.scratch, f.logger); !worked || err != nil {
		t.Fatalf("packaging: worked %v, error %v", worked, err)
	}
	ready := f.video(t, video.ID)
	if ready.State != model.VideoStateReady || ready.Attempts != 1 || ready.S3Prefix == nil {
		t.Fatalf("the video is %s after %d attempts", ready.State, ready.Attempts)
	}
	final := f.storage.text(*ready.S3Prefix + "/main.m3u8")
	if !strings.Contains(final, "#EXT-X-PLAYLIST-TYPE:VOD") || !strings.Contains(final, "#EXT-X-ENDLIST") {
		t.Fatalf("the playlist is not VOD:\n%s", final)
	}
}

// The sound of an episode, saved apart from its picture, was packaged three
// times over for each of hundreds of uploads, each an error in Sentry.
func TestAFileWithoutAPictureFailsAtOnce(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	path := filepath.Join(t.TempDir(), "episode-index-a1.mp4")
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440",
		"-t", "20", "-c:a", "aac", path)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("make the sound: %v: %s", err, output)
	}
	data, err := os.ReadFile(path) //nolint:gosec // A test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	video := f.create(t, "episode-index-a1.mp4", data)
	f.send(t, video, data, 0, int64(len(data)), 0)

	if worked, err := f.service.packageNext(f.ctx, f.scratch, f.logger); !worked || err != nil {
		t.Fatalf("packaging: worked %v, error %v", worked, err)
	}
	failed := f.video(t, video.ID)
	if failed.State != model.VideoStateFailed || failed.Attempts != 1 || failed.Error == nil || !strings.Contains(*failed.Error, "no picture") {
		t.Fatalf("the video is %s after %d attempts: %v", failed.State, failed.Attempts, failed.Error)
	}
	if worked, err := f.service.packageNext(f.ctx, f.scratch, f.logger); worked || err != nil {
		t.Fatalf("it was tried again: %v, %v", worked, err)
	}
}

// A live claim holds a short lease, renewed as short, so another worker
// carries on promptly after the one packaging the upload died.
func TestLiveClaimHoldsAShortLease(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	q := f.db.Queries()
	data := bytes.Repeat([]byte{1}, int(3*f.service.chunkSize()))
	video := f.create(t, "film.mkv", data)
	f.send(t, video, data, 0, f.service.chunkSize(), 0)

	leaseLeft := func() time.Duration {
		t.Helper()
		var left float64
		if err := f.db.Pool().QueryRow(f.ctx,
			"SELECT extract(epoch FROM lease_until - now()) FROM videos WHERE id = $1", video.ID).Scan(&left); err != nil {
			t.Fatal(err)
		}
		return time.Duration(left * float64(time.Second))
	}
	first := uuid.New()
	if _, err := q.ClaimVideo(f.ctx, first); err != nil {
		t.Fatal(err)
	}
	if left := leaseLeft(); left <= 0 || left > packageLease {
		t.Fatalf("a live claim holds its lease for %v, want at most %v", left, packageLease)
	}
	if count, err := q.ExtendPackagingLease(f.ctx, sqlcgen.ExtendPackagingLeaseParams{
		LeaseSeconds: packageLease.Seconds(), ID: video.ID, PackagingID: first,
	}); err != nil || count != 1 {
		t.Fatalf("renew the live lease: %d, %v", count, err)
	}
	if left := leaseLeft(); left <= packageLease-time.Minute || left > packageLease {
		t.Fatalf("a renewed live lease lasts %v, want %v", left, packageLease)
	}
	if _, err := q.ClaimVideo(f.ctx, uuid.New()); !store.IsNotFound(err) {
		t.Fatalf("an upload with a live lease was claimed again: %v", err)
	}

	// The worker dies: once its short lease ran out, another one claims the upload.
	if _, err := f.db.Pool().Exec(f.ctx, "UPDATE videos SET lease_until = now() - interval '1 second' WHERE id = $1", video.ID); err != nil {
		t.Fatal(err)
	}
	// A renewal that arrives after the lease ran out does not bring it back.
	if count, err := q.ExtendPackagingLease(f.ctx, sqlcgen.ExtendPackagingLeaseParams{
		LeaseSeconds: packageLease.Seconds(), ID: video.ID, PackagingID: first,
	}); err != nil || count != 0 {
		t.Fatalf("renew a lease that ran out: %d, %v", count, err)
	}
	second := uuid.New()
	claimed, err := q.ClaimVideo(f.ctx, second)
	if err != nil {
		t.Fatal(err)
	}
	if claimed.ID != video.ID || claimed.OldPackagingID == nil || *claimed.OldPackagingID != first {
		t.Fatalf("claimed %s after %v, want %s after %s", claimed.ID, claimed.OldPackagingID, video.ID, first)
	}
}

func TestLivePackagingRenewsWhileAnUploadChunkIsInFlight(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	q := f.db.Queries()
	chunk := f.service.chunkSize()
	data := bytes.Repeat([]byte{1}, int(2*chunk))
	video := f.create(t, "film.mkv", data)
	f.send(t, video, data, 0, chunk, 0)
	attempt := uuid.New()
	if _, err := q.ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}

	body, writer := io.Pipe()
	defer func() { _ = writer.Close() }()
	defer func() { _ = body.Close() }()
	appended := make(chan error, 1)
	go func() {
		defer func() { _ = body.Close() }()
		_, err := f.service.Append(f.ctx, video.ID, f.profile, chunk, chunk, body)
		appended <- err
	}()
	// S3 has started reading the chunk, but the client has yet to send the rest.
	if _, err := writer.Write(data[:1]); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(f.ctx, 2*time.Second)
	defer cancel()
	if count, err := q.ExtendPackagingLease(ctx, sqlcgen.ExtendPackagingLeaseParams{
		ID: video.ID, PackagingID: attempt, LeaseSeconds: packageLease.Seconds(),
	}); err != nil || count != 1 {
		t.Fatalf("renew while the upload is in flight: %d, %v", count, err)
	}
	if _, err := writer.Write(data[1:chunk]); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	if err := <-appended; err != nil {
		t.Fatal(err)
	}
	finished := f.video(t, video.ID)
	if finished.State != model.VideoStatePackaging || finished.ReceivedBytes != 2*chunk ||
		finished.PackagingID == nil || *finished.PackagingID != attempt {
		t.Fatalf("the completed upload lost its claim: state %s, offset %d, attempt %v",
			finished.State, finished.ReceivedBytes, finished.PackagingID)
	}
}

// A job ends once another worker took its claim over, or once its lease ran
// out before a renewal went through, so it no longer publishes under a prefix
// that is being cleaned up.
func TestLeaseRenewalEndsAJobThatLostItsClaim(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	data := bytes.Repeat([]byte{1}, int(3*f.service.chunkSize()))
	video := f.create(t, "film.mkv", data)
	f.send(t, video, data, 0, f.service.chunkSize(), 0)
	first := uuid.New()
	if _, err := f.db.Queries().ClaimVideo(f.ctx, first); err != nil {
		t.Fatal(err)
	}
	renew := func(every time.Duration, claimed time.Time) error {
		t.Helper()
		job, stop := context.WithCancelCause(f.ctx)
		defer stop(nil)
		done := make(chan struct{})
		go func() {
			defer close(done)
			f.service.renewLease(job, video.ID, first, every, packageLease, claimed, stop, f.logger)
		}()
		select {
		case <-done:
		case <-time.After(30 * time.Second):
			t.Fatal("the lease renewal did not end")
		}
		return context.Cause(job)
	}

	// Its lease ran out while no renewal went through.
	if cause := renew(time.Hour, time.Now().Add(-packageLease)); !errors.Is(cause, errLeaseLost) {
		t.Fatalf("a job past its lease goes on: %v", cause)
	}

	// Another worker claimed the upload after the lease ran out.
	if _, err := f.db.Pool().Exec(f.ctx, "UPDATE videos SET lease_until = now() - interval '1 second' WHERE id = $1", video.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := f.db.Queries().ClaimVideo(f.ctx, uuid.New()); err != nil {
		t.Fatal(err)
	}
	if cause := renew(10*time.Millisecond, time.Now()); !errors.Is(cause, errLeaseLost) {
		t.Fatalf("a job whose claim was taken over goes on: %v", cause)
	}
}

// A playback URL plays only the package it was issued for: once another
// package of the video replaced it, the URL fails instead of mixing the two.
func TestPlaybackURLIsBoundToItsPackage(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	q := f.db.Queries()
	video, err := q.InsertUpload(f.ctx, sqlcgen.InsertUploadParams{ID: uuid.New(), TitleID: f.title, FileName: "film.mkv", SizeBytes: 1})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = q.QueueCompletedUpload(f.ctx, video.ID); err != nil {
		t.Fatal(err)
	}
	attempt := uuid.New()
	if _, err = q.ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	first := videoPrefix(video.ID) + "/" + attempt.String()
	second := videoPrefix(video.ID) + "/" + uuid.NewString()
	for _, prefix := range []string{first, second} {
		if err = f.storage.Put(f.ctx, prefix+"/master.m3u8", strings.NewReader(prefix), int64(len(prefix)), ""); err != nil {
			t.Fatal(err)
		}
	}
	if _, err = q.FinishPackagedVideo(f.ctx, sqlcgen.FinishPackagedVideoParams{
		ID: video.ID, PackagingID: &attempt, S3Prefix: &first, PackageBytes: 1, Audio: model.TrackList{}, Subtitles: model.TrackList{},
	}); err != nil {
		t.Fatal(err)
	}
	early, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	if text := f.streamText(t, early, "master.m3u8"); text != first {
		t.Fatalf("the playback URL plays %q, want %q", text, first)
	}

	if count, replaceErr := q.ReplaceVideoPackage(f.ctx, sqlcgen.ReplaceVideoPackageParams{
		ID: video.ID, PackageBytes: 1, NewPrefix: &second, OldPrefix: &first, Audio: model.TrackList{}, Subtitles: model.TrackList{},
	}); replaceErr != nil || count != 1 {
		t.Fatalf("replace the package: %d, %v", count, replaceErr)
	}
	token := strings.Split(strings.TrimPrefix(early.StreamURL, f.service.PublicURL+"/stream/"), "/")[0]
	if _, _, err = f.service.OpenStream(f.ctx, token, "master.m3u8", nil); !store.IsNotFound(err) {
		t.Fatalf("a playback URL plays a package it was not issued for: %v", err)
	}
	late, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	if late.PackageID == early.PackageID {
		t.Fatalf("the replacement package has the same ID %s", late.PackageID)
	}
	if text := f.streamText(t, late, "master.m3u8"); text != second {
		t.Fatalf("a new playback URL plays %q, want %q", text, second)
	}
}

// ffmpeg may take a failed or stalled read for the end of its source, so the
// playlists published while it runs never end: only finishing does that.
func TestCompletePackageRestoresOriginalVariant(t *testing.T) {
	t.Parallel()
	dir := t.TempDir()
	files := map[string]string{
		"master.m3u8":                 "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group_audio\",NAME=\"English\",URI=\"audio-0.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=2200000,AUDIO=\"group_audio\"\nfallback.m3u8\n",
		"main.m3u8":                   "#EXTM3U\n#EXTINF:2.0,\nsegment-main-000000.m4s\n",
		"fallback.m3u8":               "#EXTM3U\n#EXTINF:2.0,\nsegment-fallback-000000.m4s\n",
		"segment-fallback-000000.m4s": strings.Repeat("v", 518_000),
		"audio-0.m3u8":                "#EXTM3U\n#EXTINF:1.0,\nsegment-audio-0-000000.m4s\n",
		"segment-main-000000.m4s":     strings.Repeat("v", 1_000_000),
		"segment-audio-0-000000.m4s":  strings.Repeat("a", 16_000),
	}
	for name, data := range files {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	out := &sqlcgen.FinishPackagedVideoParams{
		Video: &model.VideoInfo{Width: 1920, Height: 1080},
		Audio: model.TrackList{{Language: "eng"}},
	}
	for range 2 {
		if err := completePackage(t.Context(), dir, out, nil, &model.VideoInfo{Width: 1280, Height: 720}); err != nil {
			t.Fatal(err)
		}
	}
	master, err := os.ReadFile(filepath.Join(dir, "master.m3u8")) //nolint:gosec // Fixed file name in the test-owned temporary directory.
	if err != nil {
		t.Fatal(err)
	}
	text := string(master)
	if strings.Count(text, "\nmain.m3u8\n") != 1 ||
		strings.Index(text, "\nfallback.m3u8\n") > strings.Index(text, "\nmain.m3u8\n") ||
		!strings.Contains(text, "#EXT-X-STREAM-INF:BANDWIDTH=4128000,AVERAGE-BANDWIDTH=4128000,RESOLUTION=1920x1080,AUDIO=\"group_audio\"\nmain.m3u8\n") ||
		!strings.Contains(text, "#EXT-X-STREAM-INF:BANDWIDTH=2200000,AVERAGE-BANDWIDTH=2200000,AUDIO=\"group_audio\"\nfallback.m3u8\n") {
		t.Fatalf("unexpected repaired master playlist:\n%s", text)
	}
}

type gatedLiveStorage struct {
	*memoryStorage
	started          chan string
	proceed          chan struct{}
	firstMainProceed chan struct{}
	mainPublished    chan string
	fallbackProceed  chan struct{}
	fallbackUploaded chan struct{}
	masterPublished  chan string
}

func (s gatedLiveStorage) Put(ctx context.Context, key string, source io.Reader, size int64, contentType string) error {
	name := filepath.Base(key)
	if strings.HasSuffix(name, ".m4s") {
		proceed := s.proceed
		switch name {
		case "fallback0.m4s":
			proceed = s.fallbackProceed
		case "main0.m4s":
			proceed = s.firstMainProceed
		}
		select {
		case s.started <- name:
		case <-ctx.Done():
			return ctx.Err()
		}
		select {
		case <-proceed:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	err := s.memoryStorage.Put(ctx, key, source, size, contentType)
	if err == nil && name == "main.m3u8" {
		s.mainPublished <- s.text(key)
	}
	if err == nil && name == "fallback.m3u8" {
		close(s.fallbackUploaded)
	}
	if err == nil && name == "master.m3u8" {
		s.masterPublished <- s.text(key)
	}
	return err
}

func TestLivePublisherStoresSlicesBeforePublishingTheOpenPlaylist(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	dir := t.TempDir()
	files := map[string]string{
		"main.m3u8": "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:EVENT\n" +
			"#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.000000,\nmain0.m4s\n#EXTINF:4.000000,\nmain1.m4s\n#EXT-X-ENDLIST\n",
		"init.mp4":  "init",
		"main0.m4s": "segment",
		"main1.m4s": "segment",
		"fallback.m3u8": "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:EVENT\n" +
			"#EXT-X-MAP:URI=\"init-fallback.mp4\"\n#EXTINF:2.000000,\nfallback0.m4s\n",
		"init-fallback.mp4": "fallback init",
		"fallback0.m4s":     "fallback segment",
	}
	for name, text := range files {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	data := make([]byte, 2*f.service.chunkSize())
	video := f.create(t, "film.mkv", data)
	f.send(t, video, data, 0, f.service.chunkSize(), 0)
	attempt, duration := uuid.New(), 40.0
	if _, err := f.db.Queries().ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix := videoPrefix(video.ID) + "/" + attempt.String()
	out := &sqlcgen.FinishPackagedVideoParams{
		ID: video.ID, PackagingID: &attempt, S3Prefix: &prefix, DurationSeconds: &duration,
		Video: &model.VideoInfo{Width: 320, Height: 180},
	}
	publisher := f.service.newLivePublisher(dir, out, 1<<20, f.logger)
	publisher.fallback = out.Video
	storage := gatedLiveStorage{
		memoryStorage: f.storage, started: make(chan string, 3), proceed: make(chan struct{}),
		firstMainProceed: make(chan struct{}), mainPublished: make(chan string, 2),
		fallbackProceed: make(chan struct{}), fallbackUploaded: make(chan struct{}), masterPublished: make(chan string, 2),
	}
	f.service.Storage = storage
	ctx, cancel := context.WithTimeout(f.ctx, 5*time.Second)
	defer cancel()
	done := make(chan struct{})
	var publishErr error
	go func() {
		defer close(done)
		publishErr = publisher.publish(ctx)
	}()
	defer func() { cancel(); <-done }()
	started := make(map[string]bool)
	for range 3 {
		select {
		case name := <-storage.started:
			started[name] = true
		case <-done:
			t.Fatalf("publication ended before all slice writes started: %v", publishErr)
		case <-ctx.Done():
			t.Fatalf("slice writes did not overlap: %v", started)
		}
	}
	if !started["main0.m4s"] || !started["main1.m4s"] || !started["fallback0.m4s"] ||
		f.storage.has(prefix+"/fallback.m3u8") || f.storage.has(prefix+"/main.m3u8") || f.storage.has(prefix+"/master.m3u8") {
		t.Fatalf("unexpected publication before the slices completed: %v", started)
	}
	close(storage.fallbackProceed)
	select {
	case <-storage.fallbackUploaded:
	case <-ctx.Done():
		t.Fatal("the smaller playlist waited for the blocked main slices")
	}
	if !f.storage.has(prefix+"/fallback0.m4s") || f.storage.has(prefix+"/main.m3u8") {
		t.Fatal("the smaller playlist must publish independently once its slices are stored")
	}
	select {
	case master := <-storage.masterPublished:
		if names := masterPlaylists(master); len(names) != 1 || names[0] != "fallback.m3u8" {
			t.Fatalf("the initial master must expose the smaller rendition while main is blocked:\n%s", master)
		}
	case <-ctx.Done():
		t.Fatal("the initial master waited for the blocked main slices")
	}
	close(storage.firstMainProceed)
	select {
	case published := <-storage.mainPublished:
		files, length := playlistFiles(published)
		if len(files) != 2 || files[0] != "init.mp4" || files[1] != "main0.m4s" || length != 4 {
			t.Fatalf("the playlist must expose only its completed prefix:\n%s", published)
		}
		if !f.storage.has(prefix+"/main0.m4s") || f.storage.has(prefix+"/main1.m4s") {
			t.Fatal("the first slice must be stored while the second write is still blocked")
		}
	case <-ctx.Done():
		t.Fatal("the first main slice waited for the later write")
	}
	close(storage.proceed)
	<-done
	if err := publishErr; err != nil {
		t.Fatal(err)
	}
	main := f.storage.text(prefix + "/main.m3u8")
	if strings.Contains(main, "#EXT-X-ENDLIST") || !strings.Contains(main, "main0.m4s") || !strings.Contains(main, "main1.m4s") {
		t.Fatalf("the published playlist ends while ffmpeg runs:\n%s", main)
	}
	if !f.storage.has(prefix+"/main0.m4s") || !f.storage.has(prefix+"/main1.m4s") || !f.storage.has(prefix+"/master.m3u8") {
		t.Fatal("the segment and master playlist were not published")
	}
}

func TestLivePublisherFreesStoredSegments(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	dir := t.TempDir()
	segments := map[string][]byte{}
	playlist := "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MAP:URI=\"init.mp4\"\n"
	for i := range 3 {
		name := fmt.Sprintf("main%d.m4s", i)
		segments[name] = bytes.Repeat([]byte{byte('a' + i)}, 256<<10)
		playlist += "#EXTINF:4.000000,\n" + name + "\n"
	}
	files := maps.Clone(segments)
	files["init.mp4"], files["main.m3u8"] = []byte("init"), []byte(playlist)
	files["master.m3u8"] = []byte("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmain.m3u8\n")
	var want int64
	for name, data := range files {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0o600); err != nil {
			t.Fatal(err)
		}
		want += int64(len(data))
	}
	id, attempt := uuid.New(), uuid.New()
	prefix := videoPrefix(id) + "/" + attempt.String()
	out := &sqlcgen.FinishPackagedVideoParams{ID: id, PackagingID: &attempt, S3Prefix: &prefix, Video: &model.VideoInfo{Width: 320, Height: 180}}
	publisher := f.service.newLivePublisher(dir, out, 1<<20, f.logger)
	// The video has no row, so only recording what can play fails.
	if err := publisher.publish(f.ctx); err != nil && !errors.Is(err, errLeaseLost) {
		t.Fatal(err)
	}

	for name, data := range segments {
		info, err := os.Stat(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		if info.Size() != int64(len(data)) {
			t.Fatalf("%s now has %d bytes, want %d", name, info.Size(), len(data))
		}
		used := info.Sys().(*syscall.Stat_t).Blocks * 512
		// finishAudio may read the first segment again.
		if kept := name == "main0.m4s"; kept != (used > 0) {
			t.Fatalf("%s takes %d bytes of disk", name, used)
		}
		file, err := publisher.opener()(f.ctx, name)
		if err != nil {
			t.Fatal(err)
		}
		got, err := io.ReadAll(file)
		if closeErr := file.Close(); err != nil || closeErr != nil || !bytes.Equal(got, data) {
			t.Fatalf("reading %s back: %v, %v", name, err, closeErr)
		}
	}

	// Finishing the package stores no segment again, and counts them all.
	total, err := f.service.publishFiles(f.ctx, dir, prefix, nil, publisher.published())
	if err != nil || total != want {
		t.Fatalf("the package has %d bytes, want %d: %v", total, want, err)
	}
	for name, data := range segments {
		if f.storage.text(prefix+"/"+name) != string(data) {
			t.Fatalf("%s was stored without its content", name)
		}
	}
}

func TestLivePlaybackStartsBeforeMainPlaylist(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	chunk := f.service.chunkSize()
	data := make([]byte, 2*chunk)
	video := f.create(t, "film.mkv", data)
	f.send(t, video, data, 0, chunk, 0)

	attempt := uuid.New()
	if _, err := f.db.Queries().ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix, duration := videoPrefix(video.ID)+"/"+attempt.String(), 40.0
	out := &sqlcgen.FinishPackagedVideoParams{
		ID: video.ID, PackagingID: &attempt, S3Prefix: &prefix, DurationSeconds: &duration,
		Video: &model.VideoInfo{Width: 1920, Height: 1080},
		Audio: model.TrackList{{Language: "eng", Default: true}},
	}
	dir := t.TempDir()
	publisher := f.service.newLivePublisher(dir, out, int64(len(data)), f.logger)
	publisher.fallback = &model.VideoInfo{Width: 1280, Height: 720}
	writePlaylist := func(name string) {
		t.Helper()
		segment := "segment-" + name + "-000000.m4s"
		init := "init-" + name + ".mp4"
		playlist := "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:EVENT\n" +
			"#EXT-X-MAP:URI=\"" + init + "\"\n#EXTINF:2.000000,\n" + segment + "\n"
		for filename, body := range map[string]string{init: "init", segment: "slice", name + ".m3u8": playlist} {
			if err := os.WriteFile(filepath.Join(dir, filename), []byte(body), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		if err := publisher.publish(f.ctx); err != nil {
			t.Fatal(err)
		}
	}

	writePlaylist("fallback")
	if f.storage.has(prefix + "/master.m3u8") {
		t.Fatal("the master advertised audio before its playlist was stored")
	}
	writePlaylist("audio-0")
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil || !playback.Live || playback.PackageID != attempt.String() {
		t.Fatalf("playback before main is ready: live %v, package %q, error %v", playback.Live, playback.PackageID, err)
	}
	master := f.streamText(t, playback, "master.m3u8")
	if names := masterPlaylists(master); len(names) != 2 || !strings.Contains(master, "\nfallback.m3u8\n") || strings.Contains(master, "\nmain.m3u8\n") {
		t.Fatalf("the initial master must advertise the smaller video and audio:\n%s", master)
	}
	for _, name := range masterPlaylists(master) {
		files, _ := playlistFiles(f.streamText(t, playback, name))
		for _, file := range files {
			f.streamText(t, playback, file)
		}
	}

	writePlaylist("main")
	master = f.streamText(t, playback, "master.m3u8")
	if !hasBothVideoPlaylists([]byte(master)) {
		t.Fatalf("the same playback URL did not advertise both ready renditions:\n%s", master)
	}
}

func TestStreamableSources(t *testing.T) {
	t.Parallel()
	box := func(kind string, size uint32) []byte {
		b := make([]byte, size)
		binary.BigEndian.PutUint32(b, size)
		copy(b[4:8], kind)
		return b
	}
	join := func(parts ...[]byte) []byte { return bytes.Join(parts, nil) }
	ts := make([]byte, 400)
	ts[0], ts[188], ts[376] = 0x47, 0x47, 0x47
	for _, test := range []struct {
		name string
		data []byte
		want bool
	}{
		{"matroska", []byte{0x1a, 0x45, 0xdf, 0xa3, 0, 0, 0, 0}, true},
		{"mpeg-ts", ts, true},
		{"mp4 with its index first", join(box("ftyp", 24), box("free", 8), box("moov", 100), box("mdat", 100)), true},
		{"mp4 with its index last", join(box("ftyp", 24), box("mdat", 100), box("moov", 100)), false},
		{"mp4 cut before its index", join(box("ftyp", 24), box("free", 8)), false},
		{"avi", []byte("RIFF\x00\x00\x00\x00AVI LIST"), false},
	} {
		if got := streamable(bytes.NewReader(test.data), int64(len(test.data))); got != test.want {
			t.Errorf("%s: streamable %v, want %v", test.name, got, test.want)
		}
	}
}

func TestQueuedPackagePlaysBeforeEncodingEnds(t *testing.T) {
	f := newLiveFixture(t)
	data := makeVideo(t, "queued.mp4")
	video := f.create(t, "queued.mp4", data)
	f.send(t, video, data, 0, int64(len(data)), 0)
	if got := f.video(t, video.ID); got.State != model.VideoStateQueued {
		t.Fatalf("expected queued source, got %s", got.State)
	}
	if _, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token); !store.IsNotFound(err) {
		t.Fatalf("unpublished source was playable: %v", err)
	}
	real, err := exec.LookPath("ffmpeg")
	if err != nil {
		t.Fatal(err)
	}
	bin := t.TempDir()
	// Slow the synthetic input enough to observe the real EVENT playlist.
	script := "#!/bin/sh\nexec \"$QUAY_TEST_REAL_FFMPEG\" -readrate 5 \"$@\"\n"
	//nolint:gosec // Executable test wrapper inside a private temporary directory.
	if err = os.WriteFile(filepath.Join(bin, "ffmpeg"), []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("QUAY_TEST_REAL_FFMPEG", real)
	t.Setenv("PATH", bin+string(os.PathListSeparator)+os.Getenv("PATH"))
	ctx, cancel := context.WithCancel(f.ctx)
	done := make(chan struct{})
	var workerErr error
	go func() {
		defer close(done)
		_, workerErr = f.service.packageNext(ctx, f.scratch, f.logger)
	}()
	defer func() { cancel(); <-done }()
	f.waitFor(t, "queued package publishes its first playable segments", func() bool {
		select {
		case <-done:
			t.Fatalf("packaging ended before live playback was available: %v", workerErr)
		default:
		}
		row, queryErr := f.db.Queries().GetVideoProcessing(f.ctx, video.ID)
		return queryErr == nil && row.PlayableSeconds != nil && *row.PlayableSeconds > 0
	})
	early := f.video(t, video.ID)
	if early.State != model.VideoStatePackaging || early.PackagingID == nil || early.ReceivedBytes != early.SizeBytes {
		t.Fatalf("unexpected queued job state %s, attempt %v", early.State, early.PackagingID)
	}
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil || !playback.Live || playback.PackageID != early.PackagingID.String() {
		t.Fatalf("queued playback: %+v, %v", playback, err)
	}
	master := f.streamText(t, playback, "master.m3u8")
	playlists := masterPlaylists(master)
	if len(playlists) < 3 {
		t.Fatalf("missing video or audio renditions: %s", master)
	}
	for _, name := range playlists {
		text := f.streamText(t, playback, name)
		files, seconds := playlistFiles(text)
		if !strings.Contains(text, "#EXT-X-PLAYLIST-TYPE:EVENT") || strings.Contains(text, "#EXT-X-ENDLIST") || seconds <= 0 || seconds >= 40 || len(files) < 2 {
			t.Fatalf("invalid early playlist %s: %s", name, text)
		}
		for _, file := range files {
			if f.streamText(t, playback, file) == "" {
				t.Fatalf("empty published file %s", file)
			}
		}
	}
	select {
	case <-done:
	case <-time.After(60 * time.Second):
		t.Fatal("queued package did not finish")
	}
	if workerErr != nil {
		t.Fatal(workerErr)
	}
	ready := f.video(t, video.ID)
	if ready.State != model.VideoStateReady || ready.S3Prefix == nil || *ready.S3Prefix != videoPrefix(video.ID)+"/"+playback.PackageID {
		t.Fatalf("queued package changed at completion: %s %v", ready.State, ready.S3Prefix)
	}
	for _, name := range playlists {
		final := f.streamText(t, playback, name)
		if !strings.Contains(final, "#EXT-X-PLAYLIST-TYPE:VOD") || !strings.Contains(final, "#EXT-X-ENDLIST") {
			t.Fatalf("original URL did not serve finished %s", name)
		}
	}
}
