package media

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"io/fs"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func needTools(t *testing.T, tools ...string) {
	t.Helper()
	for _, tool := range append([]string{"ffmpeg", "ffprobe"}, tools...) {
		if _, err := exec.LookPath(tool); err != nil {
			t.Skipf("%s is needed for this test", tool)
		}
	}
}

// synthesize writes a 36-second test clip: a moving pattern in a frame of
// 640×360, letterboxed to 640×272 when boxed, with a dark scene, a dim scene
// and a fade to black, two audio tracks and a subtitle track.
func synthesize(ctx context.Context, t *testing.T, dir string, boxed bool) string {
	t.Helper()
	picture := "testsrc2=size=640x360:rate=25"
	if boxed {
		picture = "testsrc2=size=640x272:rate=25"
	}
	// Night: nearly black with a little light in the middle. Dim: a dark grey picture.
	picture += ",eq=brightness=-0.42:enable='between(t,8,16)',eq=contrast=0.25:enable='between(t,16,22)'"
	if boxed {
		picture += ",pad=640:360:0:44:black"
	}
	picture += ",fade=out:st=31:d=3"
	subtitles := filepath.Join(dir, "source.srt")
	if err := os.WriteFile(subtitles, []byte("1\n00:00:01,000 --> 00:00:03,000\nHello\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(dir, "source.mkv")
	//nolint:gosec // Fixed synthetic fixture and test-owned paths.
	command := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-y",
		"-f", "lavfi", "-i", picture, "-f", "lavfi", "-i", "sine=frequency=440", "-f", "lavfi", "-i", "sine=frequency=550",
		"-i", subtitles, "-map", "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:s",
		"-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=deu", "-metadata:s:s:0", "language=eng",
		"-disposition:a:1", "default", "-t", "36", "-c:v", "libx264", "-g", "25", "-c:a", "aac", "-c:s", "srt", source)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("synthesize clip: %v: %s", err, output)
	}
	return source
}

// packageLocal packages a local source as the worker does, without cutting bars.
func packageLocal(ctx context.Context, t *testing.T, source string) (string, sqlcgen.FinishPackagedVideoParams, []string, probeResult) {
	t.Helper()
	dir := t.TempDir()
	input := sourceInput(source, true)
	probe, err := probeSource(ctx, input)
	if err != nil {
		t.Fatal(err)
	}
	var out sqlcgen.FinishPackagedVideoParams
	if err := remux(ctx, dir, input, probe, &out, nil, nil, nil); err != nil {
		t.Fatal(err)
	}
	return dir, out, input, probe
}

type videoProbe struct {
	Streams []struct {
		Type   string `json:"codec_type"`
		Codec  string `json:"codec_name"`
		Width  int
		Height int
		Tags   struct{ Language string }
	}
}

func probeFile(t *testing.T, path string) videoProbe {
	t.Helper()
	//nolint:gosec // Test-owned path.
	data, err := exec.CommandContext(t.Context(), "ffprobe", "-v", "error", "-show_entries",
		"stream=codec_type,codec_name,width,height:stream_tags=language", "-of", "json", path).Output()
	if err != nil {
		t.Fatalf("ffprobe %s: %v", path, err)
	}
	var probe videoProbe
	if err := json.Unmarshal(data, &probe); err != nil {
		t.Fatal(err)
	}
	return probe
}

// firstRowLuma decodes one frame at 5 seconds and returns its top row's mean luma.
func firstRowLuma(t *testing.T, playlist string, width int) int {
	t.Helper()
	//nolint:gosec // Test-owned path.
	// Decode forward to the sample. FFmpeg 5 can return no frames when
	// seeking the fMP4 media playlist before decoding starts.
	pix, err := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-i", playlist, "-ss", "5",
		"-frames:v", "1", "-vf", "format=gray", "-f", "rawvideo", "pipe:1").Output()
	if err != nil || len(pix) < width {
		t.Fatalf("decode %s: got %d bytes, need at least %d: %v", playlist, len(pix), width, err)
	}
	sum := 0
	for _, v := range pix[:width] {
		sum += int(v)
	}
	return sum / width
}

