package media

import (
	"errors"
	"fmt"
	"io"
	"io/fs"
	"math"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

var languageTag = regexp.MustCompile("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

func trackLanguage(language string) string {
	if languageTag.MatchString(language) {
		return strings.ToLower(language)
	}
	return "und"
}

func setPackageMetadata(out *sqlcgen.FinishPackagedVideoParams, probe probeResult) []int {
	out.Subtitles = model.TrackList{}
	if seconds, err := strconv.ParseFloat(probe.Format.Duration, 64); err == nil && seconds > 0 && !math.IsInf(seconds, 0) {
		out.DurationSeconds = &seconds
	}
	var subtitleIndexes []int
	for _, stream := range probe.Streams {
		language := trackLanguage(stream.Tags.Language)
		switch {
		case stream.Type == "video" && stream.Disposition.AttachedPic == 0 && out.Video == nil:
			out.Video = &model.VideoInfo{Codec: stream.Codec, Width: stream.Width, Height: stream.Height}
		case stream.Type == "subtitle" && out.DurationSeconds != nil && isTextSubtitle(stream.Codec):
			subtitleIndexes = append(subtitleIndexes, stream.Index)
			out.Subtitles = append(out.Subtitles, model.Track{
				Codec: "webvtt", Language: language, Forced: stream.Disposition.Forced != 0,
			})
		}
	}
	return subtitleIndexes
}

// forcedKeyframes starts a keyframe every 6 seconds, so encoded video splits
// into segments of the playlists' target duration.
const forcedKeyframes = "expr:gte(t,n_forced*6)"

const fallbackBitrate = 2_200_000

// fallbackVideo describes the small SDR rendition. HDR sources keep their
// original playback path until a tone-mapped rendition is available.
func fallbackVideo(probe probeResult, video *model.VideoInfo) *model.VideoInfo {
	for _, stream := range probe.Streams {
		if stream.Type != "video" || stream.Disposition.AttachedPic != 0 {
			continue
		}
		if stream.ColorTransfer == "smpte2084" || stream.ColorTransfer == "arib-std-b67" || dolbyVision(probe) {
			return nil
		}
		if video.Width < 2 || video.Height < 2 {
			return nil
		}
		scale := min(1.0, 1280/float64(video.Width), 720/float64(video.Height))
		return &model.VideoInfo{
			Codec: "h264", Width: max(2, int(float64(video.Width)*scale)&^1),
			Height: max(2, int(float64(video.Height)*scale)&^1),
		}
	}
	return nil
}

func appendFallbackCodec(args []string, stream int, video *model.VideoInfo, crop *model.VideoCrop) []string {
	spec := ":v:" + strconv.Itoa(stream)
	filter := fmt.Sprintf("scale=%d:%d", video.Width, video.Height)
	if crop != nil {
		filter = fmt.Sprintf("crop=%d:%d:%d:%d,%s", crop.Width, crop.Height, crop.X, crop.Y, filter)
	}
	return append(args, "-c"+spec, "libx264", "-preset"+spec, "veryfast", "-tune"+spec, "zerolatency",
		"-threads"+spec, "2", "-crf"+spec, "21", "-maxrate"+spec, strconv.Itoa(fallbackBitrate), "-bufsize"+spec, "1100k",
		"-pix_fmt"+spec, "yuv420p", "-force_key_frames"+spec, "expr:gte(t,n_forced*2)", "-filter"+spec, filter)
}

func hasBothVideoPlaylists(master []byte) bool {
	var main, fallback bool
	for line := range strings.SplitSeq(string(master), "\n") {
		switch strings.TrimSpace(line) {
		case "main.m3u8":
			main = true
		case "fallback.m3u8":
			fallback = true
		}
	}
	return main && fallback
}

// preferFallbackVariant puts the smaller rendition first so players that
// start with the first listed variant can begin on a cold connection.
// Keep each variant's attributes attached to its URI.
func preferFallbackVariant(master []byte) []byte {
	lines := strings.Split(string(master), "\n")
	main, fallback := -1, -1
	for i := 1; i < len(lines); i++ {
		if !strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			continue
		}
		switch strings.TrimSpace(lines[i]) {
		case "main.m3u8":
			main = i
		case "fallback.m3u8":
			fallback = i
		}
	}
	if main == -1 || fallback == -1 || fallback < main {
		return master
	}
	lines[main-1], lines[fallback-1] = lines[fallback-1], lines[main-1]
	lines[main], lines[fallback] = lines[fallback], lines[main]
	return []byte(strings.Join(lines, "\n"))
}

// MasterFor reads a package's master playlist for one player, with the sound
// that player can take. With failover, it lists the smaller rendition twice
// (see failoverMaster).
func MasterFor(object io.ReadSeeker, sound Sound, failover bool) ([]byte, error) {
	if _, err := object.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	master, err := io.ReadAll(object)
	if err != nil {
		return nil, err
	}
	master = masterWith(master, sound)
	if failover {
		master = failoverMaster(master)
	}
	return master, nil
}

var variantCodecs = regexp.MustCompile(`[:,]CODECS="([^"]+)"`)

// withVideoCodec drops the variants of a master playlist whose video is not in
// codec, unless none would be left. HEVC goes without CODECS in some packages;
// then codecsOf reads those of a playlist from its init segment.
func withVideoCodec(master []byte, codec string, codecsOf func(playlist string) ([]string, error)) ([]byte, error) {
	lines := strings.Split(string(master), "\n")
	playlist := func(i int) string {
		name, _, _ := strings.Cut(strings.TrimSpace(lines[i+1]), "?")
		return name
	}
	var variants []int
	names := map[string]string{} // the codec by playlist: surround sound lists each twice
	for i := range len(lines) - 1 {
		if strings.HasPrefix(lines[i], "#EXT-X-STREAM-INF:") {
			variants = append(variants, i)
			names[playlist(i)] = ""
		}
	}
	if len(names) < 2 {
		return master, nil
	}
	found := false
	for _, i := range variants {
		name := playlist(i)
		if names[name] != "" {
			continue
		}
		var codecs []string
		if match := variantCodecs.FindStringSubmatch(lines[i]); match != nil {
			codecs = strings.Split(match[1], ",")
		}
		names[name] = videoCodec(codecs)
		if names[name] == "" {
			codecs, err := codecsOf(name)
			if errors.Is(err, fs.ErrNotExist) {
				return master, nil // still being made
			}
			if err != nil {
				return nil, err
			}
			names[name] = videoCodec(codecs)
		}
		found = found || names[name] == codec
	}
	if !found {
		return master, nil
	}
	var kept []string
	for i := 0; i < len(lines); i++ {
		if slices.Contains(variants, i) && names[playlist(i)] != codec {
			i++ // and the URI after it
			continue
		}
		kept = append(kept, lines[i])
	}
	return []byte(strings.Join(kept, "\n")), nil
}

// videoCodec is the one of RFC 6381 names that is a video's, as FFprobe calls it.
func videoCodec(names []string) string {
	for _, name := range names {
		kind, _, _ := strings.Cut(strings.TrimSpace(name), ".")
		switch kind {
		case "avc1", "avc3":
			return "h264"
		case "hvc1", "hev1", "dvh1", "dvhe":
			return "hevc"
		}
	}
	return ""
}

// failoverMaster lists the smaller rendition a second time, as a redundant
// stream with an audio group of its own.
//
// AVPlayer gives up on a segment after about its duration. With one variant of
// each size it then moves to the larger one, whatever bandwidth it was told to
// prefer, and once the audio both share timed out a few times it has none left
// and stops. The copies need URLs of their own, as AVPlayer merges equal ones.
func failoverMaster(master []byte) []byte {
	if !hasBothVideoPlaylists(master) {
		return master // nothing larger to keep it from
	}
	const retry = "?retry=1"
	lines := strings.Split(string(master), "\n")
	isFallback := func(i int) bool { return i > 0 && strings.TrimSpace(lines[i]) == "fallback.m3u8" }
	groups := map[string]bool{}
	for i := range lines {
		if isFallback(i) {
			if match := audioGroup.FindStringSubmatch(lines[i-1]); match != nil {
				groups[match[1]] = true
			}
		}
	}
	var out []string
	for i, line := range lines {
		out = append(out, line)
		if isFallback(i) {
			out = append(out, audioGroup.ReplaceAllString(lines[i-1], `,AUDIO="${1}_retry"`), "fallback.m3u8"+retry)
		}
		if match := audioGroupID.FindStringSubmatch(line); match != nil && groups[match[1]] {
			line = strings.Replace(line, match[0], strings.TrimSuffix(match[0], `"`)+`_retry"`, 1)
			out = append(out, strings.Replace(line, `.m3u8"`, `.m3u8`+retry+`"`, 1))
		}
	}
	return []byte(strings.Join(out, "\n"))
}

var audioGroupID = regexp.MustCompile(`^#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="([^"]+)"`)

var audioGroup = regexp.MustCompile(`,AUDIO="([^"]+)"`)

var streamBandwidth = regexp.MustCompile("(^#EXT-X-STREAM-INF:|,)BANDWIDTH=[0-9]+")

func setStreamBandwidth(line string, bandwidth int64) string {
	return streamBandwidth.ReplaceAllString(line, "${1}BANDWIDTH="+strconv.FormatInt(bandwidth, 10))
}

// completeAdaptiveMaster measures the finished renditions and restores the
// original variant if FFmpeg omitted it from the master.
func completeAdaptiveMaster(dir string, out *sqlcgen.FinishPackagedVideoParams) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	master, err := root.ReadFile("master.m3u8")
	if err != nil {
		return fmt.Errorf("read HLS master playlist: %w", err)
	}
	var audioPeak int64
	for track := range out.Audio {
		peak, peakErr := peakSegmentBitrate(root, fmt.Sprintf("audio-%d.m3u8", track))
		if peakErr != nil {
			return peakErr
		}
		audioPeak = max(audioPeak, peak)
	}
	mainPeak, err := peakSegmentBitrate(root, "main.m3u8")
	if err != nil {
		return err
	}
	fallbackPeak, err := peakSegmentBitrate(root, "fallback.m3u8")
	if err != nil {
		return err
	}
	lines := strings.Split(string(master), "\n")
	main, fallback := -1, -1
	for i := 1; i < len(lines); i++ {
		if !strings.HasPrefix(lines[i-1], "#EXT-X-STREAM-INF:") {
			continue
		}
		switch strings.TrimSpace(lines[i]) {
		case "main.m3u8":
			main = i
			lines[i-1] = setStreamBandwidth(lines[i-1], mainPeak+audioPeak)
		case "fallback.m3u8":
			fallback = i
			lines[i-1] = setStreamBandwidth(lines[i-1], fallbackPeak+audioPeak)
		}
	}
	if fallback == -1 {
		return fmt.Errorf("HLS master playlist is missing the fallback rendition")
	}
	if main == -1 {
		group := ""
		if len(out.Audio) > 0 {
			group = ",AUDIO=\"group_audio\""
		}
		lines[fallback] = fmt.Sprintf("%s\n#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%dx%d%s\nmain.m3u8",
			lines[fallback], mainPeak+audioPeak, out.Video.Width, out.Video.Height, group)
	}
	return root.WriteFile("master.m3u8", preferFallbackVariant([]byte(strings.Join(lines, "\n"))), 0o600)
}

