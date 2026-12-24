package media

import (
	"bytes"
	"context"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

type backfillArchive struct {
	files map[string][]byte
	reads atomic.Int64
}

func (a *backfillArchive) Upload(_ context.Context, _ string, size int64, source io.Reader) (string, error) {
	data, err := io.ReadAll(source)
	if err != nil {
		return "", err
	}
	if int64(len(data)) != size {
		return "", io.ErrUnexpectedEOF
	}
	id := uuid.NewString()
	a.files[id] = data
	return id, nil
}

func (a *backfillArchive) Range(_ context.Context, id string, offset, length int64) (io.ReadCloser, error) {
	a.reads.Add(1)
	data, ok := a.files[id]
	if !ok {
		return nil, fs.ErrNotExist
	}
	if offset < 0 || length < 0 || offset > int64(len(data)) || length > int64(len(data))-offset {
		return nil, io.ErrUnexpectedEOF
	}
	return io.NopCloser(bytes.NewReader(data[offset : offset+length])), nil
}

func (a *backfillArchive) Delete(_ context.Context, id string) error {
	delete(a.files, id)
	return nil
}

// Store only the original rendition, as packages from before adaptive playback did.
func storeLegacyPackage(t *testing.T, f *liveFixture) (uuid.UUID, string) {
	t.Helper()
	dir, finished, _, _ := packageLocal(f.ctx, t, synthesize(f.ctx, t, t.TempDir(), false))
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	files, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	master, err := root.ReadFile("master.m3u8")
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(string(master), "\n")
	for i, line := range lines {
		if line == "fallback.m3u8" && i > 0 && strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			lines = append(lines[:i-1], lines[i+1:]...)
			break
		}
	}
	legacyMaster := strings.Join(lines, "\n")
	if hasBothVideoPlaylists([]byte(legacyMaster)) || !strings.Contains(legacyMaster, "main.m3u8") {
		t.Fatal("expected a legacy master with only the original variant")
	}
	video := f.create(t, "legacy.mkv", []byte{1})
	q := f.db.Queries()
	if _, err = q.QueueCompletedUpload(f.ctx, video.ID); err != nil {
		t.Fatal(err)
	}
	attempt := uuid.New()
	if _, err = q.ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix := videoPrefix(video.ID) + "/" + attempt.String()
	finished.ID, finished.PackagingID, finished.S3Prefix = video.ID, &attempt, &prefix
	finished.PackageBytes = 0
	for _, file := range files {
		name := file.Name()
		if strings.Contains(name, "fallback") {
			continue
		}
		data, err := root.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		if name == "master.m3u8" {
			data = []byte(legacyMaster)
		}
		if err = f.storage.Put(f.ctx, prefix+"/"+name, bytes.NewReader(data), int64(len(data)), ""); err != nil {
			t.Fatal(err)
		}
		finished.PackageBytes += int64(len(data))
	}
	if _, err := q.FinishPackagedVideo(f.ctx, finished); err != nil {
		t.Fatal(err)
	}
	return video.ID, legacyMaster
}

func TestStageFallbackSourceFromEvictedArchive(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	archive := &backfillArchive{files: make(map[string][]byte)}
	f.service.Archive = archive
	id, _ := storeLegacyPackage(t, f)
	if archivedID, worked, err := f.service.archiveNext(f.ctx, nil, f.logger); err != nil || !worked || archivedID != id {
		t.Fatalf("archive legacy package: %v, %t, %v", archivedID, worked, err)
	}
	q := f.db.Queries()
	video, err := q.GetVideo(f.ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	open := f.service.packageOpener(video)
	dir := t.TempDir()
	if err = joinPlaylist(f.ctx, open, "main.m3u8", filepath.Join(dir, "reference.mp4")); err != nil {
		t.Fatal(err)
	}
	candidate, err := q.FindEvictionCandidate(f.ctx, sqlcgen.FindEvictionCandidateParams{PlayedBefore: time.Now().Add(time.Hour)})
	if err != nil {
		t.Fatal(err)
	}
	if evicted, evictErr := f.service.evict(f.ctx, candidate); evictErr != nil || !evicted {
		t.Fatalf("evict package: %t, %v", evicted, evictErr)
	}
	f.service.cleanMedia(f.ctx, f.logger)
	before := archive.reads.Load()
	if err = f.service.joinStoredPlaylist(f.ctx, video, open, "main.m3u8", filepath.Join(dir, "staged.mp4")); err != nil {
		t.Fatal(err)
	}
	if reads := archive.reads.Load() - before; reads != 3 {
		t.Fatalf("staging used %d archive reads, want one each for the playlist, init, and media", reads)
	}
	files, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = files.Close() }()
	want, err := files.ReadFile("reference.mp4")
	if err != nil {
		t.Fatal(err)
	}
	got, err := files.ReadFile("staged.mp4")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, want) {
		t.Fatal("the staged source differs from the original joined playlist")
	}
}

