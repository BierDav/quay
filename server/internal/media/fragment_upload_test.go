package media

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestFragmentUploadStorageBudget(t *testing.T) {
	f := newUploadFixture(t)
	q := f.db.Queries()
	const reservation = 2*maxFragmentHeadBytes + 1000
	f.service.Limit = reservation
	in := UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "source.mp4", Size: maxFragmentHeadBytes + 1000}
	if _, err := f.service.Create(f.ctx, in); !errors.Is(err, ErrStorageLimit) {
		t.Fatalf("ordinary upload without space for its source: %v", err)
	}
	in.Fragmented = true
	in.Size++
	if _, err := f.service.Create(f.ctx, in); !errors.Is(err, ErrStorageLimit) {
		t.Fatalf("oversized fragment upload: %v", err)
	}
	in.Size--
	if _, err := f.service.Create(f.ctx, in); err != nil {
		t.Fatalf("fragment package fits exactly: %v", err)
	}
	second, err := q.UpsertTitle(f.ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 2, OriginalTitle: "Second", OriginalLanguage: "en",
		Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	in.TitleID, in.Fragmented, in.Size = second.ID, false, 500
	f.service.Limit = reservation + 999
	if _, err := f.service.Create(f.ctx, in); !errors.Is(err, ErrStorageLimit) {
		t.Fatalf("mixed uploads one byte over budget: %v", err)
	}
	f.service.Limit++
	if _, err := f.service.Create(f.ctx, in); err != nil {
		t.Fatalf("mixed uploads fit exactly: %v", err)
	}
	if got, err := q.ReservedMediaBytes(f.ctx); err != nil || got != reservation+1000 {
		t.Fatalf("reserved bytes = %d, %v, want %d", got, err, reservation+1000)
	}
	if got, err := q.HotMediaBytes(f.ctx); err != nil || got.Total != reservation+1000 || got.Packages != 0 {
		t.Fatalf("hot bytes = %+v, %v, want %d for uploads", got, err, reservation+1000)
	}
}

