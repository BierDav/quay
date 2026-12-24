package media

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"image"
	"image/draw"
	"image/jpeg"
	"io"
	"log/slog"
	"math"
	"os/exec"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// The seek bar's thumbnails are the first pictures of the package's segments,
// on sheets of a few each, with a WebVTT index that says when each picture is
// and where on its sheet. They are made once a video is ready, from the start
// of each segment only, and kept beside the package rather than in it: they
// stay in S3 while the package is evicted.

const (
	// thumbnailRoot holds every video's thumbnails, by video and package.
	thumbnailRoot = "thumbnails/"
	// thumbnailSide is the longer side of a thumbnail in pixels.
	thumbnailSide = 320
	// A sheet has thumbnailColumns × thumbnailColumns pictures, small enough
	// (1600×900) for a TV to keep a few of them decoded.
	thumbnailColumns = 5
	// thumbnailSpacing is the least time between two thumbnails, in seconds.
	// The small rendition's segments are 2 s long.
	thumbnailSpacing = 5
	// thumbnailHeadBytes covers the first picture of nearly every segment;
	// the whole segment is read when it does not.
	thumbnailHeadBytes   = 256 << 10
	thumbnailQuality     = 75
	thumbnailConcurrency = 4
	thumbnailTimeout     = 30 * time.Minute
	thumbnailIndex       = "thumbnails.vtt"
)

var errNoPicture = errors.New("ffmpeg could not decode a segment's first picture")

var thumbnailFile = regexp.MustCompile(`^thumbnails([.]vtt|-[0-9]+[.]jpg)$`)

// thumbnailPrefix is where the thumbnails of the package at prefix are.
func thumbnailPrefix(prefix string) string {
	return thumbnailRoot + strings.TrimPrefix(prefix, "videos/")
}

// runThumbnails makes the thumbnails of ready videos that have none, one video
// at a time.
func (s *Service) runThumbnails(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		worked, err := s.thumbnailNext(ctx, logger)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not make thumbnails", "error", err)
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

func (s *Service) thumbnailNext(ctx context.Context, logger *slog.Logger) (bool, error) {
	job, err := s.DB.Queries().FindThumbnailJob(ctx)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	started := time.Now()
	count, err := s.makeThumbnails(ctx, job.Video)
	if err != nil {
		if ctx.Err() != nil {
			return true, ctx.Err()
		}
		deferErr := s.DB.Queries().DeferThumbnails(ctx, sqlcgen.DeferThumbnailsParams{
			VideoID: job.Video.ID, PackagePrefix: *job.Video.S3Prefix,
		})
		return true, errors.Join(fmt.Errorf("video %s: %w", job.Video.ID, err), deferErr)
	}
	logger.Info("made thumbnails", "video_id", job.Video.ID, "count", count, "total_ms", time.Since(started).Milliseconds())
	return true, nil
}

func (s *Service) makeThumbnails(ctx context.Context, video sqlcgen.Video) (int, error) {
	if video.Video == nil || video.Video.Width <= 0 || video.Video.Height <= 0 {
		return 0, errors.New("video size unknown")
	}
	workCtx, cancel := context.WithTimeout(ctx, thumbnailTimeout)
	defer cancel()
	open := s.renditionOpener(video)
	pictures, err := thumbnailPictures(workCtx, open)
	if err != nil {
		return 0, err
	}
	prefix := thumbnailPrefix(*video.S3Prefix)
	if err := s.storeThumbnails(workCtx, open, prefix, pictures, thumbnailSize(video.Video)); err != nil {
		// Nothing lists what was stored; the next try replaces it.
		return 0, err
	}
	return len(pictures), s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		current, lockErr := q.LockVideo(ctx, video.ID)
		if lockErr != nil && !store.IsNotFound(lockErr) {
			return lockErr
		}
		if lockErr != nil || current.S3Prefix == nil || *current.S3Prefix != *video.S3Prefix {
			// Deleted or packaged again meanwhile, and its cleanup may have run.
			return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: prefix, Prefix: true})
		}
		return q.PublishThumbnails(ctx, sqlcgen.PublishThumbnailsParams{VideoID: video.ID, PackagePrefix: *video.S3Prefix})
	})
}

