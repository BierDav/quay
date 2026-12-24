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
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
)

// Make 3.5-second fragments so four GOPs form a 14-second Ferry PATCH,
// and the worker can start with the last few fragments still outstanding.
func liveCropFixture(t *testing.T, picture string) ([]byte, []int) {
	t.Helper()
	//nolint:gosec // Synthetic picture generated entirely by this test.
	cmd := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", picture,
		"-t", "336", "-c:v", "libx264", "-preset", "ultrafast", "-g", "28", "-sc_threshold", "0",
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
	if len(offsets) != 96 {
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
	// Draw the bars directly so the pad filter cannot align them to even rows.
	const odd = full + ",drawbox=y=0:h=23:w=iw:color=black:t=fill,drawbox=y=157:h=23:w=iw:color=black:t=fill"
	for _, tc := range []struct {
		name, picture string
		fragmented    bool
		height        int
	}{
		{"worker", boxed, false, 132},
		{"fragments", boxed, true, 132},
		{"odd worker", odd, false, 132},
		{"odd fragments", odd, true, 132},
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
				for i := 0; i < 12; i += 4 {
					send(offsets[i], offsets[i+4])
					if i < 8 {
						if got := f.video(t, video.ID).ReceivedBytes; got != int64(offsets[i+4]) {
							t.Fatalf("held offset %d, want %d", got, offsets[i+4])
						}
						if _, playErr := f.service.Playback(f.ctx, video.ID, f.profile, f.token); !store.IsNotFound(playErr) {
							t.Fatalf("playback before crop decision: %v", playErr)
						}
						if !f.storage.has(offsetChunkKey(video.ID, int64(offsets[i]))) {
							t.Fatal("held batch missing")
						}
					}
				}
				f.service.cleanMedia(f.ctx, f.logger)
				if held, listErr := f.storage.List(f.ctx, chunkPrefix(video.ID)); listErr != nil || len(held) != 0 {
					t.Fatalf("held chunks after publication: %v, %v", held, listErr)
				}
			} else {
				f.service.chunkBytes = int64(len(data))
				send(0, offsets[4])
				ctx, stop := context.WithCancel(f.ctx)
				done := make(chan struct{})
				go func() { defer close(done); f.service.runPackaging(ctx, f.scratch, f.logger) }()
				defer func() { stop(); <-done }()
				f.waitFor(t, "worker claim", func() bool { return f.video(t, video.ID).PackagingID != nil })
				// Keep the upload open past the former eight-second sample deadline.
				// Even the last chunk here ends well before three minutes of video.
				for i := 4; i < 32; i += 4 {
					if tc.name == "worker" {
						time.Sleep(1600 * time.Millisecond)
					}
					send(offsets[i], offsets[i+4])
				}
				// The master is stored before the first playable duration is committed.
				// Playback needs that commit, and this test inspects both renditions.
				f.waitFor(t, "both live renditions and playback readiness", func() bool {
					row, queryErr := f.db.Queries().GetPlayableVideo(f.ctx, video.ID)
					if queryErr != nil {
						t.Fatal(queryErr)
					}
					if row.Video.PackagingID == nil || row.PlayableSeconds == nil || *row.PlayableSeconds <= 0 {
						return false
					}
					prefix := videoPrefix(video.ID) + "/" + row.Video.PackagingID.String()
					return hasBothVideoPlaylists([]byte(f.storage.text(prefix + "/master.m3u8")))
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
				_, seconds := playlistFiles(f.streamText(t, playback, "main.m3u8"))
				if seconds < 41.9 || seconds > 42.1 {
					t.Fatalf("first publication covers %.3f seconds, want 42", seconds)
				}
				for i := 12; i < len(offsets)-1; i += 4 {
					send(offsets[i], offsets[i+4])
				}
				checkLivePicture(t, f, playback, tc.height)
				f.makeFallback(t)
			} else {
				send(offsets[32], len(data))
			}
			f.waitFor(t, "ready video", func() bool { return f.video(t, video.ID).State == model.VideoStateReady })
			ready := f.video(t, video.ID)
			// The full-frame opening falls outside the middle sample in the late-bars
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
	// A short PATCH can consist entirely of an opening.
	if crop, ok := headCrop(t.Context(), fragmentedInput, bytes.NewReader(data[:offsets[5]]), probe); ok || crop != nil {
		t.Fatalf("accepted short opening: %+v, confident %v", crop, ok)
	}
	// A broken worker read can return enough keyframes to meet the count
	// threshold and still end before the requested 75 seconds.
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Length", strconv.Itoa(len(data)))
		_, _ = w.Write(data[:offsets[18]])
	}))
	defer server.Close()
	if crop, ok := headCrop(t.Context(), liveInput(server.URL), nil, probe); ok || crop != nil {
		t.Fatalf("accepted truncated source: %+v, confident %v", crop, ok)
	}
}

