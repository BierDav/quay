package media

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// testTrack is an audio track of a test source.
type testTrack struct {
	// codec is the FFmpeg encoder, or "atmos" for a real Dolby Atmos track, repeated.
	codec, layout, language string
}

// soundSource writes a short clip with tracks, the second one the default if there are several.
func soundSource(t *testing.T, name string, seconds int, tracks ...testTrack) string {
	t.Helper()
	needTools(t)
	dir := t.TempDir()
	args := []string{
		"-v", "error", "-strict", "-2", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25,noise=alls=20:allf=t",
	}
	var output []string
	for i, track := range tracks {
		stream := ":a:" + strconv.Itoa(i)
		output = append(output, "-map", strconv.Itoa(i+1)+":a", "-metadata:s"+stream, "language="+track.language, "-disposition"+stream, "0")
		if track.codec == "atmos" {
			frames, err := os.ReadFile("testdata/atmos.eac3")
			if err != nil {
				t.Fatal(err)
			}
			path := filepath.Join(dir, "atmos.eac3")
			// Four frames of 32 ms.
			//nolint:gosec // Test-owned path.
			if err = os.WriteFile(path, bytes.Repeat(frames, seconds*1000/128+1), 0o600); err != nil {
				t.Fatal(err)
			}
			args = append(args, "-f", "eac3", "-i", path)
			output = append(output, "-c"+stream, "copy")
			continue
		}
		args = append(args, "-f", "lavfi", "-i", "sine=frequency="+strconv.Itoa(300+100*i)+":sample_rate=48000,aformat=channel_layouts="+track.layout)
		output = append(output, "-c"+stream, track.codec)
	}
	if len(tracks) > 1 {
		output = append(output, "-disposition:a:1", "default")
	}
	path := filepath.Join(dir, name)
	args = append(args, "-map", "0:v", "-t", strconv.Itoa(seconds), "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "500k", "-g", "50", "-sc_threshold", "0")
	args = append(append(args, output...), "-strict", "-2")
	if strings.HasSuffix(name, ".mp4") {
		args = append(args, "-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer+delay_moov")
	}
	//nolint:gosec // Fixed synthetic fixture and test-owned paths.
	if text, err := exec.CommandContext(t.Context(), "ffmpeg", append(args, path)...).CombinedOutput(); err != nil {
		t.Fatalf("make %s: %v: %s", name, err, text)
	}
	return path
}

// soundOf returns the frames of an audio track as they are stored.
func soundOf(t *testing.T, path string, track int) []byte {
	t.Helper()
	//nolint:gosec // Test-owned path.
	data, err := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-i", path, "-map", "0:a:"+strconv.Itoa(track),
		"-c", "copy", "-f", "data", "pipe:1").Output()
	if err != nil {
		t.Fatalf("read the sound of %s: %v", path, err)
	}
	return data
}

type audioProbe struct {
	Codec    string `json:"codec_name"`
	Channels int
	Profile  string
}

func probeSound(t *testing.T, path string) audioProbe {
	t.Helper()
	//nolint:gosec // Test-owned path.
	data, err := exec.CommandContext(t.Context(), "ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
		"stream=codec_name,channels,profile", "-of", "json", path).Output()
	if err != nil {
		t.Fatalf("ffprobe %s: %v", path, err)
	}
	var probe struct{ Streams []audioProbe }
	if err := json.Unmarshal(data, &probe); err != nil || len(probe.Streams) != 1 {
		t.Fatalf("ffprobe %s: %v %+v", path, err, probe)
	}
	return probe.Streams[0]
}

func trackOf(group, codec, language string, channels int, isDefault, atmos bool) model.Track {
	return model.Track{Group: &group, Codec: codec, Language: language, Channels: &channels, Default: isDefault, Atmos: atmos}
}

