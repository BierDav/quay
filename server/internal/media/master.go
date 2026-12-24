package media

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Players choose a variant by the bandwidth and codecs the master playlist
// states. FFmpeg leaves out the codec of a copied picture, and takes the
// bandwidth from single segments, so Quay states both from the package's files.

const (
	maxPlaylistBytes = 4 << 20
	masterPoll       = 10 * time.Second
	masterTimeout    = 10 * time.Minute
)

var streamCodecs = regexp.MustCompile(`,CODECS="[^"]*"`)

// describeMaster states the bandwidth and codecs of every variant of a master
// playlist as the package's files have them. sizeOf returns a file's size.
func describeMaster(ctx context.Context, master []byte, open packageOpener, sizeOf func(name string) (int64, error)) ([]byte, error) {
	peaks, codecs := map[string]int64{}, map[string][]string{}
	for _, name := range masterPlaylists(string(master)) {
		if strings.HasPrefix(name, "subtitles-") {
			continue
		}
		text, err := readPackageHead(ctx, open, name, maxPlaylistBytes+1)
		if err != nil {
			return nil, fmt.Errorf("read %s: %w", name, err)
		}
		if peaks[name], err = measureSegmentBitrate(bytes.NewReader(text), name, sizeOf); err != nil {
			return nil, err
		}
		files, _ := playlistFiles(string(text))
		if packageContentType(files[0]) != "video/mp4" {
			continue
		}
		init, err := readPackageHead(ctx, open, files[0], maxPlaylistBytes)
		if err != nil {
			return nil, fmt.Errorf("read %s: %w", files[0], err)
		}
		if tracks, initErr := readInitTracks(init); initErr == nil {
			codecs[name] = tracks.codecs
		}
	}
	return withCodecs(withPeaks(master, peaks), codecs), nil
}

// measureSegmentBitrate returns the peak segment bit rate of a media playlist.
func measureSegmentBitrate(playlist io.Reader, name string, sizeOf func(string) (int64, error)) (int64, error) {
	text, err := io.ReadAll(io.LimitReader(playlist, maxPlaylistBytes+1))
	if err != nil {
		return 0, err
	}
	if len(text) > maxPlaylistBytes {
		return 0, fmt.Errorf("playlist %s exceeds the supported size", name)
	}
	var durations []float64
	var sizes []int64
	var duration, target float64
	for line := range strings.SplitSeq(string(text), "\n") {
		line = strings.TrimSpace(line)
		if value, ok := strings.CutPrefix(line, "#EXT-X-TARGETDURATION:"); ok {
			if target, err = strconv.ParseFloat(value, 64); err != nil {
				return 0, fmt.Errorf("invalid target duration in %s", name)
			}
		} else if value, ok := strings.CutPrefix(line, "#EXTINF:"); ok {
			value, _, _ = strings.Cut(value, ",")
			duration, err = strconv.ParseFloat(value, 64)
			if err != nil || duration < 0 || math.IsNaN(duration) || math.IsInf(duration, 0) {
				return 0, fmt.Errorf("invalid segment duration in %s", name)
			}
		} else if line != "" && !strings.HasPrefix(line, "#") {
			size, sizeErr := sizeOf(line)
			if sizeErr != nil {
				return 0, sizeErr
			}
			durations, sizes = append(durations, duration), append(sizes, size)
			duration = 0
		}
	}
	peak := peakBitrate(durations, sizes, target)
	if peak == 0 {
		return 0, fmt.Errorf("no media segments in %s", name)
	}
	return peak, nil
}

// peakBitrate is the peak segment bit rate as RFC 8216 defines it in section
// 4.1: the largest of any segments in a row that last between 0.5 and 1.5
// target durations together. One segment alone says little: those of a copied
// picture can be a single frame, at many times the film's bitrate. A playlist
// too short for that has its average.
func peakBitrate(durations []float64, sizes []int64, target float64) int64 {
	var peak, allSeconds, allBytes float64
	for first := range durations {
		allSeconds += durations[first]
		allBytes += float64(sizes[first])
		var seconds, size float64
		for i := first; i < len(durations) && seconds+durations[i] <= 1.5*target; i++ {
			seconds += durations[i]
			size += float64(sizes[i])
			if seconds > 0 && seconds >= 0.5*target {
				peak = max(peak, size*8/seconds)
			}
		}
	}
	if peak == 0 && allSeconds > 0 {
		peak = allBytes * 8 / allSeconds
	}
	return int64(math.Ceil(peak))
}

// withPeaks sets the bandwidth of every variant from the peaks of the media
// playlists. Players and downloads take the variant with the highest one for
// the best, so the full picture always gets more than the small rendition,
// even when a well compressed one takes less.
func withPeaks(master []byte, peaks map[string]int64) []byte {
	small := peaks["fallback.m3u8"]
	master = withBandwidth(master, "main.m3u8", max(peaks["main.m3u8"], small+1), peaks)
	return withBandwidth(master, "fallback.m3u8", small, peaks)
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
		for _, name := range variantAudio(lines, lines[i-1]) {
			audioPeak = max(audioPeak, audioPeaks[name])
		}
		lines[i-1] = setStreamBandwidth(lines[i-1], peak+audioPeak)
	}
	return []byte(strings.Join(lines, "\n"))
}

