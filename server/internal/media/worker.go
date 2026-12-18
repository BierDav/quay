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
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	// packagingTimeout bounds a remux that copies the video stream.
	packagingTimeout = 90 * time.Minute
	// encodingTimeout bounds a whole packaging job, which can encode the video
	// (to cut out black bars, or from a codec that does not play everywhere).
	encodingTimeout = 24 * time.Hour
	// leaseRenewal is how often a running job extends its 95-minute lease.
	leaseRenewal            = 5 * time.Minute
	packageWriteConcurrency = 8
)

// RunWorker packages queued uploads and retries object cleanup until ctx ends.
// Any number of workers can package side by side, since each claims a video
// of its own. Unless PackageOnly is set, it runs the archive tiers as well,
// which only one worker may do.
func (s *Service) RunWorker(ctx context.Context, scratch string, logger *slog.Logger) {
	if s.Archive != nil && !s.PackageOnly {
		var tiers sync.WaitGroup
		tiers.Go(func() { s.runArchive(ctx, logger) })
		tiers.Go(func() { s.runRestore(ctx, logger) })
		tiers.Go(func() { s.runEvict(ctx, logger) })
		defer tiers.Wait()
	}
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		s.cleanMedia(ctx, logger)
		worked, err := s.packageNext(ctx, scratch, logger)
		if err != nil {
			logger.Warn("media worker operation failed", "error", err)
		}
		if worked && err == nil {
			continue
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (s *Service) packageNext(ctx context.Context, scratch string, logger *slog.Logger) (bool, error) {
	attempt := uuid.New()
	job, err := s.DB.Queries().ClaimVideo(ctx, attempt)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("claim video: %w", err)
	}
	prefix := videoPrefix(job.ID) + "/" + attempt.String()
	jobCtx, cancel := context.WithTimeout(ctx, encodingTimeout)
	defer cancel()
	err = s.runPackage(jobCtx, scratch, job, attempt, prefix, logger)
	if err == nil {
		return true, nil
	}

	// On shutdown the writer has already stopped. Release its claim before
	// exiting so the replacement can retry immediately without losing an attempt.
	interrupted := ctx.Err() != nil
	recoveryCtx, stopRecovery := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer stopRecovery()
	recoveryErr := s.failPackage(recoveryCtx, job, attempt, prefix, interrupted)
	if interrupted {
		return true, recoveryErr
	}
	return true, fmt.Errorf("package video %s: %w", job.ID, errors.Join(err, recoveryErr))
}

func (s *Service) runPackage(ctx context.Context, scratch string, job sqlcgen.ClaimVideoRow, attempt uuid.UUID, prefix string, logger *slog.Logger) error {
	if job.OldPackagingID != nil {
		oldPrefix := videoPrefix(job.ID) + "/" + job.OldPackagingID.String()
		if cleanupErr := s.DB.Queries().ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: oldPrefix, Prefix: true}); cleanupErr != nil {
			return fmt.Errorf("schedule expired attempt cleanup: %w", cleanupErr)
		}
	}
	if job.Attempts > 3 {
		return errors.New("packaging attempts exhausted")
	}
	out := sqlcgen.FinishPackagedVideoParams{ID: job.ID, PackagingID: &attempt, S3Prefix: &prefix}
	renewCtx, stopRenewal := context.WithCancel(ctx)
	defer stopRenewal()
	go s.renewLease(renewCtx, job.ID, attempt, logger)
	progress := newPackagingProgress(s.recordPackaging(job.ID, attempt), logger.With("video_id", job.ID))
	if err := s.packageVideo(ctx, scratch, &out, progress, logger); err != nil {
		return err
	}
	return s.finishPackage(ctx, job, out)
}

// renewLease keeps a long packaging job's claim until ctx ends, so no other
// worker takes the job over while it encodes.
func (s *Service) renewLease(ctx context.Context, id, attempt uuid.UUID, logger *slog.Logger) {
	ticker := time.NewTicker(leaseRenewal)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		count, err := s.DB.Queries().ExtendPackagingLease(ctx, sqlcgen.ExtendPackagingLeaseParams{ID: id, PackagingID: &attempt})
		switch {
		case err != nil && ctx.Err() == nil:
			logger.Warn("could not extend packaging lease", "video_id", id, "error", err)
		case err == nil && count == 0:
			logger.Warn("packaging lease was lost", "video_id", id)
			return
		}
	}
}

