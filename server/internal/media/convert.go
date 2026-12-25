package media

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	conversionPoll = 10 * time.Second
	// A profile that saved its position this recently is watching.
	watchingCheck = 30 * time.Second
	// A video somebody keeps playing is swapped after this long all the same:
	// the player asks for a new link and goes on.
	watchingLimit = 4 * time.Hour
	// An upload that stalls gives its room back a day after its last chunk.
	roomLimit = 3 * 24 * time.Hour
	// How many seconds a converted track may be longer or shorter than before.
	lengthTolerance = 2
)

// errNothingToConvert ends the conversion of a video that is best left as it is.
var errNothingToConvert = errors.New("nothing to convert")

// RunConverter stores finished uploads as HEVC with a 720p HEVC rendition, one
// at a time, until ctx ends. The upload plays as it was packaged meanwhile.
func (s *Service) RunConverter(ctx context.Context, scratch string, logger *slog.Logger) {
	ticker := time.NewTicker(conversionPoll)
	defer ticker.Stop()
	for ctx.Err() == nil {
		worked, err := s.convertNext(ctx, scratch, logger)
		if err != nil && ctx.Err() == nil {
			logger.Error("could not convert a video to HEVC", "error", err)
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

func (s *Service) convertNext(ctx context.Context, scratch string, logger *slog.Logger) (bool, error) {
	lease := uuid.New()
	claimed := time.Now()
	id, err := s.DB.Queries().ClaimConversion(ctx, lease)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("claim conversion: %w", err)
	}
	logger = logger.With("video_id", id)
	jobCtx, stop := context.WithCancelCause(ctx)
	defer stop(nil)
	go keepLease(jobCtx, func(ctx context.Context) (int64, error) {
		return s.DB.Queries().ExtendConversionLease(ctx, sqlcgen.ExtendConversionLeaseParams{
			LeaseSeconds: packageLease.Seconds(), VideoID: id, LeaseID: lease,
		})
	}, leaseRenewal, packageLease, claimed, stop, logger)

	err = s.convertVideo(jobCtx, scratch, id, lease, logger)
	if err == nil {
		return true, nil
	}
	// Whatever ended the job, the row must not wait for its lease to run out.
	endCtx, stopEnd := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer stopEnd()
	if errors.Is(err, errNothingToConvert) {
		logger.Info("keeping the video as it was packaged", "reason", err)
		_, err = s.DB.Queries().FinishConversion(endCtx, sqlcgen.FinishConversionParams{VideoID: id, LeaseID: lease})
		return true, err
	}
	interrupted := ctx.Err() != nil || errors.Is(err, ErrPackageChanged) || errors.Is(err, errLeaseLost) ||
		errors.Is(context.Cause(jobCtx), errLeaseLost)
	converted, endErr := s.endConversion(endCtx, id, lease, interrupted, err)
	if converted {
		logger.Info("converted a video to HEVC, but the answer to the swap was lost", "error", err)
		return true, nil
	}
	return true, errors.Join(fmt.Errorf("video %s: %w", id, err), endErr)
}

// conversionPrefix is where the attempt with this lease publishes its package.
func conversionPrefix(id, lease uuid.UUID) string {
	return videoPrefix(id) + "/" + lease.String()
}

// endConversion gives back a job that ended with cause and deletes what it
// published, unless the package was swapped in after all.
func (s *Service) endConversion(ctx context.Context, id, lease uuid.UUID, interrupted bool, cause error) (converted bool, err error) {
	err = s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		var discardErr error
		if converted, discardErr = discardPackage(ctx, q, id, conversionPrefix(id, lease)); discardErr != nil || converted {
			return discardErr
		}
		if interrupted {
			return q.ReleaseConversion(ctx, sqlcgen.ReleaseConversionParams{VideoID: id, LeaseID: lease})
		}
		return q.FailConversion(ctx, sqlcgen.FailConversionParams{VideoID: id, LeaseID: lease, Reason: cause.Error()})
	})
	return converted, err
}

