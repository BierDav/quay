package media

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"strconv"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/model"
)

// Make six-second fragments so the first media PATCH can carry four GOPs,
// and the worker can start with the last few fragments still outstanding.
func liveCropFixture(t *testing.T, picture string) ([]byte, []int) {
	t.Helper()
	//nolint:gosec // Synthetic picture generated entirely by this test.
	cmd := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", picture,
		"-t", "288", "-c:v", "libx264", "-preset", "ultrafast", "-g", "48", "-sc_threshold", "0",
		"-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer", "-f", "mp4", "pipe:1")
	data, err := cmd.Output()
	if err != nil {
		t.Fatal(err)
	}
	var offsets []int
	for remaining := data; len(remaining) > 0; {
		kind, rest, boxErr := nextFragmentBox(remaining)
		if boxErr != nil {
			t.Fatal(boxErr)
		}
		if kind == "moof" {
			offsets = append(offsets, len(data)-len(remaining))
		}
		remaining = rest
	}
	if len(offsets) != 48 {
		t.Fatalf("got %d fragments", len(offsets))
	}
	return data, append(offsets, len(data))
}

func firstVideoPacket(t *testing.T, data []byte) string {
	t.Helper()
	cmd := exec.CommandContext(t.Context(), "ffprobe", "-v", "error", "-select_streams", "v:0", "-read_intervals", "%+#1", "-show_packets", "-show_entries", "packet=data_hash", "-show_data_hash", "sha256", "-of", "csv=p=0", "pipe:0")
	cmd.Stdin = bytes.NewReader(data)
	hash, err := cmd.Output()
	if err != nil || !bytes.Contains(hash, []byte("SHA256:")) {
		t.Fatalf("packet hash %q, %v", hash, err)
	}
	return string(hash)
}

func checkLivePicture(t *testing.T, f *liveFixture, playback PlaybackStart, height int) []byte {
	t.Helper()
	var first []byte
	for _, name := range []string{"main.m3u8", "fallback.m3u8"} {
		sections, err := parseVideoPlaylistSections(strings.NewReader(f.streamText(t, playback, name)))
		if err != nil || len(sections) == 0 {
			t.Fatalf("%s sections %v, %v", name, sections, err)
		}
		for _, section := range sections {
			init := f.streamText(t, playback, section.init)
			for i, segment := range section.segments {
				// One probe per batch suffices. The worker only runs one muxer.
				if i > 0 && (!strings.HasPrefix(segment, "part-") || strings.SplitN(segment, "-", 3)[1] == strings.SplitN(section.segments[i-1], "-", 3)[1]) {
					continue
				}
				data := []byte(init + f.streamText(t, playback, segment))
				probe, probeErr := probeMedia(f.ctx, fragmentedInput, bytes.NewReader(data))
				if probeErr != nil || len(probe.Streams) != 1 || probe.Streams[0].Width != 320 || probe.Streams[0].Height != height {
					t.Fatalf("%s/%s expected 320x%d, got %+v, %v", name, segment, height, probe.Streams, probeErr)
				}
				if first == nil {
					first = data
				}
			}
		}
	}
	return first
}

