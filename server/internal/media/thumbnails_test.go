package media

import (
	"bytes"
	"image"
	"image/jpeg"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

var testCue = regexp.MustCompile(`(?m)^00:00:(\d\d)[.](\d{3}) --> .*\n(thumbnails-\d+[.]jpg)#xywh=(\d+),(\d+),(\d+),(\d+)$`)

// TestThumbnailsShowTheirMoment makes the thumbnails of a packaged video and
// compares each with the picture its package shows at the cue's time.
func TestThumbnailsShowTheirMoment(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	archive := &backfillArchive{files: make(map[string][]byte)}
	f.service.Archive = archive
	id, _ := storeLegacyPackage(t, f)
	playback, err := f.service.Playback(f.ctx, id, f.profile, f.token)
	if err != nil {
		t.Fatal(err)
	}
	if worked, makeErr := f.service.thumbnailNext(f.ctx, f.logger); makeErr != nil || !worked {
		t.Fatalf("make thumbnails: %t, %v", worked, makeErr)
	}
	if worked, makeErr := f.service.thumbnailNext(f.ctx, f.logger); makeErr != nil || worked {
		t.Fatalf("a video with thumbnails is made again: %t, %v", worked, makeErr)
	}

	index := f.streamText(t, playback, "thumbnails.vtt")
	cues := testCue.FindAllStringSubmatch(index, -1)
	// 36 seconds in segments of 6.
	if !strings.HasPrefix(index, "WEBVTT\n\n") || len(cues) != 6 {
		t.Fatalf("got %d cues:\n%s", len(cues), index)
	}
	sheet, err := jpeg.Decode(strings.NewReader(f.streamText(t, playback, cues[0][3])))
	if err != nil {
		t.Fatal(err)
	}
	// Five to a row, so the sixth starts a second one.
	if sheet.Bounds() != image.Rect(0, 0, 5*320, 2*180) {
		t.Fatalf("the sheet is %v", sheet.Bounds())
	}
	video := f.packageBytes(t, playback, "main.m3u8")
	for _, cue := range cues {
		number := func(i int) int {
			value, parseErr := strconv.Atoi(cue[i])
			if parseErr != nil {
				t.Fatal(parseErr)
			}
			return value
		}
		at := time.Duration(number(1))*time.Second + time.Duration(number(2))*time.Millisecond
		tile := image.Rect(number(4), number(5), number(4)+number(6), number(5)+number(7))
		if tile.Size() != image.Pt(320, 180) || !tile.In(sheet.Bounds()) {
			t.Fatalf("cue at %v shows %v", at, tile)
		}
		//nolint:gosec // Fixed flags with a synthetic video on stdin.
		command := exec.CommandContext(f.ctx, "ffmpeg", "-v", "error", "-f", "mov", "-i", "pipe:0", "-ss", strconv.FormatFloat(at.Seconds(), 'f', 3, 64),
			"-frames:v", "1", "-vf", "scale=320:180", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1")
		command.Stdin = bytes.NewReader(video)
		want, runErr := command.Output()
		if runErr != nil || len(want) != 3*320*180 {
			t.Fatalf("decode %v: %d bytes, %v", at, len(want), runErr)
		}
		if diff := meanDifference(sheet, tile, want); diff > 6 {
			t.Errorf("the thumbnail at %v differs from the video by %.1f of 255", at, diff)
		}
	}

	// They stay while the package itself is only in the archive.
	if _, worked, archiveErr := f.service.archiveNext(f.ctx, nil, f.logger); archiveErr != nil || !worked {
		t.Fatalf("archive: %t, %v", worked, archiveErr)
	}
	candidate, err := f.db.Queries().FindEvictionCandidate(f.ctx, sqlcgen.FindEvictionCandidateParams{PlayedBefore: time.Now().Add(time.Hour)})
	if err != nil {
		t.Fatal(err)
	}
	if evicted, evictErr := f.service.evict(f.ctx, candidate); evictErr != nil || !evicted {
		t.Fatalf("evict: %t, %v", evicted, evictErr)
	}
	reads := archive.reads.Load()
	if f.streamText(t, playback, "thumbnails.vtt") != index || archive.reads.Load() != reads {
		t.Fatal("an evicted package's thumbnails are read from the archive")
	}

	// They go with the video.
	if err = f.service.Delete(f.ctx, id); err != nil {
		t.Fatal(err)
	}
	f.service.cleanMedia(f.ctx, f.logger)
	left, err := f.storage.List(f.ctx, "thumbnails")
	if err != nil || len(left) != 0 {
		t.Fatalf("a deleted video left %v, %v", left, err)
	}
}

func TestThumbnailsOfAnUnreadablePackageWait(t *testing.T) {
	t.Parallel()
	f := newLiveFixture(t)
	id, _ := storeLegacyPackage(t, f)
	video := f.video(t, id)
	if err := f.storage.Remove(f.ctx, *video.S3Prefix+"/main.m3u8", false); err != nil {
		t.Fatal(err)
	}
	if worked, err := f.service.thumbnailNext(f.ctx, f.logger); err == nil || !worked {
		t.Fatalf("made thumbnails without a playlist: %t, %v", worked, err)
	}
	if worked, err := f.service.thumbnailNext(f.ctx, f.logger); err != nil || worked {
		t.Fatalf("tried again at once: %t, %v", worked, err)
	}
}

// packageBytes joins a rendition's segments into one fragmented MP4.
func (f *liveFixture) packageBytes(t *testing.T, playback PlaybackStart, playlist string) []byte {
	t.Helper()
	sections, err := parseVideoPlaylistSections(strings.NewReader(f.streamText(t, playback, playlist)))
	if err != nil || len(sections) != 1 {
		t.Fatalf("%s: %d sections, %v", playlist, len(sections), err)
	}
	data := f.streamText(t, playback, sections[0].init)
	var joined strings.Builder
	joined.WriteString(data)
	for _, segment := range sections[0].segments {
		joined.WriteString(f.streamText(t, playback, segment))
	}
	return []byte(joined.String())
}

func meanDifference(sheet image.Image, tile image.Rectangle, want []byte) float64 {
	sum := 0.0
	for i := 0; i < len(want); i += 3 {
		x, y := tile.Min.X+i/3%tile.Dx(), tile.Min.Y+i/3/tile.Dx()
		r, g, b, _ := sheet.At(x, y).RGBA()
		for j, channel := range []uint32{r, g, b} {
			sum += abs(float64(channel>>8) - float64(want[i+j]))
		}
	}
	return sum / float64(len(want))
}

func abs(n float64) float64 { return max(n, -n) }
