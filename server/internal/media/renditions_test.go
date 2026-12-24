package media

import (
	"context"
	"errors"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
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
		"one that is not known": {master(small(avc), large("")), master(small(avc), large("")), master(small(avc), large("")), map[string]string{"main.m3u8": "vp09.00.51.08"}},
		"Dolby Vision, dvh1":    {master(small(avc), large(strings.Replace(hevc, "hvc1.1.6.L120.90", "dvh1.05.06", 1))), master("", large(strings.Replace(hevc, "hvc1.1.6.L120.90", "dvh1.05.06", 1))), master(small(avc), ""), nil},
		"Dolby Vision, dvhe":    {master(small(avc), large("")), master("", large("")), master(small(avc), ""), map[string]string{"main.m3u8": "dvhe.08.06"}},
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

func TestVideoCodecWithSurroundSound(t *testing.T) {
	t.Parallel()
	const master = `#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="eng",CHANNELS="2",URI="audio-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=9000000,CODECS="hvc1.1.6.L120.90,mp4a.40.2",AUDIO="group_audio"
main.m3u8

#EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.64001f,mp4a.40.2",AUDIO="group_audio"
fallback.m3u8

#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",DEFAULT=YES,LANGUAGE="eng",CHANNELS="6",URI="ac3-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=9600000,CODECS="hvc1.1.6.L120.90,ac-3",AUDIO="group_surround"
main.m3u8

#EXT-X-STREAM-INF:BANDWIDTH=2600000,CODECS="avc1.64001f,ac-3",AUDIO="group_surround"
fallback.m3u8
`
	for codec, c := range map[string]struct{ kept, dropped string }{
		"hevc": {"main.m3u8", "fallback.m3u8"},
		"h264": {"fallback.m3u8", "main.m3u8"},
	} {
		got, err := withVideoCodec([]byte(master), codec, func(string) ([]string, error) { return nil, errors.New("the names are in the list") })
		if err != nil {
			t.Fatal(err)
		}
		if text := string(got); strings.Count(text, "\n"+c.kept+"\n") != 2 || strings.Contains(text, c.dropped) ||
			!strings.Contains(text, `"ac3-0.m3u8"`) || !strings.Contains(text, `"audio-0.m3u8"`) {
			t.Errorf("%s:\n%s", codec, text)
		}
	}
}

// brokenStorage fails to read one file.
type brokenStorage struct {
	Storage
	name string
}

func (b brokenStorage) Get(ctx context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	if strings.HasSuffix(key, "/"+b.name) {
		return nil, 0, time.Time{}, errors.New("no connection")
	}
	return b.Storage.Get(ctx, key)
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
	// Storage that fails is no reason to list the other codec, but an init segment that cannot be parsed must not end playback.
	unnamed := f.streamText(t, playback, "master.m3u8")
	f.service.Storage = brokenStorage{f.storage, "init-main.mp4"}
	if _, err = f.service.OneVideoCodec(f.ctx, token, []byte(unnamed), "hevc"); err == nil {
		t.Error("no error although the init segment could not be read")
	}
	f.service.Storage = f.storage
	key := *video.S3Prefix + "/init-main.mp4"
	init := f.streamText(t, playback, "init-main.mp4")
	for name, broken := range map[string]string{"cut off": init[:len(init)/2], "no MP4": strings.Repeat("x", 100), "empty": ""} {
		if err = f.storage.Put(f.ctx, key, strings.NewReader(broken), int64(len(broken)), ""); err != nil {
			t.Fatal(err)
		}
		for _, codec := range []string{"hevc", "h264"} {
			if got, codecErr := f.service.OneVideoCodec(f.ctx, token, []byte(unnamed), codec); codecErr != nil || string(got) != unnamed {
				t.Errorf("%s, init segment %s: %v\n%s", codec, name, codecErr, got)
			}
		}
	}
	if err = f.storage.Put(f.ctx, key, strings.NewReader(init), int64(len(init)), ""); err != nil {
		t.Fatal(err)
	}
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
