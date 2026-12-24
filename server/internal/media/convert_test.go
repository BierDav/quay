package media

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

type converterFixture struct {
	service *Service
	q       *sqlcgen.Queries
	root    string
	logger  *slog.Logger
	log     *bytes.Buffer
}

func newConverterFixture(t *testing.T) *converterFixture {
	t.Helper()
	needTools(t, "initdb")
	db, root, log := storetest.OpenTestStore(t), t.TempDir(), new(bytes.Buffer)
	return &converterFixture{
		// QUAY_VAAPI_DEVICE runs these tests on a graphics chip.
		service: &Service{DB: db, Storage: dirStorage{root: root}, VAAPIDevice: os.Getenv("QUAY_VAAPI_DEVICE")},
		q:       db.Queries(), root: root,
		logger: slog.New(slog.NewTextHandler(io.MultiWriter(testWriter{t}, log), nil)), log: log,
	}
}

// convert runs the converter once and returns the video after it.
func (f *converterFixture) convert(t *testing.T, id uuid.UUID) (sqlcgen.Video, error) {
	t.Helper()
	worked, err := f.service.convertNext(t.Context(), t.TempDir(), f.logger)
	if !worked {
		t.Fatal("the finished upload was not queued for conversion")
	}
	if strings.Contains(f.log.String(), "decoding on the processor") {
		t.Error("the graphics chip did not decode the video")
	}
	video, getErr := f.q.GetVideo(t.Context(), id)
	if getErr != nil {
		t.Fatal(getErr)
	}
	return video, err
}

func (f *converterFixture) queued(t *testing.T) bool {
	t.Helper()
	_, err := f.q.ClaimConversion(t.Context(), uuid.New())
	if err != nil && !store.IsNotFound(err) {
		t.Fatal(err)
	}
	return err == nil
}

// cleanup returns the objects scheduled for deletion.
func (f *converterFixture) cleanup(t *testing.T) []string {
	t.Helper()
	rows, err := f.q.ListMediaCleanup(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	var objects []string
	for _, row := range rows {
		objects = append(objects, row.ObjectKey)
	}
	return objects
}

func (f *converterFixture) dir(video sqlcgen.Video) string {
	return filepath.Join(f.root, filepath.FromSlash(*video.S3Prefix))
}

func codecOf(t *testing.T, playlist string) (codec string, width, height int) {
	t.Helper()
	for _, stream := range probeFile(t, playlist).Streams {
		if stream.Type == "video" {
			return stream.Codec, stream.Width, stream.Height
		}
	}
	t.Fatalf("%s has no video", playlist)
	return "", 0, 0
}

func TestConverterStoresAnUploadAsHEVC(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)

	after, err := f.convert(t, before.ID)
	if err != nil {
		t.Fatal(err)
	}
	if *after.S3Prefix == *before.S3Prefix || after.State != model.VideoStateReady ||
		*after.Video != (model.VideoInfo{Codec: "hevc", Width: 640, Height: 360}) {
		t.Fatalf("converted video is %s at %s: %+v", after.State, *after.S3Prefix, after.Video)
	}
	if !reflect.DeepEqual(after.Audio, before.Audio) || !reflect.DeepEqual(after.Subtitles, before.Subtitles) {
		t.Fatalf("tracks changed: %+v %+v, were %+v %+v", after.Audio, after.Subtitles, before.Audio, before.Subtitles)
	}
	// Nobody looked for black bars, and converting must not claim so.
	if !reflect.DeepEqual(after.CropCheckedAt, before.CropCheckedAt) || !reflect.DeepEqual(after.Crop, before.Crop) {
		t.Errorf("crop is %+v, checked %v", after.Crop, after.CropCheckedAt)
	}
	for _, name := range []string{"main.m3u8", "fallback.m3u8"} {
		if codec, _, _ := codecOf(t, filepath.Join(f.dir(after), name)); codec != "hevc" {
			t.Errorf("%s is %s", name, codec)
		}
	}
	master := readText(t, filepath.Join(f.dir(after), "master.m3u8"))
	if !hasBothVideoPlaylists([]byte(master)) || strings.Contains(master, "avc1") || strings.Count(master, "hvc1") < 2 {
		t.Errorf("master playlist:\n%s", master)
	}
	if objects := f.cleanup(t); !slices.Equal(objects, []string{thumbnailPrefix(*before.S3Prefix), *before.S3Prefix}) {
		t.Errorf("cleanup deletes %v", objects)
	}
	if f.queued(t) {
		t.Error("the converted video is still queued")
	}
}

