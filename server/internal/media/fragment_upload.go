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
	// FallbackDeferred says that a worker goes on with the small rendition
	// (see deferFallback). What Media has of it is not kept up to date.
	FallbackDeferred bool
	// FrameRate is what FFmpeg took the source's for when it began the small
	// rendition. Its guess can change from batch to batch, and x264 writes it
	// into the stream's configuration.
	FrameRate string
	// Finished is set once the upload is complete and only the small rendition
	// is missing.
	Finished *sqlcgen.FinishPackagedVideoParams
}

// measureMaster has the master playlist state what the renditions take.
func (cp *fragmentCheckpoint) measureMaster() {
	rates := make(map[string]bitrates, len(cp.Media))
	for name, media := range cp.Media {
		rates[name] = media.bitrates()
	}
	cp.Master = string(withBandwidths([]byte(cp.Master), rates))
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
		complete := end == video.SizeBytes
		if complete && !checkpoint.FallbackDeferred {
			if finishErr := s.finishFragmentPackage(ctx, q, video, out, checkpoint); finishErr != nil {
				return finishErr
			}
			video, err = q.GetVideo(ctx, video.ID)
			return err
		}
		if complete {
			checkpoint.Finished = &out
		}
		if deferErr := deferFallback(ctx, q, video.ID, &checkpoint); deferErr != nil {
			return deferErr
		}
		payload, err := json.Marshal(checkpoint)
		if err != nil {
			return err
		}
		if saveErr := q.SaveFragmentCheckpoint(ctx, sqlcgen.SaveFragmentCheckpointParams{VideoID: video.ID, Checkpoint: payload}); saveErr != nil {
			return saveErr
		}
		if complete {
			video, err = q.CompleteFragmentUpload(ctx, video.ID)
		} else {
			video, err = q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: video.ID, ReceivedBytes: end})
		}
		if err != nil || checkpoint.Media == nil {
			return err
		}
		playable := checkpoint.Media["main.m3u8"].Seconds
		return q.RecordFragmentReadiness(ctx, sqlcgen.RecordFragmentReadinessParams{ID: video.ID, PlayableSeconds: &playable})
	})
	if err != nil && ctx.Err() != nil {
		// A client that went away, or the timeout, ends FFmpeg, which then only reports the signal.
		err = errors.Join(ctx.Err(), err)
	}
	return video, err
}

// fragmentBatch is what FFmpeg made of a batch, in a directory of its own.
type fragmentBatch struct {
	out      sqlcgen.FinishPackagedVideoParams
	audio    audioPlan
	pictures pictureTimes
	// fallback batches hold only the small rendition, made from the main one.
	// restarts is set where the main playlist has a discontinuity.
	fallback, restarts bool
}

func (s *Service) packageFragments(ctx context.Context, id uuid.UUID, offset int64, source func() io.Reader, checkpoint *fragmentCheckpoint) (sqlcgen.FinishPackagedVideoParams, error) {
	return s.packageBatch(ctx, id, s.FragmentScratch, fmt.Sprintf("part-%d", offset), checkpoint, func(dir string) (fragmentBatch, error) {
		return remuxFragments(ctx, dir, source, checkpoint)
	})
}

// remuxFragments makes a batch of every rendition, except of the small one
// once that is deferred.
func remuxFragments(ctx context.Context, dir string, source func() io.Reader, checkpoint *fragmentCheckpoint) (fragmentBatch, error) {
	var batch fragmentBatch
	probe, err := probeMedia(ctx, fragmentedInput, source())
	if err != nil {
		return batch, err
	}
	for _, stream := range probe.Streams {
		if stream.Type == "subtitle" {
			return batch, errors.Join(ErrUploadInput, errors.New("fragmented uploads do not support subtitle tracks"))
		}
	}
	if batch.pictures, err = probePictures(ctx, fragmentedInput, source(), 0); err != nil {
		return batch, err
	}
	// A partial probe reports the end timestamp of this batch, not the
	// duration of the entire upload. The final package uses its playlist.
	probe.Format.Duration = ""
	checkpoint.decideCrop(ctx, probe, source)
	// Every batch makes the renditions the published master playlist lists.
	batch.audio = slices.Clone(checkpoint.Audio)
	if batch.audio == nil {
		batch.audio = planAudio(probe, checkpoint.Media == nil)
	}
	if err = checkpoint.alignAudio(ctx, batch.audio, source); err != nil {
		return batch, err
	}
	if !checkpoint.FallbackDeferred {
		checkpoint.FrameRate = probe.guessedFrameRate()
	}
	if err = remuxSource(ctx, dir, fragmentedInput, source(), probe, batch.audio, &batch.out, checkpoint.Crop, nil, nil, checkpoint.FallbackDeferred); err != nil {
		return batch, err
	}
	return batch, nil
}

