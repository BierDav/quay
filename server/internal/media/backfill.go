package media

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

var (
	sharedRenditionAttributes = regexp.MustCompile(",(?:AUDIO|SUBTITLES)=\"[^\"]+\"")
	fallbackSegmentName       = regexp.MustCompile("^segment-fallback-[0-9]+[.]m4s$")
)

type fallbackMasterReader struct{ *bytes.Reader }

func (fallbackMasterReader) Close() error { return nil }

// runFallbackWarm fills the S3 cache for backfills whose original package is
// already cached. Evicted packages pick up the rendition on their next restore.
func (s *Service) runFallbackWarm(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(cachePollInterval)
	defer ticker.Stop()
	for ctx.Err() == nil {
		worked, err := s.warmFallbackNext(ctx)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not cache backfilled rendition", "error", err)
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

func (s *Service) warmFallbackNext(ctx context.Context) (bool, error) {
	q := s.DB.Queries()
	request, err := q.FindFallbackWarmRequest(ctx)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	// Hold the video row while writing below its prefix. Eviction or deletion
	// can then queue removal only after the writes have stopped. Bound the
	// hold and reuse the complete files on the next attempt.
	warmCtx, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	err = s.DB.InTx(warmCtx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, lockErr := q.LockVideo(ctx, request.VideoID)
		if store.IsNotFound(lockErr) {
			return nil
		}
		if lockErr != nil {
			return lockErr
		}
		if video.State != model.VideoStateReady || video.S3Prefix == nil || *video.S3Prefix != request.PackagePrefix {
			return nil
		}
		entries, listErr := q.ListFallbackWarmEntries(ctx, sqlcgen.ListFallbackWarmEntriesParams{
			VideoID: request.VideoID, ArchiveFileID: request.ArchiveFileID,
		})
		if listErr != nil || len(entries) == 0 {
			return listErr
		}
		stored, listErr := s.Storage.List(ctx, request.PackagePrefix)
		if listErr != nil {
			return listErr
		}
		pending := make([]sqlcgen.ListArchiveEntriesRow, 0, len(entries))
		for _, entry := range entries {
			if stored[request.PackagePrefix+"/"+entry.Name] != entry.SizeBytes {
				pending = append(pending, sqlcgen.ListArchiveEntriesRow(entry))
			}
		}
		sortForPlayback(pending)
		if copyErr := s.copyArchiveEntries(ctx, request.PackagePrefix, pending); copyErr != nil {
			return copyErr
		}
		_, markErr := q.MarkFallbackWarmed(ctx, sqlcgen.MarkFallbackWarmedParams{
			VideoID: request.VideoID, ArchiveFileID: request.ArchiveFileID,
		})
		return markErr
	})
	if err != nil && ctx.Err() == nil {
		_, retryErr := q.DeferFallbackWarm(ctx, sqlcgen.DeferFallbackWarmParams{
			VideoID: request.VideoID, ArchiveFileID: request.ArchiveFileID,
		})
		return true, errors.Join(err, retryErr)
	}
	return true, err
}

// BackfillFallback adds a low-bandwidth rendition to a ready video. The
// original package and its playback URLs stay valid. Repeating a completed
// backfill skips the video, including when another worker published it first.
func (s *Service) BackfillFallback(ctx context.Context, scratch string, id uuid.UUID) (bool, error) {
	if s.Archive == nil {
		return false, errors.New("fallback backfill requires archive storage")
	}
	q := s.DB.Queries()
	video, err := q.GetVideo(ctx, id)
	if err != nil {
		return false, err
	}
	if video.State != model.VideoStateReady || video.S3Prefix == nil {
		return false, errors.New("video has no ready package")
	}
	existing, err := q.GetFallbackMaster(ctx, sqlcgen.GetFallbackMasterParams{VideoID: id, PackagePrefix: *video.S3Prefix})
	open := s.packageOpener(video)
	if err == nil {
		return false, s.repairFallbackMaster(ctx, video, open, existing.MasterPlaylist)
	}
	if !store.IsNotFound(err) {
		return false, err
	}
	reader, err := open(ctx, "master.m3u8")
	if err != nil {
		return false, err
	}
	const maxMasterBytes = 1 << 20
	master, err := io.ReadAll(io.LimitReader(reader, maxMasterBytes+1))
	_ = reader.Close()
	if err != nil {
		return false, err
	}
	if len(master) > maxMasterBytes {
		return false, errors.New("original master playlist exceeds the supported size")
	}
	if hasBothVideoPlaylists(master) {
		return false, nil
	}
	audio, err := parseAudioRenditions(bytes.NewReader(master))
	if err != nil {
		return false, err
	}
	dir, err := os.MkdirTemp(scratch, "quay-fallback-")
	if err != nil {
		return false, err
	}
	defer func() { _ = os.RemoveAll(dir) }()
	source := filepath.Join(dir, "original.mp4")
	if err = s.joinStoredPlaylist(ctx, video, open, "main.m3u8", source); err != nil {
		return false, err
	}
	fallback, err := encodeArchivedFallback(ctx, dir, source, len(audio) > 0)
	if err != nil || fallback == nil {
		return false, err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return false, err
	}
	defer func() { _ = root.Close() }()
	bandwidth, err := peakSegmentBitrate(root, "fallback.m3u8")
	if err != nil {
		return false, err
	}
	mainPeak, audioPeaks, err := s.originalBandwidth(ctx, video, open, audio)
	if err != nil {
		return false, err
	}
	master = withBandwidth(master, "main.m3u8", mainPeak, audioPeaks)
	master, err = archivedFallbackMaster(master, *fallback)
	if err != nil {
		return false, err
	}
	master = withBandwidth(master, "fallback.m3u8", bandwidth, audioPeaks)
	playlist, err := root.ReadFile("fallback.m3u8")
	if err != nil {
		return false, err
	}
	initName, segments, err := parseVideoPlaylist(bytes.NewReader(playlist))
	if err != nil {
		return false, err
	}
	names := append([]string{"fallback.m3u8", initName}, segments...)
	index := sqlcgen.InsertFallbackEntriesParams{VideoID: id, Names: names}
	var total int64
	for _, name := range names {
		info, statErr := root.Stat(name)
		if statErr != nil {
			return false, statErr
		}
		if !info.Mode().IsRegular() || info.Size() <= 0 {
			return false, fmt.Errorf("invalid fallback file %q", name)
		}
		index.Offsets = append(index.Offsets, total)
		index.Sizes = append(index.Sizes, info.Size())
		total += info.Size()
	}
	pack := &chainReader{ctx: ctx, names: names, open: func(_ context.Context, name string) (io.ReadCloser, error) {
		return root.Open(name)
	}}
	defer func() { _ = pack.Close() }()
	fileID, err := s.Archive.Upload(ctx, id.String()+"-fallback.pack", total, pack)
	if err != nil {
		return false, fmt.Errorf("upload fallback pack: %w", err)
	}
	var published bool
	err = s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		current, lockErr := q.LockVideo(ctx, id)
		if lockErr != nil && !store.IsNotFound(lockErr) {
			return lockErr
		}
		if lockErr != nil || current.State != model.VideoStateReady || current.S3Prefix == nil || *current.S3Prefix != *video.S3Prefix {
			return q.ScheduleArchiveFileCleanup(ctx, fileID)
		}
		count, insertErr := q.InsertFallback(ctx, sqlcgen.InsertFallbackParams{
			VideoID: id, PackagePrefix: video.S3Prefix, ArchiveFileID: fileID, SizeBytes: total, MasterPlaylist: master,
		})
		if insertErr != nil {
			return insertErr
		}
		if count == 0 {
			return q.ScheduleArchiveFileCleanup(ctx, fileID)
		}
		published = true
		return q.InsertFallbackEntries(ctx, index)
	})
	if err != nil {
		// Commit may have succeeded. Keep the pack so a retry can safely
		// check for the published rendition before attempting another upload.
		return false, fmt.Errorf("record fallback (pack %s kept in archive): %w", fileID, err)
	}
	return published, nil
}

