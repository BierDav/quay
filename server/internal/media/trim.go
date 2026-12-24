package media

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// TrimOptions selects the ready videos TrimBars looks at.
type TrimOptions struct {
	// VideoID limits the run to one video.
	VideoID *uuid.UUID
	// Recheck looks at videos that were checked before as well.
	Recheck bool
	// Limit stops after this many videos; 0 looks at all of them.
	Limit int
	// DryRun only reports the bars it finds and changes nothing.
	DryRun bool
}

// TrimReport counts what TrimBars did.
type TrimReport struct {
	Checked, Trimmed, Failed int
}

// errKeepBars indicates that a video's bars are to stay, as found.
var errKeepBars = errors.New("bars kept")

// ErrPackageChanged indicates that a video's package was replaced or removed
// while it was packaged again.
var ErrPackageChanged = errors.New("the video's package changed meanwhile")

// TrimBars looks for black bars burned into ready videos packaged before
// detection existed (or all of them with Recheck) and packages the ones with
// bars again, from their stored package, with the bars cut out. Videos without
// bars are only marked as checked.
func (s *Service) TrimBars(ctx context.Context, scratch string, opts TrimOptions, logger *slog.Logger) (TrimReport, error) {
	var report TrimReport
	limit := int32(1 << 30)
	if opts.Limit > 0 {
		limit = int32(min(opts.Limit, 1<<30))
	}
	videos, err := s.DB.Queries().ListCropCandidates(ctx, sqlcgen.ListCropCandidatesParams{
		Recheck: opts.Recheck, OnlyID: opts.VideoID, MaxRows: limit,
	})
	if err != nil {
		return report, err
	}
	for _, video := range videos {
		if ctx.Err() != nil {
			return report, ctx.Err()
		}
		trimmed, trimErr := s.trimVideo(ctx, scratch, video, opts.DryRun, logger)
		report.Checked++
		switch {
		case trimErr != nil:
			report.Failed++
			logger.Warn("could not trim black bars", "video_id", video.ID, "error", trimErr)
		case trimmed:
			report.Trimmed++
		}
	}
	if report.Failed > 0 {
		return report, fmt.Errorf("%d of %d videos failed", report.Failed, report.Checked)
	}
	return report, nil
}

func (s *Service) trimVideo(ctx context.Context, scratch string, video sqlcgen.Video, dryRun bool, logger *slog.Logger) (bool, error) {
	if video.Video == nil || video.S3Prefix == nil {
		return false, errors.New("video size or package unknown")
	}
	started := time.Now()
	crop, err := detectCrop(ctx, s.packageOpener(video), video.Video.Width, video.Video.Height)
	if err != nil {
		return false, fmt.Errorf("look for bars: %w", err)
	}
	logger.Info("looked for black bars", "video_id", video.ID, "width", video.Video.Width, "height", video.Video.Height,
		"crop", formatCrop(crop), "dry_run", dryRun, "detect_ms", time.Since(started).Milliseconds())
	if dryRun {
		return crop != nil, nil
	}
	if crop == nil {
		count, markErr := s.DB.Queries().MarkCropChecked(ctx, sqlcgen.MarkCropCheckedParams{ID: video.ID, S3Prefix: video.S3Prefix})
		if markErr == nil && count == 0 {
			markErr = ErrPackageChanged
		}
		return false, markErr
	}
	if err := s.repackage(ctx, scratch, video, crop, logger); errors.Is(err, errKeepBars) {
		_, err = s.DB.Queries().MarkCropChecked(ctx, sqlcgen.MarkCropCheckedParams{ID: video.ID, S3Prefix: video.S3Prefix})
		return false, err
	} else if err != nil {
		return false, err
	}
	logger.Info("cut black bars out of video", "video_id", video.ID, "crop", formatCrop(crop),
		"total_ms", time.Since(started).Milliseconds())
	return true, nil
}

func formatCrop(crop *model.VideoCrop) string {
	if crop == nil {
		return "none"
	}
	return fmt.Sprintf("%dx%d+%d+%d", crop.Width, crop.Height, crop.X, crop.Y)
}

