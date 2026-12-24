package media

import (
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"strconv"
)

var errFragmentTimeline = errors.New("invalid fragmented MP4 output timeline")

// walkMP4Boxes visits the immediate children of an ISO BMFF container. The
// payload slices alias data so callers can update fields without resizing boxes.
func walkMP4Boxes(data []byte, visit func(string, []byte) error) error {
	for len(data) != 0 {
		if len(data) < 8 {
			return errFragmentTimeline
		}
		header := 8
		size := uint64(binary.BigEndian.Uint32(data))
		if size == 1 {
			header = 16
			if len(data) < header {
				return errFragmentTimeline
			}
			size = binary.BigEndian.Uint64(data[8:])
		}
		if size < uint64(header) || size > uint64(len(data)) {
			return fmt.Errorf("box %q has size %d with %d bytes remaining: %w", data[4:8], size, len(data), errFragmentTimeline)
		}
		end := size
		kind := string(data[4:8])
		if err := visit(kind, data[header:end]); err != nil {
			return fmt.Errorf("%s: %w", kind, err)
		}
		data = data[end:]
	}
	return nil
}

// shiftSegmentTimeline adjusts each track in its own timescale. Both the
// decode time and the segment index must agree with the committed timeline.
func shiftSegmentTimeline(data []byte, shifts map[uint32]int64, sequence *uint32) error {
	// FFmpeg restarts mfhd numbering on each invocation. A segment can
	// contain several movie fragments, each with its own sequence number.
	next := *sequence
	err := walkMP4Boxes(data, func(kind string, box []byte) error {
		switch kind {
		case "sidx":
			if len(box) < 16 {
				return errFragmentTimeline
			}
			return shiftMP4Time(box[12:], box[0], shifts[binary.BigEndian.Uint32(box[4:])])
		case "moof":
			found := false
			walkErr := walkMP4Boxes(box, func(kind string, child []byte) error {
				switch kind {
				case "mfhd":
					if found || len(child) != 8 || binary.BigEndian.Uint32(child) != 0 || next == math.MaxUint32 {
						return errFragmentTimeline
					}
					found = true
					next++
					binary.BigEndian.PutUint32(child[4:], next)
				case "traf":
					return shiftTrackTimeline(child, shifts)
				}
				return nil
			})
			if walkErr != nil {
				return walkErr
			}
			if !found {
				return errFragmentTimeline
			}
		}
		return nil
	})
	if err != nil {
		return err
	}
	if next == *sequence {
		return errFragmentTimeline
	}
	*sequence = next
	return nil
}

func shiftTrackTimeline(data []byte, shifts map[uint32]int64) error {
	var track uint32
	return walkMP4Boxes(data, func(kind string, box []byte) error {
		switch kind {
		case "tfhd":
			if len(box) < 8 {
				return errFragmentTimeline
			}
			track = binary.BigEndian.Uint32(box[4:])
		case "tfdt":
			if len(box) < 8 || track == 0 {
				return errFragmentTimeline
			}
			delta, ok := shifts[track]
			if !ok {
				return fmt.Errorf("track %d is missing from decode ranges %v: %w", track, shifts, errFragmentTimeline)
			}
			return shiftMP4Time(box[4:], box[0], delta)
		}
		return nil
	})
}

func shiftMP4Time(field []byte, version byte, delta int64) error {
	var current, limit uint64
	switch {
	case version == 0 && len(field) >= 4:
		current, limit = uint64(binary.BigEndian.Uint32(field)), math.MaxUint32
	case version == 1 && len(field) >= 8:
		current, limit = binary.BigEndian.Uint64(field), math.MaxUint64
	default:
		return fmt.Errorf("timestamp version %d with %d bytes: %w", version, len(field), errFragmentTimeline)
	}
	if delta >= 0 {
		add := uint64(delta)
		if add > limit-current {
			return errFragmentTimeline
		}
		current += add
	} else {
		subtract := uint64(-(delta + 1)) + 1 //nolint:gosec // This branch has a negative delta, including MinInt64.
		if subtract > current {
			return errFragmentTimeline
		}
		current -= subtract
	}
	if version == 0 {
		binary.BigEndian.PutUint32(field, uint32(current)) //nolint:gosec // The version-specific limit bounds current.
	} else {
		binary.BigEndian.PutUint64(field, current)
	}
	return nil
}

