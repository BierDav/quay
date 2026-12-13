package media

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	packagingTimeout        = 90 * time.Minute
	packageWriteConcurrency = 8
)

// RunWorker packages queued uploads and retries object cleanup until ctx ends.
func (s *Service) RunWorker(ctx context.Context, scratch string, logger *slog.Logger) {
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
	jobCtx, cancel := context.WithTimeout(ctx, packagingTimeout)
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
	if err := s.packageVideo(ctx, scratch, &out, logger); err != nil {
		return err
	}
	return s.finishPackage(ctx, job, out)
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
	Streams []struct {
		Codec       string "json:\"codec_name\""
		Type        string "json:\"codec_type\""
		Width       int
		Height      int
		Channels    int
		Tags        struct{ Language string }
		Disposition struct {
			AttachedPic int "json:\"attached_pic\""
		}
	}
}

func (s *Service) packageVideo(ctx context.Context, scratch string, out *sqlcgen.FinishPackagedVideoParams, logger *slog.Logger) error {
	started := time.Now()
	source, err := s.Storage.OpenSource(ctx, sourceKey(out.ID))
	if err != nil {
		return errors.New("could not open staged source")
	}
	dir, err := os.MkdirTemp(scratch, "quay-package-")
	if err != nil {
		return fmt.Errorf("create packaging directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(dir) }()

	// Permit media containers and the internal S3 HTTP transport only.
	input := []string{"-protocol_whitelist", "http,https,tcp,tls", "-format_whitelist", "mov,matroska,avi,mpegts,mpeg,flv,asf", "-rw_timeout", "30000000"}
	probeArgs := append([]string{"-v", "error", "-show_entries", "format=duration:stream=codec_name,codec_type,width,height,channels:stream_disposition=attached_pic:stream_tags=language", "-of", "json"}, input...)
	probeArgs = append(probeArgs, source.String())
	// The presigned URL can appear in diagnostics. Return an error without subprocess output.
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3.
	data, err := exec.CommandContext(ctx, "ffprobe", probeArgs...).Output()
	if err != nil {
		return errors.New("ffprobe could not inspect the staged video")
	}
	var probe probeResult
	if decodeErr := json.Unmarshal(data, &probe); decodeErr != nil {
		return errors.New("ffprobe returned invalid media metadata")
	}
	setPackageMetadata(out, probe)
	if out.Video == nil {
		return errors.New("source has no video stream")
	}

	args := append([]string{"-nostdin", "-hide_banner", "-loglevel", "error"}, input...)
	args = append(args, "-i", source.String(), "-map", "0:V:0", "-map", "0:a:0?", "-map_metadata", "-1", "-map_chapters", "-1")
	switch out.Video.Codec {
	case "h264":
		args = append(args, "-c:v", "copy")
	case "hevc":
		args = append(args, "-c:v", "copy", "-tag:v", "hvc1")
	default:
		out.Video.Codec = "h264"
		args = append(args, "-c:v", "libx264", "-crf", "20", "-pix_fmt", "yuv420p", "-force_key_frames", "expr:gte(t,n_forced*6)")
	}
	if len(out.Audio) > 0 {
		audio := &out.Audio[0]
		if audio.Codec == "aac" && audio.Channels != nil && *audio.Channels <= 2 {
			args = append(args, "-c:a", "copy")
		} else {
			stereo := 2
			audio.Codec, audio.Channels = "aac", &stereo
			args = append(args, "-c:a", "aac", "-ac", "2", "-b:a", "160k")
		}
	}
	args = append(args, "-f", "hls", "-hls_playlist_type", "vod", "-hls_time", "6", "-hls_segment_type", "fmp4",
		"-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", "segment-%06d.m4s", "-master_pl_name", "master.m3u8", "main.m3u8")
	//nolint:gosec // Fixed executable and flags, with a URL issued by private S3.
	command := exec.CommandContext(ctx, "ffmpeg", args...)
	command.Dir = dir
	if packageErr := command.Run(); packageErr != nil {
		return errors.New("ffmpeg could not package the staged video")
	}
	packaged := time.Now()
	out.PackageBytes, err = s.publishFiles(ctx, dir, *out.S3Prefix)
	if err == nil {
		logger.Info("stored HLS package", "video_id", out.ID, "bytes", out.PackageBytes,
			"package_ms", packaged.Sub(started).Milliseconds(), "store_ms", time.Since(packaged).Milliseconds())
	}
	return err
}

func setPackageMetadata(out *sqlcgen.FinishPackagedVideoParams, probe probeResult) {
	out.Audio, out.Subtitles = model.TrackList{}, model.TrackList{}
	if seconds, err := strconv.ParseFloat(probe.Format.Duration, 64); err == nil && seconds > 0 && !math.IsInf(seconds, 0) {
		out.DurationSeconds = &seconds
	}
	for _, stream := range probe.Streams {
		switch {
		case stream.Type == "video" && stream.Disposition.AttachedPic == 0 && out.Video == nil:
			out.Video = &model.VideoInfo{Codec: stream.Codec, Width: stream.Width, Height: stream.Height}
		case stream.Type == "audio" && len(out.Audio) == 0:
			language := stream.Tags.Language
			if language == "" {
				language = "und"
			}
			out.Audio = append(out.Audio, model.Track{Codec: stream.Codec, Language: language, Channels: &stream.Channels, Default: true})
		}
	}
}

func (s *Service) publishFiles(ctx context.Context, dir, prefix string) (int64, error) {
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
	contentTypes := map[string]string{
		".m3u8": "application/vnd.apple.mpegurl", ".mp4": "video/mp4", ".m4s": "video/iso.segment",
	}
	var total int64
	files := make([]os.FileInfo, 0, len(entries))
	for _, entry := range entries {
		contentType := contentTypes[filepath.Ext(entry.Name())]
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
	writes, writeCtx := errgroup.WithContext(ctx)
	writes.SetLimit(packageWriteConcurrency)
	for _, info := range files {
		if writeCtx.Err() != nil {
			break
		}
		writes.Go(func() error {
			return s.publishFile(writeCtx, root, prefix, info, contentTypes[filepath.Ext(info.Name())])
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
