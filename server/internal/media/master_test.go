package media

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestBitratesOfSegments(t *testing.T) {
	t.Parallel()
	for name, test := range map[string]struct {
		playlist string
		sizes    []int64
		want     bitrates
	}{
		// 74 Mbit/s for one frame, in a film of 5.
		"a single frame": {"#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n0\n#EXTINF:0.04,\n1\n#EXTINF:6,\n2\n", []int64{3_750_000, 370_000, 3_750_000}, bitrates{5_456_954, 5_229_236}},
		// The first alone, not with the second: 1.5 target durations are 9 s.
		"no more than one and a half":  {"#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n0\n#EXTINF:4,\n1\n", []int64{6_000_000, 8_000_000}, bitrates{16_000_000, 11_200_000}},
		"half a target duration":       {"#EXT-X-TARGETDURATION:6\n#EXTINF:3,\n0\n#EXTINF:6,\n1\n", []int64{3_000_000, 3_000_000}, bitrates{8_000_000, 5_333_334}},
		"less than half":               {"#EXT-X-TARGETDURATION:6\n#EXTINF:2,\n0\n#EXTINF:6,\n1\n", []int64{3_000_000, 3_000_000}, bitrates{6_000_000, 6_000_000}},
		"a playlist too short for any": {"#EXT-X-TARGETDURATION:6\n#EXTINF:1,\n0\n#EXTINF:1,\n1\n", []int64{100_000, 300_000}, bitrates{1_600_000, 1_600_000}},
		"a last segment of no length":  {"#EXT-X-TARGETDURATION:2\n#EXTINF:2,\n0\n#EXTINF:0.000000,\n1\n", []int64{200_000, 1_000}, bitrates{804_000, 804_000}},
		// Too short to count alone, and too long together with the first.
		"no peak below the average": {"#EXT-X-TARGETDURATION:6\n#EXTINF:6.49,\n0\n#EXTINF:2.9,\n1\n", []int64{1_000_000, 3_000_000}, bitrates{3_407_881, 3_407_881}},
	} {
		got, err := measureBitrates(strings.NewReader("#EXTM3U\n"+test.playlist), name, func(segment string) (int64, error) {
			i, err := strconv.Atoi(segment)
			if err != nil {
				return 0, err
			}
			return test.sizes[i], nil
		})
		if err != nil || got != test.want {
			t.Errorf("%s: %+v bit/s, want %+v (%v)", name, got, test.want, err)
		}
	}
	if _, err := measureBitrates(strings.NewReader("#EXTM3U\n#EXT-X-TARGETDURATION:6\n"), "empty", nil); err == nil {
		t.Error("measured a playlist without segments")
	}
}

func TestFullPictureHasTheHighestBandwidth(t *testing.T) {
	t.Parallel()
	// FFmpeg 9 states an average of its own, 5.1 none.
	const master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,AVERAGE-BANDWIDTH=7\nfallback.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmain.m3u8\n"
	const want = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2300000,AVERAGE-BANDWIDTH=1900000\nfallback.m3u8\n" +
		"#EXT-X-STREAM-INF:BANDWIDTH=%d,AVERAGE-BANDWIDTH=%d\nmain.m3u8\n"
	small := bitrates{peak: 2_300_000, average: 1_900_000}
	for main, stated := range map[bitrates]bitrates{
		{1_500_000, 1_200_000}:  {2_300_001, 1_900_001},
		{17_000_000, 1_200_000}: {17_000_000, 1_900_001},
		{17_000_000, 6_000_000}: {17_000_000, 6_000_000},
	} {
		got := withBandwidths([]byte(master), map[string]bitrates{"main.m3u8": main, "fallback.m3u8": small})
		if want := fmt.Sprintf(want, stated.peak, stated.average); string(got) != want {
			t.Errorf("got\n%s\nwant\n%s", got, want)
		}
		if again := withBandwidths(got, map[string]bitrates{"main.m3u8": main, "fallback.m3u8": small}); !bytes.Equal(again, got) {
			t.Errorf("stating it twice gives\n%s", again)
		}
	}
}