// repairFallbackMaster updates the existing declaration without uploading a
// replacement pack. A concurrent package replacement keeps its own master.
func (s *Service) repairFallbackMaster(ctx context.Context, video sqlcgen.Video, open packageOpener, master []byte) error {
	audio, err := parseAudioRenditions(bytes.NewReader(master))
	if err != nil {
		return err
	}
	mainPeak, audioPeaks, err := s.originalBandwidth(ctx, video, open, audio)
	if err != nil {
		return err
	}
	updated := withBandwidth(master, "main.m3u8", mainPeak, audioPeaks)
	if bytes.Equal(updated, master) {
		return nil
	}
	_, err = s.DB.Queries().UpdateFallbackMaster(ctx, sqlcgen.UpdateFallbackMasterParams{
		VideoID: video.ID, PackagePrefix: *video.S3Prefix, PreviousMaster: master, UpdatedMaster: updated,
	})
	return err
}

// withBandwidth sets the bandwidth of every variant of a video playlist to
// its peak and that of the audio group the variant plays with it.
func withBandwidth(master []byte, playlist string, peak int64, audioPeaks map[string]int64) []byte {
	lines := strings.Split(string(master), "\n")
	for i := 1; i < len(lines); i++ {
		if strings.TrimSpace(lines[i]) != playlist || !strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			continue
		}
		var audioPeak int64
		if match := audioGroup.FindStringSubmatch(lines[i-1]); match != nil {
			for _, line := range lines {
				if !strings.HasPrefix(line, "#EXT-X-MEDIA:") || !strings.Contains(line, `GROUP-ID="`+match[1]+`"`) {
					continue
				}
				for _, name := range masterPlaylists(line) {
					audioPeak = max(audioPeak, audioPeaks[name])
				}
			}
		}
		lines[i-1] = setStreamBandwidth(lines[i-1], peak+audioPeak)
	}
	return []byte(strings.Join(lines, "\n"))
}