func peakSegmentBitrate(root *os.Root, name string) (int64, error) {
	file, err := root.Open(name)
	if err != nil {
		return 0, err
	}
	defer func() { _ = file.Close() }()
	return measureSegmentBitrate(file, name, func(segment string) (int64, error) {
		info, statErr := root.Stat(segment)
		if statErr != nil {
			return 0, statErr
		}
		return info.Size(), nil
	})
}

func measureSegmentBitrate(playlist io.Reader, name string, sizeOf func(string) (int64, error)) (int64, error) {
	const maxPlaylistBytes = 4 << 20
	text, err := io.ReadAll(io.LimitReader(playlist, maxPlaylistBytes+1))
	if err != nil {
		return 0, err
	}
	if len(text) > maxPlaylistBytes {
		return 0, fmt.Errorf("playlist %s exceeds the supported size", name)
	}
	var duration, peak float64
	for line := range strings.SplitSeq(string(text), "\n") {
		line = strings.TrimSpace(line)
		if value, ok := strings.CutPrefix(line, "#EXTINF:"); ok {
			value, _, _ = strings.Cut(value, ",")
			duration, err = strconv.ParseFloat(value, 64)
			if err != nil || duration < 0 || math.IsNaN(duration) || math.IsInf(duration, 0) {
				return 0, fmt.Errorf("invalid segment duration in %s", name)
			}
		} else if line != "" && !strings.HasPrefix(line, "#") && duration > 0 {
			size, sizeErr := sizeOf(line)
			if sizeErr != nil {
				return 0, sizeErr
			}
			peak = max(peak, float64(size)*8/duration)
			duration = 0
		}
	}
	if peak == 0 {
		return 0, fmt.Errorf("no media segments in %s", name)
	}
	return int64(math.Ceil(peak)), nil
}