// synthesizeHDR makes a 12-second HDR10 clip of 1920×800 in HEVC of this quality.
func synthesizeHDR(ctx context.Context, t *testing.T, crf string) string {
	t.Helper()
	source := filepath.Join(t.TempDir(), "hdr.mkv")
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=1920x800:rate=24",
		"-f", "lavfi", "-i", "sine=frequency=440", "-t", "12", "-vf", "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc",
		"-c:v", "libx265", "-preset", "ultrafast", "-crf", crf, "-pix_fmt", "yuv420p10le", "-color_primaries", "bt2020", "-color_trc", "smpte2084",
		"-colorspace", "bt2020nc", "-x265-params", "keyint=48:open-gop=0:log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
		"-c:a", "aac", source)
	if output, err := command.CombinedOutput(); err != nil {
		t.Skipf("this FFmpeg cannot make an HDR clip: %v: %s", err, output)
	}
	return source
}

func TestConverterGivesHDRASmallRenditionAndKeepsItsPicture(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesizeHDR(t.Context(), t, "28"))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	if before.Video.HDRFormat == nil {
		t.Skip("this FFmpeg does not record HDR in the package")
	}

	after, err := f.convert(t, before.ID)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(after.Video, before.Video) {
		t.Fatalf("the picture changed from %+v to %+v", before.Video, after.Video)
	}
	hash := func(video sqlcgen.Video) string {
		//nolint:gosec // Fixed executable and flags, with a test-owned path.
		sum, hashErr := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-i", filepath.Join(f.dir(video), "main.m3u8"),
			"-map", "0:v:0", "-f", "md5", "-").Output()
		if hashErr != nil {
			t.Fatal(hashErr)
		}
		return string(sum)
	}
	if hash(before) != hash(after) {
		t.Error("the copied HDR picture is not the same")
	}
	if codec, width, height := codecOf(t, filepath.Join(f.dir(after), "fallback.m3u8")); codec != "hevc" || width != 1280 || height != 532 {
		t.Errorf("small rendition is %s %dx%d", codec, width, height)
	}
	root, err := os.OpenRoot(f.dir(after))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	if init, initErr := readPlaylistInit(root, "fallback"); initErr != nil || init.hdr == nil || *init.hdr != model.HDR10 {
		t.Errorf("small rendition has HDR %v, %v", init.hdr, initErr)
	}
}

// "The Odyssey" came from a disc on 2026-12-24 with 64 Mbit/s of HEVC.
func TestConverterShrinksHEVCThatTakesFarTooMuch(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesizeHDR(t.Context(), t, "1"))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	if before.Video.HDRFormat == nil {
		t.Skip("this FFmpeg does not record HDR in the package")
	}

	after, err := f.convert(t, before.ID)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(after.Video, before.Video) || !reflect.DeepEqual(after.Audio, before.Audio) {
		t.Errorf("the video changed from %+v %+v to %+v %+v", before.Video, before.Audio, after.Video, after.Audio)
	}
	size := func(video sqlcgen.Video) (bytes int64) {
		files, _ := playlistFiles(readText(t, filepath.Join(f.dir(video), "main.m3u8")))
		for _, file := range files {
			info, statErr := os.Stat(filepath.Join(f.dir(video), file))
			if statErr != nil {
				t.Fatal(statErr)
			}
			bytes += info.Size()
		}
		return bytes
	}
	const seconds, want = 12, 2_795_000 // What planHEVC gives 1920×800.
	if was, is := size(before)*8/seconds, size(after)*8/seconds; was < 2*want || is > want*5/4 {
		t.Errorf("the picture takes %d bit/s instead of %d, want about %d", is, was, want)
	}
}