// fragmentInitID compares decoder parameters and fragment defaults. FFmpeg's
// per-batch edit lists and estimated bitrates do not affect decoder compatibility.
// AC-3 and E-AC-3 have no extradata; their parameters are in a box of their own.
func fragmentInitID(init []byte, streams []json.RawMessage) (string, error) {
	if len(streams) == 0 {
		return "", errFragmentTimeline
	}
	h := sha256.New()
	dolbyConfig := false
	_, err := mapMP4Boxes(init, func(kind string, box []byte) ([]byte, error) {
		if kind == "dac3" || kind == "dec3" {
			dolbyConfig = true
			_, _ = h.Write(box)
		}
		return box, nil
	})
	if err != nil {
		return "", err
	}
	for _, stream := range streams {
		var config struct {
			Codec string `json:"codec_name"`
			Hash  string `json:"extradata_hash"`
		}
		if err = json.Unmarshal(stream, &config); err != nil {
			return "", err
		}
		if config.Hash == "" && (!dolbyConfig || (config.Codec != "ac3" && config.Codec != "eac3")) {
			return "", nil
		}
		_, _ = h.Write(stream)
	}
	found := false
	err = walkMP4Boxes(init, func(kind string, box []byte) error {
		if kind != "moov" {
			return nil
		}
		return walkMP4Boxes(box, func(child string, payload []byte) error {
			if child == "mvex" {
				found = true
				_, _ = h.Write(payload)
			}
			return nil
		})
	})
	if err != nil {
		return "", err
	}
	if !found {
		return "", errFragmentTimeline
	}
	return fmt.Sprintf("%x", h.Sum(nil)), nil
}

// fragmentTrackRanges reads decode times and durations in each output track's
// own time base. Ignore the per-batch presentation edits because tfdt and
// sidx store raw media times. Applying those edits here introduces jitter.
func fragmentTrackRanges(ctx context.Context, root *os.Root, names []string) (map[uint32]fragmentTrackRange, string, error) {
	source := &chainReader{ctx: ctx, names: names, open: func(_ context.Context, name string) (io.ReadCloser, error) {
		return root.Open(name)
	}}
	defer func() { _ = source.Close() }()
	command := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_data_hash", "sha256", "-show_entries",
		"stream=index,id,codec_name,codec_tag_string,time_base,width,height,pix_fmt,sample_rate,channels,channel_layout,extradata_hash:packet=stream_index,dts,duration", "-of", "json", "-ignore_editlist", "1", "-f", "mov", "-i", "pipe:0")
	command.Stdin = source
	raw, err := command.Output()
	if err != nil {
		return nil, "", fmt.Errorf("probe packaged fragment timeline: %w", err)
	}
	var metadata struct{ Streams []json.RawMessage }
	if err = json.Unmarshal(raw, &metadata); err != nil {
		return nil, "", err
	}
	init, err := root.ReadFile(names[0])
	if err != nil {
		return nil, "", err
	}
	identity, err := fragmentInitID(init, metadata.Streams)
	if err != nil {
		return nil, "", err
	}
	ranges, err := parseFragmentTrackRanges(raw)
	return ranges, identity, err
}

func parseFragmentTrackRanges(raw []byte) (map[uint32]fragmentTrackRange, error) {
	var result struct {
		Streams []struct {
			Index int
			ID    string
		}
		Packets []struct {
			StreamIndex int `json:"stream_index"`
			DTS         *int64
			Duration    *int64
		}
	}
	if err := json.Unmarshal(raw, &result); err != nil {
		return nil, err
	}
	ids := make(map[int]uint32, len(result.Streams))
	for _, stream := range result.Streams {
		id, err := strconv.ParseUint(stream.ID, 0, 32)
		if err != nil || id == 0 {
			return nil, errFragmentTimeline
		}
		ids[stream.Index] = uint32(id)
	}
	ranges := make(map[uint32]fragmentTrackRange, len(ids))
	latest := make(map[uint32]int64, len(ids))
	steps := make(map[uint32]int64, len(ids))
	for _, packet := range result.Packets {
		id := ids[packet.StreamIndex]
		if id == 0 || packet.DTS == nil {
			return nil, errFragmentTimeline
		}
		dts := *packet.DTS
		track, seen := ranges[id]
		if !seen {
			track = fragmentTrackRange{First: dts, End: math.MinInt64}
			latest[id] = dts
		} else {
			track.First = min(track.First, dts)
			if dts > latest[id] {
				steps[id], latest[id] = dts-latest[id], dts
			}
		}
		// FFprobe 5 can omit the first AAC packet's duration. Its DTS
		// still establishes the start, and a later packet establishes the end.
		if packet.Duration != nil && *packet.Duration != 0 {
			duration := *packet.Duration
			if duration < 0 || dts > math.MaxInt64-duration {
				return nil, errFragmentTimeline
			}
			track.End = max(track.End, dts+duration)
		}
		ranges[id] = track
	}
	if len(ranges) == 0 || len(ranges) != len(ids) {
		return nil, errFragmentTimeline
	}
	for id, track := range ranges {
		// FFprobe 5 gives no packet of a cropped picture a duration, because x264
		// writes the time base as its frame rate. The last one then lasts as long
		// as the one before.
		if track.End == math.MinInt64 && steps[id] > 0 {
			track.End = latest[id] + steps[id]
			ranges[id] = track
		}
		if track.End <= latest[id] {
			return nil, fmt.Errorf("track %d has no duration for its final packet: %w", id, errFragmentTimeline)
		}
	}
	return ranges, nil
}

