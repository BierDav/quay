package media

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// openGOPFilm is a film as Ferry sends one: with the timestamps of a Matroska
// file, which are whole milliseconds, and a fragment for each group of pictures.
// The first pictures of a group refer to the group before.
func openGOPFilm(t *testing.T, seconds string, filters ...string) string {
	t.Helper()
	return makeFilm(t, seconds, "open-gop=1:keyint=48:min-keyint=48:scenecut=0", filters...)
}

func makeFilm(t *testing.T, seconds, x264 string, filters ...string) string {
	t.Helper()
	needTools(t, "initdb")
	dir := t.TempDir()
	matroska, film := filepath.Join(dir, "film.mkv"), filepath.Join(dir, "film.mp4")
	for _, args := range [][]string{
		{
			"-f", "lavfi", "-i", strings.Join(append([]string{"testsrc2=size=160x90:rate=24000/1001"}, filters...), ","), "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
			"-t", seconds, "-c:v", "libx264", "-preset", "veryfast", "-x264-params", x264,
			"-enc_time_base", "1:90000", "-c:a", "ac3", matroska,
		},
		{
			"-i", matroska, "-c:v", "copy", "-c:a", "aac", "-ac:a", "2",
			"-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer", film,
		},
	} {
		//nolint:gosec // Fixed synthetic fixture and test-owned paths.
		if output, err := exec.CommandContext(t.Context(), "ffmpeg", append([]string{"-v", "error"}, args...)...).CombinedOutput(); err != nil {
			t.Fatalf("make the film: %v: %s", err, output)
		}
	}
	return film
}

// fragmentUpload sends a film in batches of a few fragments.
type fragmentUpload struct {
	*liveFixture
	film   string
	data   []byte
	bounds []int
	id     uuid.UUID
}