// convertVideo packages a ready video again from its own package, as HEVC, and
// swaps the new package in once it was checked and nobody watches the old one.
func (s *Service) convertVideo(ctx context.Context, scratch string, id, lease uuid.UUID, logger *slog.Logger) error {
	started := time.Now()
	video, err := s.DB.Queries().GetVideo(ctx, id)
	if err != nil {
		return err
	}
	if video.State != model.VideoStateReady || video.S3Prefix == nil || video.Video == nil {
		return ErrPackageChanged
	}
	dir, err := os.MkdirTemp(scratch, "quay-convert-")
	if err != nil {
		return fmt.Errorf("create scratch directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(dir) }()
	// The waits below have limits of their own.
	encodeCtx, cancel := context.WithTimeout(ctx, encodingTimeout)
	defer cancel()
	source := filepath.Join(dir, "source.mkv")
	pictureBytes, err := s.joinPackage(encodeCtx, video, dir, source)
	if err != nil {
		return err
	}
	probe, err := probeSource(encodeCtx, sourceInput(source, true))
	if err != nil {
		return err
	}
	packageDir := filepath.Join(dir, "package")
	out := sqlcgen.FinishPackagedVideoParams{ID: id}
	plan, err := s.encodeHEVC(encodeCtx, packageDir, source, probe, pictureBytes, &out, logger)
	if err != nil {
		return err
	}
	encoded := time.Now()
	if err = s.checkConversion(encodeCtx, packageDir, source, plan, video, &out); err != nil {
		return fmt.Errorf("the converted video is not like its source: %w", err)
	}
	_ = os.Remove(source)

	if err = s.reserveRoom(ctx, video, lease, packageDir, logger); err != nil {
		return err
	}
	prefix := conversionPrefix(id, lease)
	publishCtx, stopPublishing := context.WithTimeout(ctx, encodingTimeout)
	defer stopPublishing()
	bytes, err := s.publishFiles(publishCtx, packageDir, prefix, nil, nil)
	if err == nil {
		err = s.waitUntilUnwatched(ctx, video, logger)
	}
	if err == nil {
		err = s.swapPackage(ctx, video, prefix, bytes, out, video.Crop, video.CropCheckedAt, func(ctx context.Context, q *sqlcgen.Queries) error {
			count, finishErr := q.FinishConversion(ctx, sqlcgen.FinishConversionParams{VideoID: id, LeaseID: lease})
			if finishErr == nil && count != 1 {
				finishErr = errLeaseLost
			}
			return finishErr
		})
	}
	if err != nil {
		return err
	}
	logger.Info("converted a video to HEVC", "from", video.Video.Codec, "main_encoded", plan.main != nil, "bytes_before", video.PackageBytes, "bytes", bytes,
		"encode_ms", encoded.Sub(started).Milliseconds(), "total_ms", time.Since(started).Milliseconds())
	return nil
}

// reserveRoom returns once S3 has room for the package in dir beside the
// video's current one, and holds that room for the attempt with this lease. It
// waits out a database that is away: the encode took hours.
func (s *Service) reserveRoom(ctx context.Context, video sqlcgen.Video, lease uuid.UUID, dir string, logger *slog.Logger) error {
	files, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	var bytes int64
	for _, file := range files {
		info, infoErr := file.Info()
		if infoErr != nil {
			return infoErr
		}
		bytes += info.Size()
	}
	most := bytes
	if s.Archive == nil {
		most += video.PackageBytes // Stays in S3 until the swap.
	}
	if s.Limit > 0 && most > s.Limit {
		return fmt.Errorf("%w: S3 may hold %d bytes, too few for the new version's %d", errNothingToConvert, s.Limit, bytes)
	}
	deadline := time.Now().Add(roomLimit)
	for waiting := false; ; {
		reserved, err := s.tryReserve(ctx, video.ID, lease, bytes)
		switch {
		case reserved || errors.Is(err, errLeaseLost):
			return err
		case time.Now().After(deadline):
			return fmt.Errorf("%w: S3 had no room for the new version's %d bytes in %s", errNothingToConvert, bytes, roomLimit)
		case err != nil && ctx.Err() == nil:
			logger.Warn("could not reserve room for the converted video, will retry", "error", err)
		case !waiting:
			waiting = true
			logger.Info("waiting for room in S3 for the converted video", "bytes", bytes, "limit", s.Limit)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(conversionPoll):
		}
	}
}

// tryReserve holds bytes for the attempt with this lease if they fit into S3.
func (s *Service) tryReserve(ctx context.Context, id, lease uuid.UUID, bytes int64) (bool, error) {
	reserved := false
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		// An upload must not take the same room.
		if lockErr := q.LockMediaBudget(ctx); lockErr != nil {
			return lockErr
		}
		reserve := func(bytes int64) error {
			count, err := q.ReserveConversion(ctx, sqlcgen.ReserveConversionParams{Bytes: bytes, VideoID: id, LeaseID: lease})
			if err == nil && count != 1 {
				return errLeaseLost
			}
			return err
		}
		// An earlier try may have succeeded and only its answer was lost.
		if resetErr := reserve(0); resetErr != nil {
			return resetErr
		}
		used, budgetErr := q.ReservedMediaBytes(ctx)
		if budgetErr != nil || (s.Limit > 0 && used+bytes > s.Limit) {
			return budgetErr
		}
		reserveErr := reserve(bytes)
		reserved = reserveErr == nil
		return reserveErr
	})
	return reserved && err == nil, err
}