// originalBandwidth reads playlist text and indexed object sizes. It never
// needs to download a video or audio slice to repair a master.
func (s *Service) originalBandwidth(ctx context.Context, video sqlcgen.Video, open packageOpener, audio []string) (int64, map[string]int64, error) {
	q := s.DB.Queries()
	prefix := *video.S3Prefix
	sizes := make(map[string]int64)
	archive, err := q.GetStreamArchive(ctx, video.ID)
	switch {
	case err == nil:
		rows, listErr := q.ListArchiveEntries(ctx, sqlcgen.ListArchiveEntriesParams{
			VideoID: video.ID, ArchiveFileID: archive.ArchiveFileID, PackagePrefix: prefix,
		})
		if listErr != nil {
			return 0, nil, listErr
		}
		for _, row := range rows {
			if row.ArchiveFileID == archive.ArchiveFileID {
				sizes[prefix+"/"+row.Name] = row.SizeBytes
			}
		}
	case store.IsNotFound(err):
		sizes, err = s.Storage.List(ctx, prefix)
		if err != nil {
			return 0, nil, err
		}
	default:
		return 0, nil, err
	}
	measure := func(name string) (int64, error) {
		file, openErr := open(ctx, name)
		if openErr != nil {
			return 0, openErr
		}
		defer func() { _ = file.Close() }()
		return measureSegmentBitrate(file, name, func(segment string) (int64, error) {
			if size := sizes[prefix+"/"+segment]; size > 0 {
				return size, nil
			}
			return 0, fmt.Errorf("missing size for %q in %s", segment, name)
		})
	}
	mainPeak, err := measure("main.m3u8")
	if err != nil {
		return 0, nil, err
	}
	audioPeaks := make(map[string]int64, len(audio))
	for _, name := range audio {
		if audioPeaks[name], err = measure(name); err != nil {
			return 0, nil, err
		}
	}
	return mainPeak, audioPeaks, nil
}