func TestDetectCropOnPackagedClips(t *testing.T) {
	t.Parallel()
	needTools(t)
	for _, boxed := range []bool{true, false} {
		dir, out, _, _ := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), boxed))
		crop, err := detectCrop(t.Context(), dirOpener(dir), out.Video.Width, out.Video.Height)
		if err != nil {
			t.Fatal(err)
		}
		var want *model.VideoCrop
		if boxed {
			want = &model.VideoCrop{X: 0, Y: 44, Width: 640, Height: 272}
		}
		if !reflect.DeepEqual(crop, want) {
			t.Fatalf("boxed=%v: crop %+v, want %+v", boxed, crop, want)
		}
	}
}

func TestCutBarsEncodesThePictureAlone(t *testing.T) {
	t.Parallel()
	needTools(t)
	dir, out, input, probe := packageLocal(t.Context(), t, synthesize(t.Context(), t, t.TempDir(), true))
	logger := slog.New(slog.DiscardHandler)
	if err := cutBars(t.Context(), dir, input, probe, &out, nil, logger); err != nil {
		t.Fatal(err)
	}
	if out.CropCheckedAt == nil || !reflect.DeepEqual(out.Crop, &model.VideoCrop{X: 0, Y: 44, Width: 640, Height: 272}) {
		t.Fatalf("crop %+v checked %v", out.Crop, out.CropCheckedAt)
	}
	if *out.Video != (model.VideoInfo{Codec: "h264", Width: 640, Height: 272}) || len(out.Audio) != 2 || len(out.Subtitles) != 1 {
		t.Fatalf("package metadata %+v %+v %+v", out.Video, out.Audio, out.Subtitles)
	}
	probed := probeFile(t, filepath.Join(dir, "main.m3u8"))
	if probed.Streams[0].Width != 640 || probed.Streams[0].Height != 272 {
		t.Fatalf("package video is %dx%d", probed.Streams[0].Width, probed.Streams[0].Height)
	}
	if luma := firstRowLuma(t, filepath.Join(dir, "main.m3u8"), 640); luma < 40 {
		t.Fatalf("the top row is still dark (%d): the bar was not cut", luma)
	}
	if luma := firstRowLuma(t, filepath.Join(dir, "fallback.m3u8"), 640); luma < 40 {
		t.Fatalf("the fallback's top row is still dark (%d)", luma)
	}
	master, err := os.ReadFile(filepath.Join(dir, "master.m3u8")) //nolint:gosec // Test-owned path.
	if err != nil || !strings.Contains(string(master), "RESOLUTION=640x272") {
		t.Fatalf("master playlist %q: %v", master, err)
	}
}

func TestEncodeArchivedFallbackKeepsOriginalMedia(t *testing.T) {
	t.Parallel()
	needTools(t)
	ctx := t.Context()
	packageDir, _, _, _ := packageLocal(ctx, t, synthesize(ctx, t, t.TempDir(), false))
	original, err := os.OpenRoot(packageDir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = original.Close() }()
	before, err := original.ReadFile("main.m3u8")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	source := filepath.Join(dir, "original.mp4")
	if err = joinPlaylist(ctx, dirOpener(packageDir), "main.m3u8", source); err != nil {
		t.Fatal(err)
	}
	fallback, err := encodeArchivedFallback(ctx, dir, source, true)
	if err != nil || fallback == nil {
		t.Fatalf("encode fallback: %v, %v", fallback, err)
	}
	playlist := filepath.Join(dir, "fallback.m3u8")
	streams := probeFile(t, playlist).Streams
	if len(streams) != 1 || streams[0].Type != "video" || streams[0].Codec != "h264" {
		t.Fatalf("fallback should use the existing separate audio tracks: %+v", streams)
	}
	firstRowLuma(t, playlist, fallback.Width)
	after, err := original.ReadFile("main.m3u8")
	if err != nil || !bytes.Equal(before, after) {
		t.Fatalf("original playlist changed: %v", err)
	}
}

// dirStorage serves package files from a local directory per prefix.
type dirStorage struct {
	Storage
	root string
}

func (d dirStorage) Get(_ context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	file, err := os.Open(filepath.Join(d.root, filepath.FromSlash(key)))
	if err != nil {
		return nil, 0, time.Time{}, fs.ErrNotExist
	}
	info, err := file.Stat()
	if err != nil {
		return nil, 0, time.Time{}, err
	}
	return file, info.Size(), info.ModTime(), nil
}

