package media

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/telemetry"
)

const (
	// packagingTimeout bounds a remux that copies the video stream.
	packagingTimeout = 90 * time.Minute
	// encodingTimeout bounds a whole packaging job, which can encode the video
	// (to cut out black bars, or from a codec that does not play everywhere).
	encodingTimeout = 24 * time.Hour
	// Every input uses the same short renewable lease for prompt failover.
	leaseRenewal = 30 * time.Second
	packageLease = 3 * time.Minute
	// leaseCallTimeout bounds one renewal, so a blocked query cannot use up the
	// slack a lease leaves.
	leaseCallTimeout        = 10 * time.Second
	packageWriteConcurrency = 8
)

// errLeaseLost ends a packaging job whose claim another worker took over, or
// whose lease ran out before it could be renewed.
var errLeaseLost = errors.New("packaging lease lost")

// errNoVideo rejects a source without a picture, such as the sound of a video
// whose streams were saved apart. No other attempt can package it.
var errNoVideo = errors.New("source has no video stream")

// RunWorker packages queued uploads until ctx ends. Any number of workers can
// package side by side, since each claims a video of its own. Unless
// PackageOnly is set, it also retries object cleanup, makes the seek bar's
// thumbnails and runs the archive tiers, which only one worker may do.
func (s *Service) RunWorker(ctx context.Context, scratch string, logger *slog.Logger) {
	var tiers sync.WaitGroup
	defer tiers.Wait()
	// Both slots package videos, regardless of upload state, and make the small
	// renditions of fragmented uploads. Each begins with the other kind, so that
	// neither has to wait until nothing is left of the other.
	tiers.Go(telemetry.Guarded(func() { s.runPackaging(ctx, scratch, logger) }))
	tiers.Go(telemetry.Guarded(func() { runJobs(ctx, scratch, logger, s.fallbackNext, s.packageNext) }))
	if s.Archive != nil && !s.PackageOnly {
		tiers.Go(telemetry.Guarded(func() { s.runArchive(ctx, logger) }))
		tiers.Go(telemetry.Guarded(func() { s.runRestore(ctx, logger) }))
		tiers.Go(telemetry.Guarded(func() { s.runEvict(ctx, logger) }))
		tiers.Go(telemetry.Guarded(func() { s.runFallbackWarm(ctx, logger) }))
		tiers.Go(telemetry.Guarded(func() { s.runStorageCount(ctx, logger) }))
	}
	if s.PackageOnly {
		return
	}
	tiers.Go(telemetry.Guarded(func() { s.runThumbnails(ctx, logger) }))
	tiers.Go(telemetry.Guarded(func() { s.runMasters(ctx, logger) }))
	// Only the archiving worker may clean media. A stale cleanup row could
	// otherwise delete files restored by another worker.
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		s.cleanMedia(ctx, logger)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (s *Service) runPackaging(ctx context.Context, scratch string, logger *slog.Logger) {
	runJobs(ctx, scratch, logger, s.packageNext, s.fallbackNext)
}

// workerJob does one piece of work and reports whether there was any.
type workerJob func(ctx context.Context, scratch string, logger *slog.Logger) (bool, error)

// runJobs works until ctx ends. It does the second job only while there is
// nothing to do of the first.
func runJobs(ctx context.Context, scratch string, logger *slog.Logger, first, second workerJob) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		worked, err := first(ctx, scratch, logger)
		if !worked && err == nil {
			worked, err = second(ctx, scratch, logger)
		}
		if err != nil && ctx.Err() == nil {
			logger.Error("media worker operation failed", "error", err)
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
	return true, s.runJob(ctx, scratch, job, attempt, logger)
}

// runJob packages a claimed video, live while it uploads, and gives the video
// back when that fails.
func (s *Service) runJob(ctx context.Context, scratch string, job sqlcgen.ClaimVideoRow, attempt uuid.UUID, logger *slog.Logger) error {
	prefix := videoPrefix(job.ID) + "/" + attempt.String()
	jobCtx, cancel := context.WithTimeout(ctx, encodingTimeout)
	defer cancel()
	err := s.runPackage(jobCtx, scratch, job, attempt, prefix, logger)
	if err == nil {
		return nil
	}

	// On shutdown the writer has already stopped. Release its claim before
	// exiting so the replacement can retry immediately without losing an attempt.
	// A job that lost its lease gives back only what it still holds.
	interrupted := ctx.Err() != nil || errors.Is(err, errLeaseLost)
	recoveryCtx, stopRecovery := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer stopRecovery()
	recoveryErr := s.failPackage(recoveryCtx, job, attempt, prefix, interrupted, err)
	if interrupted {
		return recoveryErr
	}
	if job.State == model.VideoStateUploading && recoveryErr == nil && (errors.Is(err, errNotStreamable) || errors.Is(err, errUploadStalled) || errors.Is(err, errNoVideo)) {
		logger.Info("packaging the video once its upload is complete", "video_id", job.ID, "reason", err)
		return nil
	}
	if errors.Is(err, errNoVideo) && recoveryErr == nil {
		// The file is at fault, not the server: whoever sent it reads why on the video.
		logger.Warn("rejected an upload without a picture", "video_id", job.ID)
		return nil
	}
	return fmt.Errorf("package video %s: %w", job.ID, errors.Join(err, recoveryErr))
}

func (s *Service) runPackage(
	ctx context.Context, scratch string, job sqlcgen.ClaimVideoRow, attempt uuid.UUID, prefix string, logger *slog.Logger,
) error {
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
	// The claim's lease started before this point, so counting from here
	// would overrun it; one renewal interval of margin covers the gap.
	claimed := time.Now()
	jobCtx, stopJob := context.WithCancelCause(ctx)
	defer stopJob(nil)
	go s.renewLease(jobCtx, job.ID, attempt, leaseRenewal, packageLease, claimed, stopJob, logger)
	progress := newPackagingProgress(s.recordPackaging(job.ID, attempt), logger.With("video_id", job.ID))
	err := s.packageVideo(jobCtx, scratch, job, &out, progress, logger)
	if err == nil {
		err = s.finishPackage(jobCtx, job, out)
	}
	if cause := context.Cause(jobCtx); err != nil && errors.Is(cause, errLeaseLost) {
		err = errors.Join(cause, err)
	}
	return err
}

// renewLease keeps a packaging job's claim until ctx ends, so no other worker
// takes the job over while it encodes: every interval, it extends the lease to
// lease from now. It ends the job through lost once another worker holds the
// claim, or once the last lease confirmed (the first one at claimed) ran out.
func (s *Service) renewLease(
	ctx context.Context, id, attempt uuid.UUID, every, lease time.Duration, claimed time.Time,
	lost context.CancelCauseFunc, logger *slog.Logger,
) {
	keepLease(ctx, func(ctx context.Context) (int64, error) {
		return s.DB.Queries().ExtendPackagingLease(ctx, sqlcgen.ExtendPackagingLeaseParams{
			LeaseSeconds: lease.Seconds(), ID: id, PackagingID: attempt,
		})
	}, every, lease, claimed, lost, logger.With("video_id", id))
}

// keepLease is renewLease for any claim: extend renews it and returns 0 once
// another worker holds it.
func keepLease(
	ctx context.Context, extend func(context.Context) (int64, error), every, lease time.Duration, claimed time.Time,
	lost context.CancelCauseFunc, logger *slog.Logger,
) {
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	confirmed := claimed.Add(lease - every)
	expiry := time.NewTimer(time.Until(confirmed))
	defer expiry.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-expiry.C:
			logger.Warn("packaging lease ran out before it could be renewed")
			lost(errLeaseLost)
			return
		case <-ticker.C:
		}
		started := time.Now()
		// A renewal that would answer after the confirmed lease ran out could
		// extend a claim another worker may already hold; give up before then.
		deadline := started.Add(leaseCallTimeout)
		if confirmed.Before(deadline) {
			deadline = confirmed
		}
		callCtx, cancel := context.WithDeadline(ctx, deadline)
		count, err := extend(callCtx)
		cancel()
		switch {
		case err != nil:
			if ctx.Err() == nil {
				logger.Warn("could not extend packaging lease", "error", err)
			}
		case count == 0:
			logger.Warn("packaging lease was lost")
			lost(errLeaseLost)
			return
		case time.Now().After(confirmed):
			// The renewal went through, but this job may have run past the
			// lease it knew of meanwhile; another worker may hold the claim.
			logger.Warn("packaging lease was renewed too late")
			lost(errLeaseLost)
			return
		default:
			confirmed = started.Add(lease)
			expiry.Reset(time.Until(confirmed))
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
		if retireErr := retirePreviousPackage(ctx, q, job.TitleID, job.EpisodeID); retireErr != nil {
			return retireErr
		}
		count, err := q.FinishPackagedVideo(ctx, out)
		if err != nil {
			return err
		}
		if count != 1 {
			return errors.New("packaging lease changed")
		}
		return scheduleSourceCleanup(ctx, q, job.ID, nil)
	})
}