// renditionOpener reads a video's package files as players get them, with the
// small rendition that was added to an older package.
func (s *Service) renditionOpener(video sqlcgen.Video) packageOpener {
	return func(ctx context.Context, name string) (io.ReadCloser, error) {
		if s.Archive != nil {
			file, _, err := s.openFallbackFile(ctx, video, name, nil)
			if err != nil {
				return nil, err
			}
			if file != nil {
				return file, nil
			}
		}
		file, _, err := s.openStreamFile(ctx, video, name, nil)
		if err != nil {
			return nil, err
		}
		return file, nil
	}
}

// thumbnailSize fits the video's shape into thumbnailSide.
func thumbnailSize(video *model.VideoInfo) image.Point {
	scale := thumbnailSide / float64(max(video.Width, video.Height))
	side := func(pixels int) int { return max(2, int(math.Round(float64(pixels)*scale))) }
	return image.Pt(side(video.Width), side(video.Height))
}

// thumbnailPicture is a segment whose first picture becomes a thumbnail.
type thumbnailPicture struct {
	init, segment string
	start         float64
}

// thumbnailPictures picks the segments, of the small rendition if there is one.
func thumbnailPictures(ctx context.Context, open packageOpener) ([]thumbnailPicture, error) {
	playlist, err := open(ctx, "fallback.m3u8")
	if err != nil {
		if playlist, err = open(ctx, "main.m3u8"); err != nil {
			return nil, fmt.Errorf("open video playlist: %w", err)
		}
	}
	sections, err := parseVideoPlaylistSections(playlist)
	_ = playlist.Close()
	if err != nil {
		return nil, err
	}
	var pictures []thumbnailPicture
	for _, section := range sections {
		for i, name := range section.segments {
			start := section.starts[i]
			if len(pictures) == 0 || start-pictures[len(pictures)-1].start >= thumbnailSpacing {
				pictures = append(pictures, thumbnailPicture{init: section.init, segment: name, start: start})
			}
		}
	}
	return pictures, nil
}

// storeThumbnails decodes and stores the sheets, then the index that lists them.
func (s *Service) storeThumbnails(ctx context.Context, open packageOpener, prefix string, pictures []thumbnailPicture, size image.Point) error {
	const perSheet = thumbnailColumns * thumbnailColumns
	inits := make(map[string][]byte)
	for _, picture := range pictures {
		if inits[picture.init] == nil {
			data, err := readPackageHead(ctx, open, picture.init, math.MaxInt64)
			if err != nil {
				return err
			}
			inits[picture.init] = data
		}
	}
	for first := 0; first < len(pictures); first += perSheet {
		batch := pictures[first:min(first+perSheet, len(pictures))]
		rows := (len(batch) + thumbnailColumns - 1) / thumbnailColumns
		sheet := image.NewRGBA(image.Rect(0, 0, thumbnailColumns*size.X, rows*size.Y))
		// Black where a sheet has no picture, or one that could not be decoded.
		draw.Draw(sheet, sheet.Bounds(), image.Black, image.Point{}, draw.Src)
		var decoded atomic.Int32
		decodes, decodeCtx := errgroup.WithContext(ctx)
		decodes.SetLimit(thumbnailConcurrency)
		for i, picture := range batch {
			at := thumbnailTile(i, size)
			decodes.Go(func() error {
				pix, err := firstPicture(decodeCtx, open, inits[picture.init], picture.segment, size)
				if errors.Is(err, errNoPicture) {
					return nil
				}
				if err != nil {
					return fmt.Errorf("%s: %w", picture.segment, err)
				}
				// Each decode writes its own tile's pixels.
				copyPicture(sheet, at, pix)
				decoded.Add(1)
				return nil
			})
		}
		if err := decodes.Wait(); err != nil {
			return err
		}
		// One broken segment leaves a black tile; a whole sheet of them is no video to show.
		if decoded.Load() == 0 {
			return errNoPicture
		}
		var data bytes.Buffer
		if err := jpeg.Encode(&data, sheet, &jpeg.Options{Quality: thumbnailQuality}); err != nil {
			return err
		}
		name := prefix + "/" + thumbnailSheet(first/perSheet)
		if err := s.Storage.Put(ctx, name, bytes.NewReader(data.Bytes()), int64(data.Len()), "image/jpeg"); err != nil {
			return errors.New("could not store a thumbnail sheet")
		}
	}
	index := thumbnailCues(pictures, size)
	if err := s.Storage.Put(ctx, prefix+"/"+thumbnailIndex, strings.NewReader(index), int64(len(index)), "text/vtt"); err != nil {
		return errors.New("could not store the thumbnail index")
	}
	return nil
}