func newFragmentUpload(t *testing.T, film string, perBatch int) *fragmentUpload {
	t.Helper()
	data, err := os.ReadFile(film) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	u := &fragmentUpload{liveFixture: newLiveFixture(t), film: film, data: data, bounds: []int{0}}
	u.service.FragmentScratch = t.TempDir()
	fragments := 0
	for rest := data; len(rest) != 0; {
		kind, next, boxErr := nextFragmentBox(rest)
		if boxErr != nil {
			t.Fatal(boxErr)
		}
		if kind == "moof" {
			if fragments%perBatch == 0 {
				u.bounds = append(u.bounds, len(data)-len(rest))
			}
			fragments++
		}
		rest = next
	}
	u.bounds = append(u.bounds, len(data))
	video, err := u.service.Create(u.ctx, UploadRequest{
		TitleID: u.title, ProfileID: u.profile, FileName: "film.mp4", Size: int64(len(data)), Fragmented: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	u.id = video.ID
	return u
}

// batch sends one batch; the first holds the initialization segment.
func (u *fragmentUpload) batch(t *testing.T, i int) sqlcgen.Video {
	t.Helper()
	from, to := u.bounds[i], u.bounds[i+1]
	video, err := u.service.Append(u.ctx, u.id, u.profile, int64(from), int64(to-from), bytes.NewReader(u.data[from:to]))
	if err != nil {
		t.Fatalf("batch %d: %v", i, err)
	}
	return video
}

// publish sends batches until the first of them plays and returns the next one.
func (u *fragmentUpload) publish(t *testing.T) (PlaybackStart, int) {
	t.Helper()
	for i := range len(u.bounds) - 1 {
		u.batch(t, i)
		if playback, err := u.service.Playback(u.ctx, u.id, u.profile, u.token); err == nil {
			return playback, i + 1
		}
	}
	t.Fatal("the upload never played")
	return PlaybackStart{}, 0
}

func (u *fragmentUpload) checkpoint(t *testing.T) fragmentCheckpoint {
	t.Helper()
	upload, err := u.db.Queries().GetFragmentUpload(u.ctx, u.id)
	if err != nil {
		t.Fatal(err)
	}
	var checkpoint fragmentCheckpoint
	if err = json.Unmarshal(upload.Checkpoint, &checkpoint); err != nil {
		t.Fatal(err)
	}
	return checkpoint
}

// makeFallback does the worker's part until there is nothing left to do.
func (f *liveFixture) makeFallback(t *testing.T) (parts int) {
	t.Helper()
	for {
		worked, err := f.service.fallbackNext(f.ctx, f.scratch, f.logger)
		if err != nil {
			t.Fatal(err)
		}
		if !worked {
			return parts
		}
		parts++
	}
}

// checkStored fails when a playlist a player can read names a missing file.
func (u *fragmentUpload) checkStored(t *testing.T, playback PlaybackStart) {
	t.Helper()
	for _, name := range masterPlaylists(u.streamText(t, playback, "master.m3u8")) {
		files, _ := playlistFiles(u.streamText(t, playback, name))
		if len(files) < 2 {
			t.Errorf("%s has no media", name)
		}
		for _, file := range files {
			if !u.storage.has(fragmentPrefix(u.id) + "/" + file) {
				t.Errorf("%s names %s, which is not stored", name, file)
			}
		}
	}
}

// finished returns a directory with the package of the finished film, once its
// master playlist states what the files have.
func (u *fragmentUpload) finished(t *testing.T) string {
	t.Helper()
	video := u.video(t, u.id)
	if video.State != model.VideoStateReady {
		t.Fatalf("the video is %s", video.State)
	}
	dir := t.TempDir()
	objects, err := u.storage.List(u.ctx, *video.S3Prefix)
	if err != nil {
		t.Fatal(err)
	}
	var stored int64
	for key, size := range objects {
		stored += size
		if err = os.WriteFile(filepath.Join(dir, filepath.Base(key)), []byte(u.storage.text(key)), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if video.PackageBytes != stored {
		t.Errorf("the package takes %d bytes, recorded %d", stored, video.PackageBytes)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	master := readText(t, filepath.Join(dir, "master.m3u8"))
	described, err := describeMaster(t.Context(), []byte(master), dirOpener(dir), fileSizes(root))
	if err != nil || string(described) != master || strings.Count(master, "CODECS=") != strings.Count(master, "#EXT-X-STREAM-INF:") {
		t.Errorf("%v: the master playlist says\n%s\nbut the files have\n%s", err, master, described)
	}
	return dir
}

// checkBandwidth fails when the master playlist of an unfinished film does not
// state what the files so far take: more than the small rendition does, even
// while that is not listed.
func (u *fragmentUpload) checkBandwidth(t *testing.T, playback PlaybackStart) {
	t.Helper()
	master := u.streamText(t, playback, "master.m3u8")
	rates := map[string]bitrates{"fallback.m3u8": u.checkpoint(t).Media["fallback.m3u8"].bitrates()}
	for _, name := range masterPlaylists(master) {
		var err error
		if rates[name], err = measureBitrates(strings.NewReader(u.streamText(t, playback, name)), name, func(file string) (int64, error) {
			return int64(len(u.storage.text(fragmentPrefix(u.id) + "/" + file))), nil
		}); err != nil {
			t.Fatal(err)
		}
	}
	if want := withBandwidths([]byte(master), rates); string(want) != master {
		t.Errorf("the master playlist says\n%s\nbut the files so far have\n%s", master, want)
	}
}

// checkSync compares the finished film with its source, picture by picture.
func (u *fragmentUpload) checkSync(t *testing.T) {
	t.Helper()
	dir, video := u.finished(t), u.video(t, u.id)
	source, err := probePictures(t.Context(), sourceInput(u.film, true), nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	length := func(p pictureTimes) float64 { return p.shown[len(p.shown)-1] - p.shown[0] }
	for _, name := range []string{"main", "fallback"} {
		text := readText(t, filepath.Join(dir, name+".m3u8"))
		if strings.Count(text, "#EXT-X-MAP") != 1 || !strings.Contains(text, "#EXT-X-ENDLIST") {
			t.Errorf("%s is not one complete playlist:\n%s", name, text)
		}
		joined := filepath.Join(dir, name+".mp4")
		if err = joinPlaylist(t.Context(), dirOpener(dir), name+".m3u8", joined); err != nil {
			t.Fatal(err)
		}
		pictures, probeErr := probePictures(t.Context(), sourceInput(joined, true), nil, 0)
		if probeErr != nil {
			t.Fatal(probeErr)
		}
		// A PATCH that encodes the picture lacks the group before it.
		if len(pictures.shown) != len(source.shown) && video.Crop == nil {
			t.Errorf("%s has %d pictures, the source has %d", name, len(pictures.shown), len(source.shown))
		}
		if off := length(pictures) - length(source); math.Abs(off) > 0.002 {
			t.Errorf("the last picture of %s is %+.3f s off", name, off)
		}
		// The first picture of a PATCH that encodes can count the sound before it.
		tolerance := 0.005
		if video.Crop != nil {
			tolerance = 0.03
		}
		if _, listed := playlistFiles(text); math.Abs(listed-length(pictures)-1001.0/24000) > tolerance {
			t.Errorf("%s lists %.3f s, its files play %.3f s", name, listed, length(pictures)+1001.0/24000)
		}
	}
}

func TestFragmentUploadLeavesTheSmallRenditionToAWorker(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "64"), 2)
	playback, next := u.publish(t)
	u.checkStored(t, playback)
	begun := u.streamText(t, playback, "fallback.m3u8")
	// The small rendition is offered when it is complete, and not before.
	offers := func(when string, want ...string) {
		t.Helper()
		if master := u.streamText(t, playback, "master.m3u8"); !slices.Equal(masterPlaylists(master), append([]string{"audio-0.m3u8"}, want...)) {
			t.Errorf("%s the master playlist is\n%s", when, master)
		}
	}
	offers("after the first publication", "main.m3u8")
	u.checkBandwidth(t, playback)
	if next >= len(u.bounds)-3 {
		t.Fatalf("only the batches from %d of %d are left", next, len(u.bounds)-1)
	}

	u.batch(t, next)
	if u.streamText(t, playback, "fallback.m3u8") != begun {
		t.Error("a PATCH still waits for the small rendition")
	}
	// A worker takes what is there while the upload goes on.
	if parts := u.makeFallback(t); parts != 1 {
		t.Errorf("made %d parts of one batch", parts)
	}
	_, main := playlistFiles(u.streamText(t, playback, "main.m3u8"))
	if _, small := playlistFiles(u.streamText(t, playback, "fallback.m3u8")); math.Abs(small-main) > 0.01 {
		t.Errorf("the small rendition covers %.3f of %.3f s", small, main)
	}
	offers("while a worker keeps up", "main.m3u8")
	u.checkBandwidth(t, playback)
	u.checkStored(t, playback)

	var video sqlcgen.Video
	for i := next + 1; i < len(u.bounds)-1; i++ {
		video = u.batch(t, i)
	}
	// The film plays on, but it is not ready, nor is it the packager's to claim.
	if video.State != model.VideoStatePackaging || video.ReceivedBytes != video.SizeBytes {
		t.Fatalf("a complete upload is %s with %d of %d bytes", video.State, video.ReceivedBytes, video.SizeBytes)
	}
	offers("after the upload", "main.m3u8")
	u.checkBandwidth(t, playback)
	// It ends where the upload does, except in the rendition that still grows.
	for _, name := range []string{"main.m3u8", "audio-0.m3u8", "fallback.m3u8"} {
		if ends := strings.Contains(u.streamText(t, playback, name), "#EXT-X-ENDLIST"); ends != (name != "fallback.m3u8") {
			t.Errorf("%s of a complete upload ends: %v", name, ends)
		}
	}
	if worked, err := u.service.correctNextMaster(u.ctx, u.logger); worked || err != nil {
		t.Errorf("checked the master playlist of an unfinished film: %v, %v", worked, err)
	}
	if start, err := u.service.Playback(u.ctx, u.id, u.profile, u.token); err != nil || !start.Live || start.PackageID != playback.PackageID {
		t.Fatalf("a complete upload plays as %+v, %v", start, err)
	}
	if job, err := u.db.Queries().ClaimVideo(u.ctx, uuid.New()); !store.IsNotFound(err) {
		t.Fatalf("the packager claimed %v, %v", job.ID, err)
	}
	u.checkStored(t, playback)
	u.makeFallback(t)
	u.checkSync(t)
	u.checkStored(t, playback)
	offers("once the film is ready", "fallback.m3u8", "main.m3u8")
}

func TestCroppedFragmentUploadStaysInSync(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "64", "drawbox=h=10:color=black:t=fill", "drawbox=y=80:h=10:color=black:t=fill"), 2)
	for i := range len(u.bounds) - 1 {
		u.batch(t, i)
	}
	u.makeFallback(t)
	u.checkSync(t)
	if crop := u.video(t, u.id).Crop; crop == nil || crop.Height != 70 {
		t.Errorf("the crop is %+v", crop)
	}
}

// The encoder reorders the pictures of a cropped film, whether the source does or not.
func TestCroppedFilmWithoutReorderingStaysInSync(t *testing.T) {
	t.Parallel()
	film := makeFilm(t, "72", "bframes=0:keyint=48:min-keyint=48:scenecut=0", "drawbox=h=10:color=black:t=fill", "drawbox=y=80:h=10:color=black:t=fill")
	u := newFragmentUpload(t, film, 2)
	for i := range len(u.bounds) - 1 {
		u.batch(t, i)
		if i%4 == 0 {
			u.makeFallback(t)
		}
	}
	u.makeFallback(t)
	u.checkSync(t)
	if u.video(t, u.id).Crop == nil {
		t.Error("the film is not cropped")
	}
}

func TestInterruptedFallbackResumes(t *testing.T) {
	t.Parallel()
	// The pictures come faster after 20 s, so FFmpeg takes what the worker reads
	// for another frame rate than the opening.
	u := newFragmentUpload(t, openGOPFilm(t, "64", "settb=1/90000", "setpts='if(lt(N,480),N*3750,480*3750+(N-480)*3600)'"), 4)
	playback, next := u.publish(t)
	for i := next; i < len(u.bounds)-1; i++ {
		u.batch(t, i)
	}
	before := u.streamText(t, playback, "fallback.m3u8")
	attempts := func() (count int) {
		if err := u.db.Pool().QueryRow(u.ctx, "SELECT attempts FROM video_fragment_fallbacks WHERE video_id = $1 AND lease_id IS NULL", u.id).Scan(&count); err != nil {
			t.Fatal(err)
		}
		return count
	}
	// The worker stops in the middle of its work, as in a rollout.
	stopping, stop := context.WithCancel(u.ctx)
	files := u.service.Storage
	u.service.Storage = stoppingStorage{memoryStorage: u.storage, stop: stop}
	worked, err := u.service.fallbackNext(stopping, u.scratch, u.logger)
	u.service.Storage = files
	if !worked || err != nil || stopping.Err() == nil {
		t.Fatalf("an interrupted worker reports %v, %v", worked, err)
	}
	if left, readErr := os.ReadDir(u.scratch); readErr != nil || len(left) != 0 {
		t.Errorf("an interrupted worker leaves %v, %v", left, readErr)
	}
	if u.streamText(t, playback, "fallback.m3u8") != before || attempts() != 0 {
		t.Fatalf("an interrupted worker changed the playlist or cost %d attempts", attempts())
	}
	u.makeFallback(t)
	u.checkSync(t)
}

// stoppingStorage ends the worker once it stores its first segment.
type stoppingStorage struct {
	*memoryStorage
	stop context.CancelFunc
}

func (s stoppingStorage) Put(ctx context.Context, _ string, _ io.Reader, _ int64, _ string) error {
	s.stop()
	return ctx.Err()
}

func TestFilmGetsReadyWithoutAFailingFallback(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "56"), 4)
	playback, next := u.publish(t)
	for i := next; i < len(u.bounds)-1; i++ {
		u.batch(t, i)
	}
	// A segment that cannot be read stands for one that cannot be decoded.
	files, _ := playlistFiles(u.streamText(t, playback, "main.m3u8"))
	lost := fragmentPrefix(u.id) + "/" + files[len(files)-1]
	content := u.storage.text(lost)
	if err := u.storage.Remove(u.ctx, lost, false); err != nil {
		t.Fatal(err)
	}
	for attempt := range maxFallbackAttempts {
		if worked, err := u.service.fallbackNext(u.ctx, u.scratch, u.logger); !worked || err == nil {
			t.Fatalf("attempt %d: %v, %v", attempt, worked, err)
		}
		if worked, err := u.service.fallbackNext(u.ctx, u.scratch, u.logger); worked || err != nil {
			t.Fatalf("tried again at once: %v, %v", worked, err)
		}
		if _, err := u.db.Pool().Exec(u.ctx, "UPDATE video_fragment_fallbacks SET lease_until = now()"); err != nil {
			t.Fatal(err)
		}
	}
	if err := u.storage.Put(u.ctx, lost, strings.NewReader(content), int64(len(content)), ""); err != nil {
		t.Fatal(err)
	}
	u.makeFallback(t)
	if video := u.video(t, u.id); video.State != model.VideoStateReady {
		t.Fatalf("the video is %s", video.State)
	}
	u.finished(t)
	master := u.streamText(t, playback, "master.m3u8")
	if strings.Contains(master, "fallback") || !slices.Equal(masterPlaylists(master), []string{"audio-0.m3u8", "main.m3u8"}) {
		t.Errorf("master playlist:\n%s", master)
	}
	u.checkStored(t, playback)
}

