package media

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// FragmentUploadFormat identifies tus uploads whose PATCH bodies end at MP4 box boundaries.
const FragmentUploadFormat = "fmp4-fragments-v1"

const fragmentBatchTimeout = 2 * time.Minute

var fragmentedInput = []string{"-protocol_whitelist", "pipe", "-f", "mov", "-i", "pipe:0"}

type fragmentCheckpoint struct {
	HeldOffsets   []int64
	HeadSeconds   float64
	CompleteHead  bool
	Crop          *model.VideoCrop
	CropConfident bool
	DolbyVision   bool
	// Audio is missing while nothing is published, and in checkpoints of
	// packages begun before surround sound was kept.
	Audio audioPlan
	// AudioStarts is when each source track begins, for alignAudio.
	AudioStarts map[int]float64
	Master      string
	Media       map[string]fragmentPlaylist
	Bytes       int64
}

// An existing playlist fixes the dimensions, including checkpoints from
// before crop detection. A nil crop is a decision too.
func (cp *fragmentCheckpoint) decideCrop(ctx context.Context, probe probeResult, source func() io.Reader) {
	if cp.Media != nil {
		return
	}
	// Dolby Vision always keeps its bars, regardless of the encode budget.
	if dolbyVision(probe) {
		cp.DolbyVision, cp.CropConfident = true, true
		return
	}
	if (cp.HeadSeconds < fragmentHeadSeconds && !cp.CompleteHead) || !canCropFragmentHead(probe, cp.HeadSeconds) {
		return
	}
	sampleCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	cp.Crop, cp.CropConfident = headCrop(sampleCtx, fragmentedInput, source(), probe)
}

func fragmentPrefix(id uuid.UUID) string { return videoPrefix(id) + "/fragments" }

// appendFragments commits the tus offset and visible playlists together after
// storing all referenced HLS objects. A failed FFmpeg run leaves both unchanged.
func (s *Service) appendFragments(ctx context.Context, video sqlcgen.Video, offset, length int64, source io.Reader) (sqlcgen.Video, error) {
	ctx, cancel := context.WithTimeout(ctx, fragmentBatchTimeout)
	defer cancel()
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockMediaSlot(ctx, slotID(video.TitleID, video.EpisodeID)); err != nil {
			return err
		}
		if err := q.LockUpload(ctx, video.ID); err != nil {
			return err
		}
		current, err := q.GetVideo(ctx, video.ID)
		if err != nil {
			return err
		}
		if current.State != model.VideoStateUploading || current.ReceivedBytes != offset {
			return ErrUploadConflict
		}
		if length < 0 || length > min(ChunkSize, current.SizeBytes-offset) {
			return ErrUploadInput
		}
		video = current
		if length == 0 {
			return nil
		}
		batch, err := io.ReadAll(io.LimitReader(source, length))
		if err != nil || int64(len(batch)) != length {
			return errors.Join(ErrUploadInput, err)
		}
		if _, splitErr := splitFragmentInput(batch, offset == 0); splitErr != nil {
			return errors.Join(ErrUploadInput, splitErr)
		}
		if offset == 0 {
			if length == current.SizeBytes {
				return ErrUploadInput
			}
			err = q.SaveFragmentInitialization(ctx, sqlcgen.SaveFragmentInitializationParams{VideoID: video.ID, Initialization: batch})
			if err == nil {
				video, err = q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: video.ID, ReceivedBytes: length})
			}
			return err
		}
		upload, err := q.GetFragmentUpload(ctx, video.ID)
		if err != nil {
			return err
		}
		var checkpoint fragmentCheckpoint
		if len(upload.Checkpoint) != 0 {
			if decodeErr := json.Unmarshal(upload.Checkpoint, &checkpoint); decodeErr != nil {
				return decodeErr
			}
		}
		end := offset + length
		var out sqlcgen.FinishPackagedVideoParams
		if checkpoint.Media == nil {
			out, err = s.fragmentHead(ctx, q, video, upload.Initialization, batch, &checkpoint)
		} else {
			out, err = s.packageFragments(ctx, video.ID, offset, func() io.Reader {
				return io.MultiReader(bytes.NewReader(upload.Initialization), bytes.NewReader(batch))
			}, &checkpoint)
		}
		if err != nil {
			return err
		}
		if end == video.SizeBytes {
			if finishErr := s.finishFragmentPackage(ctx, q, video, out, checkpoint); finishErr != nil {
				return finishErr
			}
			video, err = q.GetVideo(ctx, video.ID)
			return err
		}
		payload, err := json.Marshal(checkpoint)
		if err != nil {
			return err
		}
		if saveErr := q.SaveFragmentCheckpoint(ctx, sqlcgen.SaveFragmentCheckpointParams{VideoID: video.ID, Checkpoint: payload}); saveErr != nil {
			return saveErr
		}
		video, err = q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: video.ID, ReceivedBytes: end})
		if err != nil || checkpoint.Media == nil {
			return err
		}
		playable := checkpoint.Media["main.m3u8"].Seconds
		return q.RecordFragmentReadiness(ctx, sqlcgen.RecordFragmentReadinessParams{ID: video.ID, PlayableSeconds: &playable})
	})
	return video, err
}