func TestFailedConversionKeepsTheUpload(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	// Longer than its pictures are: the check finds that something is missing.
	playlist := filepath.Join(f.dir(before), "main.m3u8")
	longer := strings.Replace(readText(t, playlist), "#EXTINF:", "#EXTINF:6", 1)
	if err := os.WriteFile(playlist, []byte(longer), 0o600); err != nil {
		t.Fatal(err)
	}

	after, err := f.convert(t, before.ID)
	if err == nil || !strings.Contains(err.Error(), "but its files only") {
		t.Fatalf("conversion error is %v", err)
	}
	if !reflect.DeepEqual(after, before) {
		t.Fatalf("the video changed to %+v", after)
	}
	if f.queued(t) {
		t.Error("the next attempt does not wait")
	}
}

// The playlists of a long fragmented upload add up to seconds less than the film
// lasts ("Sunrise on the Reaping" on 2026-12-23: 8792.8 s of 8797.6 s).
func TestConverterMeasuresTheFilesNotTheirPlaylist(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	playlist := filepath.Join(f.dir(before), "main.m3u8")
	text := readText(t, playlist)
	_, seconds := playlistFiles(text)
	shorter := regexp.MustCompile(`#EXTINF:[0-9.]+`).ReplaceAllString(text, "#EXTINF:0.5")
	if _, listed := playlistFiles(shorter); seconds-listed <= lengthTolerance {
		t.Fatalf("the playlist lists %.1f s of %.1f s, which proves nothing", listed, seconds)
	}
	if err := os.WriteFile(playlist, []byte(shorter), 0o600); err != nil {
		t.Fatal(err)
	}

	after, err := f.convert(t, before.ID)
	if err != nil {
		t.Fatal(err)
	}
	if after.Video.Codec != "hevc" || after.DurationSeconds == nil || math.Abs(*after.DurationSeconds-seconds) > 0.5 {
		t.Errorf("converted video is %+v and lasts %v s, want %.1f s", after.Video, after.DurationSeconds, seconds)
	}
}

func TestConverterAcceptsSoundLongerThanThePicture(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	source := filepath.Join(t.TempDir(), "long-sound.mkv")
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=8",
		"-f", "lavfi", "-i", "sine=frequency=440:duration=13", "-c:v", "libx264", "-g", "24", "-c:a", "aac", source)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("synthesize clip: %v: %s", err, output)
	}
	dir, out, _, _ := packageLocal(t.Context(), t, source)
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	if after, err := f.convert(t, before.ID); err != nil || after.Video.Codec != "hevc" {
		t.Fatalf("converted video is %+v: %v", after.Video, err)
	}
}

func TestLostAnswerToTheSwapKeepsTheConvertedVideo(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	after, err := f.convert(t, before.ID)
	if err != nil {
		t.Fatal(err)
	}
	lease := uuid.MustParse(filepath.Base(*after.S3Prefix))
	converted, err := f.service.endConversion(t.Context(), after.ID, lease, false, errors.New("commit tx: connection reset"))
	if err != nil || !converted {
		t.Errorf("the swap counts as failed: %v %v", converted, err)
	}
	if objects := f.cleanup(t); !slices.Equal(objects, []string{thumbnailPrefix(*before.S3Prefix), *before.S3Prefix}) {
		t.Errorf("cleanup deletes %v, the video is at %s", objects, *after.S3Prefix)
	}
}

func TestConverterCleansUpAfterACrash(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	video := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	crashed := uuid.New()
	if _, err := f.q.ClaimConversion(t.Context(), crashed); err != nil {
		t.Fatal(err)
	}
	if ok, err := f.service.tryReserve(t.Context(), video.ID, crashed, 5000); err != nil || !ok {
		t.Fatalf("no room without a limit: %v %v", ok, err)
	}
	if ended, err := f.service.endCrashedConversion(t.Context()); err != nil || ended {
		t.Fatalf("ended an attempt that still runs: %v %v", ended, err)
	}
	if _, err := f.service.DB.Pool().Exec(t.Context(), "UPDATE video_conversions SET lease_until = now()"); err != nil {
		t.Fatal(err)
	}
	// Its files count until they are scheduled for deletion.
	if f.queued(t) {
		t.Fatal("the next attempt started before the crashed one was cleaned up")
	}
	if ended, err := f.service.endCrashedConversion(t.Context()); err != nil || !ended {
		t.Fatalf("did not end the crashed attempt: %v %v", ended, err)
	}
	if count, err := f.q.FinishConversion(t.Context(), sqlcgen.FinishConversionParams{VideoID: video.ID, LeaseID: crashed}); err != nil || count != 0 {
		t.Errorf("the crashed attempt could still swap its package in: %v %v", count, err)
	}
	if objects := f.cleanup(t); !slices.Equal(objects, []string{conversionPrefix(video.ID, crashed)}) {
		t.Errorf("cleanup deletes %v", objects)
	}
	if reserved, err := f.q.ReservedMediaBytes(t.Context()); err != nil || reserved != video.PackageBytes {
		t.Errorf("%d bytes are reserved, want the package's %d: %v", reserved, video.PackageBytes, err)
	}
	if _, err := f.convert(t, video.ID); err != nil {
		t.Fatal(err)
	}
}