// earlierCheckpoint is what servers stored before a worker made the small rendition.
type earlierCheckpoint struct {
	HeldOffsets   []int64
	HeadSeconds   float64
	CompleteHead  bool
	Crop          *model.VideoCrop
	CropConfident bool
	DolbyVision   bool
	Audio         audioPlan
	AudioStarts   map[int]float64
	Master        string
	Media         map[string]earlierPlaylist
	Bytes         int64
}

type earlierPlaylist struct {
	DecodeEnds map[uint32]int64
	Sequence   uint32
	InitID     string
	InitName   string
	Peak       int64
	Target     int
	Seconds    float64
	Entries    string
}

func TestFragmentUploadContinuesAnEarlierCheckpoint(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "64"), 2)
	playback, next := u.publish(t)

	// What this version stores, an earlier one must refuse to go on with. It
	// does when a track has no end, which must survive the way through JSON.
	if ends := u.checkpoint(t).Media["fallback.m3u8"].DecodeEnds; ends == nil || len(ends) != 0 {
		t.Fatalf("an earlier server would go on from %v", ends)
	}

	// The state the earlier version would have left at this point.
	progress, err := u.db.Queries().GetFragmentFallback(u.ctx, u.id)
	if err != nil {
		t.Fatal(err)
	}
	var made fragmentFallback
	if err = json.Unmarshal(progress, &made); err != nil {
		t.Fatal(err)
	}
	checkpoint := u.checkpoint(t)
	checkpoint.Media["fallback.m3u8"] = made.Playlist
	var earlier earlierCheckpoint
	for _, step := range []struct{ from, to any }{{checkpoint, &earlier}, {&earlier, nil}} {
		text, jsonErr := json.Marshal(step.from)
		if jsonErr != nil {
			t.Fatal(jsonErr)
		}
		if step.to != nil {
			err = json.Unmarshal(text, step.to)
		} else {
			err = u.db.Queries().SaveFragmentCheckpoint(u.ctx, sqlcgen.SaveFragmentCheckpointParams{VideoID: u.id, Checkpoint: text})
		}
		if err != nil {
			t.Fatal(err)
		}
	}
	if _, err = u.db.Pool().Exec(u.ctx, "DELETE FROM video_fragment_fallbacks"); err != nil {
		t.Fatal(err)
	}

	// The next batch still makes every rendition and hands over after it.
	u.batch(t, next)
	_, main := playlistFiles(u.streamText(t, playback, "main.m3u8"))
	if _, small := playlistFiles(u.streamText(t, playback, "fallback.m3u8")); math.Abs(small-main) > 0.01 {
		t.Errorf("the small rendition covers %.3f of %.3f s", small, main)
	}
	if !u.checkpoint(t).FallbackDeferred {
		t.Error("the upload goes on as it began")
	}
	for i := next + 1; i < len(u.bounds)-1; i++ {
		u.batch(t, i)
	}
	u.makeFallback(t)
	if video := u.video(t, u.id); video.State != model.VideoStateReady || video.DurationSeconds == nil || math.Abs(*video.DurationSeconds-64) > 0.1 {
		t.Fatalf("the video is %s and lasts %v s", video.State, video.DurationSeconds)
	}
	u.checkStored(t, playback)
	for _, name := range []string{"main.m3u8", "fallback.m3u8"} {
		if _, seconds := playlistFiles(u.streamText(t, playback, name)); math.Abs(seconds-64) > 0.1 {
			t.Errorf("%s lists %.3f s", name, seconds)
		}
	}
}