// packageBatch has encode make a batch in a scratch directory, stores its
// files under names that begin with part, and adds them to the checkpoint.
func (s *Service) packageBatch(
	ctx context.Context, id uuid.UUID, scratch, part string, checkpoint *fragmentCheckpoint, encode func(dir string) (fragmentBatch, error),
) (sqlcgen.FinishPackagedVideoParams, error) {
	var out sqlcgen.FinishPackagedVideoParams
	dir, err := os.MkdirTemp(scratch, "quay-fragments-")
	if err != nil {
		return out, err
	}
	defer func() { _ = os.RemoveAll(dir) }()
	batch, err := encode(dir)
	if err != nil {
		return out, err
	}
	out = batch.out
	root, err := os.OpenRoot(dir)
	if err != nil {
		return out, err
	}
	defer func() { _ = root.Close() }()
	if checkpoint.Media == nil {
		master, readErr := root.ReadFile("master.m3u8")
		if readErr != nil {
			return out, readErr
		}
		checkpoint.Master, checkpoint.Audio = string(master), batch.audio
		checkpoint.Media = make(map[string]fragmentPlaylist)
	}
	prefix := fragmentPrefix(id)
	names := make(map[string]string)
	sizes := make(map[string]int64)
	playlists := masterPlaylists(checkpoint.Master)
	if batch.fallback {
		playlists = []string{"fallback.m3u8"}
	} else if checkpoint.FallbackDeferred {
		playlists = slices.DeleteFunc(playlists, func(name string) bool { return name == "fallback.m3u8" })
	}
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
	discontinuity := !reuseInit
	if batch.fallback {
		// The main playlist is already published.
		reuseInit, discontinuity = reuseInit && !batch.restarts, batch.restarts
	}
	for _, playlist := range playlists {
		current := batches[playlist]
		files, tracks := current.files, current.ranges
		previous := checkpoint.Media[playlist]
		init, readErr := root.ReadFile(files[0])
		if readErr != nil {
			return out, readErr
		}
		timescales, scaleErr := trackTimescales(init)
		if scaleErr != nil {
			return out, scaleErr
		}
		lead := previous.Lead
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
			if id == pictureTrack && (playlist == "main.m3u8" || playlist == "fallback.m3u8") {
				placed, ahead := batch.pictures.place(previous, track, float64(timescales[id]))
				shift, lead = placed, &ahead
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
			stored := part + "-" + name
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
		// Until where the next batch begins, from where the one before ended.
		// Every rendition's first track is the one it is for.
		begin, continued := previous.DecodeEnds[1]
		if !continued {
			begin = tracks[1].First
		}
		text, err := lasting(current.text, float64(ends[1]-begin)/float64(timescales[1]))
		if err != nil {
			return out, fmt.Errorf("%s: %w", playlist, err)
		}
		next, err := previous.appendBatch(text, names, reuseInit, discontinuity)
		if err != nil {
			return out, err
		}
		// The first batch alone can underestimate the rest of the film, so the
		// master playlist is measured over all of them.
		for _, name := range files {
			if packageContentType(name) == "video/iso.segment" {
				next.Sizes = append(next.Sizes, sizes[names[name]])
			}
		}
		next.Sequence = sequence
		next.DecodeEnds = ends
		next.Lead = lead
		next.InitID = current.identity
		next.InitName = names[files[0]]
		checkpoint.Media[playlist] = next
	}
	checkpoint.measureMaster()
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