func (d dirStorage) Put(_ context.Context, key string, source io.Reader, _ int64, _ string) error {
	path := filepath.Join(d.root, filepath.FromSlash(key))
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil { //nolint:gosec // A key under the test's scratch directory.
		return err
	}
	return writeFile(path, source)
}

// storeReady moves the package in dir below root, where dirStorage serves it
// as that of a ready video of a new title.
func storeReady(ctx context.Context, t *testing.T, q *sqlcgen.Queries, root, dir string, out sqlcgen.FinishPackagedVideoParams, tmdb int32) sqlcgen.Video {
	t.Helper()
	title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: tmdb, OriginalTitle: "Clip", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	video, err := q.InsertUpload(ctx, sqlcgen.InsertUploadParams{ID: uuid.New(), TitleID: title.ID, FileName: "clip.mkv", SizeBytes: 1})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = q.QueueCompletedUpload(ctx, video.ID); err != nil {
		t.Fatal(err)
	}
	attempt := uuid.New()
	if _, err = q.ClaimVideo(ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix := videoPrefix(video.ID) + "/" + attempt.String()
	if err = os.MkdirAll(filepath.Join(root, videoPrefix(video.ID)), 0o700); err != nil {
		t.Fatal(err)
	}
	if err = os.Rename(dir, filepath.Join(root, filepath.FromSlash(prefix))); err != nil {
		t.Fatal(err)
	}
	out.ID, out.PackagingID, out.S3Prefix, out.PackageBytes = video.ID, &attempt, &prefix, 1
	if _, err = q.FinishPackagedVideo(ctx, out); err != nil {
		t.Fatal(err)
	}
	ready, err := q.GetVideo(ctx, video.ID)
	if err != nil {
		t.Fatal(err)
	}
	return ready
}

func TestTrimBarsRepackagesStoredVideos(t *testing.T) {
	t.Parallel()
	needTools(t, "initdb")
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	root := t.TempDir()
	service := &Service{DB: db, Storage: dirStorage{root: root}}

	readyVideo := func(boxed bool, tmdb int32) sqlcgen.Video {
		dir, out, _, _ := packageLocal(ctx, t, synthesize(ctx, t, t.TempDir(), boxed))
		return storeReady(ctx, t, q, root, dir, out, tmdb)
	}
	boxed, plain := readyVideo(true, 1), readyVideo(false, 2)

	var logs bytes.Buffer
	logger := slog.New(slog.NewTextHandler(&logs, nil))
	report, err := service.TrimBars(ctx, t.TempDir(), TrimOptions{DryRun: true}, logger)
	if err != nil || report != (TrimReport{Checked: 2, Trimmed: 1}) {
		t.Fatalf("dry run: %+v %v\n%s", report, err, logs.String())
	}
	if unchanged, _ := q.GetVideo(ctx, boxed.ID); unchanged.CropCheckedAt != nil || *unchanged.S3Prefix != *boxed.S3Prefix {
		t.Fatal("a dry run changed a video")
	}
	report, err = service.TrimBars(ctx, t.TempDir(), TrimOptions{}, logger)
	if err != nil || report != (TrimReport{Checked: 2, Trimmed: 1}) {
		t.Fatalf("trim: %+v %v\n%s", report, err, logs.String())
	}

	trimmed, err := q.GetVideo(ctx, boxed.ID)
	if err != nil {
		t.Fatal(err)
	}
	if *trimmed.S3Prefix == *boxed.S3Prefix || trimmed.CropCheckedAt == nil ||
		!reflect.DeepEqual(trimmed.Crop, &model.VideoCrop{X: 0, Y: 44, Width: 640, Height: 272}) ||
		*trimmed.Video != (model.VideoInfo{Codec: "h264", Width: 640, Height: 272}) {
		t.Fatalf("trimmed video %+v crop %+v info %+v", trimmed.S3Prefix, trimmed.Crop, trimmed.Video)
	}
	if !reflect.DeepEqual(trimmed.Audio, boxed.Audio) || !reflect.DeepEqual(trimmed.Subtitles, boxed.Subtitles) {
		t.Fatalf("tracks changed: %+v %+v, were %+v %+v", trimmed.Audio, trimmed.Subtitles, boxed.Audio, boxed.Subtitles)
	}
	newDir := filepath.Join(root, filepath.FromSlash(*trimmed.S3Prefix))
	probed := probeFile(t, filepath.Join(newDir, "master.m3u8"))
	languages := []string{}
	for _, stream := range probed.Streams {
		if stream.Type == "video" && (stream.Width != 640 || stream.Height != 272) {
			t.Fatalf("new package video is %dx%d", stream.Width, stream.Height)
		}
		if stream.Type == "audio" {
			languages = append(languages, stream.Tags.Language)
		}
	}
	if luma := firstRowLuma(t, filepath.Join(newDir, "main.m3u8"), 640); luma < 40 {
		t.Fatalf("the new package's top row is dark (%d)", luma)
	}
	// The replaced package goes, and its thumbnails with it.
	cleanup, err := q.ListMediaCleanup(ctx)
	if err != nil {
		t.Fatal(err)
	}
	replaced := map[string]bool{}
	for _, object := range cleanup {
		replaced[object.ObjectKey] = object.Prefix
	}
	if !reflect.DeepEqual(replaced, map[string]bool{*boxed.S3Prefix: true, thumbnailPrefix(*boxed.S3Prefix): true}) {
		t.Fatalf("cleanup %+v", cleanup)
	}

	untouched, err := q.GetVideo(ctx, plain.ID)
	if err != nil || *untouched.S3Prefix != *plain.S3Prefix || untouched.Crop != nil || untouched.CropCheckedAt == nil {
		t.Fatalf("video without bars: prefix %v crop %+v checked %v (%v)", untouched.S3Prefix, untouched.Crop, untouched.CropCheckedAt, err)
	}
	// Nothing is left to check.
	if report, err = service.TrimBars(ctx, t.TempDir(), TrimOptions{}, logger); err != nil || report.Checked != 0 {
		t.Fatalf("second run: %+v %v", report, err)
	}
	t.Logf("audio languages in the new package: %v", languages)
}

// TestDetectCropOnSampleFiles reports what detection finds in real videos
// listed in QUAY_CROP_SAMPLES (comma separated paths), packaged first.
func TestDetectCropOnSampleFiles(t *testing.T) {
	samples := os.Getenv("QUAY_CROP_SAMPLES")
	if samples == "" {
		t.Skip("set QUAY_CROP_SAMPLES to check real videos")
	}
	needTools(t)
	for _, path := range strings.Split(samples, ",") {
		started := time.Now()
		dir, out, _, _ := packageLocal(t.Context(), t, path)
		packaged := time.Since(started)
		crop, err := detectCrop(t.Context(), dirOpener(dir), out.Video.Width, out.Video.Height)
		if err != nil {
			t.Fatalf("%s: %v", path, err)
		}
		t.Logf("%s: %dx%d → crop %s (package %v, detect %v)", filepath.Base(path), out.Video.Width, out.Video.Height,
			formatCrop(crop), packaged.Round(time.Millisecond), (time.Since(started) - packaged).Round(time.Millisecond))
		// With QUAY_CROP_OUTPUT set, the samples are packaged as the worker does, bars cut, into that directory.
		if target := os.Getenv("QUAY_CROP_OUTPUT"); target != "" && crop != nil {
			cut, err := cutSample(t, path, filepath.Join(target, filepath.Base(path)))
			if err != nil {
				t.Fatalf("%s: %v", path, err)
			}
			t.Logf("%s: cut to %+v in %v", filepath.Base(path), *cut.Video, time.Since(started).Round(time.Millisecond))
		}
	}
}

func cutSample(t *testing.T, path, target string) (sqlcgen.FinishPackagedVideoParams, error) {
	t.Helper()
	dir, out, input, probe := packageLocal(t.Context(), t, path)
	if err := cutBars(t.Context(), dir, input, probe, &out, nil, slog.New(slog.DiscardHandler)); err != nil {
		return out, err
	}
	//nolint:gosec // A directory the developer names for the samples.
	if err := os.MkdirAll(filepath.Dir(target), 0o700); err != nil {
		return out, err
	}
	return out, os.Rename(dir, target) //nolint:gosec // As above.
}