func TestDeletedVideoKeepsNoFallback(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "56"), 4)
	_, next := u.publish(t)
	u.batch(t, next)
	remove := sync.OnceValue(func() error {
		if err := u.service.Delete(u.ctx, u.id); err != nil {
			return err
		}
		// The cleanup runs before the worker stores the rest.
		_, err := u.db.Pool().Exec(u.ctx, "DELETE FROM media_cleanup")
		return err
	})
	u.service.Storage = deletingStorage{memoryStorage: u.storage, delete: remove}
	if worked, workErr := u.service.fallbackNext(u.ctx, u.scratch, u.logger); !worked || workErr != nil {
		t.Fatalf("%v, %v", worked, workErr)
	}
	rows, err := u.db.Queries().ListMediaCleanup(u.ctx)
	if err != nil {
		t.Fatal(err)
	}
	if !slices.ContainsFunc(rows, func(row sqlcgen.MediaCleanup) bool { return row.ObjectKey == videoPrefix(u.id) && row.Prefix }) {
		t.Errorf("what the worker stored after the video was deleted stays: %+v", rows)
	}
}

func TestStalledFallbackCountsAsFailure(t *testing.T) {
	t.Parallel()
	u := newFragmentUpload(t, openGOPFilm(t, "56"), 4)
	_, next := u.publish(t)
	for i := next; i < len(u.bounds)-1; i++ {
		u.batch(t, i)
	}
	files := u.service.Storage
	u.service.Storage, u.service.fallbackTime = stalledStorage{u.storage}, 100*time.Millisecond
	ctx, stop := context.WithTimeout(u.ctx, 10*time.Second)
	defer stop()
	for attempt := range maxFallbackAttempts {
		if worked, err := u.service.fallbackNext(ctx, u.scratch, u.logger); !worked || !errors.Is(err, context.DeadlineExceeded) || ctx.Err() != nil {
			t.Fatalf("stalled attempt %d: %v, %v", attempt, worked, err)
		}
		if _, err := u.db.Pool().Exec(u.ctx, "UPDATE video_fragment_fallbacks SET lease_until = now()"); err != nil {
			t.Fatal(err)
		}
	}
	u.service.Storage, u.service.fallbackTime = files, 0
	u.makeFallback(t)
	u.finished(t)
}

