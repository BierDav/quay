package media

import (
	"bytes"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Matroska rounds timestamps to milliseconds. FFmpeg starts a batch at its
// earliest packet, usually audio, so its video starts anywhere between two
// ticks of the frame rate. Around the middle, neighboring frames used to round
// to the same tick; the second batch here is such a one.
func TestFragmentBatchStartingBetweenFrameTicks(t *testing.T) {
	t.Parallel()
	const batches, frames = 3, 24
	source := filepath.Join(t.TempDir(), "source.mp4")
	//nolint:gosec // Synthetic fixture with a test-owned path.
	cmd := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error",
		"-f", "lavfi", "-i", "testsrc2=size=160x90:rate=24000/1001",
		"-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
		"-t", "4", "-frames:v", strconv.Itoa(batches*frames), "-vf", "settb=1/1000", "-fps_mode", "passthrough", "-enc_time_base:v", "1/1000",
		"-c:v", "libx264", "-preset", "ultrafast", "-bf", "2", "-g", strconv.Itoa(frames), "-sc_threshold", "0", "-c:a", "aac",
		"-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer", source)
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("make fragmented fixture: %v: %s", err, output)
	}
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
	if len(starts) != batches {
		t.Fatalf("fixture has %d fragments, want %d", len(starts), batches)
	}
	starts = append(starts, len(data))
	for i := range batches {
		batch := append(append([]byte{}, data[:starts[0]]...), data[starts[i]:starts[i+1]]...)
		probe, err := probeMedia(t.Context(), fragmentedInput, bytes.NewReader(batch))
		if err != nil {
			t.Fatal(err)
		}
		probe.Format.Duration = ""
		for name, crop := range map[string]*model.VideoCrop{"copied": nil, "cropped": {Width: 160, Height: 70, X: 0, Y: 10}} {
			dir := t.TempDir()
			var out sqlcgen.FinishPackagedVideoParams
			if err := remuxSource(t.Context(), dir, fragmentedInput, bytes.NewReader(batch), probe, planAudio(probe, true), &out, crop, nil, nil, false); err != nil {
				t.Errorf("batch %d %s: %v", i, name, err)
				continue
			}
			for _, rendition := range []string{"main", "fallback"} {
				if got := countHLSFrames(t, filepath.Join(dir, rendition+".m3u8")); got != frames {
					t.Errorf("batch %d %s: %s has %d frames, want %d", i, name, rendition, got, frames)
				}
			}
		}
	}
}

func countHLSFrames(t *testing.T, playlist string) int {
	t.Helper()
	//nolint:gosec // Test-owned path.
	raw, err := exec.CommandContext(t.Context(), "ffprobe", "-v", "error", "-select_streams", "v:0", "-count_packets",
		"-show_entries", "stream=nb_read_packets", "-of", "default=nokey=1:noprint_wrappers=1", playlist).Output()
	if err != nil {
		t.Fatal(err)
	}
	line, _, _ := strings.Cut(strings.TrimSpace(string(raw)), "\n")
	count, err := strconv.Atoi(strings.TrimSpace(line))
	if err != nil {
		t.Fatalf("frame count %q: %v", raw, err)
	}
	return count
}