func TestFragmentUploadRetriesAfterFFmpegIsKilled(t *testing.T) {
	f := newLiveFixture(t)
	real, err := exec.LookPath("ffmpeg")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	source := filepath.Join(dir, "source.mp4")
	//nolint:gosec // Synthetic fixture with a test-owned path.
	cmd := exec.CommandContext(t.Context(), real, "-v", "error",
		"-f", "lavfi", "-i", "testsrc2=size=160x90:rate=25",
		"-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
		"-t", "90", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "2", "-g", "150", "-sc_threshold", "0",
		"-flags", "+cgop", "-c:a", "aac", "-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer", source)
	if output, runErr := cmd.CombinedOutput(); runErr != nil {
		t.Fatalf("make fragmented fixture: %v: %s", runErr, output)
	}
	data, err := os.ReadFile(source) //nolint:gosec // Test-owned path.
	if err != nil {
		t.Fatal(err)
	}
	remaining := data
	var boundaries []int
	for len(remaining) != 0 {
		kind, rest, boxErr := nextFragmentBox(remaining)
		if boxErr != nil {
			t.Fatal(boxErr)
		}
		if kind == "moof" {
			boundaries = append(boundaries, len(data)-len(remaining))
		}
		remaining = rest
	}
	if len(boundaries) != 15 {
		t.Fatalf("fragment boundaries = %v", boundaries)
	}
	// The first 42 seconds establish the crop. Keep two more PATCHes to
	// exercise a failed encode and retry after the first publication.
	boundaries = []int{boundaries[0], boundaries[7], boundaries[11], len(data)}

	// Run the real FFmpeg, with a one-shot SIGKILL on the selected request.
	marker := filepath.Join(dir, "kill-next-ffmpeg")
	script := `#!/bin/sh
if [ -f "$QUAY_TEST_KILL_FFMPEG.hang" ]; then
  mv "$QUAY_TEST_KILL_FFMPEG.hang" "$QUAY_TEST_KILL_FFMPEG.hanging"
  exec sleep 60
fi
if [ -f "$QUAY_TEST_KILL_FFMPEG" ]; then
  rm "$QUAY_TEST_KILL_FFMPEG"
  exec 3<&0
  "$QUAY_TEST_REAL_FFMPEG" -readrate 0.5 "$@" <&3 &
  child=$!
  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    [ -s init-main.mp4 ] && break
    kill -0 "$child" 2>/dev/null || exit 1
    sleep 0.2
  done
  kill -KILL "$child" || exit 1
  wait "$child"
  status=$?
  if [ "$status" -eq 137 ]; then
    : > "$QUAY_TEST_KILL_FFMPEG.killed"
  fi
  exit "$status"
fi
exec "$QUAY_TEST_REAL_FFMPEG" "$@"
`
	//nolint:gosec // Only the owner can execute this test wrapper in a private temporary directory.
	if writeErr := os.WriteFile(filepath.Join(dir, "ffmpeg"), []byte(script), 0o700); writeErr != nil {
		t.Fatal(writeErr)
	}
	t.Setenv("QUAY_TEST_REAL_FFMPEG", real)
	t.Setenv("QUAY_TEST_KILL_FFMPEG", marker)
	t.Setenv("PATH", dir+string(os.PathListSeparator)+os.Getenv("PATH"))
	f.service.FragmentScratch = dir
	video, err := f.service.Create(f.ctx, UploadRequest{
		TitleID: f.title, ProfileID: f.profile, FileName: "source.mp4", Size: int64(len(data)), Fragmented: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	appendRange := func(from, to int) error {
		_, appendErr := f.service.Append(f.ctx, video.ID, f.profile, int64(from), int64(to-from), bytes.NewReader(data[from:to]))
		return appendErr
	}
	for i, from := range []int{0, boundaries[0]} {
		if appendErr := appendRange(from, boundaries[i]); appendErr != nil {
			t.Fatal(appendErr)
		}
	}
	playback, err := f.service.Playback(f.ctx, video.ID, f.profile, f.token)
	if err != nil || !playback.Live {
		t.Fatalf("initial fragment is not playable: %+v, %v", playback, err)
	}
	before := f.streamText(t, playback, "main.m3u8")
	if writeErr := os.WriteFile(marker, nil, 0o600); writeErr != nil {
		t.Fatal(writeErr)
	}
	if appendErr := appendRange(boundaries[1], boundaries[2]); appendErr == nil {
		t.Fatal("a killed FFmpeg advanced the upload")
	}
	if _, statErr := os.Stat(marker + ".killed"); statErr != nil {
		t.Fatalf("FFmpeg did not exit from SIGKILL: %v", statErr)
	}
	status, err := f.service.UploadStatus(f.ctx, video.ID, f.profile)
	if err != nil || status.ReceivedBytes != int64(boundaries[1]) {
		t.Fatalf("offset after kill = %d, want %d: %v", status.ReceivedBytes, boundaries[1], err)
	}
	if after := f.streamText(t, playback, "main.m3u8"); after != before {
		t.Fatalf("a failed batch changed the committed playlist:\n%s", after)
	}

	// A client that goes away is no failure of the server's.
	if writeErr := os.WriteFile(marker+".hang", nil, 0o600); writeErr != nil {
		t.Fatal(writeErr)
	}
	request, leave := context.WithCancel(f.ctx)
	defer leave()
	go func() {
		for request.Err() == nil {
			if _, statErr := os.Stat(marker + ".hanging"); statErr == nil {
				leave()
			}
			time.Sleep(10 * time.Millisecond)
		}
	}()
	_, err = f.service.Append(request, video.ID, f.profile, int64(boundaries[1]), int64(boundaries[2]-boundaries[1]), bytes.NewReader(data[boundaries[1]:boundaries[2]]))
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("upload of a client that went away = %v, want context.Canceled", err)
	}

	for i := 1; i < len(boundaries)-1; i++ {
		if appendErr := appendRange(boundaries[i], boundaries[i+1]); appendErr != nil {
			t.Fatal(appendErr)
		}
	}
	f.makeFallback(t)
	ready, err := f.service.UploadStatus(f.ctx, video.ID, f.profile)
	if err != nil || ready.State != model.VideoStateReady || ready.ReceivedBytes != int64(len(data)) {
		t.Fatalf("upload did not finish: %+v, %v", ready, err)
	}
	playlist := f.streamText(t, playback, "main.m3u8")
	_, duration := playlistFiles(playlist)
	if duration < 89.9 || duration > 90.1 || strings.Contains(playlist, "#EXT-X-DISCONTINUITY") || strings.Count(playlist, "#EXT-X-MAP:") != 1 || !strings.Contains(playlist, "#EXT-X-ENDLIST") {
		t.Fatalf("unexpected resumed timeline (%fs):\n%s", duration, playlist)
	}
	// Materialize the final package and let FFmpeg read the same playlists as
	// a player. Compare decoded frame counts and audio duration to one remux.
	recovered := filepath.Join(dir, "recovered")
	if mkdirErr := os.Mkdir(recovered, 0o700); mkdirErr != nil {
		t.Fatal(mkdirErr)
	}
	prefix := *ready.S3Prefix
	objects, err := f.storage.List(f.ctx, prefix)
	if err != nil {
		t.Fatal(err)
	}
	var recoveredBytes int64
	for key, size := range objects {
		object, _, _, getErr := f.storage.Get(f.ctx, key)
		if getErr != nil {
			t.Fatal(getErr)
		}
		content, readErr := io.ReadAll(object)
		_ = object.Close()
		if readErr != nil {
			t.Fatal(readErr)
		}
		if writeErr := os.WriteFile(filepath.Join(recovered, filepath.Base(key)), content, 0o600); writeErr != nil {
			t.Fatal(writeErr)
		}
		recoveredBytes += size
	}
	uninterrupted := filepath.Join(dir, "uninterrupted")
	if mkdirErr := os.Mkdir(uninterrupted, 0o700); mkdirErr != nil {
		t.Fatal(mkdirErr)
	}
	probe, err := probeMedia(f.ctx, fragmentedInput, bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	var baseline sqlcgen.FinishPackagedVideoParams
	if remuxErr := remuxSource(f.ctx, uninterrupted, fragmentedInput, bytes.NewReader(data), probe, planAudio(probe, true), &baseline, nil, nil, nil, false); remuxErr != nil {
		t.Fatal(remuxErr)
	}
	baselineBytes, err := directoryBytes(uninterrupted)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("HLS storage: %d bytes after retry, %d bytes uninterrupted (%+.2f%%)", recoveredBytes, baselineBytes,
		100*(float64(recoveredBytes)/float64(baselineBytes)-1))
	if recoveredBytes != ready.PackageBytes || float64(recoveredBytes) > 1.05*float64(baselineBytes) {
		t.Fatalf("unexpected package size: actual %d, accounted %d, baseline %d", recoveredBytes, ready.PackageBytes, baselineBytes)
	}
	for _, name := range []string{"main.m3u8", "fallback.m3u8", "audio-0.m3u8"} {
		manifest := f.streamText(t, playback, name)
		if strings.Count(manifest, "#EXT-X-MAP:") != 1 || strings.Contains(manifest, "#EXT-X-DISCONTINUITY") {
			t.Fatalf("%s: compatible batches restarted the timeline", name)
		}
		raw, readErr := os.ReadFile(filepath.Join(recovered, name)) //nolint:gosec // Test-owned directory.
		if readErr != nil {
			t.Fatal(readErr)
		}
		files, _ := playlistFiles(string(raw))
		var sequence uint32
		for _, file := range files[1:] {
			segment, fileErr := os.ReadFile(filepath.Join(recovered, file)) //nolint:gosec // Test-owned directory.
			if fileErr != nil {
				t.Fatal(fileErr)
			}
			prior := sequence
			walkErr := walkMP4Boxes(segment, func(kind string, payload []byte) error {
				if kind != "moof" {
					return nil
				}
				return walkMP4Boxes(payload, func(child string, header []byte) error {
					if child == "mfhd" {
						sequence++
						if len(header) != 8 || binary.BigEndian.Uint32(header[4:]) != sequence {
							t.Fatalf("%s: expected fragment %d, got %x", file, sequence, header)
						}
					}
					return nil
				})
			})
			if walkErr != nil || sequence == prior {
				t.Fatalf("%s: missing or invalid fragment header: %v", file, walkErr)
			}
		}
		actual := decodeFragmentTrack(t, real, filepath.Join(recovered, name))
		expected := decodeFragmentTrack(t, real, filepath.Join(uninterrupted, name))
		if name != "audio-0.m3u8" && actual.Frames != expected.Frames {
			t.Errorf("%s: recovered %d frames, uninterrupted %d", name, actual.Frames, expected.Frames)
		}
		if math.Abs(actual.Seconds-expected.Seconds) > 0.06 {
			t.Errorf("%s: recovered %.3fs, uninterrupted %.3fs", name, actual.Seconds, expected.Seconds)
		}
	}

	if chunks, err := f.storage.List(f.ctx, chunkPrefix(video.ID)); err != nil || len(chunks) != 0 {
		t.Fatalf("source chunks were stored: %v, %v", chunks, err)
	}
	joined := filepath.Join(dir, "joined.mp4")
	if err := joinPlaylist(f.ctx, dirOpener(recovered), "main.m3u8", joined); err != nil {
		t.Fatalf("join a resumed playlist for maintenance: %v", err)
	}
	if actual, expected := decodeFragmentTrack(t, real, joined), decodeFragmentTrack(t, real, filepath.Join(recovered, "main.m3u8")); actual.Frames != expected.Frames {
		t.Fatalf("joining the resumed playlist kept %d of %d frames", actual.Frames, expected.Frames)
	}
}

func directoryBytes(dir string) (int64, error) {
	files, err := os.ReadDir(dir)
	if err != nil {
		return 0, err
	}
	var total int64
	for _, file := range files {
		info, err := file.Info()
		if err != nil {
			return 0, err
		}
		total += info.Size()
	}
	return total, nil
}

type decodedFragmentTrack struct {
	Frames  int
	Seconds float64
}

func decodeFragmentTrack(t *testing.T, ffmpeg, playlist string) decodedFragmentTrack {
	t.Helper()
	//nolint:gosec // Fixed decoder with a synthetic test playlist path.
	cmd := exec.CommandContext(t.Context(), ffmpeg, "-v", "error", "-xerror", "-i", playlist, "-f", "null", "-")
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("decode %s: %v: %s", playlist, err, output)
	}
	//nolint:gosec // Inspect the same synthetic playlist and its local segments.
	probe := exec.CommandContext(t.Context(), "ffprobe", "-v", "error", "-show_frames", "-show_entries", "frame=media_type,nb_samples", "-of", "json", playlist)
	payload, err := probe.Output()
	if err != nil {
		t.Fatal(err)
	}
	var decoded struct {
		Frames []struct {
			Type    string `json:"media_type"`
			Samples int    `json:"nb_samples"`
		}
	}
	if err := json.Unmarshal(payload, &decoded); err != nil {
		t.Fatal(err)
	}
	var result decodedFragmentTrack
	for _, frame := range decoded.Frames {
		if frame.Type == "video" {
			result.Frames++
			result.Seconds += 1.0 / 25
		} else {
			result.Seconds += float64(frame.Samples) / 48000
		}
	}
	return result
}

func TestFragmentCropEncodeBudget(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		codec         string
		width, height int
		seconds       float64
		want          bool
	}{
		{"h264", 1920, 1080, 42, true},
		{"h264", 1920, 1080, 45, true},
		{"h264", 1920, 1080, 45.01, false},
		{"h264", 1920, 1080, 84, false},
		{"hevc", 1280, 720, 14, false},
		{"h264", 1922, 1080, 14, false},
		{"h264", 1920, 1082, 14, false},
		{"h264", 3840, 2160, 14, false},
		{"vp9", 1280, 720, 14, false},
	} {
		probe := probeResult{Streams: []probeStream{{Type: "video", Codec: tc.codec, Width: tc.width, Height: tc.height}}}
		if got := canCropFragmentHead(probe, tc.seconds); got != tc.want {
			t.Errorf("%s %dx%d %.2fs: crop allowed %v, want %v", tc.codec, tc.width, tc.height, tc.seconds, got, tc.want)
		}
	}
}

func TestFragmentCheckpointPreservesDolbyVisionDecision(t *testing.T) {
	t.Parallel()
	var probe probeResult
	if err := json.Unmarshal([]byte(`{"streams":[{"codec_type":"video","codec_name":"hevc","width":3840,"height":2160,"side_data_list":[{"side_data_type":"DOVI configuration record"}]}]}`), &probe); err != nil {
		t.Fatal(err)
	}
	source := func() io.Reader { t.Fatal("unexpected crop sampling for HEVC"); return nil }
	cp := fragmentCheckpoint{HeadSeconds: 49}
	cp.decideCrop(t.Context(), probe, source)
	if !cp.DolbyVision || !cp.CropConfident || cp.Crop != nil {
		t.Fatalf("Dolby Vision checkpoint: %+v", cp)
	}
	probe.Streams[0].SideData = nil
	plain := fragmentCheckpoint{HeadSeconds: 42}
	plain.decideCrop(t.Context(), probe, source)
	if plain.DolbyVision || plain.CropConfident || plain.Crop != nil {
		t.Fatalf("plain HEVC checkpoint: %+v", plain)
	}
}