// stalledStorage answers no read before the reader gives up.
type stalledStorage struct{ *memoryStorage }

func (stalledStorage) Get(ctx context.Context, _ string) (io.ReadSeekCloser, int64, time.Time, error) {
	<-ctx.Done()
	return nil, 0, time.Time{}, ctx.Err()
}

// deletingStorage deletes the video, and cleans up after it, as soon as the worker stores something.
type deletingStorage struct {
	*memoryStorage
	delete func() error
}

func (s deletingStorage) Put(ctx context.Context, key string, source io.Reader, size int64, contentType string) error {
	if err := s.delete(); err != nil {
		return err
	}
	return s.memoryStorage.Put(ctx, key, source, size, contentType)
}

func TestNextFallbackPart(t *testing.T) {
	t.Parallel()
	var main fragmentPlaylist
	for section, count := range []int{3, 40} {
		if section > 0 {
			main.Entries += "#EXT-X-DISCONTINUITY\n"
		}
		main.Entries += fmt.Sprintf("#EXT-X-MAP:URI=\"init-%c.mp4\"\n", 'a'+section)
		for i := range count {
			main.Entries += fmt.Sprintf("#EXTINF:4.000000,\n%c-%d.m4s\n", 'a'+section, i)
			main.Seconds += 4
		}
	}
	for made, want := range map[int]struct {
		init, before   string
		segments       int
		restarts, last bool
	}{
		0:  {init: "init-a.mp4", segments: 3},
		1:  {init: "init-a.mp4", before: "a-0.m4s", segments: 2},
		3:  {init: "init-b.mp4", segments: 15, restarts: true},
		18: {init: "init-b.mp4", before: "b-14.m4s", segments: 15},
		33: {init: "init-b.mp4", before: "b-29.m4s", segments: 10, last: true},
	} {
		part, err := nextFallbackPart(main, made)
		if err != nil {
			t.Fatal(err)
		}
		if part.init != want.init || part.before != want.before || len(part.segments) != want.segments || part.restarts != want.restarts || part.last != want.last {
			t.Errorf("after %d segments: %+v, want %+v", made, part, want)
		}
	}
	if _, err := nextFallbackPart(main, 43); err == nil {
		t.Error("found more to do after the last segment")
	}
}