// sourcePixFmt returns the pixel format of the video stream the package takes.
func sourcePixFmt(probe probeResult) string {
	for _, stream := range probe.Streams {
		if stream.Type == "video" && stream.Disposition.AttachedPic == 0 {
			return stream.PixFmt
		}
	}
	return ""
}

// appendVideoCodec copies H.264 and HEVC video unless crop cuts black bars out
// of it, and encodes everything else. It updates video to what the package
// holds and reports whether the video is encoded.
func appendVideoCodec(args []string, video *model.VideoInfo, pixFmt string, crop *model.VideoCrop) ([]string, bool) {
	if crop == nil {
		switch video.Codec {
		case "h264":
			return append(args, "-c:v", "copy"), false
		case "hevc":
			return append(args, "-c:v", "copy", "-tag:v", "hvc1"), false
		}
		video.Codec = "h264"
		return append(args, "-c:v", "libx264", "-crf", "20", "-pix_fmt", "yuv420p", "-force_key_frames", forcedKeyframes), true
	}
	// Bars are pixels of the picture; no decoder reliably drops them from a
	// copied stream (Apple's ignore the cropping offsets in H.264 and HEVC
	// headers), so the picture inside them is encoded anew.
	args = append(args, "-vf", fmt.Sprintf("crop=%d:%d:%d:%d", crop.Width, crop.Height, crop.X, crop.Y))
	video.Width, video.Height = crop.Width, crop.Height
	if video.Codec == "hevc" {
		// HEVC sources are kept HEVC, in 10 bits when they have more than 8.
		format := "yuv420p"
		if highBitDepth(pixFmt) {
			format = "yuv420p10le"
		}
		return append(args, "-c:v", "libx265", "-preset", "fast", "-crf", "20", "-pix_fmt", format, "-tag:v", "hvc1",
			"-forced-idr", "1", "-x265-params", "open-gop=0:log-level=error", "-force_key_frames", forcedKeyframes), true
	}
	video.Codec = "h264"
	return append(args, "-c:v", "libx264", "-preset", "medium", "-crf", "18", "-pix_fmt", "yuv420p",
		"-force_key_frames", forcedKeyframes), true
}

