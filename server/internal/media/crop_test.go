package media

import (
	"math/rand/v2"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/model"
)

const (
	testWidth  = 320
	testHeight = 180
)

// frame draws a grey test frame: black (limited-range 16) everywhere, a
// picture of the given luma inside [x0,x1)×[y0,y1), and darkRows/darkCols
// of near-black picture along its top and left edges (a dark scene).
type frame struct {
	x0, y0, x1, y1 int
	luma           byte
	darkTop        int
	darkLeft       int
	noise          *rand.Rand
}

func (f frame) pixels() []byte {
	pix := make([]byte, testWidth*testHeight)
	for y := range testHeight {
		for x := range testWidth {
			v := byte(16)
			if x >= f.x0 && x < f.x1 && y >= f.y0 && y < f.y1 {
				v = f.luma
				if y < f.y0+f.darkTop || x < f.x0+f.darkLeft {
					v = 20
				}
			}
			if f.noise != nil {
				v = byte(min(255, max(0, int(v)+f.noise.IntN(7)-3)))
			}
			pix[y*testWidth+x] = v
		}
	}
	return pix
}

func measure(t *testing.T, frames ...frame) []barEdges {
	t.Helper()
	var out []barEdges
	for _, f := range frames {
		if edges, ok := measureBars(f.pixels(), testWidth, testHeight); ok {
			out = append(out, edges)
		}
	}
	return out
}

// letterboxed is a 2.4:1 picture in the 16:9 test frame: 133 rows, bars of 23 and 24.
func letterboxed(luma byte, darkTop int) frame {
	return frame{x0: 0, y0: 23, x1: testWidth, y1: testHeight - 24, luma: luma, darkTop: darkTop}
}

func fullFrame(luma byte) frame {
	return frame{x0: 0, y0: 0, x1: testWidth, y1: testHeight, luma: luma}
}

func TestMeasureBars(t *testing.T) {
	t.Parallel()
	edges, ok := measureBars(letterboxed(120, 0).pixels(), testWidth, testHeight)
	if !ok || edges != (barEdges{top: 23, bottom: 24}) {
		t.Fatalf("letterbox measured %+v (%v)", edges, ok)
	}
	pillar := frame{x0: 40, y0: 0, x1: testWidth - 40, y1: testHeight, luma: 90}
	if edges, ok = measureBars(pillar.pixels(), testWidth, testHeight); !ok || edges != (barEdges{left: 40, right: 40}) {
		t.Fatalf("pillarbox measured %+v (%v)", edges, ok)
	}
	if _, ok = measureBars(fullFrame(16).pixels(), testWidth, testHeight); ok {
		t.Fatal("a black frame must not be measured")
	}
	// A few bright pixels in a bar line (a speck of noise) leave it dark; a subtitle does not.
	pix := letterboxed(120, 0).pixels()
	pix[5*testWidth+10] = 255
	if edges, _ = measureBars(pix, testWidth, testHeight); edges.top != 23 {
		t.Fatalf("one bright pixel moved the bar to %d", edges.top)
	}
	for x := 100; x < 220; x++ {
		pix[(testHeight-10)*testWidth+x] = 235
	}
	if edges, _ = measureBars(pix, testWidth, testHeight); edges.bottom != 9 {
		t.Fatalf("a subtitle line in the bar measured bottom %d, want 9", edges.bottom)
	}
}

func TestDecideCropLetterboxWithDarkScenes(t *testing.T) {
	t.Parallel()
	frames := []frame{
		fullFrame(16), // black frame between scenes: ignored
		letterboxed(16+10, 0),
	}
	// Bright scenes, then night scenes whose top rows are dark too.
	for i := range 8 {
		frames = append(frames, letterboxed(byte(60+20*i), 0))
	}
	for i := range 7 {
		frames = append(frames, letterboxed(70, 3+7*i))
	}
	got := decideCrop(testWidth, testHeight, measure(t, frames...))
	want := &model.VideoCrop{X: 0, Y: 24, Width: testWidth, Height: testHeight - 24 - 24}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("crop %+v, want %+v", got, want)
	}
}