// openFallbackFile handles the additional rendition only. New packages that
// already contain their own fallback use the normal package read path.
func (s *Service) openFallbackFile(ctx context.Context, video sqlcgen.Video, name string, start StreamStart) (io.ReadSeekCloser, time.Time, error) {
	q := s.DB.Queries()
	if name == "master.m3u8" {
		row, err := q.GetFallbackMaster(ctx, sqlcgen.GetFallbackMasterParams{VideoID: video.ID, PackagePrefix: *video.S3Prefix})
		if store.IsNotFound(err) {
			return nil, time.Time{}, nil
		}
		if err != nil {
			return nil, time.Time{}, err
		}
		return fallbackMasterReader{bytes.NewReader(row.MasterPlaylist)}, time.Time{}, nil
	}
	if name != "fallback.m3u8" && name != "init-fallback.mp4" && !fallbackSegmentName.MatchString(name) {
		return nil, time.Time{}, nil
	}
	entry, err := q.GetFallbackEntry(ctx, sqlcgen.GetFallbackEntryParams{VideoID: video.ID, PackagePrefix: *video.S3Prefix, Name: name})
	if store.IsNotFound(err) {
		return nil, time.Time{}, nil
	}
	if err != nil {
		return nil, time.Time{}, err
	}
	// Restore writes complete files under the original package prefix. Use
	// the archive while the copy is pending or if eviction removed the file.
	key := *video.S3Prefix + "/" + name
	object, size, _, err := s.openObject(ctx, key, func(size int64, _ time.Time) int64 {
		return start.at(size, entry.PublishedAt)
	})
	if err == nil {
		if size == entry.SizeBytes {
			return object, entry.PublishedAt, nil
		}
		_ = object.Close()
	}
	return s.openArchivedFile(ctx, entry.ArchiveFileID, entry.ByteOffset, entry.SizeBytes, entry.PublishedAt, start)
}

// archivedFallbackMaster adds a variant beside each of the original stream's
// (one for each audio group), preserving those and their audio and subtitle
// declarations. The new variants' bandwidth is still to be set.
func archivedFallbackMaster(master []byte, fallback model.VideoInfo) ([]byte, error) {
	if hasBothVideoPlaylists(master) {
		return preferFallbackVariant(master), nil
	}
	lines := strings.Split(string(master), "\n")
	first, variants := -1, ""
	for i := 1; i < len(lines); i++ {
		if strings.TrimSpace(lines[i]) != "main.m3u8" || !strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			continue
		}
		if first < 0 {
			first = i - 1
		}
		variants += fmt.Sprintf("#EXT-X-STREAM-INF:BANDWIDTH=0,RESOLUTION=%dx%d%s\nfallback.m3u8\n",
			fallback.Width, fallback.Height, strings.Join(sharedRenditionAttributes.FindAllString(lines[i-1], -1), ""))
	}
	if first < 0 {
		return nil, errors.New("archived master playlist has no original video variant")
	}
	lines[first] = variants + lines[first]
	return []byte(strings.Join(lines, "\n")), nil
}

const (
	// joinConcurrency is how many files a join reads at once: half as many as a
	// restore, which can run beside it.
	joinConcurrency = 8
	// A join stops adding neighbours to an archive read at this size, so that a
	// long track is read in several parts at once.
	joinPartBytes = 32 << 20
)

