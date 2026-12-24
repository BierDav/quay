package media

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	// maxFallbackSeconds bounds how much of a film one job encodes, and so the
	// scratch space it takes and what a restart costs.
	maxFallbackSeconds = 60
	// maxFallbackAttempts ends a rendition that keeps failing.
	maxFallbackAttempts = 3
	// maxFallbackTime ends an attempt that hangs, as FFmpeg or a read from S3
	// may. The longest parts, of 4K at 60 pictures a second, take a laptop over
	// two minutes, so a slow processor has enough of it left.
	maxFallbackTime = 20 * time.Minute
)

// fragmentFallback is what a worker has made of an upload's small rendition.
type fragmentFallback struct {
	// Playlist follows the main one: its source is the stored full picture.
	Playlist fragmentPlaylist
	Bytes    int64
}

// deferFallback leaves the small rendition of an upload to a worker, once a
// PATCH has published its beginning together with the other renditions. It is
// what takes a PATCH long: encoding is slower than the upload. Later PATCHes
// only tell the worker how much there is to do.
func deferFallback(ctx context.Context, q *sqlcgen.Queries, id uuid.UUID, cp *fragmentCheckpoint) error {
	main := cp.Media["main.m3u8"]
	files, _ := playlistFiles(main.Entries)
	segments := len(slices.DeleteFunc(files, func(name string) bool { return packageContentType(name) != "video/iso.segment" }))
	if cp.FallbackDeferred {
		return q.RaiseFragmentFallback(ctx, sqlcgen.RaiseFragmentFallbackParams{VideoID: id, Available: int32(segments)}) //nolint:gosec // A film has thousands.
	}
	fallback, ok := cp.Media["fallback.m3u8"]
	if !ok {
		return nil // nothing published yet, or HDR
	}
	made := fragmentFallback{Playlist: fallback}
	lead := *fallback.Lead - *main.Lead
	made.Playlist.Lead = &lead
	progress, err := json.Marshal(made)
	if err != nil {
		return err
	}
	cp.FallbackDeferred = true
	// A server from before this would go on with the rendition here and miss
	// what a worker did. It refuses a batch when a track has no end, so Ferry
	// sends it again until a newer server takes it.
	fallback.DecodeEnds = map[uint32]int64{}
	cp.Media["fallback.m3u8"] = fallback
	return q.CreateFragmentFallback(ctx, sqlcgen.CreateFragmentFallbackParams{
		VideoID: id, Progress: progress, Segments: int32(segments), //nolint:gosec // A film has thousands.
	})
}

// fallbackNext makes the next part of the small rendition of a fragmented
// upload, if one lacks any.
func (s *Service) fallbackNext(ctx context.Context, scratch string, logger *slog.Logger) (bool, error) {
	lease := uuid.New()
	claimed := time.Now()
	job, err := s.DB.Queries().ClaimFragmentFallback(ctx, lease)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("claim a small rendition: %w", err)
	}
	logger = logger.With("video_id", job.VideoID)
	jobCtx, stop := context.WithCancelCause(ctx)
	defer stop(nil)
	go keepLease(jobCtx, func(ctx context.Context) (int64, error) {
		return s.DB.Queries().ExtendFragmentFallbackLease(ctx, sqlcgen.ExtendFragmentFallbackLeaseParams{
			LeaseSeconds: packageLease.Seconds(), VideoID: job.VideoID, LeaseID: lease,
		})
	}, leaseRenewal, packageLease, claimed, stop, logger)

	limit := maxFallbackTime
	if s.fallbackTime > 0 {
		limit = s.fallbackTime
	}
	workCtx, cancel := context.WithTimeout(jobCtx, limit)
	defer cancel()
	err = s.extendFallback(workCtx, scratch, job, logger)
	if err == nil {
		return true, nil
	}
	endCtx, stopEnd := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer stopEnd()
	interrupted := ctx.Err() != nil || errors.Is(err, errLeaseLost) || errors.Is(context.Cause(jobCtx), errLeaseLost)
	endErr := s.DB.InTx(endCtx, func(ctx context.Context, q *sqlcgen.Queries) error {
		// Deleting a video removes its files, but not those stored since.
		if _, getErr := q.GetVideo(ctx, job.VideoID); store.IsNotFound(getErr) {
			interrupted = true
			return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: videoPrefix(job.VideoID), Prefix: true})
		}
		return q.ReleaseFragmentFallback(ctx, sqlcgen.ReleaseFragmentFallbackParams{
			Interrupted: interrupted, VideoID: job.VideoID, LeaseID: lease,
		})
	})
	if interrupted {
		return true, endErr
	}
	return true, errors.Join(fmt.Errorf("small rendition of video %s: %w", job.VideoID, err), endErr)
}