func thumbnailSheet(number int) string { return fmt.Sprintf("thumbnails-%03d.jpg", number) }

// thumbnailTile is where the i-th picture of a sheet is on it.
func thumbnailTile(i int, size image.Point) image.Rectangle {
	corner := image.Pt(i%thumbnailColumns*size.X, i/thumbnailColumns*size.Y)
	return image.Rectangle{Min: corner, Max: corner.Add(size)}
}

// thumbnailCues writes the index: each picture lasts until the next one.
func thumbnailCues(pictures []thumbnailPicture, size image.Point) string {
	const perSheet = thumbnailColumns * thumbnailColumns
	var cues strings.Builder
	cues.WriteString("WEBVTT\n")
	for i, picture := range pictures {
		end := picture.start + thumbnailSpacing
		if i+1 < len(pictures) {
			end = pictures[i+1].start
		}
		tile := thumbnailTile(i%perSheet, size)
		fmt.Fprintf(&cues, "\n%s --> %s\n%s#xywh=%d,%d,%d,%d\n", cueTime(picture.start), cueTime(end),
			thumbnailSheet(i/perSheet), tile.Min.X, tile.Min.Y, tile.Dx(), tile.Dy())
	}
	return cues.String()
}

func cueTime(seconds float64) string {
	ms := int64(math.Round(seconds * 1_000))
	return fmt.Sprintf("%02d:%02d:%02d.%03d", ms/3_600_000, ms/60_000%60, ms/1_000%60, ms%1_000)
}

func readPackageHead(ctx context.Context, open packageOpener, name string, limit int64) ([]byte, error) {
	file, err := open(ctx, name)
	if err != nil {
		return nil, err
	}
	defer func() { _ = file.Close() }()
	return io.ReadAll(io.LimitReader(file, limit))
}

// firstPicture decodes the first picture of a segment to size, as RGB bytes.
func firstPicture(ctx context.Context, open packageOpener, init []byte, segment string, size image.Point) ([]byte, error) {
	for _, limit := range []int64{thumbnailHeadBytes, math.MaxInt64} {
		head, err := readPackageHead(ctx, open, segment, limit)
		if err != nil {
			return nil, err
		}
		//nolint:gosec // Fixed executable and flags, with the package on stdin.
		command := exec.CommandContext(ctx, "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "quiet",
			// A picture cut off at the end of the head is dropped, not decoded in part.
			"-fflags", "+discardcorrupt", "-threads", "1", "-f", "mov", "-i", "pipe:0",
			"-map", "0:V:0", "-frames:v", "1", "-vf", fmt.Sprintf("scale=%d:%d", size.X, size.Y),
			"-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1")
		command.Stdin = io.MultiReader(bytes.NewReader(init), bytes.NewReader(head))
		// ffmpeg also fails for the cut segment's missing rest; the picture counts.
		pix, _ := command.Output()
		if len(pix) == 3*size.X*size.Y {
			return pix, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if int64(len(head)) < limit {
			break
		}
	}
	return nil, errNoPicture
}

// copyPicture puts RGB bytes onto sheet at tile.
func copyPicture(sheet *image.RGBA, tile image.Rectangle, pix []byte) {
	for y := tile.Min.Y; y < tile.Max.Y; y++ {
		row := sheet.Pix[sheet.PixOffset(tile.Min.X, y):]
		for x := range tile.Dx() {
			copy(row[4*x:4*x+3], pix[:3])
			pix = pix[3:]
		}
	}
}