// failPackage gives a video back after its packaging attempt failed with
// cause. An attempt on an upload still arriving counts for nothing: the upload
// is packaged once it is complete instead (or, interrupted, live again).
func (s *Service) failPackage(
	ctx context.Context, job sqlcgen.ClaimVideoRow, attempt uuid.UUID, prefix string, interrupted bool, cause error,
) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		// Check the ready prefix before cleanup in case COMMIT succeeded and its acknowledgement was lost.
		current, err := q.LockVideo(ctx, job.ID)
		if err != nil && !store.IsNotFound(err) {
			return err
		}
		if current.S3Prefix != nil && *current.S3Prefix == prefix {
			return nil
		}
		if current.State == model.VideoStateUploading || (current.State == model.VideoStatePackaging && errors.Is(cause, errNotStreamable)) {
			var live *bool
			if !interrupted {
				live = new(bool)
			}
			if _, releaseErr := q.ReleaseLivePackaging(ctx, sqlcgen.ReleaseLivePackagingParams{
				ID: job.ID, PackagingID: attempt, LivePackaging: live,
			}); releaseErr != nil {
				return releaseErr
			}
			return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
		}
		if interrupted {
			if requeueErr := q.RequeueInterruptedPackage(ctx, sqlcgen.RequeueInterruptedPackageParams{ID: job.ID, PackagingID: &attempt}); requeueErr != nil {
				return requeueErr
			}
			return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
		}
		final, reason := job.Attempts >= 3, "Video packaging failed"
		if errors.Is(cause, errNoVideo) {
			final, reason = true, "The file has no picture, only sound or subtitles"
		}
		count, err := q.MarkPackagingFailure(ctx, sqlcgen.MarkPackagingFailureParams{
			ID: job.ID, PackagingID: &attempt, Reason: reason, Final: final,
		})
		if err != nil {
			return err
		}
		if count == 1 && final {
			if err := scheduleSourceCleanup(ctx, q, job.ID, nil); err != nil {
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
		// Append takes the upload lock before updating the row we hold here.
		// Skip an active transfer instead of waiting for the lock in reverse order.
		idle, lockErr := q.TryLockUpload(ctx, video.ID)
		if lockErr != nil || !idle {
			return lockErr
		}
		if err := scheduleDelete(ctx, q, video); err != nil {
			return err
		}
		return q.DeleteVideo(ctx, video.ID)
	}); err != nil && ctx.Err() == nil {
		logger.Warn("could not expire abandoned upload", "error", err)
	}
	if ended, err := s.endCrashedConversion(ctx); err != nil && ctx.Err() == nil {
		logger.Warn("could not end a crashed conversion", "error", err)
	} else if ended {
		logger.Info("cleaning up after a crashed conversion")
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
		BitRate  string `json:"bit_rate"`
	}
	Streams []probeStream
}