func readText(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func TestPackageKeepsSurroundSound(t *testing.T) {
	t.Parallel()
	for _, test := range []struct {
		name  string
		track testTrack
		// want is the surround rendition: its codec and channels as recorded, and
		// the CHANNELS and CODECS of the master playlist. None for stereo sources.
		codec    string
		channels int
		signal   string
		codecs   string
		copied   bool
	}{
		{"AC-3", testTrack{"ac3", "5.1", "eng"}, "ac3", 6, "6", "ac-3", true},
		{"E-AC-3", testTrack{"eac3", "5.1", "eng"}, "eac3", 6, "6", "ec-3", true},
		{"Dolby Atmos", testTrack{"atmos", "", "eng"}, "eac3", 6, "16/JOC", "ec-3", true},
		{"DTS", testTrack{"dca", "5.1(side)", "eng"}, "eac3", 6, "6", "ec-3", false},
		{"TrueHD", testTrack{"truehd", "5.1", "eng"}, "eac3", 6, "6", "ec-3", false},
		{"AAC 5.1", testTrack{"aac", "5.1", "eng"}, "eac3", 6, "6", "ec-3", false},
		{"FLAC 7.1", testTrack{"flac", "7.1", "eng"}, "eac3", 6, "6", "ec-3", false},
		{"quadraphonic", testTrack{"flac", "quad", "eng"}, "eac3", 4, "4", "ec-3", false},
		{"AAC stereo", testTrack{"aac", "stereo", "eng"}, "", 0, "", "", false},
		{"AC-3 stereo", testTrack{"ac3", "stereo", "eng"}, "", 0, "", "", false},
	} {
		t.Run(test.name, func(t *testing.T) {
			t.Parallel()
			source := soundSource(t, "film.mkv", 7, test.track)
			dir, out, _, _ := packageLocal(t.Context(), t, source)
			master := readText(t, filepath.Join(dir, "master.m3u8"))
			want := model.TrackList{trackOf("stereo", "aac", "eng", 2, true, false)}
			if test.codec != "" {
				want = append(want, trackOf("surround", test.codec, "eng", test.channels, true, test.track.codec == "atmos"))
			}
			if !reflect.DeepEqual(out.Audio, want) {
				t.Fatalf("recorded %+v, want %+v", out.Audio, want)
			}
			if stereo := probeSound(t, filepath.Join(dir, "audio-0.m3u8")); stereo.Codec != "aac" || stereo.Channels != 2 {
				t.Errorf("stereo rendition is %+v", stereo)
			}
			if test.codec == "" {
				if strings.Contains(master, "surround") {
					t.Errorf("a stereo source got a surround group:\n%s", master)
				}
				return
			}
			rendition := test.codec + "-0"
			playlist := filepath.Join(dir, rendition+".m3u8")
			if got := probeSound(t, playlist); got.Codec != test.codec || got.Channels != test.channels {
				t.Errorf("surround rendition is %+v", got)
			}
			if test.copied && !bytes.Equal(soundOf(t, source, 0), soundOf(t, playlist, 0)) {
				t.Error("the packaged sound is not the source's")
			}
			for _, line := range []string{
				`#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="eng",CHANNELS="2",URI="audio-0.m3u8"`,
				`#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",DEFAULT=YES,LANGUAGE="eng",CHANNELS="` + test.signal + `",URI="` + rendition + `.m3u8"`,
			} {
				if strings.Count(master, line+"\n") != 1 {
					t.Errorf("the master playlist lacks %s:\n%s", line, master)
				}
			}
			checkVariants(t, dir, master, test.codecs, rendition)
			root, err := os.OpenRoot(dir)
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = root.Close() }()
			init, err := readPlaylistInit(root, rendition)
			if err != nil || (init.complexity == 16) != out.Audio[1].Atmos {
				t.Errorf("the init segment gives an Atmos complexity of %d, %v", init.complexity, err)
			}
		})
	}
}

