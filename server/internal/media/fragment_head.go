package media

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"os"
	"os/exec"
	"strconv"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Keep this cap in sync with ReservedMediaBytes and HotMediaBytes. The
// triggering PATCH is already in memory and never needs a staged copy.
const maxFragmentHeadBytes = 128 << 20

// The API node encoded cropped 1080p H.264 plus the fallback at 0.70×
// realtime under load. Three typical Ferry batches cover 42 seconds and
// take about 60 seconds to encode. Cap the crop at 45 seconds to leave
// room for probing, storage and the commit within fragmentBatchTimeout.
const (
	fragmentHeadSeconds    = 40
	maxFragmentCropSeconds = 45
)

// The worker has a separate encoding budget. Only the synchronous PATCH
// path needs these limits on the cost of encoding the main rendition.
func canCropFragmentHead(probe probeResult, seconds float64) bool {
	if seconds <= 0 || seconds > maxFragmentCropSeconds {
		return false
	}
	for _, stream := range probe.Streams {
		if stream.Type == "video" && stream.Disposition.AttachedPic == 0 {
			return stream.Codec == "h264" && stream.Width > 0 && stream.Width <= 1920 && stream.Height > 0 && stream.Height <= 1080
		}
	}
	return false
}

// fragmentHead commits each held batch with its tus offset. The first
// publication reads the original fragments in order, with just one init.
// Cleanup commits with publication so a failed PATCH can replay the head.
func (s *Service) fragmentHead(ctx context.Context, q *sqlcgen.Queries, video sqlcgen.Video, init, batch []byte, cp *fragmentCheckpoint) (sqlcgen.FinishPackagedVideoParams, error) {
	var out sqlcgen.FinishPackagedVideoParams
	offset := video.ReceivedBytes
	end := offset + int64(len(batch))
	seconds, err := fragmentVideoSeconds(ctx, init, batch)
	if err != nil {
		return out, errors.Join(ErrUploadInput, err)
	}
	cp.HeadSeconds += seconds
	if end < video.SizeBytes && cp.HeadSeconds < fragmentHeadSeconds && end-int64(len(init)) <= maxFragmentHeadBytes && len(cp.HeldOffsets) < 32 {
		key := offsetChunkKey(video.ID, offset)
		if err = s.Storage.Put(ctx, key, bytes.NewReader(batch), int64(len(batch)), "application/octet-stream"); err != nil {
			return out, err
		}
		cp.HeldOffsets = append(cp.HeldOffsets, offset)
		return out, nil
	}
	file, err := os.CreateTemp(s.FragmentScratch, "quay-head-*.mp4")
	if err != nil {
		return out, err
	}
	defer func() { _ = file.Close(); _ = os.Remove(file.Name()) }()
	if _, err = file.Write(init); err != nil {
		return out, err
	}
	for i, start := range cp.HeldOffsets {
		next := offset
		if i+1 < len(cp.HeldOffsets) {
			next = cp.HeldOffsets[i+1]
		}
		object, _, _, getErr := s.Storage.Get(ctx, offsetChunkKey(video.ID, start))
		if getErr != nil {
			return out, getErr
		}
		n, copyErr := io.Copy(file, object)
		_ = object.Close()
		if copyErr != nil {
			return out, copyErr
		}
		if n != next-start {
			return out, io.ErrUnexpectedEOF
		}
	}
	if _, err = file.Write(batch); err != nil {
		return out, err
	}
	if len(cp.HeldOffsets) > 0 {
		if err = q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: chunkPrefix(video.ID), Prefix: true}); err != nil {
			return out, err
		}
	}
	// A storage cap can force publication before the opening is long
	// enough. Only a genuinely complete short video may use a shorter sample.
	cp.CompleteHead = end == video.SizeBytes
	cp.HeldOffsets = nil
	return s.packageFragments(ctx, video.ID, int64(len(init)), func() io.Reader { return io.NewSectionReader(file, 0, end) }, cp)
}

// Measure the video packets in this PATCH alone. The container duration can
// include previous batches because their timestamps share one timeline.
func fragmentVideoSeconds(ctx context.Context, init, batch []byte) (float64, error) {
	cmd := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-protocol_whitelist", "pipe", "-f", "mov", "-i", "pipe:0", "-select_streams", "V:0", "-show_entries", "packet=dts_time,duration_time", "-of", "json")
	cmd.Stdin = io.MultiReader(bytes.NewReader(init), bytes.NewReader(batch))
	raw, err := cmd.Output()
	if err != nil {
		return 0, err
	}
	var result struct {
		Packets []struct {
			DTS      string `json:"dts_time"`
			Duration string `json:"duration_time"`
		}
	}
	if err = json.Unmarshal(raw, &result); err != nil {
		return 0, err
	}
	first, last := math.Inf(1), math.Inf(-1)
	for _, packet := range result.Packets {
		dts, parseErr := strconv.ParseFloat(packet.DTS, 64)
		if parseErr != nil {
			return 0, errFragmentTimeline
		}
		duration, _ := strconv.ParseFloat(packet.Duration, 64)
		first = min(first, dts)
		last = max(last, dts+duration)
	}
	seconds := last - first
	if seconds <= 0 || math.IsInf(seconds, 0) || math.IsNaN(seconds) {
		return 0, errFragmentTimeline
	}
	return seconds, nil
}