// withCodecs names the codecs of every variant: those of its video playlist
// and of the audio group it plays, by playlist in codecs. Players refuse a
// variant with a wrong name, and hls.js never switches between variants of
// which only some have one, so the playlist stays as it is unless all are known.
func withCodecs(master []byte, codecs map[string][]string) []byte {
	lines := strings.Split(string(master), "\n")
	for i := 1; i < len(lines); i++ {
		if !strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			continue
		}
		picture := codecs[strings.TrimSpace(lines[i])]
		if len(picture) == 0 {
			return master
		}
		var sound []string
		for _, name := range variantAudio(lines, lines[i-1]) {
			if len(codecs[name]) == 0 {
				return master
			}
			for _, codec := range codecs[name] {
				if !slices.Contains(sound, codec) {
					sound = append(sound, codec)
				}
			}
		}
		// In the order surroundMaster has them, and at the place FFmpeg does.
		slices.Sort(sound)
		variant := streamCodecs.ReplaceAllString(lines[i-1], "")
		end := len(variant)
		if groups := sharedRenditionAttributes.FindStringIndex(variant); groups != nil {
			end = groups[0]
		}
		lines[i-1] = variant[:end] + `,CODECS="` + strings.Join(slices.Concat(picture, sound), ",") + `"` + variant[end:]
	}
	return []byte(strings.Join(lines, "\n"))
}

// variantAudio returns the playlists of the audio group a variant plays.
func variantAudio(lines []string, variant string) []string {
	match := audioGroup.FindStringSubmatch(variant)
	if match == nil {
		return nil
	}
	var names []string
	for _, line := range lines {
		if strings.HasPrefix(line, "#EXT-X-MEDIA:") && strings.Contains(line, `GROUP-ID="`+match[1]+`"`) {
			names = append(names, masterPlaylists(line)...)
		}
	}
	return names
}

// runMasters goes once through the master playlists of all ready videos, for
// those packaged before Quay stated the variants' bandwidth and codecs itself.
// The packages stay as they are, most of them in the archive: the corrected
// playlist is kept in the database, where playback looks first.
func (s *Service) runMasters(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(masterPoll)
	defer ticker.Stop()
	for ctx.Err() == nil {
		worked, err := s.correctNextMaster(ctx, logger)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not check a master playlist", "error", err)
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

func (s *Service) correctNextMaster(ctx context.Context, logger *slog.Logger) (bool, error) {
	q := s.DB.Queries()
	job, err := q.FindMasterJob(ctx)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	video, prefix := job.Video, *job.Video.S3Prefix
	changed, err := s.correctMaster(ctx, video)
	if err != nil {
		if ctx.Err() != nil {
			return true, ctx.Err()
		}
		deferErr := q.DeferMaster(ctx, sqlcgen.DeferMasterParams{VideoID: video.ID, PackagePrefix: prefix})
		return true, errors.Join(fmt.Errorf("video %s: %w", video.ID, err), deferErr)
	}
	logger.Info("checked a master playlist", "video_id", video.ID, "corrected", changed)
	return true, nil
}

// correctMaster publishes a video's master playlist as describeMaster has it
// and reports whether that changed it.
func (s *Service) correctMaster(ctx context.Context, video sqlcgen.Video) (bool, error) {
	ctx, cancel := context.WithTimeout(ctx, masterTimeout)
	defer cancel()
	open := s.renditionOpener(video)
	master, err := readPackageHead(ctx, open, "master.m3u8", maxPlaylistBytes)
	if err != nil {
		return false, fmt.Errorf("read master.m3u8: %w", err)
	}
	sizeOf, err := s.packageSizes(ctx, video)
	if err != nil {
		return false, err
	}
	described, err := describeMaster(ctx, master, open, sizeOf)
	if err != nil {
		return false, err
	}
	return !bytes.Equal(described, master), s.DB.Queries().PublishMaster(ctx, sqlcgen.PublishMasterParams{
		VideoID: video.ID, PackagePrefix: *video.S3Prefix, MasterPlaylist: described,
	})
}

// packageSizes returns the sizes of a package's files, from the archive's
// index or, before it is archived, from S3.
func (s *Service) packageSizes(ctx context.Context, video sqlcgen.Video) (func(name string) (int64, error), error) {
	q, prefix := s.DB.Queries(), *video.S3Prefix
	sizes := make(map[string]int64)
	archive, err := q.GetStreamArchive(ctx, video.ID)
	switch {
	case err == nil:
		rows, listErr := q.ListArchiveEntries(ctx, sqlcgen.ListArchiveEntriesParams{
			VideoID: video.ID, ArchiveFileID: archive.ArchiveFileID, PackagePrefix: prefix,
		})
		if listErr != nil {
			return nil, listErr
		}
		for _, row := range rows {
			sizes[row.Name] = row.SizeBytes
		}
	case store.IsNotFound(err):
		objects, listErr := s.Storage.List(ctx, prefix)
		if listErr != nil {
			return nil, listErr
		}
		for key, size := range objects {
			sizes[strings.TrimPrefix(key, prefix+"/")] = size
		}
	default:
		return nil, err
	}
	return func(name string) (int64, error) {
		if size := sizes[name]; size > 0 {
			return size, nil
		}
		return 0, fmt.Errorf("missing size for %q", name)
	}, nil
}