// packageOpener reads a video's package files from S3, or from the archive
// while it is evicted.
func (s *Service) packageOpener(video sqlcgen.Video) packageOpener {
	return func(ctx context.Context, name string) (io.ReadCloser, error) {
		file, _, err := s.openStreamFile(ctx, video, name, nil)
		return file, err
	}
}

// repackage rebuilds a source from a video's package, packages it again with
// crop cut out under a new prefix, and swaps the new package in.
func (s *Service) repackage(ctx context.Context, scratch string, video sqlcgen.Video, crop *model.VideoCrop, logger *slog.Logger) error {
	dir, err := os.MkdirTemp(scratch, "quay-trim-")
	if err != nil {
		return fmt.Errorf("create scratch directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(dir) }()
	source := filepath.Join(dir, "source.mkv")
	if _, err = s.joinPackage(ctx, video, dir, source); err != nil {
		return err
	}
	packageDir := filepath.Join(dir, "package")
	if err = os.Mkdir(packageDir, 0o700); err != nil {
		return err
	}
	input := sourceInput(source, true)
	probe, err := probeSource(ctx, input)
	if err != nil {
		return err
	}
	if dolbyVision(probe) {
		logger.Info("keeping the black bars of a Dolby Vision video", "video_id", video.ID, "crop", formatCrop(crop))
		return errKeepBars
	}
	out := sqlcgen.FinishPackagedVideoParams{ID: video.ID}
	if err = remux(ctx, packageDir, input, probe, &out, crop, nil, nil); err != nil {
		return err
	}
	_ = os.Remove(source)
	// The crop is kept in the original source's pixels, when the package was cut before.
	stored := *crop
	if video.Crop != nil {
		stored.X += video.Crop.X
		stored.Y += video.Crop.Y
	}
	prefix := videoPrefix(video.ID) + "/" + uuid.NewString()
	bytes, err := s.publishFiles(ctx, packageDir, prefix, nil, nil)
	if err == nil {
		checked := time.Now()
		err = s.swapPackage(ctx, video, prefix, bytes, out, &stored, &checked, nil)
	}
	if err != nil {
		cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
		defer cancel()
		var live bool
		cleanupErr := s.DB.InTx(cleanupCtx, func(ctx context.Context, q *sqlcgen.Queries) error {
			var discardErr error
			live, discardErr = discardPackage(ctx, q, video.ID, prefix)
			return discardErr
		})
		if cleanupErr != nil {
			logger.Warn("could not schedule cleanup of an unused package", "video_id", video.ID, "error", cleanupErr)
		} else if live {
			return nil
		}
	}
	return err
}

// swapPackage replaces a video's package with one made again from it, and
// schedules the old package and its archived pack for deletion. The archive
// worker then archives the new package. also, when set, runs in the same transaction.
func (s *Service) swapPackage(
	ctx context.Context, video sqlcgen.Video, prefix string, bytes int64, out sqlcgen.FinishPackagedVideoParams,
	crop *model.VideoCrop, cropChecked *time.Time, also func(context.Context, *sqlcgen.Queries) error,
) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if _, err := q.LockVideo(ctx, video.ID); err != nil {
			return err
		}
		count, err := q.ReplaceVideoPackage(ctx, sqlcgen.ReplaceVideoPackageParams{
			ID: video.ID, NewPrefix: &prefix, OldPrefix: video.S3Prefix, PackageBytes: bytes,
			DurationSeconds: out.DurationSeconds, Video: out.Video, Audio: out.Audio, Subtitles: out.Subtitles, Crop: crop, CropCheckedAt: cropChecked,
		})
		if err != nil {
			return err
		}
		if count != 1 {
			return ErrPackageChanged
		}
		if also != nil {
			if err := also(ctx, q); err != nil {
				return err
			}
		}
		if err := q.RemoveFallback(ctx, video.ID); err != nil {
			return err
		}
		if err := q.ScheduleArchiveCleanup(ctx, video.ID); err != nil {
			return err
		}
		if err := q.DeleteVideoArchive(ctx, video.ID); err != nil {
			return err
		}
		// The new package gets thumbnails of its own.
		if err := q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: thumbnailPrefix(*video.S3Prefix), Prefix: true}); err != nil {
			return err
		}
		return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: *video.S3Prefix, Prefix: true})
	})
}

