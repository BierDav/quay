package media

import (
	"errors"
	"fmt"
	"math"
	"strconv"
	"strings"
)

// fragmentPlaylist records only output referenced by a committed input batch.
// A new FFmpeg run can change the initialization section and timestamp base.
type fragmentPlaylist struct {
	DecodeEnds map[uint32]int64
	// Lead is how far the times of its pictures are ahead of the source's, in
	// seconds. It stays the same through all batches (see pictureTimes.place).
	Lead     *float64
	Sequence uint32
	InitID   string
	InitName string
	Sizes    []int64 // of the last segments in Entries, all of them since they are kept
	Target   int
	Seconds  float64
	Entries  string
}

// lasting makes the segments in one batch's playlist text add up to seconds,
// how long the batch plays, by the length of the last one. FFmpeg measures the
// others from one to the next, but adds up packets for the last. FFmpeg 5.1
// leaves out those it knows no length of, down to `#EXTINF:0.000000`.
func lasting(text string, seconds float64) (string, error) {
	lines := strings.Split(text, "\n")
	last := -1
	var others, length float64
	for i, line := range lines {
		value, found := strings.CutPrefix(line, "#EXTINF:")
		if !found {
			continue
		}
		others += length
		value, _, _ = strings.Cut(value, ",")
		var err error
		if length, err = strconv.ParseFloat(value, 64); err != nil {
			return "", fmt.Errorf("invalid length in a fragment playlist: %w", err)
		}
		last = i
	}
	if last < 0 {
		return "", errors.New("fragment playlist without media")
	}
	// Pictures shown out of order can leave nothing for a segment of one or two.
	lines[last] = fmt.Sprintf("#EXTINF:%.6f,", max(seconds-others, 0.001))
	return strings.Join(lines, "\n"), nil
}

// bitrates returns the bit rates over every batch so far.
func (p fragmentPlaylist) bitrates() bitrates {
	var durations []float64
	for line := range strings.SplitSeq(p.Entries, "\n") {
		if value, ok := strings.CutPrefix(line, "#EXTINF:"); ok {
			value, _, _ = strings.Cut(value, ",")
			duration, _ := strconv.ParseFloat(value, 64) // appendBatch checked it.
			durations = append(durations, duration)
		}
	}
	return segmentBitrates(durations[len(durations)-len(p.Sizes):], p.Sizes, float64(p.Target))
}

// appendBatch adds the entries of one batch's playlist text, naming files by
// names. The init section in force stays with reuseInit. Without it, a new one
// starts, after a discontinuity unless it continues the same encoding.
func (p fragmentPlaylist) appendBatch(text string, names map[string]string, reuseInit, discontinuity bool) (fragmentPlaylist, error) {
	var entries strings.Builder
	var durationLine string
	segments := 0
	for raw := range strings.SplitSeq(text, "\n") {
		line := strings.TrimSpace(raw)
		switch {
		case strings.HasPrefix(line, "#EXT-X-MAP:"):
			_, rest, found := strings.Cut(line, "URI=\"")
			name, _, closed := strings.Cut(rest, "\"")
			if !found || !closed || names[name] == "" {
				return fragmentPlaylist{}, errors.New("invalid fragment playlist initialization")
			}
			fmt.Fprintf(&entries, "#EXT-X-MAP:URI=%q\n", names[name])
		case strings.HasPrefix(line, "#EXTINF:"):
			durationLine = line
		case line != "" && !strings.HasPrefix(line, "#"):
			value, _, _ := strings.Cut(strings.TrimPrefix(durationLine, "#EXTINF:"), ",")
			duration, err := strconv.ParseFloat(value, 64)
			if err != nil || duration <= 0 || math.IsNaN(duration) || math.IsInf(duration, 0) || names[line] == "" {
				return fragmentPlaylist{}, errors.New("invalid fragment playlist media entry")
			}
			p.Target = max(p.Target, int(math.Ceil(duration)))
			p.Seconds += duration
			fmt.Fprintf(&entries, "%s\n%s\n", durationLine, names[line])
			durationLine = ""
			segments++
		}
	}
	if segments == 0 || !strings.HasPrefix(entries.String(), "#EXT-X-MAP:") || durationLine != "" {
		return fragmentPlaylist{}, errors.New("incomplete fragment playlist")
	}
	batch := entries.String()
	if reuseInit {
		// The existing map remains in force throughout this continuous timeline.
		_, batch, _ = strings.Cut(batch, "\n")
	} else if p.Entries != "" && discontinuity {
		p.Entries += "#EXT-X-DISCONTINUITY\n"
	}
	p.Entries += batch
	return p, nil
}

func (p fragmentPlaylist) render(complete bool) string {
	kind, end := "EVENT", ""
	if complete {
		kind, end = "VOD", "#EXT-X-ENDLIST\n"
	}
	return fmt.Sprintf("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%d\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:%s\n%s%s", p.Target, kind, p.Entries, end)
}