func TestLiveCropFromFirstSegment(t *testing.T) {
	const full = "testsrc2=size=320x180:rate=8"
	const opening = full + ",drawbox=y=0:h=24:w=iw:color=black:t=fill:enable='lt(t,18)',drawbox=y=156:h=24:w=iw:color=black:t=fill:enable='lt(t,18)'"
	const lateBars = full + ",drawbox=y=0:h=24:w=iw:color=black:t=fill:enable='gte(t,24)',drawbox=y=156:h=24:w=iw:color=black:t=fill:enable='gte(t,24)'"
	const boxed = "testsrc2=size=320x132:rate=8,pad=320:180:0:24:black"
	for _, tc := range []struct {
		name, picture string
		fragmented    bool
		height        int
	}{
		{"worker", boxed, false, 132},
		{"fragments", boxed, true, 132},
		{"opening", opening, false, 180},
		{"fragment opening", opening, true, 180},
		{"missed bars", lateBars, true, 180},
		{"copy", full, false, 180},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			f := newLiveFixture(t)
			data, offsets := liveCropFixture(t, tc.picture)
			video, err := f.service.Create(f.ctx, UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "source.mp4", Size: int64(len(data)), Fragmented: tc.fragmented})
			if err != nil {
				t.Fatal(err)
			}
			send := func(from, to int) {
				if _, appendErr := f.service.Append(f.ctx, video.ID, f.profile, int64(from), int64(to-from), bytes.NewReader(data[from:to])); appendErr != nil {
					t.Fatal(appendErr)
				}
			}
			if tc.fragmented {
				send(0, offsets[0])
				send(offsets[0], offsets[4])
			} else {
				f.service.chunkBytes = int64(offsets[34])
				send(0, offsets[34])
				ctx, stop := context.WithCancel(f.ctx)
				done := make(chan struct{})
				go func() { defer close(done); f.service.runPackaging(ctx, f.scratch, f.logger) }()
				defer func() { stop(); <-done }()
				f.waitFor(t, "both live renditions", func() bool {
					v := f.video(t, video.ID)
					return v.PackagingID != nil && hasBothVideoPlaylists([]byte(f.storage.text(videoPrefix(video.ID)+"/"+v.PackagingID.String()+"/master.m3u8")))
				})
			}
			playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
			if err != nil || !playback.Live {
				t.Fatalf("live playback %+v, %v", playback, err)
			}
			first := checkLivePicture(t, f, playback, tc.height)
			if tc.height == 180 && firstVideoPacket(t, data) != firstVideoPacket(t, first) {
				t.Fatal("main video was re-encoded")
			}
			if tc.fragmented {
				for i := 4; i < len(offsets)-1; i += 4 {
					send(offsets[i], offsets[i+4])
				}
				checkLivePicture(t, f, playback, tc.height)
			} else {
				send(offsets[34], len(data))
			}
			f.waitFor(t, "ready video", func() bool { return f.video(t, video.ID).State == model.VideoStateReady })
			ready := f.video(t, video.ID)
			// The four full-frame keyframes fall outside the middle sample in the late-bars
			// fixture. The full check must leave this package eligible for trim-bars.
			wantChecked := tc.picture != lateBars
			if (ready.CropCheckedAt != nil) != wantChecked || ready.Video == nil || ready.Video.Height != tc.height {
				t.Fatalf("ready video %+v, checked %v", ready.Video, ready.CropCheckedAt)
			}
			if tc.height == 132 {
				if ready.Crop == nil || *ready.Crop != (model.VideoCrop{Y: 24, Width: 320, Height: 132}) {
					t.Fatalf("stored crop %+v", ready.Crop)
				}
			} else if ready.Crop != nil {
				t.Fatalf("unexpected crop %+v", ready.Crop)
			}
		})
	}
}

func TestHeadCropRejectsIncompleteOpening(t *testing.T) {
	t.Parallel()
	needTools(t)
	data, offsets := liveCropFixture(t, "testsrc2=size=320x132:rate=8,pad=320:180:0:24:black")
	probe, err := probeMedia(t.Context(), fragmentedInput, bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	// An 18-second first PATCH can consist entirely of a short opening.
	if crop, ok := headCrop(t.Context(), fragmentedInput, bytes.NewReader(data[:offsets[3]]), probe); ok || crop != nil {
		t.Fatalf("accepted short opening: %+v, confident %v", crop, ok)
	}
	// A broken worker read can return enough keyframes to meet the count
	// threshold and still end well before the requested three minutes.
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Length", strconv.Itoa(len(data)))
		_, _ = w.Write(data[:offsets[12]])
	}))
	defer server.Close()
	if crop, ok := headCrop(t.Context(), liveInput(server.URL), nil, probe); ok || crop != nil {
		t.Fatalf("accepted truncated source: %+v, confident %v", crop, ok)
	}
}