// discardPackage schedules a package that was not swapped in for deletion. It
// reports true and keeps the package when it is the video's current one: the
// swap's COMMIT succeeded and only its answer was lost.
func discardPackage(ctx context.Context, q *sqlcgen.Queries, id uuid.UUID, prefix string) (live bool, err error) {
	current, err := q.LockVideo(ctx, id)
	if err != nil && !store.IsNotFound(err) {
		return false, err
	}
	if current.S3Prefix != nil && *current.S3Prefix == prefix {
		return true, nil
	}
	return false, q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
}

// joinPackage turns a video's HLS package back into one Matroska source with
// every track of the original package: each playlist's fragments are joined
// into one fragmented MP4, and those and the WebVTT subtitles are muxed
// together with the tracks' languages and flags. It returns how many bytes the
// picture takes, with the sound if a package keeps its only track in there.
func (s *Service) joinPackage(ctx context.Context, video sqlcgen.Video, dir, target string) (int64, error) {
	open := s.packageOpener(video)
	master, err := open(ctx, "master.m3u8")
	if err != nil {
		return 0, fmt.Errorf("open master playlist: %w", err)
	}
	audioPlaylists, err := parseAudioRenditions(master)
	_ = master.Close()
	if err != nil {
		return 0, err
	}
	audioPlaylists = bestRenditions(audioPlaylists)
	playlists := append([]string{"main.m3u8"}, audioPlaylists...)
	var inputs []string
	for i, playlist := range playlists {
		joined := filepath.Join(dir, fmt.Sprintf("track-%d.mp4", i))
		if err = s.joinStoredPlaylist(ctx, video, open, playlist, joined); err != nil {
			return 0, err
		}
		inputs = append(inputs, joined)
	}
	for i := range video.Subtitles {
		local := filepath.Join(dir, subtitleStem(i)+".vtt")
		if err = copyPackageFile(ctx, open, subtitleStem(i)+".vtt", local); err != nil {
			return 0, err
		}
		inputs = append(inputs, local)
	}
	picture, err := os.Stat(inputs[0])
	if err != nil {
		return 0, err
	}
	args := joinArgs(inputs, len(audioPlaylists), sourceTracks(video.Audio), video.Subtitles, target)
	//nolint:gosec // Fixed executable and flags, with scratch files only.
	if output, err := exec.CommandContext(ctx, "ffmpeg", args...).CombinedOutput(); err != nil {
		return 0, fmt.Errorf("ffmpeg could not join the package: %w: %s", err, strings.TrimSpace(string(output)))
	}
	for _, input := range inputs {
		_ = os.Remove(input)
	}
	return picture.Size(), nil
}

// joinArgs muxes the joined playlists (video first, then audioRenditions audio
// renditions) and the subtitle files into target, keeping every timestamp.
func joinArgs(inputs []string, audioRenditions int, audio, subtitles model.TrackList, target string) []string {
	args := []string{"-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-copyts"}
	for _, input := range inputs {
		args = append(args, "-protocol_whitelist", "file", "-i", input)
	}
	args = append(args, "-map", "0:V:0")
	if audioRenditions == 0 {
		// Without renditions, the only audio track is muxed into the video's playlist.
		args = append(args, "-map", "0:a?")
	}
	for i := range audioRenditions {
		args = append(args, "-map", strconv.Itoa(1+i)+":a:0")
	}
	for i := range len(inputs) - 1 - audioRenditions {
		args = append(args, "-map", strconv.Itoa(1+audioRenditions+i)+":s:0")
	}
	args = append(args, "-c", "copy", "-map_metadata", "-1")
	for i, track := range audio {
		stream := ":s:a:" + strconv.Itoa(i)
		disposition := "0"
		if track.Default {
			disposition = "default"
		}
		args = append(args, "-metadata"+stream, "language="+track.Language, "-disposition"+stream[2:], disposition)
	}
	for i, track := range subtitles {
		stream := ":s:s:" + strconv.Itoa(i)
		disposition := "0"
		if track.Forced {
			disposition = "forced"
		}
		args = append(args, "-metadata"+stream, "language="+track.Language, "-disposition"+stream[2:], disposition)
	}
	return append(args, "-f", "matroska", target)
}