func TestCodecsAreNamedForAllVariantsOrNone(t *testing.T) {
	t.Parallel()
	const master = `#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",URI="eac3-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_2",URI="audio-1.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",URI="subtitles-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=5,RESOLUTION=1920x1080,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=6,RESOLUTION=1920x1080,AUDIO="group_surround",SUBTITLES="subtitles"
main.m3u8
`
	codecs := map[string][]string{
		"main.m3u8": {"avc1.640028"}, "fallback.m3u8": {"avc1.640020"},
		"audio-0.m3u8": {"mp4a.40.2"}, "audio-1.m3u8": {"mp4a.40.2"}, "eac3-0.m3u8": {"ec-3"},
	}
	want := strings.NewReplacer(
		`CODECS="avc1.64001f,mp4a.40.2"`, `CODECS="avc1.640020,mp4a.40.2"`,
		`1920x1080,AUDIO="group_audio"`, `1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="group_audio"`,
		`1920x1080,AUDIO="group_surround"`, `1920x1080,CODECS="avc1.640028,ec-3,mp4a.40.2",AUDIO="group_surround"`,
	).Replace(master)
	named := withCodecs([]byte(master), codecs)
	if string(named) != want {
		t.Fatalf("got\n%s\nwant\n%s", named, want)
	}
	if again := withCodecs(named, codecs); string(again) != want {
		t.Errorf("naming them twice gives\n%s", again)
	}
	// Players still get the sound they ask for.
	if stereo := string(masterWith(named, StereoSound)); strings.Contains(stereo, "ec-3") || strings.Count(stereo, `CODECS="avc1.640028,mp4a.40.2"`) != 1 {
		t.Errorf("stereo:\n%s", stereo)
	}
	if surround := string(masterWith(named, SurroundOnly)); strings.Count(surround, `CODECS="avc1.640028,ec-3,mp4a.40.2"`) != 1 || strings.Contains(surround, "fallback") {
		t.Errorf("surround:\n%s", surround)
	}
	const alone = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5\nmain.m3u8\n"
	if got := string(withCodecs([]byte(alone), codecs)); got != strings.Replace(alone, "=5", `=5,CODECS="avc1.640028"`, 1) {
		t.Errorf("a picture without audio groups:\n%s", got)
	}
	for name := range codecs {
		known := codecs[name]
		delete(codecs, name)
		if got := withCodecs([]byte(master), codecs); string(got) != master {
			t.Errorf("without the codec of %s:\n%s", name, got)
		}
		codecs[name] = known
	}
}

func TestInitSegmentWithAnUnknownTrackNamesNoCodecs(t *testing.T) {
	t.Parallel()
	box := func(kind string, payload ...byte) []byte {
		//nolint:gosec // A few bytes.
		return append(append(binary.BigEndian.AppendUint32(nil, uint32(8+len(payload))), kind...), payload...)
	}
	picture := box("trak", append(box("tkhd"), box("avcC", 1, 0x64, 0, 0x28)...)...)
	if tracks, err := readInitTracks(box("moov", picture...)); err != nil || len(tracks.codecs) != 1 || tracks.codecs[0] != "avc1.640028" {
		t.Errorf("got %q, %v", tracks.codecs, err)
	}
	unknown := box("trak", append(box("tkhd"), box("dOps", 0)...)...)
	if tracks, err := readInitTracks(box("moov", append(picture, unknown...)...)); err != nil || len(tracks.codecs) != 0 {
		t.Errorf("got %q for a picture with unknown sound, %v", tracks.codecs, err)
	}
}

