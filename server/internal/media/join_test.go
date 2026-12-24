package media

import (
	"bytes"
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// slowArchive takes a while to answer each read, as Google Drive does, and
// counts them.
type slowArchive struct {
	backfillArchive
	delay time.Duration
	// The body of read number breakAt ends halfway, with this error.
	breakAt int
	broken  error
	// Bodies from read number stallFrom on send nothing until cancelled.
	stallFrom int

	mu                sync.Mutex
	reads, open, most int
	failedAt          int           // how many reads had begun when the broken one failed
	busy              chan struct{} // closed once joinConcurrency reads are open
}

func (a *slowArchive) Range(ctx context.Context, id string, offset, length int64) (io.ReadCloser, error) {
	content, err := a.backfillArchive.Range(ctx, id, offset, length)
	if err != nil {
		return nil, err
	}
	a.mu.Lock()
	a.reads++
	a.open++
	if a.open > a.most {
		if a.most = a.open; a.most == joinConcurrency {
			close(a.busy)
		}
	}
	body := &slowBody{Reader: content, ctx: ctx, archive: a, stalled: a.stallFrom > 0 && a.reads >= a.stallFrom}
	if a.reads == a.breakAt {
		body.Reader = io.MultiReader(io.LimitReader(content, length/2), brokenReader{a})
	}
	a.mu.Unlock()
	select {
	case <-time.After(a.delay):
		return body, nil
	case <-ctx.Done():
		_ = body.Close()
		return nil, ctx.Err()
	}
}

// reset starts to count anew, and returns how many reads there were and how
// many at once. It fails the test if one is still open.
func (a *slowArchive) reset(t *testing.T) (reads, most int) {
	t.Helper()
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.open != 0 {
		t.Errorf("%d archive reads were left open", a.open)
	}
	reads, most = a.reads, a.most
	a.reads, a.most, a.failedAt, a.breakAt, a.stallFrom, a.busy = 0, 0, 0, 0, 0, make(chan struct{})
	return reads, most
}

type brokenReader struct{ archive *slowArchive }

func (r brokenReader) Read([]byte) (int, error) {
	r.archive.mu.Lock()
	defer r.archive.mu.Unlock()
	if r.archive.failedAt == 0 {
		r.archive.failedAt = r.archive.reads
	}
	return 0, r.archive.broken
}

type slowBody struct {
	io.Reader
	ctx     context.Context //nolint:containedctx // Bound to one read.
	archive *slowArchive
	stalled bool
	closed  bool
}

func (b *slowBody) Read(p []byte) (int, error) {
	if b.stalled {
		<-b.ctx.Done()
	}
	if err := b.ctx.Err(); err != nil {
		return 0, err
	}
	return b.Reader.Read(p)
}

func (b *slowBody) Close() error {
	b.archive.mu.Lock()
	defer b.archive.mu.Unlock()
	if !b.closed {
		b.closed = true
		b.archive.open--
	}
	return nil
}

// testTrackFiles makes one track's files, and what they are when joined. With
// a batch size, they are named as a fragmented upload names them.
func testTrackFiles(files map[string][]byte, stem string, segments, size, batch int) []byte {
	random := rand.NewChaCha8(sha256.Sum256([]byte(stem)))
	var joined []byte
	add := func(name string, size int) {
		data := make([]byte, size)
		_, _ = random.Read(data)
		files[name] = data
		joined = append(joined, data...)
	}
	part := func(int) string { return "" }
	if batch > 0 {
		part = func(i int) string { return fmt.Sprintf("part-%d-", 900+i/batch*3_000_000) }
	}
	add(part(0)+"init-"+stem+".mp4", 700)
	playlist := fmt.Sprintf("#EXTM3U\n#EXT-X-MAP:URI=%q\n", part(0)+"init-"+stem+".mp4")
	for i := range segments {
		name := fmt.Sprintf("%ssegment-%s-%06d.m4s", part(i), stem, i)
		add(name, size+i%7)
		playlist += "#EXTINF:2.000000,\n" + name + "\n"
	}
	files[stem+".m3u8"] = []byte(playlist + "#EXT-X-ENDLIST\n")
	return joined
}

// storeArchived stores a ready package and archives it, as the worker does.
func storeArchived(t *testing.T, f *liveFixture, files map[string][]byte) sqlcgen.Video {
	t.Helper()
	var id uuid.UUID
	if err := f.db.Pool().QueryRow(f.ctx, `INSERT INTO videos (title_id, state, size_bytes, package_bytes, file_name, s3_prefix)
		VALUES ($1, 'ready', 1000, 1000, 'film.mkv', 'videos/' || gen_random_uuid() || '/package') RETURNING id`, f.title).Scan(&id); err != nil {
		t.Fatal(err)
	}
	video, err := f.db.Queries().GetVideo(f.ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	for name, data := range files {
		if err = f.storage.Put(f.ctx, *video.S3Prefix+"/"+name, bytes.NewReader(data), int64(len(data)), ""); err != nil {
			t.Fatal(err)
		}
	}
	if archived, worked, err := f.service.archiveNext(f.ctx, nil, f.logger); err != nil || !worked || archived != id {
		t.Fatalf("archive the package: %v, %t, %v", archived, worked, err)
	}
	return video
}

func evictStored(t *testing.T, f *liveFixture) {
	t.Helper()
	candidate, err := f.db.Queries().FindEvictionCandidate(f.ctx, sqlcgen.FindEvictionCandidateParams{PlayedBefore: time.Now().Add(time.Hour)})
	if err != nil {
		t.Fatal(err)
	}
	if evicted, evictErr := f.service.evict(f.ctx, candidate); evictErr != nil || !evicted {
		t.Fatalf("evict the package: %t, %v", evicted, evictErr)
	}
	f.service.cleanMedia(f.ctx, f.logger)
}

func TestJoinEvictedPlaylist(t *testing.T) {
	t.Parallel()
	const delay = 10 * time.Millisecond
	for _, test := range []struct {
		name, stem            string
		segments, size, batch int
		reads                 int
	}{
		// The playlist, the init segment and all segments at once.
		{"ordinary", "audio-0", 300, 4000, 0, 3},
		// 40 MiB are read in two parts.
		{"long", "main", 40, 1 << 20, 0, 4},
		// One read for each of 43 batches; the first one's init segment lies apart.
		{"fragmented", "audio-0", 300, 4000, 7, 45},
	} {
		t.Run(test.name, func(t *testing.T) {
			t.Parallel()
			f := newUploadFixture(t)
			archive := &slowArchive{backfillArchive: backfillArchive{files: make(map[string][]byte)}, delay: delay}
			f.service.Archive = archive
			files := map[string][]byte{}
			testTrackFiles(files, "audio-1", test.segments, 100, test.batch)
			want := testTrackFiles(files, test.stem, test.segments, test.size, test.batch)
			video := storeArchived(t, f, files)
			open := f.service.packageOpener(video)
			dir := t.TempDir()
			join := func(how string, join func(target string) error) time.Duration {
				t.Helper()
				started := time.Now()
				if err := join(filepath.Join(dir, how)); err != nil {
					t.Fatalf("%s: %v", how, err)
				}
				took := time.Since(started)
				if got := readText(t, filepath.Join(dir, how)); got != string(want) {
					t.Errorf("%s: joined %d bytes that are not the package's %d", how, len(got), len(want))
				}
				return took
			}
			stored := func(target string) error {
				return f.service.joinStoredPlaylist(f.ctx, video, open, test.stem+".m3u8", target)
			}

			archive.reset(t)
			join("from S3", stored)
			if reads, _ := archive.reset(t); reads != 0 {
				t.Errorf("%d archive reads for a package in S3", reads)
			}
			evictStored(t, f)
			before := join("one by one", func(target string) error { return joinPlaylist(f.ctx, open, test.stem+".m3u8", target) })
			readsBefore, _ := archive.reset(t)
			after := join("in parts", stored)
			reads, most := archive.reset(t)
			t.Logf("%d segments, %v per request: one by one %d requests in %v, in parts %d requests, up to %d at once, in %v (%.0f times as fast)",
				test.segments, delay, readsBefore, before.Round(time.Millisecond), reads, most, after.Round(time.Millisecond), before.Seconds()/after.Seconds())
			if reads != test.reads || most > joinConcurrency {
				t.Errorf("%d archive reads, up to %d at once; want %d, up to %d", reads, most, test.reads, joinConcurrency)
			}
		})
	}
}

func TestJoinEvictedPlaylistStops(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	archive := &slowArchive{backfillArchive: backfillArchive{files: make(map[string][]byte)}, delay: time.Millisecond}
	f.service.Archive = archive
	files := map[string][]byte{}
	testTrackFiles(files, "audio-0", 300, 4000, 7)
	// Every batch of this one starts with an init segment of its own.
	sections := "#EXTM3U\n"
	for i := range 40 {
		init, segment := fmt.Sprintf("part-%d-init-main.mp4", i), fmt.Sprintf("part-%d-segment-main-000000.m4s", i)
		files[init], files[segment] = make([]byte, 700), make([]byte, 4000)
		sections += fmt.Sprintf("#EXT-X-MAP:URI=%q\n#EXTINF:2.000000,\n%s\n#EXT-X-DISCONTINUITY\n", init, segment)
	}
	files["main.m3u8"] = []byte(sections)
	video := storeArchived(t, f, files)
	evictStored(t, f)
	open := f.service.packageOpener(video)

	for _, playlist := range []string{"audio-0.m3u8", "main.m3u8"} {
		lost := errors.New("the connection was lost")
		for broken, want := range map[error]error{lost: lost, io.EOF: io.ErrUnexpectedEOF} {
			archive.reset(t)
			archive.breakAt, archive.broken = 20, broken
			dir := t.TempDir()
			err := f.service.joinStoredPlaylist(f.ctx, video, open, playlist, filepath.Join(dir, "joined.mp4"))
			if !errors.Is(err, want) {
				t.Errorf("%s: error %v, want %v", playlist, err, want)
			}
			// Reads that had begun may end; few more begin.
			failedAt := archive.failedAt
			if reads, _ := archive.reset(t); failedAt < 20 || reads > failedAt+2*joinConcurrency {
				t.Errorf("%s: %d archive reads although one failed after %d", playlist, reads, failedAt)
			}
			checkNoScratch(t, dir)
		}

		archive.reset(t)
		archive.stallFrom = 3 // after the playlist, which is read twice for several sections
		busy := archive.busy
		ctx, cancel := context.WithCancel(f.ctx)
		go func() {
			<-busy
			cancel()
		}()
		dir := t.TempDir()
		err := f.service.joinStoredPlaylist(ctx, video, open, playlist, filepath.Join(dir, "joined.mp4"))
		cancel()
		if !errors.Is(err, context.Canceled) {
			t.Errorf("%s: cancelled join returned %v", playlist, err)
		}
		if reads, most := archive.reset(t); most != joinConcurrency || reads > 3+2*joinConcurrency {
			t.Errorf("%s: %d archive reads, %d at once, although the join was cancelled", playlist, reads, most)
		}
		checkNoScratch(t, dir)
	}
}

func checkNoScratch(t *testing.T, dir string) {
	t.Helper()
	if left, err := filepath.Glob(filepath.Join(dir, "quay-hls-*")); err != nil || len(left) != 0 {
		t.Errorf("scratch files left behind: %v, %v", left, err)
	}
}

// TestJoinEvictedPackage joins a real package as a conversion does, from S3
// and once it is evicted, and one whose picture has two init segments.
func TestJoinEvictedPackage(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	archive := &slowArchive{backfillArchive: backfillArchive{files: make(map[string][]byte)}, delay: 10 * time.Millisecond}
	f.service.Archive = archive
	dir, finished, _, _ := packageLocal(f.ctx, t, synthesize(f.ctx, t, t.TempDir(), false))
	names, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	files := map[string][]byte{}
	for _, name := range names {
		files[name.Name()] = []byte(readText(t, filepath.Join(dir, name.Name())))
	}
	init, segments, err := parseVideoPlaylist(bytes.NewReader(files["main.m3u8"]))
	if err != nil || len(segments) < 2 {
		t.Fatalf("%d segments, %v", len(segments), err)
	}
	files["init-again.mp4"] = files[init]
	files["resumed.m3u8"] = []byte(strings.Replace(string(files["main.m3u8"]), segments[0]+"\n",
		segments[0]+"\n#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"init-again.mp4\"\n", 1))
	video := storeArchived(t, f, files)
	video.Audio, video.Subtitles = finished.Audio, finished.Subtitles
	open := f.service.packageOpener(video)

	out := t.TempDir()
	join := func(how string) (picture, sound, resumed string) {
		t.Helper()
		if joinErr := f.service.joinStoredPlaylist(f.ctx, video, open, "resumed.m3u8", filepath.Join(out, how+".mp4")); joinErr != nil {
			t.Fatal(joinErr)
		}
		reads, most := archive.reset(t)
		t.Logf("%s, two init segments: %d requests, up to %d at once", how, reads, most)
		scratch := t.TempDir()
		joined := filepath.Join(scratch, "joined.mkv")
		if _, joinErr := f.service.joinPackage(f.ctx, video, scratch, joined); joinErr != nil {
			t.Fatal(joinErr)
		}
		return hashStream(t, joined, "0:v:0"), hashStream(t, joined, "0:a"), readText(t, filepath.Join(out, how+".mp4"))
	}
	picture, sound, resumed := join("from S3")
	archive.reset(t)
	evictStored(t, f)
	evictedPicture, evictedSound, evictedResumed := join("evicted")
	if picture != evictedPicture || sound != evictedSound {
		t.Error("the evicted package was joined differently")
	}
	if resumed != evictedResumed {
		t.Error("the evicted playlist with two init segments was joined differently")
	}
	// The master playlist and the subtitles, then a playlist, an init segment
	// and the media of each track.
	want := 1 + len(video.Subtitles) + 3*(1+len(sourceTracks(video.Audio)))
	if reads, _ := archive.reset(t); reads != want {
		t.Errorf("joining the package took %d archive reads, want %d", reads, want)
	}
}

func hashStream(t *testing.T, path, stream string) string {
	t.Helper()
	//nolint:gosec // Fixed executable and flags, and a test-owned path.
	output, err := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-i", path, "-map", stream, "-c", "copy", "-f", "framemd5", "-").Output()
	if err != nil {
		t.Fatal(err)
	}
	return string(output)
}