func (s *Service) finishPackage(ctx context.Context, job sqlcgen.ClaimVideoRow, out sqlcgen.FinishPackagedVideoParams) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockMediaSlot(ctx, slotID(job.TitleID, job.EpisodeID)); err != nil {
			return err
		}
		current, err := q.LockVideo(ctx, job.ID)
		if err != nil {
			return err
		}
		if current.PackagingID == nil || *current.PackagingID != *out.PackagingID {
			return errors.New("packaging lease changed")
		}
		previous, err := q.FindReadyVideoForSlot(ctx, sqlcgen.FindReadyVideoForSlotParams{TitleID: job.TitleID, EpisodeID: job.EpisodeID})
		switch {
		case err == nil:
			// Wait for an archive of the previous video to commit, so its pack is cleaned up too.
			if _, lockErr := q.LockVideo(ctx, previous.ID); lockErr != nil {
				return lockErr
			}
			if cleanupErr := scheduleDelete(ctx, q, previous); cleanupErr != nil {
				return cleanupErr
			}
			if deleteErr := q.DeleteVideo(ctx, previous.ID); deleteErr != nil {
				return deleteErr
			}
		case !store.IsNotFound(err):
			return err
		}
		count, err := q.FinishPackagedVideo(ctx, out)
		if err != nil {
			return err
		}
		if count != 1 {
			return errors.New("packaging lease changed")
		}
		return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: sourceKey(job.ID)})
	})
}

func (s *Service) failPackage(ctx context.Context, job sqlcgen.ClaimVideoRow, attempt uuid.UUID, prefix string, interrupted bool) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		// Check the ready prefix before cleanup in case COMMIT succeeded and its acknowledgement was lost.
		current, err := q.LockVideo(ctx, job.ID)
		if err != nil && !store.IsNotFound(err) {
			return err
		}
		if current.S3Prefix != nil && *current.S3Prefix == prefix {
			return nil
		}
		if interrupted {
			if requeueErr := q.RequeueInterruptedPackage(ctx, sqlcgen.RequeueInterruptedPackageParams{ID: job.ID, PackagingID: &attempt}); requeueErr != nil {
				return requeueErr
			}
			return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
		}
		count, err := q.MarkPackagingFailure(ctx, sqlcgen.MarkPackagingFailureParams{
			ID: job.ID, PackagingID: &attempt, Reason: "Video packaging failed",
		})
		if err != nil {
			return err
		}
		if count == 1 && job.Attempts >= 3 {
			if err := q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: sourceKey(job.ID)}); err != nil {
				return err
			}
		}
		return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
	})
}

func (s *Service) cleanMedia(ctx context.Context, logger *slog.Logger) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	if err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, err := q.FindAbandonedUpload(ctx)
		if store.IsNotFound(err) {
			return nil
		}
		if err != nil {
			return err
		}
		if err := scheduleDelete(ctx, q, video); err != nil {
			return err
		}
		return q.DeleteVideo(ctx, video.ID)
	}); err != nil && ctx.Err() == nil {
		logger.Warn("could not expire abandoned upload", "error", err)
	}
	rows, err := s.DB.Queries().ListMediaCleanup(ctx)
	if err != nil {
		if ctx.Err() == nil {
			logger.Warn("could not list media cleanup", "error", err)
		}
		return
	}
	for _, row := range rows {
		if ctx.Err() != nil {
			return
		}
		if err := s.cleanObject(ctx, row); err != nil && ctx.Err() == nil {
			logger.Warn("media object cleanup will retry", "object", row.ObjectKey)
		}
	}
}

func (s *Service) cleanObject(ctx context.Context, row sqlcgen.MediaCleanup) error {
	if row.UploadID != nil {
		if err := s.Storage.Abort(ctx, row.ObjectKey, *row.UploadID); err != nil {
			return err
		}
	}
	if err := s.Storage.Remove(ctx, row.ObjectKey, row.Prefix); err != nil {
		return err
	}
	return s.DB.Queries().RemoveMediaCleanup(ctx, row.ObjectKey)
}

type probeResult struct {
	Format struct {
		Duration string
	}
	Streams []probeStream
}

type probeStream struct {
	Index    int
	Codec    string "json:\"codec_name\""
	Type     string "json:\"codec_type\""
	Width    int
	Height   int
	PixFmt   string "json:\"pix_fmt\""
	SideData []struct {
		Type string "json:\"side_data_type\""
	} "json:\"side_data_list\""
	Channels    int
	Tags        struct{ Language string }
	Disposition struct {
		AttachedPic int "json:\"attached_pic\""
		Default     int
		Forced      int
	}
}