type probeStream struct {
	Index         int
	Codec         string "json:\"codec_name\""
	Type          string "json:\"codec_type\""
	Width         int
	Height        int
	PixFmt        string "json:\"pix_fmt\""
	FrameRate     string `json:"avg_frame_rate"`
	GuessedRate   string `json:"r_frame_rate"`
	ColorTransfer string `json:"color_transfer"`
	SideData      []struct {
		Type string "json:\"side_data_type\""
	} "json:\"side_data_list\""
	Channels    int
	BitRate     string `json:"bit_rate"`
	Tags        struct{ Language string }
	Disposition struct {
		AttachedPic int "json:\"attached_pic\""
		Default     int
		Forced      int
	}
}

// guessedFrameRate returns the frame rate FFmpeg takes the video for, or "".
func (p probeResult) guessedFrameRate() string {
	for _, stream := range p.Streams {
		if stream.Type == "video" && stream.Disposition.AttachedPic == 0 && frameRate(stream.GuessedRate) > 0 {
			return stream.GuessedRate
		}
	}
	return ""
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
	return probeMedia(ctx, input, nil)
}

func probeMedia(ctx context.Context, input []string, source io.Reader) (probeResult, error) {
	args := append([]string{"-v", "error", "-show_entries", "format=duration,bit_rate:stream=index,codec_name,codec_type,width,height,pix_fmt,avg_frame_rate,r_frame_rate,color_transfer,channels,bit_rate:stream_disposition=attached_pic,default,forced:stream_tags=language:stream_side_data=side_data_type", "-of", "json"}, input...)
	// The presigned URL can appear in diagnostics. Return an error without subprocess output.
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3 or a scratch file.
	command := exec.CommandContext(ctx, "ffprobe", args...)
	command.Stdin = source
	data, err := command.Output()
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
	ctx context.Context, scratch string, job sqlcgen.ClaimVideoRow, out *sqlcgen.FinishPackagedVideoParams,
	progress *packagingProgress, logger *slog.Logger,
) error {
	started := time.Now()
	progress.Stage(ctx, stageProbing, false)
	dir, err := os.MkdirTemp(scratch, "quay-package-")
	if err != nil {
		return fmt.Errorf("create packaging directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(dir) }()
	source, err := s.openSource(ctx, job)
	if err != nil {
		return err
	}
	defer source.Close()

	probe, err := probeSource(ctx, source.input)
	if err != nil {
		return errors.Join(source.err(), err)
	}
	// Both seekable uploads and growing sources can publish EVENT playlists.
	// The input mode still determines how FFmpeg reads and verifies the source.
	progress.Stage(ctx, stageAnalyzing, false)
	sampleInput := source.input
	if job.State == model.VideoStateUploading {
		// Stop analyzing on an idle upload without shortening the remux wait.
		sampleInput = liveInput(source.chunks.url + "?sample")
	}
	crop, confident := headCrop(ctx, sampleInput, nil, probe)
	out.Crop = crop
	if job.State == model.VideoStateUploading {
		// Only the packaging read can prove that ffmpeg consumed the upload.
		source.input = liveInput(source.chunks.url + "?package")
	}
	publisher := s.newLivePublisher(dir, out, job.SizeBytes, logger)
	if err = remux(ctx, dir, source.input, probe, out, crop, progress, publisher); err != nil {
		return errors.Join(source.err(), err)
	}
	published := publisher.published()
	if job.State == model.VideoStateUploading {
		// ffmpeg takes a source that stopped early for one that ended.
		if err = source.err(); err != nil {
			return err
		}
		if !source.chunks.readToEnd() {
			return errors.New("ffmpeg stopped before the end of the source")
		}
		if out.DurationSeconds == nil {
			if out.DurationSeconds, err = liveDuration(dir); err != nil {
				return err
			}
		}
	}
	if job.State != model.VideoStateUploading && len(published) == 0 && crop == nil {
		// A seekable source with nothing published can still be packaged again.
		if err = cutBars(ctx, dir, source.input, probe, out, progress, logger); err != nil {
			return err
		}
	} else {
		progress.Stage(ctx, stageAnalyzing, false)
		out.CropCheckedAt = checkLiveCrop(ctx, publisher.opener(), out.Video, confident, dolbyVision(probe))
	}
	packaged := time.Now()
	out.PackageBytes, err = s.publishFiles(ctx, dir, *out.S3Prefix, progress, published)
	if err == nil {
		logger.Info("stored HLS package", "video_id", out.ID, "bytes", out.PackageBytes, "cropped", out.Crop != nil, "growing_input", job.State == model.VideoStateUploading,
			"package_ms", packaged.Sub(started).Milliseconds(), "store_ms", time.Since(packaged).Milliseconds())
	}
	return err
}

// packageSource is where ffmpeg reads a video being packaged.
type packageSource struct {
	input  []string
	chunks *chunkSource
	watch  *uploadWatch
}

// openSource opens the upload of job for ffmpeg: its chunks, served while
// they arrive, or the object of an upload made before chunks. Live, it reads
// front to back, and fails with errNotStreamable for a source that cannot.
func (s *Service) openSource(ctx context.Context, job sqlcgen.ClaimVideoRow) (*packageSource, error) {
	live := job.State == model.VideoStateUploading
	key, _, _, err := s.uploadChunk(ctx, job.ID, job.SizeBytes, 0)
	if err != nil {
		return nil, err
	}
	first, _, _, err := s.Storage.Get(ctx, key)
	if errors.Is(err, fs.ErrNotExist) && !live {
		url, urlErr := s.Storage.OpenSource(ctx, sourceKey(job.ID))
		if urlErr != nil {
			return nil, errors.New("could not open staged source")
		}
		return &packageSource{input: sourceInput(url.String(), false)}, nil
	}
	if err != nil {
		return nil, errors.New("could not open staged source")
	}
	_ = first.Close()
	watch := newUploadWatch(s.DB, job)
	if live {
		// A tus request may end in the middle of a container header. Read only
		// the bytes needed for detection, across committed chunk boundaries.
		head := &chunkReader{ctx: ctx, source: &chunkSource{
			service: s, id: job.ID, size: job.SizeBytes, watch: watch,
		}}
		sniffed := streamable(readerAt{head}, min(job.SizeBytes, s.chunkSize()))
		head.Close()
		if !sniffed {
			return nil, errors.Join(errNotStreamable, watch.err())
		}
	}
	chunks, err := s.openChunkSource(ctx, job, watch)
	if err != nil {
		return nil, err
	}
	input := sourceInput(chunks.url, false)
	if live {
		input = liveInput(chunks.url)
	}
	return &packageSource{input: input, chunks: chunks, watch: watch}, nil
}

// err returns why reading the upload failed, if it did.
func (p *packageSource) err() error {
	if p.watch == nil {
		return nil
	}
	return p.watch.err()
}

func (p *packageSource) Close() {
	if p.chunks != nil {
		_ = p.chunks.Close()
	}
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
	return remux(ctx, dir, input, probe, out, crop, progress, nil)
}

// remux packages the source into dir as HLS. The video stream is copied when
// its codec plays everywhere and nothing is cut out of it; otherwise it is
// encoded, with crop (when set) cut out. It reports how far ffmpeg is to
// progress (which can be nil) as the packaging or encoding stage. With live
// set, the playlists are EVENT playlists while ffmpeg runs, which live
// publishes as they grow, and VOD playlists once it is done.
func remux(
	ctx context.Context, dir string, input []string, probe probeResult, out *sqlcgen.FinishPackagedVideoParams,
	crop *model.VideoCrop, progress *packagingProgress, live *livePublisher,
) error {
	return remuxSource(ctx, dir, input, nil, probe, planAudio(probe, true), out, crop, progress, live, false)
}

// fragmentEncoderTimeBase is the clock of the pictures encoded for a batch. By
// default it ticks once per frame. Matroska rounds timestamps to milliseconds,
// so in a batch that starts between two ticks, neighboring frames round to the
// same one and FFmpeg aborts, on every retry. The MP4 track timescale follows
// this clock; 24000 is what 23.976 fps sources got from the default.
const fragmentEncoderTimeBase = "1/24000"

// remuxSource also accepts a non-seekable fragmented MP4 on stdin. Each
// batch retains its input frame cadence, including when its first PTS is nonzero.
// With deferred set, the package goes without the small rendition for now.
func remuxSource(
	ctx context.Context, dir string, input []string, source io.Reader, probe probeResult, audio audioPlan,
	out *sqlcgen.FinishPackagedVideoParams, crop *model.VideoCrop, progress *packagingProgress, live *livePublisher, deferred bool,
) error {
	out.Video = nil
	out.Audio = audio.tracks()
	subtitles := setPackageMetadata(out, probe)
	if out.Video == nil {
		return errNoVideo
	}
	args := []string{"-nostdin", "-hide_banner", "-loglevel", "error"}
	if source != nil {
		args = append(args, "-xerror")
	}
	measured := progress != nil && out.DurationSeconds != nil
	if measured {
		args = append(args, "-progress", "pipe:1", "-nostats")
	}
	args = append(args, input...)
	args = append(args, "-map", "0:V:0", "-map_metadata", "-1", "-map_chapters", "-1")
	args, encoded := appendVideoCodec(args, out.Video, sourcePixFmt(probe), crop)
	if source != nil && crop != nil {
		// Each PATCH must encode both renditions within fragmentBatchTimeout.
		preset := "veryfast"
		if out.Video.Codec == "hevc" {
			preset = "ultrafast"
		}
		args = append(args, "-preset:v:0", preset, "-fps_mode:v:0", "passthrough", "-enc_time_base:v:0", fragmentEncoderTimeBase)
	}
	fallback := fallbackVideo(probe, out.Video)
	if fallback != nil {
		// FFmpeg 5 omits a copied stream whose bitrate is unknown from a
		// multi-variant master. This option supplies metadata for the copy.
		if !encoded {
			bitrate, _ := strconv.ParseInt(probe.Format.BitRate, 10, 64)
			if bitrate <= 0 {
				bitrate = 8_000_000
			}
			args = append(args, "-b:v:0", strconv.FormatInt(bitrate, 10))
		}
	}
	if fallback != nil && !deferred {
		var filters []string
		if crop != nil {
			filters = append(filters, fmt.Sprintf("crop=%d:%d:%d:%d", crop.Width, crop.Height, crop.X, crop.Y))
		}
		args = append(args, "-map", "0:V:0")
		args = appendFallbackCodec(args, 1, fallback, filters...)
		if source != nil {
			// A fresh CFR encoder can fill the initial PTS offset with duplicate frames.
			args = append(args, "-fps_mode:v:1", "passthrough", "-enc_time_base:v:1", fragmentEncoderTimeBase)
		}
	}
	if live != nil {
		live.fallback, live.audio = fallback, audio
	}
	args = appendAudioCodecs(args, audio)
	args = appendPlaylists(args, audio, subtitles, live != nil, fallback != nil, deferred)
	if deferred {
		fallback = nil
	}
	stage := stagePackaging
	if encoded || fallback != nil {
		stage = stageEncoding
	} else if live == nil {
		// A live package takes as long as its upload; a stalled upload ends it.
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, packagingTimeout)
		defer cancel()
	}
	progress.Stage(ctx, stage, measured)
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3 or a scratch file.
	command := exec.CommandContext(ctx, "ffmpeg", args...)
	command.Dir = dir
	command.Stdin = source
	var report func(float64)
	if measured {
		duration := *out.DurationSeconds
		report = func(seconds float64) { progress.Update(ctx, seconds/duration) }
	}
	stopLive := func() {}
	if live != nil {
		liveCtx, cancel := context.WithCancel(ctx)
		done := make(chan struct{})
		go telemetry.Guarded(func() { defer close(done); live.run(liveCtx) })()
		stopLive = func() { cancel(); <-done }
	}
	var messages outputEnd
	command.Stderr = &messages
	packageErr := runFFmpeg(command, report)
	stopLive()
	if packageErr != nil {
		return fmt.Errorf("ffmpeg could not package the staged video: %w: %s", packageErr, &messages)
	}
	if err := completePackage(ctx, dir, out, audio, fallback); err != nil {
		return err
	}
	if live != nil {
		if err := finishPlaylists(dir); err != nil {
			return err
		}
	}
	return addSubtitlePlaylists(dir, out)
}

// completePackage records in out what the package FFmpeg wrote to dir holds,
// and corrects its master playlist and what its init segments leave out.
func completePackage(
	ctx context.Context, dir string, out *sqlcgen.FinishPackagedVideoParams, audio audioPlan, fallback *model.VideoInfo,
) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	if out.Video.Codec == "hevc" {
		main, readErr := readPlaylistInit(root, "main")
		if readErr != nil {
			return readErr
		}
		out.Video.HDRFormat, out.Video.HDR = main.hdr, main.hdr != nil
	}
	var master []byte
	if audio.hasSurround() {
		if err = finishAudio(root, audio); err != nil {
			return err
		}
		out.Audio = audio.tracks()
		unknown := func(string) int64 { return 0 } // until describeMaster
		var variants []masterVariant
		if fallback != nil {
			variants = append(variants, masterVariant{stem: "fallback", video: fallback, bandwidth: unknown})
		}
		variants = append(variants, masterVariant{stem: "main", video: out.Video, bandwidth: unknown})
		master, err = surroundMaster(root, audio, variants)
	} else {
		master, err = root.ReadFile("master.m3u8")
		if err == nil && fallback != nil {
			master, err = withMainVariant(master, out)
		}
	}
	if err != nil {
		return fmt.Errorf("HLS master playlist: %w", err)
	}
	if master, err = describeMaster(ctx, master, dirOpener(dir), fileSizes(root)); err != nil {
		return err
	}
	return root.WriteFile("master.m3u8", preferFallbackVariant(master), 0o600)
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

// outputEnd keeps the end of what a command writes, which says why it failed.
type outputEnd struct{ text []byte }

// outputEndSize is enough for FFmpeg's last few messages.
const outputEndSize = 1 << 10

func (o *outputEnd) Write(p []byte) (int, error) {
	o.text = append(o.text, p...)
	if extra := len(o.text) - outputEndSize; extra > 0 {
		o.text = append(o.text[:0], o.text[extra:]...)
	}
	return len(p), nil
}

// urlQuery is the part of a private S3 URL that opens it.
var urlQuery = regexp.MustCompile(`(https?://[^\s?'"]*)\?[^\s'"]*`)

// String leaves out the signatures of URLs, because errors are logged and
// reported. The first line can be cut off anywhere, even within a URL, so a
// full buffer goes without it.
func (o *outputEnd) String() string {
	text := string(o.text)
	if len(o.text) == outputEndSize {
		_, text, _ = strings.Cut(text, "\n")
	}
	return urlQuery.ReplaceAllString(strings.TrimSpace(text), "$1")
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
// its bytes stored so far to progress (which can be nil). Files in stored, by
// name and size, are there already. Segments go first, then the playlists,
// and the master playlist last, so a player that reads the package while it
// is stored (a live package) never finds a file missing.
func (s *Service) publishFiles(ctx context.Context, dir, prefix string, progress *packagingProgress, stored map[string]int64) (int64, error) {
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
	var total, pending int64
	var waves [3][]os.FileInfo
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
		if size, done := stored[info.Name()]; done && size == info.Size() {
			continue
		}
		pending += info.Size()
		wave := 0
		switch {
		case info.Name() == "master.m3u8":
			wave = 2
		case strings.HasSuffix(info.Name(), ".m3u8"):
			wave = 1
		}
		waves[wave] = append(waves[wave], info)
	}
	progress.Stage(ctx, stagePublishing, true)
	var done atomic.Int64
	for _, files := range waves {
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
				if pending > 0 {
					progress.Update(writeCtx, float64(done.Add(info.Size()))/float64(pending))
				}
				return nil
			})
		}
		if err := writes.Wait(); err != nil {
			return 0, err
		}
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