func TestPlacePictures(t *testing.T) {
	t.Parallel()
	lead := 0.5
	pictures := pictureTimes{shown: []float64{10.1, 10.14, 10.18, 10.22}, leading: 2}
	for name, tc := range map[string]struct {
		previous fragmentPlaylist
		packets  int
		shift    int64
		lead     float64
	}{
		"the first batch keeps its time":       {fragmentPlaylist{}, 4, 0, -9.32},
		"an earlier version's batch continues": {fragmentPlaylist{DecodeEnds: map[uint32]int64{1: 10_400}}, 4, 9_700, 0.38},
		"a guessed length does not count":      {fragmentPlaylist{DecodeEnds: map[uint32]int64{1: 10_521}, Lead: &lead}, 4, 9_820, 0.5},
		"pictures left out leave a gap":        {fragmentPlaylist{DecodeEnds: map[uint32]int64{1: 10_520}, Lead: &lead}, 2, 9_900, 0.5},
		"only leading pictures are left out":   {fragmentPlaylist{DecodeEnds: map[uint32]int64{1: 10_520}, Lead: &lead}, 1, 9_900, 0.5},
		"pictures stay in order":               {fragmentPlaylist{DecodeEnds: map[uint32]int64{1: 10_600}, Lead: &lead}, 4, 9_895, 0.5},
	} {
		shift, got := pictures.place(tc.previous, fragmentTrackRange{First: 700, Shown: 780, Packets: tc.packets}, 1000)
		if shift != tc.shift || math.Abs(got-tc.lead) > 1e-9 {
			t.Errorf("%s: moved by %d with a lead of %v, want %d and %v", name, shift, got, tc.shift, tc.lead)
		}
	}
}