// endCrashedConversion gives back the job of a converter that died and deletes
// what it published. It reports whether there was one.
func (s *Service) endCrashedConversion(ctx context.Context) (bool, error) {
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		job, err := q.EndExpiredConversion(ctx)
		if err != nil {
			return err
		}
		return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: conversionPrefix(job.VideoID, *job.LeaseID), Prefix: true})
	})
	if store.IsNotFound(err) {
		return false, nil
	}
	return err == nil, err
}

// waitUntilUnwatched returns once no profile plays the video, or after watchingLimit.
func (s *Service) waitUntilUnwatched(ctx context.Context, video sqlcgen.Video, logger *slog.Logger) error {
	deadline := time.Now().Add(watchingLimit)
	for waited := false; ; waited = true {
		watched, err := s.DB.Queries().IsVideoWatched(ctx, sqlcgen.IsVideoWatchedParams{TitleID: video.TitleID, EpisodeID: video.EpisodeID})
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not see whether somebody watches the video, will retry", "error", err)
			watched = true
		}
		if !watched || time.Now().After(deadline) {
			return ctx.Err()
		}
		if !waited {
			logger.Info("waiting to swap in the converted video while somebody watches it")
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(watchingCheck):
		}
	}
}

// hevcRendition is one HEVC encode of a conversion.
type hevcRendition struct {
	video   *model.VideoInfo
	bitrate int64
}

// hevcPlan says how a source becomes HEVC. Its picture has ten bits when the
// source has more than eight, which keeps HDR what it is.
type hevcPlan struct {
	// main is the full picture, or nil to copy the source's.
	main *hevcRendition
	// fallback is the small rendition for weak connections. Players do not
	// switch between codecs, nor between HDR and SDR, so it has those of main.
	fallback *hevcRendition
	tenBit   bool
}

const (
	// What a 1080p film takes. Larger pictures need less for each pixel.
	fullHDBitrate = 3_500_000
	// HEVC looks as good as H.264 with about this share of its bitrate.
	hevcShare = 0.65
	// HEVC is copied unless it takes more than this many times what it would be
	// encoded with: below that, encoding it again costs quality and saves little.
	hevcExcess = 1.5
)