// checkVariants expects each video playlist with stereo, then with surround
// sound, and the bandwidth their files have.
func checkVariants(t *testing.T, dir, master, codec, rendition string) {
	t.Helper()
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	rates := func(name string) bitrates {
		value, rateErr := playlistBitrates(root, name+".m3u8")
		if rateErr != nil {
			t.Fatal(rateErr)
		}
		return value
	}
	var got []string
	lines := strings.Split(master, "\n")
	for i, line := range lines {
		if !strings.HasPrefix(line, "#EXT-X-STREAM-INF:") {
			continue
		}
		stem := strings.TrimSuffix(lines[i+1], ".m3u8")
		group, sound, audio := stereoGroupID, "mp4a.40.2", "audio-0"
		if strings.Contains(line, surroundGroupID) {
			group, sound, audio = surroundGroupID, codec, rendition
		}
		got = append(got, stem+" "+group)
		video, played := rates(stem), rates(audio)
		if small := rates("fallback"); stem == "main" { // always states more
			video = bitrates{peak: max(video.peak, small.peak+1), average: max(video.average, small.average+1)}
		}
		if !strings.Contains(line, fmt.Sprintf(":BANDWIDTH=%d,AVERAGE-BANDWIDTH=%d,", video.peak+played.peak, video.average+played.average)) ||
			!strings.Contains(line, `,CODECS="avc1.`) || !strings.Contains(line, ","+sound+`",AUDIO="`+group+`"`) {
			t.Errorf("unexpected variant of %s: %s", stem, line)
		}
	}
	want := []string{"fallback " + stereoGroupID, "fallback " + surroundGroupID, "main " + stereoGroupID, "main " + surroundGroupID}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("variants %v, want %v", got, want)
	}
}

func TestSurroundGroupHasEveryLanguage(t *testing.T) {
	t.Parallel()
	source := soundSource(t, "film.mkv", 7,
		testTrack{"ac3", "5.1", "eng"}, testTrack{"dca", "5.1(side)", "deu"}, testTrack{"aac", "stereo", "fra"}, testTrack{"atmos", "", "eng"})
	dir, out, _, _ := packageLocal(t.Context(), t, source)
	if want := (model.TrackList{
		trackOf("stereo", "aac", "eng", 2, false, false), trackOf("stereo", "aac", "deu", 2, true, false),
		trackOf("stereo", "aac", "fra", 2, false, false), trackOf("stereo", "aac", "eng", 2, false, false),
		trackOf("surround", "ac3", "eng", 6, false, false), trackOf("surround", "eac3", "deu", 6, true, false),
		trackOf("surround", "eac3", "eng", 6, false, true),
	}); !reflect.DeepEqual(out.Audio, want) {
		t.Errorf("recorded %+v, want %+v", out.Audio, want)
	}
	master := readText(t, filepath.Join(dir, "master.m3u8"))
	var surround []string
	for line := range strings.SplitSeq(master, "\n") {
		if strings.Contains(line, `GROUP-ID="group_surround"`) {
			surround = append(surround, strings.TrimPrefix(line, `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",`))
		}
	}
	if want := []string{
		`NAME="audio_1",DEFAULT=NO,LANGUAGE="eng",CHANNELS="6",URI="ac3-0.m3u8"`,
		`NAME="audio_2",DEFAULT=YES,LANGUAGE="deu",CHANNELS="6",URI="eac3-1.m3u8"`,
		`NAME="audio_3",DEFAULT=NO,LANGUAGE="fra",CHANNELS="2",URI="audio-2.m3u8"`,
		`NAME="audio_4",DEFAULT=NO,LANGUAGE="eng",CHANNELS="16/JOC",URI="eac3-3.m3u8"`,
	}; !reflect.DeepEqual(surround, want) {
		t.Errorf("surround group %s\nwant %s", strings.Join(surround, "\n"), strings.Join(want, "\n"))
	}
	if !strings.Contains(master, `,ac-3,ec-3,mp4a.40.2",AUDIO="group_surround"`) {
		t.Errorf("the surround variants do not name every codec:\n%s", master)
	}

	// Players that do not ask for surround sound see a package like any other.
	stereo, err := MasterFor(strings.NewReader(master), StereoSound, false)
	if err != nil {
		t.Fatal(err)
	}
	if text := string(stereo); strings.Contains(text, "surround") || strings.Contains(text, "ac3") || strings.Contains(text, "ec-3") ||
		strings.Count(text, "#EXT-X-STREAM-INF:") != 2 || strings.Count(text, "TYPE=AUDIO") != 4 || !hasBothVideoPlaylists(stereo) {
		t.Errorf("stereo master:\n%s", text)
	}
	if all, readErr := MasterFor(strings.NewReader(master), SurroundSound, false); readErr != nil || string(all) != master {
		t.Errorf("surround master: %v\n%s", readErr, all)
	}
	only, err := MasterFor(strings.NewReader(master), SurroundOnly, false)
	if err != nil {
		t.Fatal(err)
	}
	if text := string(only); strings.Contains(text, stereoGroupID) || strings.Count(text, "#EXT-X-STREAM-INF:") != 2 ||
		strings.Count(text, "TYPE=AUDIO") != 4 || strings.Count(text, `URI="audio-`) != 1 || !hasBothVideoPlaylists(only) {
		t.Errorf("master with surround sound only:\n%s", text)
	}
	if again, readErr := MasterFor(bytes.NewReader(stereo), SurroundOnly, false); readErr != nil || !bytes.Equal(again, stereo) {
		t.Errorf("a package without surround sound lost its stereo tracks: %v\n%s", readErr, again)
	}
	failover, err := MasterFor(strings.NewReader(master), SurroundSound, true)
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range []string{
		`GROUP-ID="group_audio_retry",NAME="audio_1",DEFAULT=NO,LANGUAGE="eng",CHANNELS="2",URI="audio-0.m3u8?retry=1"`,
		`GROUP-ID="group_surround_retry",NAME="audio_4",DEFAULT=NO,LANGUAGE="eng",CHANNELS="16/JOC",URI="eac3-3.m3u8?retry=1"`,
	} {
		if strings.Count(string(failover), line+"\n") != 1 {
			t.Errorf("the master for failing over lacks %s:\n%s", line, failover)
		}
	}
	if strings.Count(string(failover), "\nfallback.m3u8?retry=1\n") != 2 || strings.Count(string(failover), "\nmain.m3u8\n") != 2 ||
		strings.Count(string(failover), `AUDIO="group_surround_retry"`+"\n") != 1 {
		t.Errorf("master for failing over:\n%s", failover)
	}
}