// sourceInput returns ffmpeg's input options for a source: the private S3 URL
// of an upload, or a local file.
func sourceInput(source string, local bool) []string {
	protocols := "http,https,tcp,tls"
	if local {
		protocols = "file"
	}
	// Permit media containers and the internal S3 HTTP transport (or local files) only.
	return []string{
		"-protocol_whitelist", protocols, "-format_whitelist", "mov,matroska,avi,mpegts,mpeg,flv,asf",
		"-rw_timeout", "30000000", "-i", source,
	}
}

func probeSource(ctx context.Context, input []string) (probeResult, error) {
	args := append([]string{"-v", "error", "-show_entries", "format=duration:stream=index,codec_name,codec_type,width,height,pix_fmt,channels:stream_disposition=attached_pic,default,forced:stream_tags=language:stream_side_data=side_data_type", "-of", "json"}, input...)
	// The presigned URL can appear in diagnostics. Return an error without subprocess output.
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3 or a scratch file.
	data, err := exec.CommandContext(ctx, "ffprobe", args...).Output()
	if err != nil {
		return probeResult{}, errors.New("ffprobe could not inspect the source video")
	}
	var probe probeResult
	if decodeErr := json.Unmarshal(data, &probe); decodeErr != nil {
		return probeResult{}, errors.New("ffprobe returned invalid media metadata")
	}
	return probe, nil
}

func (s *Service) packageVideo(
	ctx context.Context, scratch string, out *sqlcgen.FinishPackagedVideoParams, progress *packagingProgress, logger *slog.Logger,
) error {
	started := time.Now()
	progress.Stage(ctx, stageProbing, false)
	source, err := s.Storage.OpenSource(ctx, sourceKey(out.ID))
	if err != nil {
		return errors.New("could not open staged source")
	}
	dir, err := os.MkdirTemp(scratch, "quay-package-")
	if err != nil {
		return fmt.Errorf("create packaging directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(dir) }()

	input := sourceInput(source.String(), false)
	probe, err := probeSource(ctx, input)
	if err != nil {
		return err
	}
	if err = remux(ctx, dir, input, probe, out, nil, progress); err != nil {
		return err
	}
	if err = cutBars(ctx, dir, input, probe, out, progress, logger); err != nil {
		return err
	}
	packaged := time.Now()
	out.PackageBytes, err = s.publishFiles(ctx, dir, *out.S3Prefix, progress)
	if err == nil {
		logger.Info("stored HLS package", "video_id", out.ID, "bytes", out.PackageBytes, "cropped", out.Crop != nil,
			"package_ms", packaged.Sub(started).Milliseconds(), "store_ms", time.Since(packaged).Milliseconds())
	}
	return err
}

// cutBars looks for black bars in the package in dir and, when the video has
// them, packages the source into dir again with the bars cut out. Detection
// failures leave the package as it is, unchecked, for `quay trim-bars`.
func cutBars(
	ctx context.Context, dir string, input []string, probe probeResult, out *sqlcgen.FinishPackagedVideoParams,
	progress *packagingProgress, logger *slog.Logger,
) error {
	progress.Stage(ctx, stageAnalyzing, false)
	crop, err := detectCrop(ctx, dirOpener(dir), out.Video.Width, out.Video.Height)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		logger.Warn("could not look for black bars", "video_id", out.ID, "error", err)
		return nil
	}
	checked := time.Now()
	out.CropCheckedAt = &checked
	if crop == nil {
		return nil
	}
	if dolbyVision(probe) {
		logger.Info("keeping the black bars of a Dolby Vision video", "video_id", out.ID, "crop", formatCrop(crop))
		return nil
	}
	logger.Info("cutting black bars out of video", "video_id", out.ID, "width", out.Video.Width, "height", out.Video.Height,
		"crop", fmt.Sprintf("%dx%d+%d+%d", crop.Width, crop.Height, crop.X, crop.Y))
	if err := clearDir(dir); err != nil {
		return err
	}
	out.Crop = crop
	return remux(ctx, dir, input, probe, out, crop, progress)
}

// remux packages the source into dir as HLS. The video stream is copied when
// its codec plays everywhere and nothing is cut out of it; otherwise it is
// encoded, with crop (when set) cut out. It reports how far ffmpeg is to
// progress (which can be nil) as the packaging or encoding stage.
func remux(
	ctx context.Context, dir string, input []string, probe probeResult, out *sqlcgen.FinishPackagedVideoParams,
	crop *model.VideoCrop, progress *packagingProgress,
) error {
	out.Video = nil
	subtitles := setPackageMetadata(out, probe)
	if out.Video == nil {
		return errors.New("source has no video stream")
	}
	args := []string{"-nostdin", "-hide_banner", "-loglevel", "error"}
	measured := progress != nil && out.DurationSeconds != nil
	if measured {
		args = append(args, "-progress", "pipe:1", "-nostats")
	}
	args = append(args, input...)
	args = append(args, "-map", "0:V:0", "-map", "0:a?", "-map_metadata", "-1", "-map_chapters", "-1")
	args, encoded := appendVideoCodec(args, out.Video, sourcePixFmt(probe), crop)
	args = appendAudioCodecs(args, out.Audio)
	args = appendPlaylists(args, out.Audio, subtitles)
	stage := stagePackaging
	if encoded {
		stage = stageEncoding
	} else {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, packagingTimeout)
		defer cancel()
	}
	progress.Stage(ctx, stage, measured)
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3 or a scratch file.
	command := exec.CommandContext(ctx, "ffmpeg", args...)
	command.Dir = dir
	var report func(float64)
	if measured {
		duration := *out.DurationSeconds
		report = func(seconds float64) { progress.Update(ctx, seconds/duration) }
	}
	if packageErr := runFFmpeg(command, report); packageErr != nil {
		return errors.New("ffmpeg could not package the staged video")
	}
	return addSubtitlePlaylists(dir, out)
}

