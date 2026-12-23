package media

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"os/exec"
	"strconv"
)

// encodedAudioRate is the sample rate of audio encoded for a fragmented upload.
const encodedAudioRate = 48_000

// audioSpan is when a batch's part of a source track plays, in seconds on the
// timeline all batches share.
type audioSpan struct{ start, end float64 }

// alignAudio sets how many samples of each encoded rendition a batch makes.
//
// Every batch is encoded on its own. An encoder pads its input to whole frames
// and AAC adds one before it, so left alone a track gets some 30 ms longer
// than its source with every batch: 15 seconds by the end of a film. Counting
// whole frames up to where the source ends keeps it within half a frame.
func (cp *fragmentCheckpoint) alignAudio(ctx context.Context, audio audioPlan, source func() io.Reader) error {
	var spans []audioSpan
	for i := range audio {
		rendition := &audio[i]
		if rendition.Copy {
			continue
		}
		if spans == nil {
			var err error
			if spans, err = fragmentAudioSpans(ctx, source()); err != nil {
				return err
			}
		}
		if rendition.Source >= len(spans) {
			return errFragmentTimeline
		}
		span := spans[rendition.Source]
		var made float64
		if previous, ok := cp.Media[rendition.stem()+".m3u8"]; ok {
			made = float64(previous.DecodeEnds[1]) / encodedAudioRate
		} else if cp.Media != nil {
			continue // muxed with the video
		} else {
			if cp.AudioStarts == nil {
				cp.AudioStarts = make(map[int]float64)
			}
			cp.AudioStarts[rendition.Source] = span.start
		}
		start, ok := cp.AudioStarts[rendition.Source]
		if !ok {
			continue // begun before this correction existed
		}
		// Frames FFmpeg's encoders make of a number of samples.
		frame, extra := 1024.0, 1.0
		if rendition.surround() {
			frame, extra = 1536, 0
		}
		frames := math.Round((span.end - start - made) * encodedAudioRate / frame)
		rendition.samples = int64((max(frames, extra+1) - extra) * frame)
	}
	return nil
}

// fragmentAudioSpans reads when each audio track of a batch plays.
func fragmentAudioSpans(ctx context.Context, source io.Reader) ([]audioSpan, error) {
	command := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-protocol_whitelist", "pipe", "-f", "mov", "-i", "pipe:0",
		"-select_streams", "a", "-show_entries", "stream=index:packet=stream_index,pts_time,duration_time", "-of", "json")
	command.Stdin = source
	raw, err := command.Output()
	if err != nil {
		return nil, fmt.Errorf("probe the audio of a fragment batch: %w", err)
	}
	var result struct {
		Streams []struct{ Index int }
		Packets []struct {
			Stream   int    `json:"stream_index"`
			PTS      string `json:"pts_time"`
			Duration string `json:"duration_time"`
		}
	}
	if err = json.Unmarshal(raw, &result); err != nil {
		return nil, err
	}
	tracks := make(map[int]int, len(result.Streams))
	spans := make([]audioSpan, len(result.Streams))
	for i, stream := range result.Streams {
		tracks[stream.Index] = i
		spans[i] = audioSpan{start: math.Inf(1), end: math.Inf(-1)}
	}
	for _, packet := range result.Packets {
		pts, parseErr := strconv.ParseFloat(packet.PTS, 64)
		if parseErr != nil {
			return nil, errFragmentTimeline
		}
		duration, _ := strconv.ParseFloat(packet.Duration, 64) // missing for some last packets
		span := &spans[tracks[packet.Stream]]
		span.start = min(span.start, pts)
		span.end = max(span.end, pts+duration)
	}
	for _, span := range spans {
		if span.end <= span.start {
			return nil, errFragmentTimeline
		}
	}
	return spans, nil
}