func TestBrowserWithOneDolbyDecoder(t *testing.T) {
	t.Parallel()
	for _, name := range []string{"ac3", "eac3"} {
		master := []byte(`#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",URI="` + name + `-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=200,AUDIO="group_audio"
main.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=600,AUDIO="group_surround"
main.m3u8
`)
		for _, decoder := range []Sound{AC3Sound, EAC3Sound} {
			want := StereoSound
			if string(decoder) == name {
				want = SurroundOnly
			}
			if got := masterWith(master, decoder); !bytes.Equal(got, masterWith(master, want)) {
				t.Errorf("decoder %s with %s got %s", decoder, name, got)
			}
		}
	}
}

func TestLivePackageKeepsSurroundSound(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	// Long enough for the search for black bars to end before the upload does.
	data, err := os.ReadFile(soundSource(t, "film.mkv", 100, testTrack{"ac3", "5.1", "eng"}, testTrack{"atmos", "", "deu"}, testTrack{"aac", "stereo", "fra"}))
	if err != nil {
		t.Fatal(err)
	}
	video := f.create(t, "film.mkv", data)
	chunk := f.service.chunkSize()
	most := int64(len(data)) * 9 / 10 / chunk * chunk
	f.send(t, video, data, 0, most, 0)
	workerCtx, stop := context.WithCancel(f.ctx)
	worker := make(chan struct{})
	go func() { defer close(worker); f.service.runPackaging(workerCtx, f.scratch, f.logger) }()
	defer func() { stop(); <-worker }()

	var prefix string
	f.waitFor(t, "both renditions play", func() bool {
		if early := f.video(t, video.ID); early.PackagingID != nil {
			prefix = videoPrefix(video.ID) + "/" + early.PackagingID.String()
		}
		return hasBothVideoPlaylists([]byte(f.storage.text(prefix + "/master.m3u8")))
	})
	if f.video(t, video.ID).State != model.VideoStateUploading {
		t.Fatal("the upload ended before the package played")
	}
	const atmos = `GROUP-ID="group_surround",NAME="audio_2",DEFAULT=YES,LANGUAGE="deu",CHANNELS="16/JOC",URI="eac3-1.m3u8"`
	live := f.storage.text(prefix + "/master.m3u8")
	if !strings.Contains(live, atmos) || strings.Count(live, `,ac-3,ec-3,mp4a.40.2",AUDIO="group_surround"`) != 2 {
		t.Fatalf("live master:\n%s", live)
	}
	liveInit := f.storage.text(prefix + "/init-eac3-1.mp4")
	if init, initErr := readInitTracks([]byte(liveInit)); initErr != nil || init.complexity != 16 {
		t.Fatalf("the live init segment gives an Atmos complexity of %d, %v", init.complexity, initErr)
	}
	for _, name := range masterPlaylists(live) {
		files, _ := playlistFiles(f.storage.text(prefix + "/" + name))
		for _, file := range files {
			if !f.storage.has(prefix + "/" + file) {
				t.Errorf("%s names %s before it is stored", name, file)
			}
		}
	}

	f.send(t, video, data, most, int64(len(data)), 0)
	f.waitFor(t, "the video is ready", func() bool { return f.video(t, video.ID).State == model.VideoStateReady })
	ready := f.video(t, video.ID)
	if want := (model.TrackList{
		trackOf("stereo", "aac", "eng", 2, false, false), trackOf("stereo", "aac", "deu", 2, true, false), trackOf("stereo", "aac", "fra", 2, false, false),
		trackOf("surround", "ac3", "eng", 6, false, false), trackOf("surround", "eac3", "deu", 6, true, true),
	}); !reflect.DeepEqual(ready.Audio, want) {
		t.Errorf("recorded %+v, want %+v", ready.Audio, want)
	}
	if final := f.storage.text(prefix + "/master.m3u8"); !strings.Contains(final, atmos) || strings.Count(final, "#EXT-X-STREAM-INF:") != 4 {
		t.Errorf("final master:\n%s", final)
	}
	if f.storage.text(prefix+"/init-eac3-1.mp4") != liveInit {
		t.Error("the init segment changed after players could have read it")
	}
	if playlist := f.storage.text(prefix + "/eac3-1.m3u8"); !strings.Contains(playlist, "#EXT-X-PLAYLIST-TYPE:VOD") {
		t.Errorf("the finished playlist is not VOD:\n%s", playlist)
	}
}