// singleFrameSource writes a noisy clip of 30 seconds whose picture is copied
// and has keyframes one frame apart, where FFmpeg makes segments of one frame.
func singleFrameSource(t *testing.T, name, encoder string) string {
	t.Helper()
	needTools(t)
	path := filepath.Join(t.TempDir(), name)
	args := []string{
		"-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25,noise=alls=20:allf=t", "-f", "lavfi", "-i", "sine=frequency=440",
		"-map", "0:v", "-map", "1:a", "-t", "30", "-c:v", encoder, "-preset", "ultrafast", "-b:v", "700k", "-pix_fmt", "yuv420p",
		"-force_key_frames", "0,10,10.04,10.08,20,20.04", "-g", "1000", "-c:a", "aac", "-ac", "2",
	}
	if encoder == "libx265" {
		args = append(args, "-forced-idr", "1", "-x265-params", "log-level=error:scenecut=0:open-gop=0")
	} else {
		args = append(args, "-sc_threshold", "0")
	}
	if strings.HasSuffix(name, ".mp4") {
		args = append(args, "-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer+delay_moov")
	}
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	if output, err := exec.CommandContext(t.Context(), "ffmpeg", append(args, path)...).CombinedOutput(); err != nil {
		t.Fatalf("make %s: %v: %s", name, err, output)
	}
	return path
}

var variantLine = regexp.MustCompile(`(?m)^#EXT-X-STREAM-INF:BANDWIDTH=(\d+),AVERAGE-BANDWIDTH=(\d+),.*\n(main|fallback)\.m3u8$`)

// averageBitrate is what the segments of a media playlist in root take.
func averageBitrate(t *testing.T, root *os.Root, name string) float64 {
	t.Helper()
	files, seconds := playlistFiles(readText(t, filepath.Join(root.Name(), name+".m3u8")))
	var size int64
	for _, file := range files {
		info, err := root.Stat(file)
		if err != nil {
			t.Fatal(err)
		}
		if packageContentType(file) == "video/iso.segment" {
			size += info.Size()
		}
	}
	return float64(size) * 8 / seconds
}

// checkMaster expects a master playlist to name the same kinds of codecs for
// each variant of a package in dir, the average its files take with their
// sound, and a peak near it.
func checkMaster(t *testing.T, dir, master, video string) {
	t.Helper()
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	variants := variantLine.FindAllStringSubmatch(master, -1)
	if len(variants) != 2 || variants[0][3] != "fallback" || variants[1][3] != "main" {
		t.Fatalf("want the small variant, then the original:\n%s", master)
	}
	var small float64
	for _, variant := range variants {
		tracks, err := readPlaylistInit(root, variant[3])
		if err != nil {
			t.Fatal(err)
		}
		if len(tracks.codecs) != 1 || !strings.HasPrefix(tracks.codecs[0], video+".") ||
			!strings.Contains(variant[0], `CODECS="`+tracks.codecs[0]+`,mp4a.40.2"`) {
			t.Errorf("%s has %q: %s", variant[3], tracks.codecs, variant[0])
		}
		peak, peakErr := strconv.ParseFloat(variant[1], 64)
		average, averageErr := strconv.ParseFloat(variant[2], 64)
		if err = errors.Join(peakErr, averageErr); err != nil {
			t.Fatal(err)
		}
		// Rounded up, for the picture and its sound.
		takes := max(averageBitrate(t, root, variant[3])+averageBitrate(t, root, "audio-0"), small)
		if average < takes || average > takes+3 || peak < average || peak > 2.5*average {
			t.Errorf("%s takes %.0f bit/s on average, but the master playlist states %.0f, and %.0f at its peak", variant[3], takes, average, peak)
		}
		small = average
	}
}

// singleFrames is how many segments of one frame the picture in dir has.
func singleFrames(t *testing.T, dir string) int {
	t.Helper()
	return strings.Count(readText(t, filepath.Join(dir, "main.m3u8")), "#EXTINF:0.04")
}

func TestPackagedVariantsNameCodecsAndPeaks(t *testing.T) {
	t.Parallel()
	dir, out, _, _ := packageLocal(t.Context(), t, singleFrameSource(t, "film.mkv", "libx264"))
	if singleFrames(t, dir) == 0 {
		t.Fatal("the picture has no segment of one frame")
	}
	checkMaster(t, dir, readText(t, filepath.Join(dir, "master.m3u8")), "avc1")

	// While it is made, whatever FFmpeg has written of its own.
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	publisher := &livePublisher{out: &out, sourceBytes: 3_000_000, fallback: &model.VideoInfo{Width: 320, Height: 180}}
	for ready, want := range map[bool]int{false: 1, true: 2} {
		master, err := publisher.masterSoFar(root, ready)
		if err != nil || strings.Count(string(master), `CODECS="avc1.`) != want || strings.Count(string(master), "#EXT-X-STREAM-INF:") != want {
			t.Errorf("%d variants while packaging: %v\n%s", want, err, master)
		}
	}
}