// Until the swap, S3 holds a second package that no eviction can remove.
func TestConversionReservesRoomForItsPackage(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	video := storeReady(t.Context(), t, f.q, f.root, t.TempDir(), sqlcgen.FinishPackagedVideoParams{Audio: model.TrackList{}, Subtitles: model.TrackList{}}, 1)
	if _, err := f.service.DB.Pool().Exec(t.Context(), "UPDATE videos SET package_bytes = 1000"); err != nil {
		t.Fatal(err)
	}
	lease := uuid.New()
	if _, err := f.q.ClaimConversion(t.Context(), lease); err != nil {
		t.Fatal(err)
	}
	used := func(packages, total, reserved int64) {
		t.Helper()
		if got, err := f.q.HotMediaBytes(t.Context()); err != nil || got.Packages != packages || got.Total != total {
			t.Errorf("S3 holds %+v, want %d of packages, %d in total: %v", got, packages, total, err)
		}
		if got, err := f.q.ReservedMediaBytes(t.Context()); err != nil || got != reserved {
			t.Errorf("%d bytes are reserved, want %d: %v", got, reserved, err)
		}
	}
	used(0, 1000, 1000) // A claim alone takes no room.
	f.service.Limit = 2999
	if ok, err := f.service.tryReserve(t.Context(), video.ID, lease, 2000); err != nil || ok {
		t.Fatalf("reserved more than S3 may hold: %v %v", ok, err)
	}
	// Once the old package is archived, the worker can evict it.
	if _, err := f.q.InsertVideoArchive(t.Context(), sqlcgen.InsertVideoArchiveParams{VideoID: video.ID, ArchiveFileID: "pack", SizeBytes: 1000}); err != nil {
		t.Fatal(err)
	}
	// An upload that is being admitted comes first.
	if err := f.service.DB.InTx(t.Context(), func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockMediaBudget(ctx); err != nil {
			return err
		}
		waitCtx, cancel := context.WithTimeout(ctx, 300*time.Millisecond)
		defer cancel()
		if ok, err := f.service.tryReserve(waitCtx, video.ID, lease, 2000); err == nil || ok {
			t.Errorf("reserved while an upload was looking for room: %v %v", ok, err)
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if ok, err := f.service.tryReserve(t.Context(), video.ID, lease, 2000); err != nil || !ok {
		t.Fatalf("no room though the old package can go: %v %v", ok, err)
	}
	used(1000, 3000, 2000)
	// Its own reservation is not in the way when it asks again.
	if ok, err := f.service.tryReserve(t.Context(), video.ID, lease, 2000); err != nil || !ok {
		t.Errorf("the same attempt cannot reserve again: %v %v", ok, err)
	}
	if _, err := f.service.tryReserve(t.Context(), video.ID, uuid.New(), 2000); !errors.Is(err, errLeaseLost) {
		t.Errorf("another attempt reserved room: %v", err)
	}
	if err := f.q.FailConversion(t.Context(), sqlcgen.FailConversionParams{VideoID: video.ID, LeaseID: lease, Reason: "test"}); err != nil {
		t.Fatal(err)
	}
	used(1000, 1000, 0)
}

func TestConverterWaitsForRoom(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	video := storeReady(t.Context(), t, f.q, f.root, t.TempDir(), sqlcgen.FinishPackagedVideoParams{Audio: model.TrackList{}, Subtitles: model.TrackList{}}, 1)
	pool := f.service.DB.Pool()
	if _, err := pool.Exec(t.Context(), "UPDATE videos SET package_bytes = 1000"); err != nil {
		t.Fatal(err)
	}
	lease, dir := uuid.New(), t.TempDir()
	if _, err := f.q.ClaimConversion(t.Context(), lease); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "main.mp4"), make([]byte, 2000), 0o600); err != nil {
		t.Fatal(err)
	}
	f.service.Limit, f.service.Archive = 2999, &stuckArchive{}
	// The first query fails as during a database outage.
	if _, err := pool.Exec(t.Context(), "ALTER TABLE video_conversions RENAME TO away"); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- f.service.reserveRoom(t.Context(), video, lease, dir, f.logger) }()
	time.Sleep(2 * time.Second)
	if _, err := pool.Exec(t.Context(), "ALTER TABLE away RENAME TO video_conversions"); err != nil {
		t.Fatal(err)
	}
	time.Sleep(conversionPoll)
	select {
	case err := <-done:
		t.Fatalf("went on without room: %v", err)
	default:
	}
	if _, err := f.q.InsertVideoArchive(t.Context(), sqlcgen.InsertVideoArchiveParams{VideoID: video.ID, ArchiveFileID: "pack", SizeBytes: 1000}); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if got, err := f.q.ReservedMediaBytes(t.Context()); err != nil || got != 2000 {
		t.Errorf("%d bytes are reserved, want 2000: %v", got, err)
	}
}