func TestFragmentUploadKeepsSurroundSound(t *testing.T) {
	t.Parallel()
	const seconds = 72
	f := newLiveFixture(t)
	f.service.FragmentScratch = t.TempDir()
	source := soundSource(t, "film.mp4", seconds, testTrack{"ac3", "5.1", "eng"}, testTrack{"atmos", "", "deu"}, testTrack{"aac", "5.1", "fra"})
	data, err := os.ReadFile(source) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	var starts []int
	for rest := data; len(rest) != 0; {
		kind, next, boxErr := nextFragmentBox(rest)
		if boxErr != nil {
			t.Fatal(boxErr)
		}
		if kind == "moof" {
			starts = append(starts, len(data)-len(rest))
		}
		rest = next
	}
	// Batches of eight two-second fragments, after the init segment.
	bounds := []int{0, starts[0]}
	for i := 8; i < len(starts); i += 8 {
		bounds = append(bounds, starts[i])
	}
	bounds = append(bounds, len(data))
	video, err := f.service.Create(f.ctx, UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "film.mp4", Size: int64(len(data)), Fragmented: true})
	if err != nil {
		t.Fatal(err)
	}
	for i := range len(bounds) - 1 {
		if _, err = f.service.Append(f.ctx, video.ID, f.profile, int64(bounds[i]), int64(bounds[i+1]-bounds[i]), bytes.NewReader(data[bounds[i]:bounds[i+1]])); err != nil {
			t.Fatalf("batch %d: %v", i, err)
		}
	}
	f.makeFallback(t)
	ready := f.video(t, video.ID)
	if want := (model.TrackList{
		trackOf("stereo", "aac", "eng", 2, false, false), trackOf("stereo", "aac", "deu", 2, true, false), trackOf("stereo", "aac", "fra", 2, false, false),
		trackOf("surround", "ac3", "eng", 6, false, false), trackOf("surround", "eac3", "deu", 6, true, true), trackOf("surround", "eac3", "fra", 6, false, false),
	}); ready.State != model.VideoStateReady || !reflect.DeepEqual(ready.Audio, want) {
		t.Fatalf("%s with %+v, want %+v", ready.State, ready.Audio, want)
	}
	dir := t.TempDir()
	objects, err := f.storage.List(f.ctx, *ready.S3Prefix)
	if err != nil {
		t.Fatal(err)
	}
	for key := range objects {
		if err = os.WriteFile(filepath.Join(dir, filepath.Base(key)), []byte(f.storage.text(key)), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if ready.DurationSeconds == nil || math.Abs(*ready.DurationSeconds-seconds) > 0.1 {
		t.Errorf("the video lasts %v s, want %d", ready.DurationSeconds, seconds)
	}
	for name, copied := range map[string]int{
		"main": -1, "fallback": -1, "ac3-0": 0, "eac3-1": 1, "eac3-2": -1, "audio-0": -1, "audio-1": -1, "audio-2": -1,
	} {
		playlist := readText(t, filepath.Join(dir, name+".m3u8"))
		if strings.Contains(playlist, "#EXT-X-DISCONTINUITY") || strings.Count(playlist, "#EXT-X-MAP:") != 1 {
			t.Errorf("%s: compatible batches restarted the timeline:\n%s", name, playlist)
		}
		if copied >= 0 && !bytes.Equal(soundOf(t, source, copied), soundOf(t, filepath.Join(dir, name+".m3u8"), 0)) {
			t.Errorf("%s is not the source's sound", name)
		}
		// Each batch used to add 30 ms to the encoded tracks. Two frames of E-AC-3 are 64 ms.
		_, length := playlistFiles(playlist)
		if math.Abs(length-seconds) > 0.0645 {
			t.Errorf("%s lasts %.3f s, want %d", name, length, seconds)
		}
	}
	// The peak of each playlist can be in a different batch.
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	master := readText(t, filepath.Join(dir, "master.m3u8"))
	rates := map[string]bitrates{}
	for _, name := range masterPlaylists(master) {
		if rates[name], err = playlistBitrates(root, name); err != nil {
			t.Fatal(err)
		}
	}
	if want := withBandwidths([]byte(master), rates); string(want) != master {
		t.Errorf("bandwidth across batches:\n%s\nwant\n%s", master, want)
	}
	init, err := readInitTracks([]byte(readText(t, filepath.Join(dir, firstFile(t, dir, "eac3-1")))))
	if err != nil || init.complexity != 16 {
		t.Errorf("the init segment gives an Atmos complexity of %d, %v", init.complexity, err)
	}
}

func playlistBitrates(root *os.Root, name string) (bitrates, error) {
	file, err := root.Open(name)
	if err != nil {
		return bitrates{}, err
	}
	defer func() { _ = file.Close() }()
	return measureBitrates(file, name, fileSizes(root))
}

func firstFile(t *testing.T, dir, rendition string) string {
	t.Helper()
	files, _ := playlistFiles(readText(t, filepath.Join(dir, rendition+".m3u8")))
	if len(files) == 0 {
		t.Fatalf("%s is empty", rendition)
	}
	return files[0]
}

// Checkpoints written before surround sound was kept have published a master
// playlist without it, so the rest of the upload goes on without it.
func TestFragmentUploadBegunWithStereoStaysStereo(t *testing.T) {
	t.Parallel()
	source := soundSource(t, "film.mp4", 8, testTrack{"ac3", "5.1", "eng"})
	data, err := os.ReadFile(source) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	input := func() io.Reader { return bytes.NewReader(data) }
	probe, err := probeMedia(t.Context(), fragmentedInput, input())
	if err != nil {
		t.Fatal(err)
	}
	if plan := planAudio(probe, false); plan.hasSurround() || len(plan) != 1 {
		t.Fatalf("plan %+v", plan)
	}
	service := &Service{Storage: newMemoryStorage(), FragmentScratch: t.TempDir()}
	// As a server from before surround sound left it.
	checkpoint := fragmentCheckpoint{HeadSeconds: 60}
	if _, err = service.packageFragments(t.Context(), uuid.New(), 1, input, &checkpoint); err != nil {
		t.Fatal(err)
	}
	if !checkpoint.Audio.hasSurround() || len(checkpoint.Media) != 4 {
		t.Fatalf("new checkpoint %+v", checkpoint.Audio)
	}
	checkpoint.Audio = nil
	checkpoint.Master = string(masterWith([]byte(checkpoint.Master), StereoSound))
	delete(checkpoint.Media, "ac3-0.m3u8")
	out, err := service.packageFragments(t.Context(), uuid.New(), 2, input, &checkpoint)
	if err != nil || len(out.Audio) != 1 || len(checkpoint.Media) != 3 || checkpoint.Audio.hasSurround() {
		t.Fatalf("resumed with %+v and %d playlists: %v", out.Audio, len(checkpoint.Media), err)
	}
}

func TestTrimmingKeepsSurroundSound(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	source := soundSource(t, "film.mkv", 7, testTrack{"aac", "stereo", "eng"}, testTrack{"atmos", "", "deu"}, testTrack{"dca", "5.1(side)", "fra"})
	dir, out, _, _ := packageLocal(ctx, t, source)
	root := t.TempDir()
	prefix := "package"
	if err := os.Rename(dir, filepath.Join(root, prefix)); err != nil {
		t.Fatal(err)
	}
	service := &Service{Storage: dirStorage{root: root}}
	scratch := t.TempDir()
	joined := filepath.Join(scratch, "joined.mkv")
	video := sqlcgen.Video{S3Prefix: &prefix, Audio: out.Audio, Subtitles: out.Subtitles}
	if _, err := service.joinPackage(ctx, video, scratch, joined); err != nil {
		t.Fatal(err)
	}
	again, repackaged, _, _ := packageLocal(ctx, t, joined)
	if !reflect.DeepEqual(repackaged.Audio, out.Audio) {
		t.Errorf("tracks changed from %+v to %+v", out.Audio, repackaged.Audio)
	}
	for _, rendition := range []string{"eac3-1.m3u8", "eac3-2.m3u8"} {
		if !bytes.Equal(soundOf(t, filepath.Join(root, prefix, rendition), 0), soundOf(t, filepath.Join(again, rendition), 0)) {
			t.Errorf("%s changed", rendition)
		}
	}
}

// hdrSource writes a short 10-bit HEVC clip with the transfer function and AC-3 5.1.
func hdrSource(t *testing.T, transfer string) string {
	t.Helper()
	needTools(t)
	source := filepath.Join(t.TempDir(), "film.mkv")
	//nolint:gosec // Fixed synthetic fixture and a test-owned path.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25",
		"-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000,aformat=channel_layouts=5.1", "-t", "3",
		"-vf", "setparams=color_primaries=bt2020:color_trc="+transfer+":colorspace=bt2020nc",
		"-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=error", "-pix_fmt", "yuv420p10le", "-c:a", "ac3", source)
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("make the source: %v: %s", err, output)
	}
	return source
}