func TestBackfillKeepsAnIssuedPlaybackURL(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	archive := &backfillArchive{files: make(map[string][]byte)}
	f.service.Archive = archive
	id, legacyMaster := storeLegacyPackage(t, f)
	if archivedID, worked, err := f.service.archiveNext(f.ctx, nil, f.logger); err != nil || !worked || archivedID != id {
		t.Fatalf("archive legacy package: %v, %t, %v", archivedID, worked, err)
	}
	playback, err := f.service.Playback(f.ctx, id, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	if got := f.streamText(t, playback, "master.m3u8"); got != legacyMaster {
		t.Fatal("the issued playback URL did not serve the legacy master")
	}
	original := f.streamText(t, playback, "main.m3u8")
	_, originalSegments, err := parseVideoPlaylist(strings.NewReader(original))
	if err != nil || len(originalSegments) == 0 {
		t.Fatalf("original playlist: %v", err)
	}
	originalSegment := f.streamText(t, playback, originalSegments[0])
	if published, publishErr := f.service.BackfillFallback(f.ctx, f.scratch, id); publishErr != nil || !published {
		t.Fatalf("publish fallback: %t, %v", published, publishErr)
	}
	master := f.streamText(t, playback, "master.m3u8")
	if !hasBothVideoPlaylists([]byte(master)) {
		t.Fatal("the issued playback URL did not advertise both renditions")
	}
	if strings.Index(master, "\nfallback.m3u8\n") > strings.Index(master, "\nmain.m3u8\n") {
		t.Fatal("the backfilled master should list the smaller variant first")
	}
	// All but the bandwidth, which must exceed the new rendition's.
	bandwidth := regexp.MustCompile("INF:BANDWIDTH=[0-9]+,AVERAGE-BANDWIDTH=[0-9]+")
	declarations := bandwidth.ReplaceAllString(master, "INF:")
	for _, line := range strings.Split(bandwidth.ReplaceAllString(legacyMaster, "INF:"), "\n") {
		if (strings.HasPrefix(line, "#EXT-X-MEDIA:") || strings.HasPrefix(line, "#EXT-X-STREAM-INF:")) &&
			!strings.Contains(declarations, line+"\n") {
			t.Fatalf("master lost original declaration %q", line)
		}
	}
	if f.streamText(t, playback, "main.m3u8") != original ||
		f.streamText(t, playback, originalSegments[0]) != originalSegment {
		t.Fatal("backfill changed the original media")
	}
	// A film whose small rendition was added before the worker corrected masters.
	staleMaster := oldMaster(master)
	if strings.Count(master, `,CODECS="avc1.`) != 2 || strings.Count(staleMaster, `,CODECS="avc1.`) != 1 {
		t.Fatalf("the backfill did not name the codecs of both renditions:\n%s", master)
	}
	if _, err = f.db.Pool().Exec(f.ctx, `WITH forgotten AS (DELETE FROM video_masters)
		UPDATE video_fallbacks SET master_playlist = $1`, []byte(staleMaster)); err != nil {
		t.Fatal(err)
	}
	if got := f.streamText(t, playback, "master.m3u8"); got != staleMaster {
		t.Fatal("the issued URL did not serve the stale master")
	}
	token, _, _ := strings.Cut(strings.TrimPrefix(playback.StreamURL, f.service.PublicURL+"/stream/"), "/")
	assertFallbackRange(t, f, playback, token)
	if published, err := f.service.BackfillFallback(f.ctx, f.scratch, id); err != nil || published || len(archive.files) != 2 {
		t.Fatalf("repeat backfill: %t, %v, %d archive files", published, err, len(archive.files))
	}
	if worked, err := f.service.correctNextMaster(f.ctx, f.logger); err != nil || !worked {
		t.Fatalf("correct the stale master: %t, %v", worked, err)
	}
	if got := f.streamText(t, playback, "master.m3u8"); got != master {
		t.Fatalf("the issued URL serves\n%s\nwant\n%s", got, master)
	}
	if warmed, err := f.service.warmFallbackNext(f.ctx); err != nil || !warmed {
		t.Fatalf("warm fallback for cached package: %t, %v", warmed, err)
	}
	reads := archive.reads.Load()
	assertFallbackRange(t, f, playback, token)
	if archive.reads.Load() != reads {
		t.Fatal("fallback for the cached package was read from the archive after warming")
	}
	if warmed, err := f.service.warmFallbackNext(f.ctx); err != nil || warmed {
		t.Fatalf("repeat warming: %t, %v", warmed, err)
	}
	assertBackfilledPackageRestores(t, f, id, archive, playback, token)
	if err := f.service.Delete(f.ctx, id); err != nil {
		t.Fatal(err)
	}
	f.service.cleanArchive(f.ctx, f.logger)
	if len(archive.files) != 0 {
		t.Fatal("deleting the video left a fallback archive")
	}
	if _, _, err := f.service.OpenStream(f.ctx, token, "master.m3u8", nil); !store.IsNotFound(err) {
		t.Fatalf("the deleted video remains playable: %v", err)
	}
}

func assertBackfilledPackageRestores(t *testing.T, f *liveFixture, id uuid.UUID, archive *backfillArchive, playback PlaybackStart, token string) {
	t.Helper()
	q := f.db.Queries()
	candidate, err := q.FindEvictionCandidate(f.ctx, sqlcgen.FindEvictionCandidateParams{PlayedBefore: time.Now().Add(time.Hour)})
	if err != nil {
		t.Fatal(err)
	}
	var total int64
	for _, pack := range archive.files {
		total += int64(len(pack))
	}
	if candidate.PackageBytes != total {
		t.Fatalf("eviction accounts for %d bytes, want %d", candidate.PackageBytes, total)
	}
	if evicted, err := f.service.evict(f.ctx, candidate); err != nil || !evicted {
		t.Fatalf("evict backfilled package: %t, %v", evicted, err)
	}
	f.service.cleanMedia(f.ctx, f.logger)
	before := archive.reads.Load()
	assertFallbackRange(t, f, playback, token)
	if archive.reads.Load() <= before {
		t.Fatal("evicted fallback was not served from the archive")
	}
	if err := q.MarkVideoPlayed(f.ctx, id); err != nil {
		t.Fatal(err)
	}
	if restored, err := f.service.restoreNext(f.ctx, f.logger); err != nil || !restored {
		t.Fatalf("restore backfilled package: %t, %v", restored, err)
	}
	if hot, err := q.HotMediaBytes(f.ctx); err != nil || hot.Total != total || hot.Packages != total {
		t.Fatalf("hot media bytes: %+v, want %d: %v", hot, total, err)
	}
	before = archive.reads.Load()
	assertFallbackRange(t, f, playback, token)
	if archive.reads.Load() != before {
		t.Fatal("restored fallback was read from the archive")
	}
}

func assertFallbackRange(t *testing.T, f *liveFixture, playback PlaybackStart, token string) {
	t.Helper()
	playlist := f.streamText(t, playback, "fallback.m3u8")
	init, segments, err := parseVideoPlaylist(strings.NewReader(playlist))
	if err != nil || len(segments) < 2 {
		t.Fatalf("fallback playlist has %d segments: %v", len(segments), err)
	}
	if f.streamText(t, playback, init) == "" {
		t.Fatal("fallback init is empty")
	}
	// Use a segment after the first to exercise both the pack and request offsets.
	name := segments[1]
	full := f.streamText(t, playback, name)
	if len(full) < 200 {
		t.Fatalf("fallback segment only has %d bytes", len(full))
	}
	file, modified, err := f.service.OpenStream(f.ctx, token, name, func(int64, time.Time) int64 { return 100 })
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = file.Close() }()
	request := httptest.NewRequestWithContext(f.ctx, http.MethodGet, "/"+name, nil)
	request.Header.Set("Range", "bytes=100-199")
	response := httptest.NewRecorder()
	response.Header().Set("Content-Type", packageContentType(name))
	http.ServeContent(response, request, name, modified, file)
	if response.Code != http.StatusPartialContent || response.Body.String() != full[100:200] {
		t.Fatalf("fallback range: status %d, %d bytes", response.Code, response.Body.Len())
	}
}

func TestArchivedFallbackPlaysWithEitherSound(t *testing.T) {
	t.Parallel()
	const master = `#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",URI="eac3-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="group_surround",SUBTITLES="subtitles"
main.m3u8
`
	const want = `#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",URI="eac3-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2160,AVERAGE-BANDWIDTH=1100,RESOLUTION=1280x720,AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2640,AVERAGE-BANDWIDTH=1600,RESOLUTION=1280x720,AUDIO="group_surround",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=9160,AVERAGE-BANDWIDTH=4100,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=9640,AVERAGE-BANDWIDTH=4600,AUDIO="group_surround",SUBTITLES="subtitles"
main.m3u8
`
	rates := map[string]bitrates{"main.m3u8": {9000, 4000}, "fallback.m3u8": {2000, 1000}, "audio-0.m3u8": {160, 100}, "eac3-0.m3u8": {640, 600}}
	added, err := archivedFallbackMaster([]byte(master), model.VideoInfo{Width: 1280, Height: 720})
	if err != nil {
		t.Fatal(err)
	}
	if got := withBandwidths(added, rates); string(got) != want {
		t.Fatalf("%s\nwant\n%s", got, want)
	}
}
