package media

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// HDRReport counts what FillHDR did.
type HDRReport struct {
	Checked, HDR, Failed int
}

// FillHDR records which ready videos are HDR, for those packaged before that
// was recorded. It reads their init segments and changes no package.
func (s *Service) FillHDR(ctx context.Context, dryRun bool, logger *slog.Logger) (HDRReport, error) {
	var report HDRReport
	videos, err := s.DB.Queries().ListVideosWithUnknownRange(ctx)
	if err != nil {
		return report, err
	}
	for _, video := range videos {
		if ctx.Err() != nil {
			return report, ctx.Err()
		}
		report.Checked++
		format, readErr := s.packagedHDR(ctx, video)
		if readErr == nil && format != nil {
			report.HDR++
			logger.Info("found an HDR video", "video_id", video.ID, "format", *format, "dry_run", dryRun)
			if !dryRun {
				info := *video.Video
				info.HDR, info.HDRFormat = true, format
				_, readErr = s.DB.Queries().SetVideoInfo(ctx, sqlcgen.SetVideoInfoParams{ID: video.ID, Video: &info, S3Prefix: video.S3Prefix})
			}
		}
		if readErr != nil {
			report.Failed++
			logger.Warn("could not look for HDR", "video_id", video.ID, "error", readErr)
		}
	}
	if report.Failed > 0 {
		return report, fmt.Errorf("%d of %d videos failed", report.Failed, report.Checked)
	}
	return report, nil
}

// packagedHDR returns the kind of HDR a stored package has, if any.
func (s *Service) packagedHDR(ctx context.Context, video sqlcgen.Video) (*string, error) {
	const maxFileBytes = 4 << 20
	open := s.packageOpener(video)
	read := func(name string) ([]byte, error) {
		file, err := open(ctx, name)
		if err != nil {
			return nil, err
		}
		defer func() { _ = file.Close() }()
		return io.ReadAll(io.LimitReader(file, maxFileBytes))
	}
	playlist, err := read("main.m3u8")
	if err != nil {
		return nil, err
	}
	files, _ := playlistFiles(string(playlist))
	if len(files) == 0 {
		return nil, errors.New("the package has no init segment")
	}
	init, err := read(files[0])
	if err != nil {
		return nil, err
	}
	tracks, err := readInitTracks(init)
	return tracks.hdr, err
}