func TestPackageRecordsHDR(t *testing.T) {
	t.Parallel()
	for transfer, want := range map[string]string{"smpte2084": model.HDR10, "arib-std-b67": model.HDRHLG, "bt709": ""} {
		t.Run(transfer, func(t *testing.T) {
			t.Parallel()
			dir, out, _, _ := packageLocal(t.Context(), t, hdrSource(t, transfer))
			got := ""
			if out.Video.HDRFormat != nil {
				got = *out.Video.HDRFormat
			}
			if got != want || out.Video.HDR != (want != "") {
				t.Errorf("recorded %q, %v", got, out.Video.HDR)
			}
			// HDR has no smaller rendition, so its variants are the original with either sound.
			master := readText(t, filepath.Join(dir, "master.m3u8"))
			if want != "" && (strings.Count(master, "\nmain.m3u8\n") != 2 || strings.Contains(master, "fallback")) ||
				!strings.Contains(master, `CODECS="hvc1.2.4.L60.9`) {
				t.Errorf("master:\n%s", master)
			}
		})
	}
}

func TestFillHDRCorrectsOlderPackages(t *testing.T) {
	t.Parallel()
	needTools(t, "initdb")
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	root := t.TempDir()
	service := &Service{DB: db, Storage: dirStorage{root: root}}
	var videos []sqlcgen.Video
	for i, transfer := range []string{"smpte2084", "bt709"} {
		dir, out, _, _ := packageLocal(ctx, t, hdrSource(t, transfer))
		// As packages were recorded before.
		out.Video.HDR, out.Video.HDRFormat = false, nil
		videos = append(videos, storeReady(ctx, t, q, root, dir, out, int32(i+1)))
	}
	hdr := func(i int) string {
		video, err := q.GetVideo(ctx, videos[i].ID)
		if err != nil {
			t.Fatal(err)
		}
		if video.Video.HDRFormat == nil {
			return ""
		}
		return *video.Video.HDRFormat
	}
	logger := slog.New(slog.DiscardHandler)
	if report, err := service.FillHDR(ctx, true, logger); err != nil || report != (HDRReport{Checked: 2, HDR: 1}) || hdr(0) != "" {
		t.Fatalf("dry run: %+v, %v, recorded %q", report, err, hdr(0))
	}
	if report, err := service.FillHDR(ctx, false, logger); err != nil || report != (HDRReport{Checked: 2, HDR: 1}) || hdr(0) != model.HDR10 || hdr(1) != "" {
		t.Fatalf("%+v, %v, recorded %q and %q", report, err, hdr(0), hdr(1))
	}
	if report, err := service.FillHDR(ctx, false, logger); err != nil || report != (HDRReport{Checked: 1}) {
		t.Fatalf("second run: %+v, %v", report, err)
	}
}