// runFFmpeg runs command, passing the positions (in seconds) ffmpeg writes to
// its standard output with `-progress pipe:1` to report when report is set.
func runFFmpeg(command *exec.Cmd, report func(float64)) error {
	if report == nil {
		return command.Run()
	}
	stdout, err := command.StdoutPipe()
	if err != nil {
		return err
	}
	if err := command.Start(); err != nil {
		return err
	}
	readFFmpegProgress(stdout, report)
	return command.Wait()
}

func dirOpener(dir string) packageOpener {
	return func(_ context.Context, name string) (io.ReadCloser, error) {
		root, err := os.OpenRoot(dir)
		if err != nil {
			return nil, err
		}
		defer func() { _ = root.Close() }()
		return root.Open(name)
	}
}

// clearDir removes the files in dir, keeping dir.
func clearDir(dir string) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if err := root.RemoveAll(entry.Name()); err != nil {
			return err
		}
	}
	return nil
}

// publishFiles stores the package in dir under prefix, reporting the share of
// its bytes stored so far to progress (which can be nil).
func (s *Service) publishFiles(ctx context.Context, dir, prefix string, progress *packagingProgress) (int64, error) {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return 0, err
	}
	defer func() { _ = root.Close() }()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return 0, err
	}
	if _, err := os.Stat(filepath.Join(dir, "master.m3u8")); err != nil {
		return 0, errors.New("HLS master playlist was not produced")
	}
	var total int64
	files := make([]os.FileInfo, 0, len(entries))
	for _, entry := range entries {
		contentType := packageContentType(entry.Name())
		if !entry.Type().IsRegular() || contentType == "" {
			return 0, errors.New("unexpected packaging output")
		}
		info, err := entry.Info()
		if err != nil {
			return 0, err
		}
		total += info.Size()
		files = append(files, info)
	}
	progress.Stage(ctx, stagePublishing, true)
	var stored atomic.Int64
	writes, writeCtx := errgroup.WithContext(ctx)
	writes.SetLimit(packageWriteConcurrency)
	for _, info := range files {
		if writeCtx.Err() != nil {
			break
		}
		writes.Go(func() error {
			if err := s.publishFile(writeCtx, root, prefix, info, packageContentType(info.Name())); err != nil {
				return err
			}
			if total > 0 {
				progress.Update(writeCtx, float64(stored.Add(info.Size()))/float64(total))
			}
			return nil
		})
	}
	if err := writes.Wait(); err != nil {
		return 0, err
	}
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	return total, nil
}

func (s *Service) publishFile(ctx context.Context, root *os.Root, prefix string, info os.FileInfo, contentType string) error {
	file, err := root.Open(info.Name())
	if err != nil {
		return err
	}
	defer func() { _ = file.Close() }()
	if err := s.Storage.Put(ctx, prefix+"/"+info.Name(), file, info.Size(), contentType); err != nil {
		return errors.New("could not store the HLS package")
	}
	return nil
}