// planHEVC decides what to encode of a source with this picture, which takes
// pictureBytes.
func planHEVC(probe probeResult, video *model.VideoInfo, pictureBytes int64) hevcPlan {
	plan := hevcPlan{tenBit: highBitDepth(sourcePixFmt(probe))}
	var stream probeStream
	for _, candidate := range probe.Streams {
		if candidate.Type == "video" && candidate.Disposition.AttachedPic == 0 {
			stream = candidate
			break
		}
	}
	bitrate := func(info *model.VideoInfo, reference float64) int64 {
		rate := reference * math.Pow(float64(info.Width*info.Height)/(1920*1080), 0.75)
		if frames := frameRate(stream.FrameRate); frames > 30 {
			rate *= math.Sqrt(frames / 25)
		}
		return int64(rate)
	}
	rate := bitrate(video, fullHDBitrate)
	encode := video.Codec != "hevc"
	if encode {
		// More than the source's quality is not to be had.
		if source, err := strconv.ParseFloat(probe.Format.BitRate, 64); err == nil && source > 0 {
			rate = min(rate, int64(source*hevcShare))
		}
	} else if seconds, err := strconv.ParseFloat(probe.Format.Duration, 64); err == nil && seconds > 0 {
		encode = float64(pictureBytes)*8/seconds > hevcExcess*float64(rate)
		// Packages lose the mark of Dolby Vision. Its profile 5 names no transfer
		// function, and would have wrong colours for good once encoded again.
		if plan.tenBit && (stream.ColorTransfer == "" || stream.ColorTransfer == "unknown") {
			encode = false
		}
	}
	if encode {
		plan.main = &hevcRendition{bitrate: max(rate, 300_000), video: &model.VideoInfo{Codec: "hevc", Width: video.Width, Height: video.Height}}
	}
	// Dolby Vision without a picture that plays as HDR10 (profile 5) has wrong
	// colours for every player that would need the small rendition.
	if dolbyVision(probe) && stream.ColorTransfer != "smpte2084" && stream.ColorTransfer != "arib-std-b67" {
		return plan
	}
	if video.Width < 2 || video.Height < 2 {
		return plan
	}
	scale := min(1.0, 1280/float64(video.Width), 720/float64(video.Height))
	small := &model.VideoInfo{
		Codec: "hevc", Width: max(2, int(float64(video.Width)*scale)&^1), Height: max(2, int(float64(video.Height)*scale)&^1),
	}
	// 1 Mbit/s for 1280×720.
	rate = bitrate(small, 1_840_000)
	if plan.main != nil {
		rate = min(rate, plan.main.bitrate)
	}
	plan.fallback = &hevcRendition{bitrate: max(rate, 200_000), video: small}
	return plan
}

// frameRate reads ffprobe's fraction, such as 24000/1001; 0 when it is unknown.
func frameRate(fraction string) float64 {
	numerator, denominator, _ := strings.Cut(fraction, "/")
	n, err := strconv.ParseFloat(numerator, 64)
	d, err2 := strconv.ParseFloat(denominator, 64)
	if err != nil || err2 != nil || d <= 0 {
		return 0
	}
	return n / d
}

