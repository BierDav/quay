package media

import (
	"math"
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

func TestFragmentPlaylistLastsAsLongAsItsFiles(t *testing.T) {
	t.Parallel()
	names := map[string]string{
		"init-audio-0.mp4":           "part-1-init-audio-0.mp4",
		"segment-audio-0-000006.m4s": "part-1-segment-audio-0-000006.m4s",
		"segment-audio-0-000007.m4s": "part-1-segment-audio-0-000007.m4s",
	}
	if _, err := (fragmentPlaylist{}).appendBatch(zeroLengthAudioBatch, names, false, true); err == nil {
		t.Fatal("a segment without a length was accepted")
	}
	const frame = 1024.0 / 48000
	for length, last := range map[float64]string{2.005333 + frame: "0.021333", 2.005333: "0.001000"} {
		text, err := lasting(zeroLengthAudioBatch, length)
		if err != nil {
			t.Fatal(err)
		}
		playlist, err := fragmentPlaylist{}.appendBatch(text, names, false, true)
		if err != nil {
			t.Fatal(err)
		}
		if want := "#EXT-X-MAP:URI=\"part-1-init-audio-0.mp4\"\n#EXTINF:2.005333,\npart-1-segment-audio-0-000006.m4s\n" +
			"#EXTINF:" + last + ",\npart-1-segment-audio-0-000007.m4s\n"; playlist.Entries != want {
			t.Fatalf("entries:\n%s\nwant:\n%s", playlist.Entries, want)
		}
		if math.Abs(playlist.Seconds-length) > 0.0011 {
			t.Fatalf("seconds = %v, want %v", playlist.Seconds, length)
		}
	}
	negative, err := lasting(strings.Replace(zeroLengthAudioBatch, "#EXTINF:2.005333,", "#EXTINF:-1,", 1), 1)
	if err == nil {
		_, err = fragmentPlaylist{}.appendBatch(negative, names, false, true)
	}
	if err == nil {
		t.Fatal("a negative length was accepted")
	}
}