func TestDecideCropKeepsFullFrameWithDarkScenes(t *testing.T) {
	t.Parallel()
	// Most frames of a dark show start with a few dark lines, never the same number.
	rng := rand.New(rand.NewPCG(1, 2)) //nolint:gosec // Deterministic test noise.
	var frames []frame
	for i := range 30 {
		f := fullFrame(byte(50 + rng.IntN(150))) //nolint:gosec // At most 199.
		if i%5 != 0 {
			f.darkTop, f.darkLeft = 2+rng.IntN(50), rng.IntN(60)
		}
		f.noise = rng
		frames = append(frames, f)
	}
	if got := decideCrop(testWidth, testHeight, measure(t, frames...)); got != nil {
		t.Fatalf("dark scenes produced a crop: %+v", got)
	}
}

func TestDecideCropIgnoresAFewFramesInsideTheBars(t *testing.T) {
	t.Parallel()
	var frames []frame
	for i := range 20 {
		f := letterboxed(byte(80+5*i), 0)
		if i == 4 || i == 11 { // a flash or a logo over the bars
			f = fullFrame(150)
		}
		frames = append(frames, f)
	}
	got := decideCrop(testWidth, testHeight, measure(t, frames...))
	if got == nil || got.Y != 24 || got.Height != 132 {
		t.Fatalf("crop %+v, want 24 rows cut at each edge", got)
	}
}

func TestHeadCropRejectsOneWiderPictureBeforeAlignment(t *testing.T) {
	t.Parallel()
	frames := make([]barEdges, 20)
	for i := range frames {
		frames[i] = barEdges{top: 23, bottom: 23}
	}
	if crop, ok := decideHeadCrop(testWidth, testHeight, frames); !ok || crop == nil || crop.Y != 24 || crop.Height != 132 {
		t.Fatalf("consistent odd bars: %+v, confident %v", crop, ok)
	}
	frames[0].top = 22
	if crop, ok := decideHeadCrop(testWidth, testHeight, frames); ok || crop != nil {
		t.Fatalf("accepted a wider picture: %+v, confident %v", crop, ok)
	}
}

func TestDecideCropNeedsConsistentBars(t *testing.T) {
	t.Parallel()
	// Part letterboxed, part full frame (a programme that changes shape): no crop.
	var frames []frame
	for i := range 20 {
		if i%3 == 0 {
			frames = append(frames, fullFrame(120))
		} else {
			frames = append(frames, letterboxed(120, 0))
		}
	}
	if got := decideCrop(testWidth, testHeight, measure(t, frames...)); got != nil {
		t.Fatalf("changing shape produced a crop: %+v", got)
	}
	// A bar at the top only (a dark sky that never ends on one line elsewhere) is not cropped alone.
	frames = frames[:0]
	for range 12 {
		frames = append(frames, frame{x0: 0, y0: 30, x1: testWidth, y1: testHeight, luma: 120})
	}
	if got := decideCrop(testWidth, testHeight, measure(t, frames...)); got != nil {
		t.Fatalf("a bar at one edge produced a crop: %+v", got)
	}
	// Too few frames to tell.
	if got := decideCrop(testWidth, testHeight, measure(t, letterboxed(120, 0), letterboxed(130, 0))); got != nil {
		t.Fatalf("two frames produced a crop: %+v", got)
	}
}

func TestDecideCropPillarbox(t *testing.T) {
	t.Parallel()
	var frames []frame
	for i := range 10 {
		f := frame{x0: 41, y0: 0, x1: testWidth - 41, y1: testHeight, luma: byte(60 + 10*i)}
		if i%3 == 1 { // dark at the left edge of the picture
			f.darkLeft = 5 + i
		}
		frames = append(frames, f)
	}
	got := decideCrop(testWidth, testHeight, measure(t, frames...))
	want := &model.VideoCrop{X: 42, Y: 0, Width: testWidth - 84, Height: testHeight}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("crop %+v, want %+v", got, want)
	}
}

