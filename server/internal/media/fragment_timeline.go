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
	"slices"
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

// fragmentTrackRanges reads the times and durations in each output track's
// own time base. Ignore the per-batch presentation edits because tfdt and
// sidx store raw media times. Applying those edits here introduces jitter.
func fragmentTrackRanges(ctx context.Context, root *os.Root, names []string) (map[uint32]fragmentTrackRange, string, error) {
	source := &chainReader{ctx: ctx, names: names, open: func(_ context.Context, name string) (io.ReadCloser, error) {
		return root.Open(name)
	}}
	defer func() { _ = source.Close() }()
	command := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-show_data_hash", "sha256", "-show_entries",
		"stream=index,id,codec_name,codec_tag_string,time_base,width,height,pix_fmt,sample_rate,channels,channel_layout,extradata_hash:packet=stream_index,pts,dts,duration", "-of", "json", "-ignore_editlist", "1", "-f", "mov", "-i", "pipe:0")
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
			PTS         *int64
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
		if id == 0 || packet.PTS == nil || packet.DTS == nil {
			return nil, errFragmentTimeline
		}
		dts := *packet.DTS
		track, seen := ranges[id]
		if !seen {
			track = fragmentTrackRange{First: dts, End: math.MinInt64, Shown: math.MaxInt64}
			latest[id] = dts
		} else {
			track.First = min(track.First, dts)
			if dts > latest[id] {
				steps[id], latest[id] = dts-latest[id], dts
			}
		}
		track.Packets++
		track.Shown = min(track.Shown, *packet.PTS)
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
	First   int64 // decode time
	End     int64 // decode time
	Shown   int64 // the earliest presentation time
	Packets int
}

// pictureTrack is the picture's track ID in the renditions FFmpeg writes.
const pictureTrack = 1

// maxPictureOverlap is how long before the end of one batch the next may begin,
// in seconds: less than a picture lasts, so that they stay in order.
const maxPictureOverlap = 0.005

// pictureTimes is when the pictures of a batch play in its source, in seconds.
type pictureTimes struct {
	// shown are their presentation times, in order.
	shown []float64
	// leading is how many of them play before the one that is decoded first.
	// They may need the batch before this one to be decoded.
	leading int
}

// probePictures reads the pictures of a batch that begin at byte from of its
// source or later.
func probePictures(ctx context.Context, input []string, source io.Reader, from int64) (pictureTimes, error) {
	args := append([]string{"-v", "error", "-ignore_editlist", "1"}, input...)
	args = append(args, "-select_streams", "V:0", "-show_entries", "packet=pts_time,pos", "-of", "json")
	//nolint:gosec // Fixed executable and flags, with stdin or a scratch file.
	command := exec.CommandContext(ctx, "ffprobe", args...)
	command.Stdin = source
	raw, err := command.Output()
	if err != nil {
		return pictureTimes{}, fmt.Errorf("probe the pictures of a fragment batch: %w", err)
	}
	var result struct {
		Packets []struct {
			PTS string `json:"pts_time"`
			Pos string
		}
	}
	if err = json.Unmarshal(raw, &result); err != nil {
		return pictureTimes{}, err
	}
	var pictures pictureTimes
	for _, packet := range result.Packets {
		pts, ptsErr := strconv.ParseFloat(packet.PTS, 64)
		pos, posErr := strconv.ParseInt(packet.Pos, 10, 64)
		if ptsErr != nil || posErr != nil {
			return pictureTimes{}, errFragmentTimeline
		}
		if pos >= from {
			pictures.shown = append(pictures.shown, pts)
		}
	}
	if len(pictures.shown) == 0 {
		return pictureTimes{}, errFragmentTimeline
	}
	first := pictures.shown[0]
	slices.Sort(pictures.shown)
	pictures.leading, _ = slices.BinarySearch(pictures.shown, first)
	return pictures, nil
}

// place says how far to move a rendition's pictures of this batch, so that each
// plays when it does in the source, and how far the rendition's times are ahead
// of the source's (see fragmentPlaylist.Lead).
//
// Put right after the batch before it, a batch would pass on every rounding,
// and also the length of the leading pictures its encoder left out. Its decode
// times are no measure: an encoder reorders the pictures in its own way.
func (p pictureTimes) place(previous fragmentPlaylist, track fragmentTrackRange, scale float64) (shift int64, lead float64) {
	first := p.shown[min(max(len(p.shown)-track.Packets, 0), p.leading)]
	end, continued := previous.DecodeEnds[pictureTrack]
	switch {
	case previous.Lead != nil:
		lead = *previous.Lead
	case continued: // begun before this was recorded
		lead = float64(end-track.First+track.Shown)/scale - p.shown[0]
	default:
		lead = float64(track.Shown)/scale - first
	}
	shift = int64(math.Round((first+lead)*scale)) - track.Shown
	if continued {
		// Where the last batch ends counts the length of its last picture, which
		// FFmpeg may have guessed. Waiting for that end would add the guesses up.
		shift = max(shift, end-int64(maxPictureOverlap*scale)-track.First)
	}
	return shift, lead
}

// trackTimescales reads the timescale of each track from its mdhd in init.
func trackTimescales(init []byte) (map[uint32]uint32, error) {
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
	return timescales, err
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
