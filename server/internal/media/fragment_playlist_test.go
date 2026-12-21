package media

import (
	"encoding/binary"
	"errors"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// FFmpeg 5.1 ended this batch's audio playlists with a one-packet segment of no
// length (Psych S3E11 on 2026-12-20), which stalled the upload for good.
const zeroLengthAudioBatch = `#EXTM3U
#EXT-X-VERSION:7
#EXT-X-TARGETDURATION:2
#EXT-X-MEDIA-SEQUENCE:0
#EXT-X-PLAYLIST-TYPE:VOD
#EXT-X-MAP:URI="init-audio-0.mp4"
#EXTINF:2.005333,
segment-audio-0-000006.m4s
#EXTINF:0.000000,
segment-audio-0-000007.m4s
#EXT-X-ENDLIST
`

func TestFragmentPlaylistMeasuresZeroLengthSegment(t *testing.T) {
	t.Parallel()
	names := map[string]string{
		"init-audio-0.mp4":           "part-1-init-audio-0.mp4",
		"segment-audio-0-000006.m4s": "part-1-segment-audio-0-000006.m4s",
		"segment-audio-0-000007.m4s": "part-1-segment-audio-0-000007.m4s",
	}
	var asked []string
	measure := func(name string) (float64, error) {
		asked = append(asked, name)
		return 1024.0 / 48000, nil
	}
	playlist, err := fragmentPlaylist{}.appendBatch(zeroLengthAudioBatch, names, false, measure)
	if err != nil {
		t.Fatal(err)
	}
	if len(asked) != 1 || asked[0] != "segment-audio-0-000007.m4s" {
		t.Fatalf("measured %v, want only the segment without a length", asked)
	}
	if !strings.Contains(playlist.Entries, "#EXTINF:0.021333,\npart-1-segment-audio-0-000007.m4s\n") {
		t.Fatalf("entries do not carry the measured length:\n%s", playlist.Entries)
	}
	if want := 2.005333 + 1024.0/48000; math.Abs(playlist.Seconds-want) > 1e-9 {
		t.Fatalf("seconds = %v, want %v", playlist.Seconds, want)
	}

	failed := func(string) (float64, error) { return 0, errFragmentTimeline }
	if _, err := (fragmentPlaylist{}).appendBatch(zeroLengthAudioBatch, names, false, failed); err == nil {
		t.Fatal("a segment that cannot be measured was accepted")
	}
	negative := strings.Replace(zeroLengthAudioBatch, "#EXTINF:0.000000,", "#EXTINF:-1,", 1)
	if _, err := (fragmentPlaylist{}).appendBatch(negative, names, false, measure); err == nil {
		t.Fatal("a negative length was accepted")
	}
}

func TestTrailingFragmentSeconds(t *testing.T) {
	t.Parallel()
	box := testFragmentBox
	u32 := func(values ...uint32) []byte {
		out := make([]byte, 0, 4*len(values))
		for _, v := range values {
			out = binary.BigEndian.AppendUint32(out, v)
		}
		return out
	}
	// tkhd v0: version and flags, creation, modification, track ID; mdhd v0: the same, then the timescale.
	track := box("trak", append(box("tkhd", u32(0, 0, 0, 1)), box("mdia", box("mdhd", u32(0, 0, 0, 48000)))...))
	init := box("moov", track)
	// As FFmpeg 5.1 stored it: one packet at 672768 with no duration (tfhd's default is 0), tfdt version 1.
	traf := append(box("tfhd", u32(0x020038, 1, 0, 0x163, 0x02000000)), box("tfdt", u32(0x01000000, 0, 672768))...)
	segment := box("moof", box("traf", append(traf, box("trun", u32(1, 1, 0x6c))...)))

	seconds, err := trailingFragmentSeconds(init, segment, map[uint32]fragmentTrackRange{1: {End: 672768 + 1024}})
	if err != nil || math.Abs(seconds-1024.0/48000) > 1e-12 {
		t.Fatalf("seconds = %v, %v, want one AAC frame", seconds, err)
	}
	for name, tracks := range map[string]map[uint32]fragmentTrackRange{
		"no end for the track": {2: {End: 700000}},
		"an end at its start":  {1: {End: 672768}},
	} {
		if _, err := trailingFragmentSeconds(init, segment, tracks); !errors.Is(err, errFragmentTimeline) {
			t.Fatalf("%s returned %v", name, err)
		}
	}
}

// trailingFragmentSeconds agrees with the length FFmpeg's HLS muxer gives a
// last segment it does measure.
func TestTrailingFragmentSecondsMatchesFFmpeg(t *testing.T) {
	t.Parallel()
	needTools(t)
	dir := t.TempDir()
	//nolint:gosec // Fixed test command.
	command := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=5",
		"-c:a", "aac", "-b:a", "128k", "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod", "-hls_segment_type", "fmp4",
		"-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", filepath.Join(dir, "segment-%d.m4s"), filepath.Join(dir, "audio.m3u8"))
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("ffmpeg: %v\n%s", err, output)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	text, err := root.ReadFile("audio.m3u8")
	if err != nil {
		t.Fatal(err)
	}
	files, _ := playlistFiles(string(text))
	tracks, _, err := fragmentTrackRanges(t.Context(), root, files)
	if err != nil {
		t.Fatal(err)
	}
	init, err := root.ReadFile(files[0])
	if err != nil {
		t.Fatal(err)
	}
	last := files[len(files)-1]
	segment, err := root.ReadFile(last)
	if err != nil {
		t.Fatal(err)
	}
	seconds, err := trailingFragmentSeconds(init, segment, tracks)
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(string(text)), "\n")
	var listed float64
	for i, line := range lines {
		if line == last {
			value, _, _ := strings.Cut(strings.TrimPrefix(lines[i-1], "#EXTINF:"), ",")
			if listed, err = strconv.ParseFloat(value, 64); err != nil {
				t.Fatal(err)
			}
		}
	}
	// The muxer measures to the last packet's end as well, give or take a frame of rounding.
	if listed <= 0 || math.Abs(seconds-listed) > 0.03 {
		t.Fatalf("%s measures %v s, the playlist says %v s:\n%s", last, seconds, listed, text)
	}
}