type fragmentTrackRange struct {
	First int64
	End   int64
}

// trailingFragmentSeconds measures how long the last segment of a batch plays:
// from its first decode time (tfdt) to the end its track reaches in the batch
// (tracks, in each track's timescale from init's mdhd, as fragmentTrackRanges
// reads them). FFmpeg 5.1 can end a batch's audio with a one-packet segment
// that stores no duration for that packet and gets `#EXTINF:0.000000`; the
// batch's end still accounts for the packet, and the next batch starts there.
func trailingFragmentSeconds(init, segment []byte, tracks map[uint32]fragmentTrackRange) (float64, error) {
	timescales := make(map[uint32]uint32)
	err := walkMP4Boxes(init, func(kind string, moov []byte) error {
		if kind != "moov" {
			return nil
		}
		return walkMP4Boxes(moov, func(kind string, trak []byte) error {
			if kind != "trak" {
				return nil
			}
			return readTrackTimescale(trak, timescales)
		})
	})
	if err != nil {
		return 0, err
	}
	starts := make(map[uint32]int64)
	err = walkMP4Boxes(segment, func(kind string, moof []byte) error {
		if kind != "moof" {
			return nil
		}
		return walkMP4Boxes(moof, func(kind string, traf []byte) error {
			if kind != "traf" {
				return nil
			}
			return readTrackStart(traf, starts)
		})
	})
	if err != nil {
		return 0, err
	}
	seconds := 0.0
	for track, start := range starts {
		batch, ok := tracks[track]
		end := batch.End
		scale := timescales[track]
		if !ok || scale == 0 || end <= start {
			return 0, fmt.Errorf("track %d has no length in its batch: %w", track, errFragmentTimeline)
		}
		seconds = max(seconds, float64(end-start)/float64(scale))
	}
	if seconds <= 0 {
		return 0, errFragmentTimeline
	}
	return seconds, nil
}

// readTrackTimescale records a trak's track ID with its media timescale.
func readTrackTimescale(trak []byte, timescales map[uint32]uint32) error {
	var track, scale uint32
	err := walkMP4Boxes(trak, func(kind string, box []byte) error {
		switch kind {
		case "tkhd":
			// Version and flags, creation and modification times, then the track ID.
			offset := 12
			if len(box) > 0 && box[0] == 1 {
				offset = 20
			}
			if len(box) < offset+4 {
				return errFragmentTimeline
			}
			track = binary.BigEndian.Uint32(box[offset:])
		case "mdia":
			return walkMP4Boxes(box, func(kind string, mdhd []byte) error {
				if kind != "mdhd" {
					return nil
				}
				offset := 12
				if len(mdhd) > 0 && mdhd[0] == 1 {
					offset = 20
				}
				if len(mdhd) < offset+4 {
					return errFragmentTimeline
				}
				scale = binary.BigEndian.Uint32(mdhd[offset:])
				return nil
			})
		}
		return nil
	})
	if err != nil {
		return err
	}
	if track == 0 || scale == 0 {
		return errFragmentTimeline
	}
	timescales[track] = scale
	return nil
}

// readTrackStart records the earliest decode time of a traf's track.
func readTrackStart(traf []byte, starts map[uint32]int64) error {
	var track uint32
	return walkMP4Boxes(traf, func(kind string, box []byte) error {
		switch kind {
		case "tfhd":
			if len(box) < 8 {
				return errFragmentTimeline
			}
			track = binary.BigEndian.Uint32(box[4:])
		case "tfdt":
			if track == 0 || len(box) < 8 {
				return errFragmentTimeline
			}
			var start uint64
			switch {
			case box[0] == 1 && len(box) >= 12:
				start = binary.BigEndian.Uint64(box[4:])
			case box[0] == 0:
				start = uint64(binary.BigEndian.Uint32(box[4:]))
			default:
				return errFragmentTimeline
			}
			if start > math.MaxInt64 {
				return errFragmentTimeline
			}
			if previous, ok := starts[track]; !ok || int64(start) < previous {
				starts[track] = int64(start)
			}
		}
		return nil
	})
}