func TestConversionOfAnHEVCSourceNamesCodecsAndPeaks(t *testing.T) {
	t.Parallel()
	source := singleFrameSource(t, "film.mkv", "libx265")
	probe, err := probeSource(t.Context(), sourceInput(source, true))
	if err != nil {
		t.Fatal(err)
	}
	f := &Service{}
	dir := filepath.Join(t.TempDir(), "package")
	var out sqlcgen.FinishPackagedVideoParams
	plan, err := f.encodeHEVC(t.Context(), dir, source, probe, 0, &out, nil)
	if err != nil || plan.main != nil {
		t.Fatalf("the picture was not copied: %+v, %v", plan.main, err)
	}
	if singleFrames(t, dir) == 0 {
		t.Fatal("the picture has no segment of one frame")
	}
	checkMaster(t, dir, readText(t, filepath.Join(dir, "master.m3u8")), "hvc1")
}

// Batches of a fragmented upload are measured together: the checkpoint's
// master playlist must be right after each one.
func TestFragmentBatchesNameCodecsAndPeaks(t *testing.T) {
	t.Parallel()
	source := singleFrameSource(t, "film.mp4", "libx264")
	data, err := os.ReadFile(source) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	var fragments []int
	for rest := data; len(rest) != 0; {
		kind, next, boxErr := nextFragmentBox(rest)
		if boxErr != nil {
			t.Fatal(boxErr)
		}
		if kind == "moof" {
			fragments = append(fragments, len(data)-len(rest))
		}
		rest = next
	}
	storage := newMemoryStorage()
	service := &Service{Storage: storage, FragmentScratch: t.TempDir()}
	id := uuid.New()
	checkpoint := fragmentCheckpoint{HeadSeconds: 60}
	// The single frames end the first batch and begin the second.
	bounds := []int{fragments[0], fragments[2], len(data)}
	for i := range len(bounds) - 1 {
		batch := func() io.Reader {
			return io.MultiReader(bytes.NewReader(data[:fragments[0]]), bytes.NewReader(data[bounds[i]:bounds[i+1]]))
		}
		if _, err = service.packageFragments(t.Context(), id, int64(bounds[i]), batch, &checkpoint); err != nil {
			t.Fatalf("batch %d: %v", i, err)
		}
		dir := t.TempDir()
		for name, playlist := range checkpoint.Media {
			if err = os.WriteFile(filepath.Join(dir, name), []byte(playlist.render(true)), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		objects, listErr := storage.List(t.Context(), fragmentPrefix(id))
		if listErr != nil {
			t.Fatal(listErr)
		}
		for key := range objects {
			if err = os.WriteFile(filepath.Join(dir, filepath.Base(key)), []byte(storage.text(key)), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		if singleFrames(t, dir) == 0 {
			t.Fatal("the picture has no segment of one frame")
		}
		checkMaster(t, dir, checkpoint.Master, "avc1")
		// Exactly what the stored files have.
		described, describeErr := describeMaster(t.Context(), []byte(checkpoint.Master), dirOpener(dir), func(name string) (int64, error) {
			info, statErr := os.Stat(filepath.Join(dir, name))
			if statErr != nil {
				return 0, statErr
			}
			return info.Size(), nil
		})
		if describeErr != nil || string(described) != checkpoint.Master {
			t.Errorf("after batch %d: %v\n%s\nwant\n%s", i, describeErr, checkpoint.Master, described)
		}
	}
	// An upload begun before sizes were kept is measured from what is known.
	main := checkpoint.Media["main.m3u8"]
	main.Sizes = main.Sizes[len(main.Sizes)-1:]
	if rates := main.bitrates(); rates.average <= 0 || rates.peak < rates.average {
		t.Errorf("bit rates of an older checkpoint are %+v", rates)
	}
}

// withoutAverages is the master playlist as Quay first corrected it.
func withoutAverages(master string) string {
	return regexp.MustCompile(",AVERAGE-BANDWIDTH=[0-9]+").ReplaceAllString(master, "")
}

// oldMaster is the master playlist as FFmpeg 5.1 left it: no averages, no
// codecs for the copied picture, and the bandwidth of a single frame.
func oldMaster(master string) string {
	lines := strings.Split(master, "\n")
	for i := 1; i < len(lines); i++ {
		if lines[i] == "main.m3u8" {
			lines[i-1] = setStreamBandwidth(streamCodecs.ReplaceAllString(lines[i-1], ""), bitrates{peak: 74_000_000})
		}
	}
	return withoutAverages(strings.Join(lines, "\n"))
}

// storeOldPackage makes a ready video whose package has the master playlist
// Quay stored for it before, and returns the right one.
func storeOldPackage(t *testing.T, f *liveFixture, dir string, out sqlcgen.FinishPackagedVideoParams) (sqlcgen.Video, string) {
	t.Helper()
	video := f.create(t, "film.mkv", []byte{1})
	q := f.db.Queries()
	if _, err := q.QueueCompletedUpload(f.ctx, video.ID); err != nil {
		t.Fatal(err)
	}
	attempt := uuid.New()
	if _, err := q.ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix := videoPrefix(video.ID) + "/" + attempt.String()
	out.ID, out.PackagingID, out.S3Prefix, out.PackageBytes = video.ID, &attempt, &prefix, 0
	files, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	master := readText(t, filepath.Join(dir, "master.m3u8"))
	checkMaster(t, dir, master, "avc1")
	for _, file := range files {
		text := readText(t, filepath.Join(dir, file.Name()))
		if file.Name() == "master.m3u8" {
			text = oldMaster(master)
		}
		if err = f.storage.Put(f.ctx, prefix+"/"+file.Name(), strings.NewReader(text), int64(len(text)), ""); err != nil {
			t.Fatal(err)
		}
		out.PackageBytes += int64(len(text))
	}
	if _, err = q.FinishPackagedVideo(f.ctx, out); err != nil {
		t.Fatal(err)
	}
	return f.video(t, video.ID), master
}

// TestExistingMastersAreCorrected plays films packaged before, from S3 and
// from the archive. Those with an added small rendition, whose master playlist
// is in the database, are in TestBackfillKeepsAnIssuedPlaybackURL.
func TestExistingMastersAreCorrected(t *testing.T) {
	t.Parallel()
	dir, out, _, _ := packageLocal(t.Context(), t, singleFrameSource(t, "film.mkv", "libx264"))
	for _, evicted := range []bool{false, true} {
		t.Run(fmt.Sprintf("evicted=%t", evicted), func(t *testing.T) {
			t.Parallel()
			f := newLiveFixture(t)
			archive := &backfillArchive{files: make(map[string][]byte)}
			f.service.Archive = archive
			video, want := storeOldPackage(t, f, dir, out)
			if evicted {
				if _, worked, err := f.service.archiveNext(f.ctx, nil, f.logger); err != nil || !worked {
					t.Fatalf("archive: %t, %v", worked, err)
				}
				candidate, err := f.db.Queries().FindEvictionCandidate(f.ctx, sqlcgen.FindEvictionCandidateParams{PlayedBefore: time.Now().Add(time.Hour)})
				if err != nil {
					t.Fatal(err)
				}
				if done, evictErr := f.service.evict(f.ctx, candidate); evictErr != nil || !done {
					t.Fatalf("evict: %t, %v", done, evictErr)
				}
				f.service.cleanMedia(f.ctx, f.logger)
			}
			objects := len(f.storage.objects)
			playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
			if err != nil {
				t.Fatal(err)
			}
			if got := f.streamText(t, playback, "master.m3u8"); got != oldMaster(want) {
				t.Fatalf("the package's own master playlist is\n%s", got)
			}

			// A URL issued before keeps playing.
			if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || !worked {
				t.Fatalf("correct: %t, %v", worked, workErr)
			}
			reads := archive.reads.Load()
			if got := f.streamText(t, playback, "master.m3u8"); got != want {
				t.Fatalf("got\n%s\nwant\n%s", got, want)
			}
			if archive.reads.Load() != reads {
				t.Error("the corrected master playlist is read from the archive")
			}
			if len(f.storage.objects) != objects {
				t.Error("the package changed")
			}
			if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || worked {
				t.Fatalf("checked again: %t, %v", worked, workErr)
			}

			// A package made again has a master playlist of its own.
			next := *video.S3Prefix + "-next"
			if err = f.storage.Put(f.ctx, next+"/master.m3u8", strings.NewReader("#EXTM3U\n"), 8, ""); err != nil {
				t.Fatal(err)
			}
			if err = f.service.swapPackage(f.ctx, video, next, 1, out, nil, nil, nil); err != nil {
				t.Fatal(err)
			}
			// What was measured of the old one meanwhile comes too late.
			if err = f.db.Queries().PublishMaster(f.ctx, sqlcgen.PublishMasterParams{
				VideoID: video.ID, PackagePrefix: *video.S3Prefix, MasterPlaylist: []byte("late"), Replace: true,
			}); err != nil {
				t.Fatal(err)
			}
			if playback, err = f.service.Playback(f.ctx, video.ID, f.profile, f.token); err != nil {
				t.Fatal(err)
			}
			if got := f.streamText(t, playback, "master.m3u8"); got != "#EXTM3U\n" {
				t.Fatalf("the new package plays with\n%s", got)
			}
			// It has no variant to state anything of, so it is checked just once.
			for _, want := range []bool{true, false} {
				if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || worked != want {
					t.Fatalf("checked %t, want %t: %v", worked, want, workErr)
				}
			}
		})
	}
}

// TestMastersWithoutAnAverageAreCheckedAgain has films whose master playlist
// was corrected before Quay stated the average, or by a server that does not
// state it yet during the rollout.
func TestMastersWithoutAnAverageAreCheckedAgain(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, singleFrameSource(t, "film.mkv", "libx264"))
	video, want := storeOldPackage(t, f, dir, out)
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	exec := func(sql string, args ...any) {
		t.Helper()
		if _, execErr := f.db.Pool().Exec(f.ctx, sql, args...); execErr != nil {
			t.Fatal(execErr)
		}
	}
	plays := func(want string) {
		t.Helper()
		if got := f.streamText(t, playback, "master.m3u8"); got != want {
			t.Fatalf("it plays with\n%s\nwant\n%s", got, want)
		}
	}
	check := func(want, fails bool) {
		t.Helper()
		if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); worked != want || (workErr != nil) != fails {
			t.Fatalf("checked %t, want %t: %v", worked, want, workErr)
		}
	}
	before := withoutAverages(want)
	exec("INSERT INTO video_masters (video_id, package_prefix, master_playlist) VALUES ($1, $2, $3)", video.ID, *video.S3Prefix, []byte(before))
	plays(before)

	// While its files can't be read, it keeps what it has, and waits.
	init := *video.S3Prefix + "/init-main.mp4"
	content := f.storage.text(init)
	if err = f.storage.Remove(f.ctx, init, false); err != nil {
		t.Fatal(err)
	}
	check(true, true)
	plays(before)
	check(false, false)
	if err = f.storage.Put(f.ctx, init, strings.NewReader(content), int64(len(content)), ""); err != nil {
		t.Fatal(err)
	}
	exec("UPDATE video_masters SET retry_at = now()")
	check(true, false)
	plays(want)
	check(false, false)

	// An older server adds the small rendition while this one checks the film.
	added := before + "# added\n"
	exec("UPDATE video_masters SET master_playlist = $1, retry_at = NULL", []byte(added))
	if err = f.db.Queries().PublishMaster(f.ctx, sqlcgen.PublishMasterParams{
		VideoID: video.ID, PackagePrefix: *video.S3Prefix, MasterPlaylist: []byte(want), Previous: []byte(before),
	}); err != nil {
		t.Fatal(err)
	}
	plays(added)
	check(true, false)
	plays(want)

	// The playlist of a replaced package is not for the new one.
	exec("UPDATE video_masters SET master_playlist = $1, package_prefix = 'videos/before'", []byte(before))
	if err = f.storage.Remove(f.ctx, init, false); err != nil {
		t.Fatal(err)
	}
	check(true, true)
	plays(oldMaster(want))
}

func TestUnreadablePackageKeepsItsMaster(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	dir, out, _, _ := packageLocal(t.Context(), t, singleFrameSource(t, "film.mkv", "libx264"))
	video, want := storeOldPackage(t, f, dir, out)
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	init := *video.S3Prefix + "/init-main.mp4"
	content := f.storage.text(init)
	if err = f.storage.Remove(f.ctx, init, false); err != nil {
		t.Fatal(err)
	}
	if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr == nil || !worked {
		t.Fatalf("corrected without an init segment: %t, %v", worked, workErr)
	}
	if got := f.streamText(t, playback, "master.m3u8"); got != oldMaster(want) {
		t.Errorf("an unreadable package plays with\n%s", got)
	}
	if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || worked {
		t.Fatalf("tried again at once: %t, %v", worked, workErr)
	}

	// One with a codec Quay cannot name gets the right bandwidth all the same.
	broken := strings.Replace(content, "avcC", "xxxx", 1)
	if err = f.storage.Put(f.ctx, init, strings.NewReader(broken), int64(len(broken)), ""); err != nil {
		t.Fatal(err)
	}
	if _, err = f.db.Pool().Exec(f.ctx, "UPDATE video_masters SET retry_at = now()"); err != nil {
		t.Fatal(err)
	}
	// It waits for the videos not tried yet, however old they are.
	var untried uuid.UUID
	if err = f.db.Pool().QueryRow(f.ctx, `WITH title AS (
			INSERT INTO titles (kind, tmdb_id, original_title, original_language, genres)
			VALUES ('movie', 987654, 'Older', 'en', '[]') RETURNING id)
		INSERT INTO videos (title_id, state, size_bytes, package_bytes, file_name, s3_prefix, created_at)
		SELECT id, 'ready', 1, 1, 'older.mkv', 'videos/older', now() - interval '1 day' FROM title RETURNING id`).Scan(&untried); err != nil {
		t.Fatal(err)
	}
	if job, jobErr := f.db.Queries().FindMasterJob(f.ctx); jobErr != nil || job.Video.ID != untried {
		t.Fatalf("the next video is %s, want %s: %v", job.Video.ID, untried, jobErr)
	}
	if _, err = f.db.Pool().Exec(f.ctx, "DELETE FROM videos WHERE id = $1", untried); err != nil {
		t.Fatal(err)
	}
	if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || !worked {
		t.Fatalf("correct: %t, %v", worked, workErr)
	}
	got := variantLine.FindAllStringSubmatch(f.streamText(t, playback, "master.m3u8"), -1)
	if len(got) != 2 || strings.Contains(got[1][0], "CODECS") {
		t.Fatalf("got %q", got)
	}
	if bandwidth, parseErr := strconv.ParseFloat(got[1][1], 64); parseErr != nil || bandwidth > 10_000_000 {
		t.Errorf("bandwidth %v, %v", got[1][1], parseErr)
	}
}

func TestAACCodec(t *testing.T) {
	t.Parallel()
	for want, config := range map[string][]byte{
		"mp4a.40.2":  {0x12, 0x10},
		"mp4a.40.5":  {0x2b, 0x92},
		"mp4a.40.42": {0xf9, 0x46}, // xHE-AAC, in the longer form
	} {
		esds := make([]byte, 35, 37)
		esds[30] = 5
		if got := aacCodec(append(esds, config...)); got != want {
			t.Errorf("%x is %s, want %s", config, got, want)
		}
	}
}