func TestParseVideoPlaylist(t *testing.T) {
	t.Parallel()
	playlist := "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"init-main.mp4\"\n" +
		"#EXTINF:6.000,\nsegment-main-000000.m4s\n#EXTINF:4.5,\nsegment-main-000001.m4s\n#EXT-X-ENDLIST\n"
	initName, segments, err := parseVideoPlaylist(strings.NewReader(playlist))
	if err != nil || initName != "init-main.mp4" || !slices.Equal(segments, []string{"segment-main-000000.m4s", "segment-main-000001.m4s"}) {
		t.Fatalf("parsed %q %q %v", initName, segments, err)
	}
	for _, bad := range []string{
		"#EXTM3U\n#EXTINF:6,\nsegment.ts\n",
		"#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6,\n../secret.m4s\n",
		"#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6,\nhttps://example.test/a.m4s\n",
	} {
		if _, _, err := parseVideoPlaylist(strings.NewReader(bad)); err == nil {
			t.Fatalf("accepted %q", bad)
		}
	}
}

func TestParseAudioRenditions(t *testing.T) {
	t.Parallel()
	master := "#EXTM3U\n#EXT-X-VERSION:7\n" +
		"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group_audio\",NAME=\"audio_0\",DEFAULT=YES,LANGUAGE=\"eng\",URI=\"audio-0.m3u8\"\n" +
		"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group_audio\",NAME=\"audio_1\",DEFAULT=NO,LANGUAGE=\"deu\",URI=\"audio-1.m3u8\"\n" +
		"#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subtitles\",NAME=\"Track 1\",URI=\"subtitles-0.m3u8\"\n" +
		"#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=320x180,AUDIO=\"group_audio\"\nmain.m3u8\n"
	got, err := parseAudioRenditions(strings.NewReader(master))
	if err != nil || !slices.Equal(got, []string{"audio-0.m3u8", "audio-1.m3u8"}) {
		t.Fatalf("parsed %q %v", got, err)
	}
}

func TestSampleSegments(t *testing.T) {
	t.Parallel()
	var segments []string
	for i := range 500 {
		segments = append(segments, string(rune('a'+i%26))+strings.Repeat("x", i/26))
	}
	picked := sampleSegments(segments, 40)
	if len(picked) != 40 || picked[0] != segments[50] || slices.Index(segments, picked[39]) >= 450 {
		t.Fatalf("picked %d segments from %q to %q", len(picked), picked[0], picked[len(picked)-1])
	}
	if short := sampleSegments(segments[:12], 40); len(short) != 12 {
		t.Fatalf("a short video was sampled to %d segments", len(short))
	}
}

func TestDolbyVisionKeepsBars(t *testing.T) {
	t.Parallel()
	var probe probeResult
	probe.Streams = []probeStream{{Type: "video", Codec: "hevc"}}
	if dolbyVision(probe) {
		t.Fatal("plain HEVC taken for Dolby Vision")
	}
	probe.Streams[0].SideData = append(probe.Streams[0].SideData, struct {
		Type string "json:\"side_data_type\""
	}{Type: "DOVI configuration record"})
	if !dolbyVision(probe) {
		t.Fatal("Dolby Vision not recognized")
	}
}

func TestAppendVideoCodecCutsBars(t *testing.T) {
	t.Parallel()
	crop := &model.VideoCrop{X: 0, Y: 132, Width: 1920, Height: 816}
	video := &model.VideoInfo{Codec: "hevc", Width: 1920, Height: 1080}
	args, encoded := appendVideoCodec(nil, video, "yuv420p10le", crop)
	joined := strings.Join(args, " ")
	if !encoded || !strings.Contains(joined, "-vf crop=1920:816:0:132") || !strings.Contains(joined, "libx265") ||
		!strings.Contains(joined, "yuv420p10le") || *video != (model.VideoInfo{Codec: "hevc", Width: 1920, Height: 816}) {
		t.Fatalf("hevc crop args %q, video %+v", joined, video)
	}
	video = &model.VideoInfo{Codec: "h264", Width: 1920, Height: 1080}
	if args, encoded = appendVideoCodec(nil, video, "yuv420p", nil); encoded || strings.Join(args, " ") != "-c:v copy" {
		t.Fatalf("uncropped h264 args %q", args)
	}
	if args, _ = appendVideoCodec(nil, video, "yuv420p", crop); !slices.Contains(args, "libx264") || video.Height != 816 {
		t.Fatalf("h264 crop args %q, video %+v", args, video)
	}
}