// joinPlaylist writes the init segment and every media segment of a package
// playlist, back to back, into one fragmented MP4 file.
func joinPlaylist(ctx context.Context, open packageOpener, playlist, target string) error {
	file, err := open(ctx, playlist)
	if err != nil {
		return fmt.Errorf("open %s: %w", playlist, err)
	}
	text, err := io.ReadAll(io.LimitReader(file, (4<<20)+1))
	_ = file.Close()
	if err != nil {
		return err
	}
	if len(text) > 4<<20 {
		return errors.New("video playlist exceeds the supported size")
	}
	sections, err := parseVideoPlaylistSections(strings.NewReader(string(text)))
	if err != nil {
		return fmt.Errorf("%s: %w", playlist, err)
	}
	if len(sections) > 1 {
		return joinPlaylistSections(ctx, open, sections, text, target)
	}
	stream := &chainReader{ctx: ctx, open: open, names: append([]string{sections[0].init}, sections[0].segments...)}
	defer func() { _ = stream.Close() }()
	return writeFile(target, stream)
}

func joinPlaylistSections(ctx context.Context, open packageOpener, sections []videoPlaylistSection, text []byte, target string) error {
	dir, err := os.MkdirTemp(filepath.Dir(target), "quay-hls-")
	if err != nil {
		return err
	}
	defer func() { _ = os.RemoveAll(dir) }()
	copied := make(map[string]bool)
	copies, copyCtx := errgroup.WithContext(ctx)
	copies.SetLimit(joinConcurrency)
	for _, section := range sections {
		for _, name := range append([]string{section.init}, section.segments...) {
			if copied[name] || copyCtx.Err() != nil {
				continue
			}
			copied[name] = true
			copies.Go(func() error { return copyPackageFile(copyCtx, open, name, filepath.Join(dir, name)) })
		}
	}
	if err := copies.Wait(); err != nil {
		return err
	}
	manifest := filepath.Join(dir, "playlist.m3u8")
	if err := writeFile(manifest, strings.NewReader(string(text))); err != nil {
		return err
	}
	//nolint:gosec // Fixed executable and flags, with scratch files only.
	cmd := exec.CommandContext(ctx, "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-xerror",
		"-protocol_whitelist", "file", "-i", manifest, "-map", "0", "-c", "copy",
		"-movflags", "+empty_moov+default_base_moof+frag_keyframe", "-f", "mp4", target)
	if output, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("ffmpeg could not join the playlist: %w: %s", err, strings.TrimSpace(string(output)))
	}
	return nil
}

func copyPackageFile(ctx context.Context, open packageOpener, name, target string) error {
	file, err := open(ctx, name)
	if err != nil {
		return fmt.Errorf("open %s: %w", name, err)
	}
	defer func() { _ = file.Close() }()
	return writeFile(target, file)
}

func writeFile(target string, source io.Reader) error {
	//nolint:gosec // A scratch path built by the caller.
	file, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	if _, err := io.Copy(file, source); err != nil {
		_ = file.Close()
		return err
	}
	return file.Close()
}

// parseAudioRenditions returns the playlists of the audio renditions a master
// playlist declares, in order.
func parseAudioRenditions(source io.Reader) ([]string, error) {
	var playlists []string
	scanner := bufio.NewScanner(source)
	for scanner.Scan() {
		line := scanner.Text()
		if !strings.HasPrefix(line, "#EXT-X-MEDIA:") || !strings.Contains(line, "TYPE=AUDIO") {
			continue
		}
		_, rest, found := strings.Cut(line, `URI="`)
		name, _, closed := strings.Cut(rest, `"`)
		if !found || !closed || strings.ContainsAny(name, "/\\?#") || !strings.HasSuffix(name, ".m3u8") {
			return nil, fmt.Errorf("unexpected audio rendition in the master playlist: %q", line)
		}
		playlists = append(playlists, name)
	}
	return playlists, scanner.Err()
}
