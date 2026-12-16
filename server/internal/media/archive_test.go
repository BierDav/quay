package media

import (
	"slices"
	"testing"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestSortForPlaybackRestoresTheTimelineFirst(t *testing.T) {
	t.Parallel()
	names := []string{
		"audio-0.m3u8", "audio-1.m3u8", "init-audio-0.mp4", "init-audio-1.mp4", "init-main.mp4", "main.m3u8", "master.m3u8",
		"segment-audio-0-000000.m4s", "segment-audio-0-000001.m4s", "segment-audio-0-000002.m4s",
		"segment-audio-1-000000.m4s", "segment-audio-1-000001.m4s", "segment-audio-1-000002.m4s",
		"segment-main-000000.m4s", "segment-main-000001.m4s", "segment-main-000002.m4s",
		"subtitles-0.m3u8", "subtitles-0.vtt",
	}
	entries := make([]sqlcgen.ListArchiveEntriesRow, len(names))
	for i, name := range names {
		entries[i].Name = name
	}
	sortForPlayback(entries)
	got := make([]string, len(entries))
	for i, entry := range entries {
		got[i] = entry.Name
	}
	want := []string{
		"audio-0.m3u8", "audio-1.m3u8", "init-audio-0.mp4", "init-audio-1.mp4", "init-main.mp4", "main.m3u8", "master.m3u8",
		"subtitles-0.m3u8", "subtitles-0.vtt",
		"segment-audio-0-000000.m4s", "segment-audio-1-000000.m4s", "segment-main-000000.m4s",
		"segment-audio-0-000001.m4s", "segment-audio-1-000001.m4s", "segment-main-000001.m4s",
		"segment-audio-0-000002.m4s", "segment-audio-1-000002.m4s", "segment-main-000002.m4s",
	}
	if !slices.Equal(got, want) {
		t.Fatalf("restore order\n got %v\nwant %v", got, want)
	}

	single := []sqlcgen.ListArchiveEntriesRow{{Name: "segment-000001.m4s"}, {Name: "segment-000000.m4s"}, {Name: "init.mp4"}}
	sortForPlayback(single)
	if single[0].Name != "init.mp4" || single[1].Name != "segment-000000.m4s" {
		t.Fatalf("single-rendition order is %v", single)
	}
}