func TestAtmosIsReadFromTheBitstream(t *testing.T) {
	t.Parallel()
	frames, err := os.ReadFile("testdata/atmos.eac3")
	if err != nil {
		t.Fatal(err)
	}
	if got := atmosComplexity(frames); got != 16 {
		t.Errorf("complexity %d, want 16", got)
	}
	for _, length := range []int{0, 1, 5, 9} {
		if got := atmosComplexity(frames[:length]); got != 0 {
			t.Errorf("complexity %d in the first %d bytes", got, length)
		}
	}
	if got := atmosComplexity(frames[2:]); got != 0 {
		t.Errorf("complexity %d without a frame at the start", got)
	}
}

func TestSignalAtmos(t *testing.T) {
	t.Parallel()
	box := testFragmentBox
	entry := func(config []byte) []byte {
		stsd := append(make([]byte, 8), box("ec-3", append(make([]byte, 28), box("dec3", config)...))...)
		track := box("trak", box("mdia", box("minf", box("stbl", box("stsd", stsd)))))
		return append(box("ftyp", []byte("iso5")), box("moov", append(box("mvhd", make([]byte, 100)), track...))...)
	}
	for name, test := range map[string]struct{ before, after []byte }{
		// FFmpeg 5.1 leaves a zero byte at the end.
		"FFmpeg 5.1":       {[]byte{0x14, 0, 0x20, 0x0f, 0, 0}, []byte{0x14, 0, 0x20, 0x0f, 0, 1, 16}},
		"already there":    {[]byte{0x14, 0, 0x20, 0x0f, 0, 1, 16}, []byte{0x14, 0, 0x20, 0x0f, 0, 1, 16}},
		"dependent frames": {[]byte{0x30, 0, 0x20, 0x0f, 2, 1}, []byte{0x30, 0, 0x20, 0x0f, 2, 1, 1, 16}},
	} {
		got, err := signalAtmos(entry(test.before), 16)
		if err != nil || !bytes.Equal(got, entry(test.after)) {
			t.Errorf("%s: %v\n%x\nwant\n%x", name, err, got, entry(test.after))
		}
		if tracks, err := readInitTracks(got); err != nil || tracks.complexity != 16 || !reflect.DeepEqual(tracks.codecs, []string{"ec-3"}) {
			t.Errorf("%s: read back %+v, %v", name, tracks, err)
		}
	}
	if _, err := signalAtmos(entry([]byte{0x14, 0, 0x20}), 16); err == nil {
		t.Error("accepted a short dec3 box")
	}
}