// extendFallback encodes what comes next of the small rendition from stored
// segments of the full picture. The part that completes the package of a
// complete upload also makes the video ready.
func (s *Service) extendFallback(ctx context.Context, scratch string, job sqlcgen.VideoFragmentFallback, logger *slog.Logger) error {
	upload, err := s.DB.Queries().GetFragmentUpload(ctx, job.VideoID)
	if err != nil {
		return err
	}
	var checkpoint fragmentCheckpoint
	if err = json.Unmarshal(upload.Checkpoint, &checkpoint); err != nil {
		return err
	}
	var made fragmentFallback
	if err = json.Unmarshal(job.Progress, &made); err != nil {
		return err
	}
	others := checkpoint.Bytes
	checkpoint.Bytes = made.Bytes
	if job.Attempts > maxFallbackAttempts && checkpoint.Finished != nil {
		logger.Error("finishing a video without its small rendition, which kept failing", "covered_segments", job.Segments)
		checkpoint.Master = withoutFallback(checkpoint.Master)
		delete(checkpoint.Media, "fallback.m3u8")
		checkpoint.measureMaster()
		checkpoint.Bytes += others
		return s.finishDeferred(ctx, job.VideoID, checkpoint)
	}
	part, err := nextFallbackPart(checkpoint.Media["main.m3u8"], int(job.Segments))
	if err != nil {
		return err
	}
	checkpoint.Media["fallback.m3u8"] = made.Playlist
	_, err = s.packageBatch(ctx, job.VideoID, scratch, fmt.Sprintf("from-%06d", job.Segments), &checkpoint, func(dir string) (fragmentBatch, error) {
		return s.encodeFallbackPart(ctx, scratch, dir, fragmentPrefix(job.VideoID), part, checkpoint.FrameRate)
	})
	if err != nil {
		return err
	}
	if checkpoint.Finished != nil && part.last {
		checkpoint.Bytes += others
		return s.finishDeferred(ctx, job.VideoID, checkpoint)
	}
	made = fragmentFallback{Playlist: checkpoint.Media["fallback.m3u8"], Bytes: checkpoint.Bytes}
	progress, err := json.Marshal(made)
	if err != nil {
		return err
	}
	count, err := s.DB.Queries().SaveFragmentFallback(ctx, sqlcgen.SaveFragmentFallbackParams{
		Progress: progress, Segments: job.Segments + int32(len(part.segments)), VideoID: job.VideoID, LeaseID: *job.LeaseID, //nolint:gosec // At most a minute.
	})
	if err == nil && count != 1 {
		err = errLeaseLost
	}
	return err
}

// finishDeferred makes a video ready with the checkpoint that now completes its package.
func (s *Service) finishDeferred(ctx context.Context, id uuid.UUID, checkpoint fragmentCheckpoint) error {
	ctx, cancel := context.WithTimeout(ctx, fragmentBatchTimeout)
	defer cancel()
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, err := q.GetVideo(ctx, id)
		if err != nil {
			return err
		}
		if lockErr := q.LockMediaSlot(ctx, slotID(video.TitleID, video.EpisodeID)); lockErr != nil {
			return lockErr
		}
		if lockErr := q.LockUpload(ctx, video.ID); lockErr != nil {
			return lockErr
		}
		return s.finishFragmentPackage(ctx, q, video, *checkpoint.Finished, checkpoint)
	})
}

// withoutFallback removes the small rendition from a master playlist.
func withoutFallback(master string) string {
	lines := strings.Split(master, "\n")
	var kept []string
	for i := 0; i < len(lines); i++ {
		if i+1 < len(lines) && strings.HasPrefix(lines[i], "#EXT-X-STREAM-INF:") && strings.TrimSpace(lines[i+1]) == "fallback.m3u8" {
			i++
			continue
		}
		kept = append(kept, lines[i])
	}
	return strings.Join(kept, "\n")
}