func (s *Service) packageFragments(ctx context.Context, id uuid.UUID, offset int64, source func() io.Reader, checkpoint *fragmentCheckpoint) (sqlcgen.FinishPackagedVideoParams, error) {
	var out sqlcgen.FinishPackagedVideoParams
	probe, err := probeMedia(ctx, fragmentedInput, source())
	if err != nil {
		return out, err
	}
	for _, stream := range probe.Streams {
		if stream.Type == "subtitle" {
			return out, errors.Join(ErrUploadInput, errors.New("fragmented uploads do not support subtitle tracks"))
		}
	}
	dir, err := os.MkdirTemp(s.FragmentScratch, "quay-fragments-")
	if err != nil {
		return out, err
	}
	defer func() { _ = os.RemoveAll(dir) }()
	// A partial probe reports the end timestamp of this batch, not the
	// duration of the entire upload. The final package uses its playlist.
	probe.Format.Duration = ""
	checkpoint.decideCrop(ctx, probe, source)
	// Every batch makes the renditions the published master playlist lists.
	audio := slices.Clone(checkpoint.Audio)
	if audio == nil {
		audio = planAudio(probe, checkpoint.Media == nil)
	}
	if alignErr := checkpoint.alignAudio(ctx, audio, source); alignErr != nil {
		return out, alignErr
	}
	if remuxErr := remuxSource(ctx, dir, fragmentedInput, source(), probe, audio, &out, checkpoint.Crop, nil, nil); remuxErr != nil {
		return out, remuxErr
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return out, err
	}
	defer func() { _ = root.Close() }()
	master, err := root.ReadFile("master.m3u8")
	if err != nil {
		return out, err
	}
	if checkpoint.Media == nil {
		checkpoint.Master, checkpoint.Audio = string(master), audio
		checkpoint.Media = make(map[string]fragmentPlaylist)
	}
	prefix := fragmentPrefix(id)
	names := make(map[string]string)
	sizes := make(map[string]int64)
	playlists := masterPlaylists(checkpoint.Master)
	// All renditions must agree on discontinuity boundaries. An older checkpoint
	// has no init identity, so it starts a new sequence once on upgrade.
	reuseInit := len(checkpoint.Media) != 0
	type batchTrack struct {
		text     string
		files    []string
		ranges   map[uint32]fragmentTrackRange
		identity string
	}
	batches := make(map[string]batchTrack, len(playlists))
	for _, playlist := range playlists {
		text, readErr := root.ReadFile(playlist)
		if readErr != nil {
			return out, readErr
		}
		files, _ := playlistFiles(string(text))
		if len(files) < 2 || packageContentType(files[0]) != "video/mp4" {
			return out, errFragmentTimeline
		}
		tracks, identity, probeErr := fragmentTrackRanges(ctx, root, files)
		if probeErr != nil {
			return out, fmt.Errorf("%s: %w", playlist, probeErr)
		}
		batches[playlist] = batchTrack{text: string(text), files: files, ranges: tracks, identity: identity}
		previous := checkpoint.Media[playlist]
		if previous.Sequence == 0 || identity == "" || previous.InitID != identity || previous.InitName == "" {
			reuseInit = false
		}
	}
	for _, playlist := range playlists {
		current := batches[playlist]
		files, tracks := current.files, current.ranges
		previous := checkpoint.Media[playlist]
		shifts := make(map[uint32]int64, len(tracks))
		ends := make(map[uint32]int64, len(tracks))
		for id, track := range tracks {
			var shift int64
			if previous.DecodeEnds != nil {
				end, ok := previous.DecodeEnds[id]
				if !ok {
					return out, errFragmentTimeline
				}
				shift = end - track.First
			}
			shifts[id] = shift
			ends[id] = track.End + shift
		}
		sequence := previous.Sequence
		for _, name := range files {
			if names[name] != "" {
				continue
			}
			kind := packageContentType(name)
			if strings.ContainsAny(name, "/\\") || (kind != "video/mp4" && kind != "video/iso.segment") {
				return out, errors.New("unexpected fragmented upload output")
			}
			if kind == "video/mp4" && reuseInit {
				names[name] = previous.InitName
				continue
			}
			stored := fmt.Sprintf("part-%d-%s", offset, name)
			content, readErr := root.ReadFile(name)
			if readErr != nil {
				return out, readErr
			}
			if kind == "video/iso.segment" {
				if shiftErr := shiftSegmentTimeline(content, shifts, &sequence); shiftErr != nil {
					return out, fmt.Errorf("%s: %w", name, shiftErr)
				}
			}
			size := int64(len(content))
			if putErr := s.Storage.Put(ctx, prefix+"/"+stored, bytes.NewReader(content), size, kind); putErr != nil {
				return out, putErr
			}
			names[name] = stored
			sizes[stored] = size
			checkpoint.Bytes += size
		}
		// Measured in the batch's own timeline, like tracks: the files as FFmpeg wrote them.
		measure := func(name string) (float64, error) {
			if name != files[len(files)-1] {
				return 0, errors.New("only a batch's last segment can lack a length")
			}
			init, readErr := root.ReadFile(files[0])
			if readErr != nil {
				return 0, readErr
			}
			segment, readErr := root.ReadFile(name)
			if readErr != nil {
				return 0, readErr
			}
			return trailingFragmentSeconds(init, segment, tracks)
		}
		next, err := previous.appendBatch(current.text, names, reuseInit, measure)
		if err != nil {
			return out, err
		}
		// The first batch alone can underestimate the rest of the film. Use
		// the durations as published, including any corrected last segment.
		if checkpoint.Audio.hasSurround() {
			batch := strings.NewReader(next.Entries[len(previous.Entries):])
			peak, peakErr := measureSegmentBitrate(batch, playlist, func(name string) (int64, error) {
				return sizes[name], nil
			})
			if peakErr != nil {
				return out, peakErr
			}
			next.Peak = max(previous.Peak, peak)
		}
		next.Sequence = sequence
		next.DecodeEnds = ends
		next.InitID = current.identity
		next.InitName = names[files[0]]
		checkpoint.Media[playlist] = next
	}
	if checkpoint.Audio.hasSurround() {
		peaks := make(map[string]int64, len(checkpoint.Media))
		for name, media := range checkpoint.Media {
			peaks[name] = media.Peak
		}
		for _, name := range []string{"main.m3u8", "fallback.m3u8"} {
			checkpoint.Master = string(withBandwidth([]byte(checkpoint.Master), name, peaks[name], peaks))
		}
	}
	if checkpoint.Media["main.m3u8"].Seconds <= 0 {
		return out, errors.New("fragment batch produced no playable video")
	}
	return out, nil
}

