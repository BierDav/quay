package media

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestFailoverMasterListsTheSmallerRenditionAgain(t *testing.T) {
	t.Parallel()
	const master = `#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",URI="subtitles-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=16202311,RESOLUTION=1920x1080,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
`
	const want = `#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio_retry",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8?retry=1"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio_retry",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8?retry=1"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",URI="subtitles-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio_retry",SUBTITLES="subtitles"
fallback.m3u8?retry=1
#EXT-X-STREAM-INF:BANDWIDTH=16202311,RESOLUTION=1920x1080,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
`
	for name, c := range map[string]struct{ master, want string }{
		"audio of its own":   {master, want},
		"sound in the video": {"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8?retry=1\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n"},
		"one rendition":      {"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n"},
	} {
		got, err := MasterFor(strings.NewReader(c.master), StereoSound, true)
		if err != nil || string(got) != c.want {
			t.Errorf("%s: %v\n%s", name, err, got)
		}
	}
}

func TestVideoCodecKeepsTheVariantsInIt(t *testing.T) {
	t.Parallel()
	const avc, hevc = `,CODECS="avc1.64001f,mp4a.40.2"`, `,CODECS="hvc1.1.6.L120.90,mp4a.40.2"`
	master := func(fallback, main string) string {
		return "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group_audio\",URI=\"audio-0.m3u8\"\n" + fallback + main
	}
	small := func(codecs string) string { return "#EXT-X-STREAM-INF:BANDWIDTH=2" + codecs + "\nfallback.m3u8\n" }
	large := func(codecs string) string { return "#EXT-X-STREAM-INF:BANDWIDTH=9" + codecs + "\nmain.m3u8\n" }
	inits := func(codecs map[string]string) func(string) ([]string, error) {
		return func(playlist string) ([]string, error) {
			if codec, ok := codecs[playlist]; ok {
				return []string{codec, "mp4a.40.2"}, nil
			}
			return nil, fs.ErrNotExist
		}
	}
	for name, c := range map[string]struct {
		master, hevc, h264 string
		inits              map[string]string
	}{
		"both":                  {master(small(avc), large(hevc)), master("", large(hevc)), master(small(avc), ""), nil},
		"HEVC without a name":   {master(small(avc), large("")), master("", large("")), master(small(avc), ""), map[string]string{"main.m3u8": "hvc1.1.6.L120.90"}},
		"H.264 without a name":  {master(small(avc), large("")), master(small(avc), large("")), master(small(avc), large("")), map[string]string{"main.m3u8": "avc1.640028"}},
		"HEVC only":             {master(small(hevc), large(hevc)), master(small(hevc), large(hevc)), master(small(hevc), large(hevc)), nil},
		"one rendition":         {master("", large(avc)), master("", large(avc)), master("", large(avc)), nil},
		"not known yet":         {master(small(avc), large("")), master(small(avc), large("")), master(small(avc), large("")), nil},
		"with a second listing": {master(small(avc)+strings.Replace(small(avc), ".m3u8", ".m3u8?retry=1", 1), large(hevc)), master("", large(hevc)), master(small(avc)+strings.Replace(small(avc), ".m3u8", ".m3u8?retry=1", 1), ""), nil},
	} {
		for codec, want := range map[string]string{"hevc": c.hevc, "h264": c.h264, "av1": c.master} {
			got, err := withVideoCodec([]byte(c.master), codec, inits(c.inits))
			if err != nil || string(got) != want {
				t.Errorf("%s, %s: %v\n%s", name, codec, err, got)
			}
		}
	}
	broken := errors.New("no connection")
	if _, err := withVideoCodec([]byte(master(small(avc), large(""))), "hevc", func(string) ([]string, error) { return nil, broken }); !errors.Is(err, broken) {
		t.Errorf("a playlist that cannot be read gives %v", err)
	}
}

// An HEVC film that is packaged, but not converted yet, has its smaller rendition in H.264. Its master playlist comes
// from the package's own file, where FFmpeg may leave out the codecs, until the database has the corrected one.
func TestOneVideoCodecOfAnHEVCFilm(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	root := t.TempDir()
	dir, out, _, _ := packageLocal(f.ctx, t, hdrSource(t, "bt709"))
	file := filepath.Join(dir, "master.m3u8")
	master := variantCodecs.ReplaceAllString(readText(t, file), "")
	if err := os.WriteFile(file, []byte(master), 0o600); err != nil {
		t.Fatal(err)
	}
	video := storeReady(f.ctx, t, f.db.Queries(), root, dir, out, 1)
	files, err := filepath.Glob(filepath.Join(root, filepath.FromSlash(*video.S3Prefix), "*.m*"))
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range files {
		text := readText(t, name)
		if err = f.storage.Put(f.ctx, *video.S3Prefix+"/"+filepath.Base(name), strings.NewReader(text), int64(len(text)), ""); err != nil {
			t.Fatal(err)
		}
	}
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	token := strings.Split(playback.StreamURL, "/")[4]
	for _, source := range []string{"package", "database"} {
		if source == "database" {
			if worked, workErr := f.service.correctNextMaster(f.ctx, f.logger); workErr != nil || !worked {
				t.Fatal(worked, workErr)
			}
		}
		served := f.streamText(t, playback, "master.m3u8")
		if strings.Contains(served, `CODECS="hvc1`) != (source == "database") || !hasBothVideoPlaylists([]byte(served)) {
			t.Fatalf("master from the %s:\n%s", source, served)
		}
		for codec, want := range map[string]string{"hevc": "main.m3u8", "h264": "fallback.m3u8"} {
			got, err := f.service.OneVideoCodec(f.ctx, token, []byte(served), codec)
			if err != nil {
				t.Fatal(err)
			}
			var videos []string
			for _, playlist := range masterPlaylists(string(got)) {
				if playlist == "main.m3u8" || playlist == "fallback.m3u8" {
					videos = append(videos, playlist)
				}
			}
			if !slices.Equal(videos, []string{want}) {
				t.Errorf("%s from the %s has %v:\n%s", codec, source, videos, got)
			}
		}
	}
}