// encodeHEVC packages source into dir as HLS with its picture in HEVC.
func (s *Service) encodeHEVC(
	ctx context.Context, dir, source string, probe probeResult, pictureBytes int64, out *sqlcgen.FinishPackagedVideoParams, logger *slog.Logger,
) (hevcPlan, error) {
	audio := planAudio(probe, true)
	out.Audio = audio.tracks()
	subtitles := setPackageMetadata(out, probe)
	if out.Video == nil {
		return hevcPlan{}, errors.New("source has no video stream")
	}
	plan := planHEVC(probe, out.Video, pictureBytes)
	if plan.main == nil && plan.fallback == nil {
		return plan, fmt.Errorf("%w: it is HEVC and cannot get a small rendition", errNothingToConvert)
	}
	decoders := []bool{false}
	if s.VAAPIDevice != "" {
		// Chips do not decode everything, such as H.264 with ten bits.
		decoders = []bool{true, false}
	}
	var err error
	for _, hardware := range decoders {
		if err = os.RemoveAll(dir); err != nil {
			return plan, err
		}
		if err = os.Mkdir(dir, 0o700); err != nil {
			return plan, err
		}
		args := append([]string{"-nostdin", "-hide_banner", "-loglevel", "error"}, plan.arguments(s.VAAPIDevice, hardware, source, probe)...)
		args = appendAudioCodecs(args, audio)
		args = appendPlaylists(args, audio, subtitles, false, plan.fallback != nil, false)
		//nolint:gosec // Fixed executable and flags, with a scratch file and the operator's device.
		command := exec.CommandContext(ctx, "ffmpeg", args...)
		command.Dir = dir
		output, runErr := command.CombinedOutput()
		if runErr == nil {
			break
		}
		err = fmt.Errorf("ffmpeg could not encode the video: %w: %s", runErr, lastLine(output))
		if ctx.Err() != nil {
			return plan, errors.Join(ctx.Err(), err)
		}
		if hardware {
			logger.Warn("decoding on the processor instead of the graphics chip", "error", err)
		}
	}
	if err != nil {
		return plan, err
	}
	var fallback *model.VideoInfo
	if plan.main != nil {
		out.Video = plan.main.video
	}
	if plan.fallback != nil {
		fallback = plan.fallback.video
	}
	if err = completePackage(ctx, dir, out, audio, fallback); err != nil {
		return plan, err
	}
	return plan, addSubtitlePlaylists(dir, out)
}

func lastLine(output []byte) string {
	lines := strings.Split(strings.TrimSpace(string(output)), "\n")
	return lines[len(lines)-1]
}

// arguments are ffmpeg's for the source and its video. With a VA-API device,
// the graphics chip encodes, and also decodes when hardwareDecode is set;
// without one, libx265 does it.
func (p hevcPlan) arguments(device string, hardwareDecode bool, source string, probe probeResult) []string {
	format := "nv12"
	if p.tenBit {
		format = "p010"
	}
	var args []string
	switch {
	case device == "":
		format = "yuv420p"
		if p.tenBit {
			format = "yuv420p10le"
		}
	case hardwareDecode:
		// The device has a name because the filters need it too: FFmpeg 5 gave
		// them the decoder's, later versions do not.
		args = append(args, "-init_hw_device", "vaapi=chip:"+device, "-filter_hw_device", "chip",
			"-hwaccel", "vaapi", "-hwaccel_device", "chip", "-hwaccel_output_format", "vaapi")
	default:
		args = append(args, "-vaapi_device", device)
	}
	args = append(args, sourceInput(source, true)...)
	args = append(args, "-map", "0:V:0", "-map_metadata", "-1", "-map_chapters", "-1")
	if p.main == nil {
		// FFmpeg 5 leaves a copied stream without a bitrate out of the master playlist.
		bitrate := probe.Format.BitRate
		if rate, err := strconv.ParseInt(bitrate, 10, 64); err != nil || rate <= 0 {
			bitrate = "8000000"
		}
		args = append(args, "-c:v:0", "copy", "-tag:v:0", "hvc1", "-b:v:0", bitrate)
	} else {
		filter := "format=" + format
		if device != "" {
			filter += ",hwupload"
			if hardwareDecode {
				filter = "scale_vaapi=format=" + format
			}
		}
		args = append(args, p.main.arguments(0, device != "", p.tenBit, filter)...)
	}
	if p.fallback == nil {
		return args
	}
	small := p.fallback.video
	// The chip's scaler skips pixels when it shrinks a picture a lot, which
	// looks jagged, so the processor does the last step. To keep that fast, the
	// chip first brings pictures beyond 1080p down to it.
	filter := fmt.Sprintf("scale=%d:%d:flags=bicubic,format=%s", small.Width, small.Height, format)
	if hardwareDecode && device != "" {
		filter = "hwdownload,format=" + format + "," + filter
		width := 0
		for _, stream := range probe.Streams {
			if stream.Type == "video" && stream.Disposition.AttachedPic == 0 {
				width = stream.Width
				break
			}
		}
		if width > small.Width*3/2 {
			filter = fmt.Sprintf("scale_vaapi=w=%d:h=%d:format=%s,", small.Width*3/2, small.Height*3/2, format) + filter
		}
	}
	if device != "" {
		filter += ",hwupload"
	}
	args = append(args, "-map", "0:V:0")
	return append(args, p.fallback.arguments(1, device != "", p.tenBit, filter)...)
}