// dolbyVision reports whether the source video carries Dolby Vision. Encoding
// it anew would drop the Dolby Vision metadata, and a profile 5 picture shows
// wrong colours without it, so its bars stay.
func dolbyVision(probe probeResult) bool {
	for _, stream := range probe.Streams {
		if stream.Type == "video" && stream.Disposition.AttachedPic == 0 {
			for _, data := range stream.SideData {
				if strings.HasPrefix(data.Type, "DOVI") {
					return true
				}
			}
			return false
		}
	}
	return false
}

func highBitDepth(pixFmt string) bool {
	return strings.Contains(pixFmt, "p10") || strings.Contains(pixFmt, "p12")
}

func isTextSubtitle(codec string) bool {
	switch codec {
	case "subrip", "ass", "ssa", "mov_text", "webvtt", "text":
		return true
	default:
		return false
	}
}

// appendPlaylists writes HLS playlists: EVENT playlists, rewritten after each
// segment, for a package published as it is made (event), else VOD playlists
// written at the end.
func appendPlaylists(args []string, audio audioPlan, subtitles []int, event, fallback bool) []string {
	playlistType := "vod"
	if event {
		playlistType = "event"
	}
	segmentTime := "6"
	if fallback {
		segmentTime = "2"
	}
	args = append(args, "-f", "hls", "-hls_playlist_type", playlistType, "-hls_time", segmentTime,
		"-hls_segment_type", "fmp4", "-master_pl_name", "master.m3u8")
	if len(audio) < 2 && !fallback {
		args = append(args, "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", "segment-%06d.m4s", "main.m3u8")
	} else {
		var variants strings.Builder
		group := ""
		if len(audio) > 0 {
			group = ",agroup:audio"
		}
		fmt.Fprintf(&variants, "v:0%s,name:main", group)
		if fallback {
			fmt.Fprintf(&variants, " v:1%s,name:fallback", group)
		}
		for i, rendition := range audio {
			defaultFlag := "no"
			if rendition.Track.Default {
				defaultFlag = "yes"
			}
			fmt.Fprintf(&variants, " a:%d,agroup:audio,name:%s,language:%s,default:%s", i, rendition.stem(), rendition.Track.Language, defaultFlag)
		}
		args = append(args, "-var_stream_map", variants.String(),
			"-hls_fmp4_init_filename", "init-%v.mp4", "-hls_segment_filename", "segment-%v-%06d.m4s", "%v.m3u8")
	}
	for i, index := range subtitles {
		args = append(args, "-map", fmt.Sprintf("0:%d", index), "-map_metadata", "-1", "-c:s", "webvtt", subtitleStem(i)+".vtt")
	}
	return args
}