func TestConversionThatCanNeverFitKeepsTheUpload(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	before := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	f.service.Limit = 2000
	after, err := f.convert(t, before.ID)
	if err != nil || !reflect.DeepEqual(after, before) {
		t.Fatalf("the video changed to %+v: %v", after, err)
	}
	if f.queued(t) {
		t.Error("it is tried again")
	}
}

func TestOnlyNewUploadsAreConverted(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), false))
	video := storeReady(t.Context(), t, f.q, f.root, dir, out, 1)
	if watched, err := f.q.IsVideoWatched(t.Context(), sqlcgen.IsVideoWatchedParams{TitleID: video.TitleID}); err != nil || watched {
		t.Errorf("nobody watches, but got %v %v", watched, err)
	}
	if !f.queued(t) {
		t.Fatal("a finished upload is not queued")
	}
	// Another change of a ready video, as when its bars are cut out, queues nothing.
	if _, err := f.q.MarkCropChecked(t.Context(), sqlcgen.MarkCropCheckedParams{ID: video.ID, S3Prefix: video.S3Prefix}); err != nil {
		t.Fatal(err)
	}
	if f.queued(t) {
		t.Error("the video was queued twice")
	}
}

func TestPlanHEVC(t *testing.T) {
	t.Parallel()
	source := func(codec, format, transfer, rate string, width, height int) probeResult {
		var probe probeResult
		probe.Format.BitRate, probe.Format.Duration = rate, "1000"
		probe.Streams = []probeStream{{
			Type: "video", Codec: codec, PixFmt: format, ColorTransfer: transfer, FrameRate: "24000/1001", Width: width, Height: height,
		}}
		return probe
	}
	dolby5 := source("hevc", "yuv420p10le", "", "20000000", 3840, 2160)
	dolby5.Streams[0].SideData = append(dolby5.Streams[0].SideData, struct {
		Type string "json:\"side_data_type\""
	}{"DOVI configuration record"})
	for name, test := range map[string]struct {
		probe          probeResult
		main, fallback int64
		tenBit         bool
	}{
		"1080p H.264":        {source("h264", "yuv420p", "bt709", "8000000", 1920, 1080), 3_500_000, 1_001_000, false},
		"4K H.264":           {source("h264", "yuv420p", "bt709", "60000000", 3840, 2160), 9_899_000, 1_001_000, false},
		"small H.264 source": {source("h264", "yuv420p", "bt709", "1000000", 1920, 1080), 650_000, 650_000, false},
		"4K HDR10":           {source("hevc", "yuv420p10le", "smpte2084", "14000000", 3840, 2160), 0, 1_001_000, true},
		"4K HDR10 of a disc": {source("hevc", "yuv420p10le", "smpte2084", "64000000", 3840, 2160), 9_899_000, 1_001_000, true},
		"1080p HEVC":         {source("hevc", "yuv420p", "", "5000000", 1920, 1080), 0, 1_001_000, false},
		"large 1080p HEVC":   {source("hevc", "yuv420p", "", "8000000", 1920, 1080), 3_500_000, 1_001_000, false},
		// Nothing tells it from Dolby Vision 5 in a package, which loses that mark.
		"10 bits of unknown range": {source("hevc", "yuv420p10le", "", "64000000", 3840, 2160), 0, 1_001_000, true},
		"Dolby Vision 5":           {dolby5, 0, 0, true},
	} {
		stream := test.probe.Streams[0]
		rate, err := strconv.ParseInt(test.probe.Format.BitRate, 10, 64)
		if err != nil {
			t.Fatal(err)
		}
		plan := planHEVC(test.probe, &model.VideoInfo{Codec: stream.Codec, Width: stream.Width, Height: stream.Height}, rate/8*1000)
		planned := func(r *hevcRendition) int64 {
			if r == nil {
				return 0
			}
			return r.bitrate
		}
		near := func(got, want int64) bool { return got >= want*99/100 && got <= want*101/100 }
		if !near(planned(plan.main), test.main) || !near(planned(plan.fallback), test.fallback) || plan.tenBit != test.tenBit {
			t.Errorf("%s: main %d, fallback %d, ten bits %v", name, planned(plan.main), planned(plan.fallback), plan.tenBit)
		}
	}
}