func (r hevcRendition) arguments(stream int, hardware, tenBit bool, filter string) []string {
	spec := ":v:" + strconv.Itoa(stream)
	profile := "main"
	if tenBit {
		profile = "main10"
	}
	args := []string{"-filter" + spec, filter, "-tag" + spec, "hvc1", "-profile" + spec, profile}
	if hardware {
		args = append(args, "-c"+spec, "hevc_vaapi", "-rc_mode"+spec, "VBR")
	} else {
		args = append(args, "-c"+spec, "libx265", "-preset"+spec, "fast", "-forced-idr"+spec, "1",
			"-x265-params"+spec, "open-gop=0:log-level=error")
	}
	return append(args, "-b"+spec, strconv.FormatInt(r.bitrate, 10), "-maxrate"+spec, strconv.FormatInt(2*r.bitrate, 10),
		"-bufsize"+spec, strconv.FormatInt(4*r.bitrate, 10), "-fps_mode"+spec, "passthrough",
		"-g"+spec, "600", "-force_key_frames"+spec, "expr:gte(t,n_forced*2)")
}

// checkConversion compares a converted package with its source before the
// original is deleted: the same pictures, all of them decodable, picture and
// sound as long as before, and no kind of HDR or audio track lost.
func (s *Service) checkConversion(
	ctx context.Context, dir, source string, plan hevcPlan, video sqlcgen.Video, out *sqlcgen.FinishPackagedVideoParams,
) error {
	pictures, err := countPictures(ctx, source)
	if err != nil {
		return err
	}
	if len(sourceTracks(out.Audio)) != len(sourceTracks(video.Audio)) || len(out.Subtitles) != len(video.Subtitles) {
		return fmt.Errorf("%d audio and %d subtitle tracks instead of %d and %d", len(sourceTracks(out.Audio)), len(out.Subtitles),
			len(sourceTracks(video.Audio)), len(video.Subtitles))
	}
	if was, is := video.Video.HDRFormat, out.Video.HDRFormat; was != nil && (is == nil || *is != *was) {
		return fmt.Errorf("the picture is no longer %s", *was)
	}
	listed, err := packageLengths(ctx, s.packageOpener(video))
	if err != nil {
		return err
	}
	was, err := trackLengths(ctx, source)
	if err != nil {
		return err
	}
	is, err := packageLengths(ctx, func(_ context.Context, name string) (io.ReadCloser, error) {
		return os.Open(filepath.Join(dir, name)) //nolint:gosec // A file of the scratch package.
	})
	if err != nil {
		return err
	}
	// A package with its only audio track inside the video's playlist lists no length for it.
	for i := range min(len(listed), len(was)) {
		// The playlists of a fragmented upload add a few milliseconds less than
		// each batch plays, seconds in a film, so the source may be longer.
		if was[i] < listed[i]-lengthTolerance {
			return fmt.Errorf("playlist %d lasts %.1f s, but its files only %.1f s", i, listed[i], was[i])
		}
	}
	for i := range min(len(was), len(is)) {
		if math.Abs(is[i]-was[i]) > lengthTolerance {
			return fmt.Errorf("playlist %d lasts %.1f s instead of %.1f s", i, is[i], was[i])
		}
	}
	check := func(name string, decode bool) error {
		path := filepath.Join(dir, name)
		count, countErr := countPictures(ctx, path)
		if countErr != nil {
			return countErr
		}
		if count != pictures {
			return fmt.Errorf("%s has %d pictures instead of %d", name, count, pictures)
		}
		if !decode {
			return nil
		}
		args := []string{"-nostdin", "-hide_banner", "-loglevel", "error", "-xerror"}
		if s.VAAPIDevice != "" {
			args = append(args, "-hwaccel", "vaapi", "-hwaccel_device", s.VAAPIDevice, "-hwaccel_output_format", "vaapi")
		}
		args = append(args, "-protocol_whitelist", "file", "-i", path, "-map", "0:v:0", "-f", "null", "-")
		if output, runErr := exec.CommandContext(ctx, "ffmpeg", args...).CombinedOutput(); runErr != nil {
			return fmt.Errorf("%s does not decode: %w: %s", name, runErr, lastLine(output))
		}
		return nil
	}
	if err = check("main.m3u8", plan.main != nil); err != nil {
		return err
	}
	if plan.fallback != nil {
		return check("fallback.m3u8", true)
	}
	return nil
}