func subtitleStem(i int) string {
	return fmt.Sprintf("subtitles-%d", i)
}

func addSubtitlePlaylists(dir string, out *sqlcgen.FinishPackagedVideoParams) error {
	if len(out.Subtitles) == 0 {
		return nil
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	master, err := root.ReadFile("master.m3u8")
	if err != nil {
		return err
	}
	duration := *out.DurationSeconds
	var renditions strings.Builder
	for i, track := range out.Subtitles {
		stem := subtitleStem(i)
		playlist := fmt.Sprintf("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%.0f\n#EXT-X-PLAYLIST-TYPE:VOD\n"+
			"#EXTINF:%.3f,\n%s.vtt\n#EXT-X-ENDLIST\n", math.Ceil(duration), duration, stem)
		if writeErr := root.WriteFile(stem+".m3u8", []byte(playlist), 0o600); writeErr != nil {
			return writeErr
		}
		forced := "NO"
		if track.Forced {
			forced = "YES"
		}
		fmt.Fprintf(&renditions, "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subtitles\",NAME=\"Track %d\","+
			"LANGUAGE=\"%s\",AUTOSELECT=YES,DEFAULT=NO,FORCED=%s,URI=\"%s.m3u8\"\n", i+1, track.Language, forced, stem)
	}
	var updated strings.Builder
	declared := false
	for line := range strings.SplitSeq(string(master), "\n") {
		if strings.HasPrefix(line, "#EXT-X-STREAM-INF:") {
			if !declared {
				updated.WriteString(renditions.String())
				declared = true
			}
			line += ",SUBTITLES=\"subtitles\""
		}
		if line != "" {
			updated.WriteString(line + "\n")
		}
	}
	return root.WriteFile("master.m3u8", []byte(updated.String()), 0o600)
}