func (s *Service) finishFragmentPackage(ctx context.Context, q *sqlcgen.Queries, video sqlcgen.Video, out sqlcgen.FinishPackagedVideoParams, checkpoint fragmentCheckpoint) error {
	prefix := fragmentPrefix(video.ID)
	total := checkpoint.Bytes
	put := func(name, text string) error {
		total += int64(len(text))
		return s.Storage.Put(ctx, prefix+"/"+name, strings.NewReader(text), int64(len(text)), packageContentType(name))
	}
	for name, playlist := range checkpoint.Media {
		if err := put(name, playlist.render(true)); err != nil {
			return err
		}
	}
	if err := put("master.m3u8", checkpoint.Master); err != nil {
		return err
	}
	// Reserve time for the transaction to finish even if package reads stall.
	deadline, _ := ctx.Deadline()
	checkCtx, cancel := context.WithTimeout(ctx, min(15*time.Second, time.Until(deadline)-5*time.Second))
	defer cancel()
	open := func(ctx context.Context, name string) (io.ReadCloser, error) {
		file, _, _, err := s.Storage.Get(ctx, prefix+"/"+name)
		return file, err
	}
	checked := checkLiveCrop(checkCtx, open, out.Video, checkpoint.CropConfident, checkpoint.DolbyVision)
	if err := retirePreviousPackage(ctx, q, video.TitleID, video.EpisodeID); err != nil {
		return err
	}
	duration := checkpoint.Media["main.m3u8"].Seconds
	count, err := q.FinishFragmentUpload(ctx, sqlcgen.FinishFragmentUploadParams{
		ID: video.ID, Prefix: &prefix, PackageBytes: total, DurationSeconds: &duration,
		Video: out.Video, Audio: out.Audio, Subtitles: out.Subtitles, Crop: checkpoint.Crop, CropCheckedAt: checked,
	})
	if err != nil {
		return err
	}
	if count != 1 {
		return pgx.ErrNoRows
	}
	return q.DeleteFragmentUpload(ctx, video.ID)
}

func retirePreviousPackage(ctx context.Context, q *sqlcgen.Queries, titleID uuid.UUID, episodeID *uuid.UUID) error {
	previous, err := q.FindReadyVideoForSlot(ctx, sqlcgen.FindReadyVideoForSlotParams{TitleID: titleID, EpisodeID: episodeID})
	if store.IsNotFound(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if _, err := q.LockVideo(ctx, previous.ID); err != nil {
		return err
	}
	if err := scheduleDelete(ctx, q, previous); err != nil {
		return err
	}
	return q.DeleteVideo(ctx, previous.ID)
}