func TestHeldFragmentOpening(t *testing.T) {
	t.Parallel()
	needTools(t)
	data, offsets := liveCropFixture(t, "testsrc2=size=320x132:rate=8,pad=320:180:0:24:black")
	// Two 14-second batches and a shorter final batch finish before 40 seconds.
	data = data[:offsets[11]]
	for _, name := range []string{"abandoned", "short upload with retry"} {
		t.Run(name, func(t *testing.T) {
			f := newLiveFixture(t)
			video, err := f.service.Create(f.ctx, UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "short.mp4", Size: int64(len(data)), Fragmented: true})
			if err != nil {
				t.Fatal(err)
			}
			send := func(from, to int) error {
				_, appendErr := f.service.Append(f.ctx, video.ID, f.profile, int64(from), int64(to-from), bytes.NewReader(data[from:to]))
				return appendErr
			}
			for _, bounds := range [][2]int{{0, offsets[0]}, {offsets[0], offsets[4]}, {offsets[4], offsets[8]}} {
				if err := send(bounds[0], bounds[1]); err != nil {
					t.Fatal(err)
				}
			}
			first := offsetChunkKey(video.ID, int64(offsets[0]))
			second := offsetChunkKey(video.ID, int64(offsets[4]))
			if !f.storage.has(first) || !f.storage.has(second) {
				t.Fatal("opening was not staged")
			}
			if name == "abandoned" {
				if _, err := f.db.Pool().Exec(f.ctx, "UPDATE videos SET updated_at=now()-interval '25 hours' WHERE id=$1", video.ID); err != nil {
					t.Fatal(err)
				}
			} else {
				// Losing a held object must leave the offset and earlier batches intact.
				if err := f.storage.Remove(f.ctx, second, false); err != nil {
					t.Fatal(err)
				}
				if err := send(offsets[8], len(data)); err == nil {
					t.Fatal("published an incomplete opening")
				}
				f.service.cleanMedia(f.ctx, f.logger)
				if !f.storage.has(first) || f.video(t, video.ID).ReceivedBytes != int64(offsets[8]) {
					t.Fatal("failed publication lost the committed opening")
				}
				batch := data[offsets[4]:offsets[8]]
				if err := f.storage.Put(f.ctx, second, bytes.NewReader(batch), int64(len(batch)), "application/octet-stream"); err != nil {
					t.Fatal(err)
				}
				if err := send(offsets[8], len(data)); err != nil {
					t.Fatal(err)
				}
				ready := f.video(t, video.ID)
				if ready.State != model.VideoStateReady || ready.Crop == nil || ready.Crop.Height != 132 || ready.DurationSeconds == nil || *ready.DurationSeconds < 38.4 || *ready.DurationSeconds > 38.6 {
					t.Fatalf("short package state %s crop %+v duration %v", ready.State, ready.Crop, ready.DurationSeconds)
				}
			}
			f.service.cleanMedia(f.ctx, f.logger)
			if f.storage.has(first) || f.storage.has(second) {
				t.Fatal("held opening survived cleanup")
			}
		})
	}
}

func TestFragmentOpeningOverEncodeBudgetKeepsFullPicture(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	data, offsets := liveCropFixture(t, "testsrc2=size=320x132:rate=8,pad=320:180:0:24:black")
	video, err := f.service.Create(f.ctx, UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "overshoot.mp4", Size: int64(len(data)), Fragmented: true})
	if err != nil {
		t.Fatal(err)
	}
	// Two held 14-second batches plus a 21-second PATCH cross the 45-second
	// encode limit. The first publication must keep the original video packets.
	for _, bounds := range [][2]int{{0, offsets[0]}, {offsets[0], offsets[4]}, {offsets[4], offsets[8]}, {offsets[8], offsets[14]}} {
		from, to := bounds[0], bounds[1]
		if _, appendErr := f.service.Append(f.ctx, video.ID, f.profile, int64(from), int64(to-from), bytes.NewReader(data[from:to])); appendErr != nil {
			t.Fatal(appendErr)
		}
	}
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil || !playback.Live {
		t.Fatalf("expected playback after 49 seconds: %+v, %v", playback, err)
	}
	first := checkLivePicture(t, f, playback, 180)
	if firstVideoPacket(t, data) != firstVideoPacket(t, first) {
		t.Fatal("oversized opening was re-encoded")
	}
}