// joinStoredPlaylist is joinPlaylist for a stored package. While the package is
// evicted, it uses the archive index to read files that are adjacent in the
// pack in one request, and writes several such parts at once, each straight to
// its place in target. A request for each segment took about half a second, and
// a film has thousands of them in every track.
func (s *Service) joinStoredPlaylist(ctx context.Context, video sqlcgen.Video, open packageOpener, playlist, target string) error {
	if s.Archive == nil {
		return joinPlaylist(ctx, open, playlist, target)
	}
	q := s.DB.Queries()
	archive, err := q.GetStreamArchive(ctx, video.ID)
	if store.IsNotFound(err) || (err == nil && archive.EvictedAt == nil) {
		return joinPlaylist(ctx, open, playlist, target)
	}
	if err != nil {
		return err
	}
	text, err := open(ctx, playlist)
	if err != nil {
		return fmt.Errorf("open %s: %w", playlist, err)
	}
	sections, err := parseVideoPlaylistSections(text)
	_ = text.Close()
	if err != nil {
		return fmt.Errorf("%s: %w", playlist, err)
	}
	if len(sections) > 1 {
		return joinPlaylist(ctx, open, playlist, target)
	}
	rows, err := q.ListArchiveEntries(ctx, sqlcgen.ListArchiveEntriesParams{
		VideoID: video.ID, ArchiveFileID: archive.ArchiveFileID, PackagePrefix: *video.S3Prefix,
	})
	if err != nil {
		return err
	}
	entries := make(map[string]sqlcgen.ListArchiveEntriesRow, len(rows))
	for _, row := range rows {
		if row.ArchiveFileID == archive.ArchiveFileID {
			entries[row.Name] = row
		}
	}
	type packPart struct{ offset, size, target int64 }
	var parts []packPart
	var total int64
	for _, name := range append([]string{sections[0].init}, sections[0].segments...) {
		entry := entries[name]
		if entry.SizeBytes <= 0 {
			return joinPlaylist(ctx, open, playlist, target)
		}
		if last := len(parts) - 1; last >= 0 && parts[last].size < joinPartBytes && parts[last].offset+parts[last].size == entry.ByteOffset {
			parts[last].size += entry.SizeBytes
		} else {
			parts = append(parts, packPart{offset: entry.ByteOffset, size: entry.SizeBytes, target: total})
		}
		total += entry.SizeBytes
	}
	//nolint:gosec // A scratch path built by the caller.
	file, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	copies, copyCtx := errgroup.WithContext(ctx)
	copies.SetLimit(joinConcurrency)
	for _, part := range parts {
		if copyCtx.Err() != nil {
			break
		}
		copies.Go(func() error {
			body, _, readErr := s.openArchivedFile(copyCtx, archive.ArchiveFileID, part.offset, part.size, archive.ArchivedAt, nil)
			if readErr == nil {
				_, readErr = io.Copy(io.NewOffsetWriter(file, part.target), body)
				_ = body.Close()
			}
			if readErr != nil {
				return fmt.Errorf("read %s from the archive: %w", playlist, readErr)
			}
			return nil
		})
	}
	if err = copies.Wait(); err == nil {
		err = ctx.Err()
	}
	if err != nil {
		_ = file.Close()
		return err
	}
	return file.Close()
}

// encodeArchivedFallback encodes the staged original video. Separate audio
// stays in its existing rendition. Muxed audio stays with the video.
func encodeArchivedFallback(ctx context.Context, dir, source string, sharedAudio bool) (*model.VideoInfo, error) {
	input := sourceInput(source, true)
	probe, err := probeSource(ctx, input)
	if err != nil {
		return nil, err
	}
	for _, stream := range probe.Streams {
		if stream.Type != "video" || stream.Disposition.AttachedPic != 0 {
			continue
		}
		fallback := fallbackVideo(probe, &model.VideoInfo{Width: stream.Width, Height: stream.Height})
		if fallback == nil {
			return nil, nil
		}
		args := append([]string{"-nostdin", "-v", "error"}, input...)
		args = append(args, "-map", "0:V:0")
		if !sharedAudio {
			args = append(args, "-map", "0:a?", "-c:a", "copy")
		}
		args = appendFallbackCodec(args, 0, fallback, nil)
		args = append(args, "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod", "-hls_segment_type", "fmp4",
			"-hls_fmp4_init_filename", "init-fallback.mp4", "-hls_segment_filename", "segment-fallback-%06d.m4s", "fallback.m3u8")
		//nolint:gosec // Fixed executable and flags, with a scratch input made from the stored video.
		command := exec.CommandContext(ctx, "ffmpeg", args...)
		command.Dir = dir
		if err := command.Run(); err != nil {
			return nil, errors.New("ffmpeg could not encode the archived fallback")
		}
		return fallback, nil
	}
	return nil, errors.New("original playlist has no video stream")
}