// packageLengths returns how many seconds a package's picture lasts, followed
// by the best rendition of each audio track.
func packageLengths(ctx context.Context, open packageOpener) ([]float64, error) {
	read := func(name string) (string, error) {
		file, err := open(ctx, name)
		if err != nil {
			return "", fmt.Errorf("open %s: %w", name, err)
		}
		defer func() { _ = file.Close() }()
		text, err := io.ReadAll(file)
		return string(text), err
	}
	master, err := read("master.m3u8")
	if err != nil {
		return nil, err
	}
	audio, err := parseAudioRenditions(strings.NewReader(master))
	if err != nil {
		return nil, err
	}
	var lengths []float64
	for _, name := range append([]string{"main.m3u8"}, bestRenditions(audio)...) {
		text, readErr := read(name)
		if readErr != nil {
			return nil, readErr
		}
		_, seconds := playlistFiles(text)
		lengths = append(lengths, seconds)
	}
	return lengths, nil
}

// trackLengths returns when the picture of a joined package ends, in seconds,
// followed by its audio tracks: what the files hold, whatever playlists say.
func trackLengths(ctx context.Context, source string) ([]float64, error) {
	// FFmpeg's Matroska muxer notes the end of each track in a tag.
	//nolint:gosec // Fixed executable and flags, with a scratch file.
	output, err := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-protocol_whitelist", "file",
		"-show_entries", "stream=codec_type:stream_tags=DURATION", "-of", "json", source).Output()
	if err != nil {
		return nil, fmt.Errorf("measure the tracks of %s: %w", filepath.Base(source), err)
	}
	var probe struct {
		Streams []struct {
			Type string `json:"codec_type"`
			Tags struct{ Duration string }
		}
	}
	if err = json.Unmarshal(output, &probe); err != nil {
		return nil, err
	}
	var lengths []float64
	for i, stream := range probe.Streams {
		if stream.Type != "video" && stream.Type != "audio" {
			continue
		}
		var hours, minutes int
		var seconds float64
		if _, err = fmt.Sscanf(stream.Tags.Duration, "%d:%d:%f", &hours, &minutes, &seconds); err != nil {
			return nil, fmt.Errorf("track %d of %s has the length %q: %w", i, filepath.Base(source), stream.Tags.Duration, err)
		}
		lengths = append(lengths, float64(hours*3600+minutes*60)+seconds)
	}
	return lengths, nil
}

func countPictures(ctx context.Context, path string) (int, error) {
	//nolint:gosec // Fixed executable and flags, with a scratch file.
	output, err := exec.CommandContext(ctx, "ffprobe", "-v", "error", "-protocol_whitelist", "file", "-count_packets",
		"-select_streams", "V:0", "-show_entries", "stream=nb_read_packets", "-of", "default=nk=1:nw=1", path).Output()
	if err != nil {
		return 0, fmt.Errorf("count the pictures of %s: %w", filepath.Base(path), err)
	}
	// A playlist lists its stream once more as part of a program.
	line, _, _ := strings.Cut(strings.TrimSpace(string(output)), "\n")
	return strconv.Atoi(strings.TrimSpace(line))
}