// 60 pictures a second take more than 24, for the limit as for the encode.
func TestPlanHEVCSeesTheFrameRate(t *testing.T) {
	t.Parallel()
	needTools(t)
	source := filepath.Join(t.TempDir(), "sport.mkv")
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=60:duration=1",
		"-c:v", "libx264", source)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("synthesize clip: %v: %s", err, output)
	}
	probe, err := probeSource(t.Context(), sourceInput(source, true))
	if err != nil {
		t.Fatal(err)
	}
	probe.Format.Duration = "1000"
	hd := &model.VideoInfo{Codec: "hevc", Width: 1920, Height: 1080}
	if plan := planHEVC(probe, hd, 7_000_000/8*1000); plan.main != nil {
		t.Errorf("7 Mbit/s are encoded again with %d", plan.main.bitrate)
	}
	if plan := planHEVC(probe, hd, 20_000_000/8*1000); plan.main == nil || plan.main.bitrate/100_000 != 54 {
		t.Errorf("20 Mbit/s become %+v, want 5.4 Mbit/s", plan.main)
	}
}

func TestHEVCArgumentsOnAGraphicsChip(t *testing.T) {
	t.Parallel()
	var probe probeResult
	probe.Streams = []probeStream{{Type: "video", Codec: "hevc", PixFmt: "yuv420p10le", ColorTransfer: "smpte2084", Width: 3840, Height: 2160}}
	args := planHEVC(probe, &model.VideoInfo{Codec: "hevc", Width: 3840, Height: 2160}, 0).arguments("/dev/dri/renderD128", true, "source.mkv", probe)
	// 4K goes to 1080p on the chip, then to 720p on the processor.
	filter := "scale_vaapi=w=1920:h=1080:format=p010,hwdownload,format=p010,scale=1280:720:flags=bicubic,format=p010,hwupload"
	for _, want := range [][]string{
		{"-init_hw_device", "vaapi=chip:/dev/dri/renderD128", "-filter_hw_device", "chip"},
		{"-hwaccel", "vaapi", "-hwaccel_device", "chip"},
		{"-c:v:0", "copy"},
		{"-filter:v:1", filter},
		{"-c:v:1", "hevc_vaapi"},
		{"-profile:v:1", "main10"},
	} {
		at := slices.Index(args, want[0])
		if at < 0 || at+len(want) > len(args) || !slices.Equal(args[at:at+len(want)], want) {
			t.Errorf("arguments lack %v: %v", want, args)
		}
	}
	if slices.Index(args, "-hwaccel") > slices.Index(args, "-i") {
		t.Error("the decoder options come after the source")
	}
}

func TestKeepLeaseStopsWhenAnotherWorkerHoldsTheClaim(t *testing.T) {
	t.Parallel()
	ctx, stop := context.WithCancelCause(t.Context())
	defer stop(nil)
	keepLease(ctx, func(context.Context) (int64, error) { return 0, nil }, 5*time.Millisecond, time.Minute, time.Now(), stop, slog.New(slog.DiscardHandler))
	if context.Cause(ctx) != errLeaseLost { //nolint:errorlint // The very error.
		t.Errorf("cause is %v", context.Cause(ctx))
	}
}