// fallbackPart is a run of stored segments of the full picture to encode.
type fallbackPart struct {
	init     string
	segments []string
	// before is the segment that precedes them, unless they begin a section.
	// Their first pictures may refer to it.
	before string
	// restarts is set when they begin a section other than the first one.
	restarts bool
	// last is set when nothing comes after them.
	last bool
}

// nextFallbackPart picks the segments of the main playlist after the first
// made ones: about a minute of them, all with the same init section.
func nextFallbackPart(main fragmentPlaylist, made int) (fallbackPart, error) {
	sections, err := parseVideoPlaylistSections(strings.NewReader(main.Entries))
	if err != nil {
		return fallbackPart{}, err
	}
	for i, section := range sections {
		if made >= len(section.segments) {
			made -= len(section.segments)
			continue
		}
		part := fallbackPart{init: section.init, restarts: i > 0 && made == 0}
		if made > 0 {
			part.before = section.segments[made-1]
		}
		end := made + 1
		for end < len(section.segments) {
			until := main.Seconds
			if end+1 < len(section.segments) {
				until = section.starts[end+1]
			} else if i+1 < len(sections) {
				until = sections[i+1].starts[0]
			}
			if until-section.starts[made] > maxFallbackSeconds {
				break
			}
			end++
		}
		part.segments = section.segments[made:end]
		part.last = end == len(section.segments) && i == len(sections)-1
		return part, nil
	}
	return fallbackPart{}, errors.New("the small rendition covers everything already")
}

// encodeFallbackPart writes the small rendition of a part into dir.
func (s *Service) encodeFallbackPart(ctx context.Context, scratch, dir, prefix string, part fallbackPart, frameRate string) (fragmentBatch, error) {
	batch := fragmentBatch{fallback: true, restarts: part.restarts}
	source, err := os.CreateTemp(scratch, "quay-fallback-*.mp4")
	if err != nil {
		return batch, err
	}
	defer func() { _ = source.Close(); _ = os.Remove(source.Name()) }()
	names := append([]string{part.init}, part.segments...)
	if part.before != "" {
		names = slices.Insert(names, 1, part.before)
	}
	var size, from int64
	for _, name := range names {
		if name == part.segments[0] {
			from = size
		}
		object, _, _, getErr := s.Storage.Get(ctx, prefix+"/"+name)
		if getErr != nil {
			return batch, fmt.Errorf("read %s: %w", name, getErr)
		}
		n, copyErr := io.Copy(source, object)
		_ = object.Close()
		if copyErr != nil {
			return batch, fmt.Errorf("read %s: %w", name, copyErr)
		}
		size += n
	}
	input := sourceInput(source.Name(), true)
	if batch.pictures, err = probePictures(ctx, input, nil, from); err != nil {
		return batch, err
	}
	probe, err := probeSource(ctx, input)
	if err != nil {
		return batch, err
	}
	setPackageMetadata(&batch.out, probe)
	var small *model.VideoInfo
	if batch.out.Video != nil {
		small = fallbackVideo(probe, batch.out.Video)
	}
	if small == nil {
		return batch, errors.New("the stored picture cannot have a small rendition")
	}
	// Decode the segment before the part, but leave its pictures out.
	first := fmt.Sprintf("trim=start=%.6f", batch.pictures.shown[0]-0.001)
	args := append([]string{"-nostdin", "-hide_banner", "-loglevel", "error", "-xerror", "-copyts", "-ignore_editlist", "1"}, input...)
	args = append(args, "-map", "0:V:0", "-map_metadata", "-1", "-map_chapters", "-1")
	args = appendFallbackCodec(args, 0, small, first, "setpts=PTS-STARTPTS")
	args = append(args, "-fps_mode:v:0", "passthrough", "-enc_time_base:v:0", fragmentEncoderTimeBase)
	if frameRate != "" {
		args = append(args, "-x264-params:v:0", "fps="+frameRate)
	}
	//nolint:gosec // Fixed executable and flags, with scratch files.
	command := exec.CommandContext(ctx, "ffmpeg", append(args, fallbackOutput...)...)
	command.Dir = filepath.Clean(dir)
	if output, runErr := command.CombinedOutput(); runErr != nil {
		return batch, fmt.Errorf("ffmpeg could not encode the small rendition: %w: %s", runErr, lastLine(output))
	}
	return batch, nil
}
