package media

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"math"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/BierDav/quay/server/internal/model"
)

// Black bars burned into a video (letterbox above and below, pillarbox at the
// sides) are checked before publication and again across the finished package.
// Keyframes spread over the middle of the video are decoded to grey,
// and in each frame every edge's band
// of dark lines is measured. An edge is a bar only when nearly every frame is
// dark at least that far in and most frames end their dark band right there:
// a bar ends on the same line in every scene, while dark scenes end their dark
// edges anywhere, so night scenes, fades and black frames never crop a picture.

const (
	// cropTimeout bounds one video's detection, reads included.
	cropTimeout = 10 * time.Minute
	// cropSegments is how many segments are sampled (one or two keyframes each).
	cropSegments = 40
	// cropSkipShare of the segments at each end are skipped: intros and credits
	// often have another shape than the programme.
	cropSkipShare = 0.1
	// cropMinFrames is how many frames with a picture detection needs at least.
	cropMinFrames = 6

	// A line is dark when its mean luma is at most darkLineMean and at most
	// one pixel in brightShare is brighter than brightPixel (0–255; limited
	// range black is 16).
	darkLineMean = 32
	brightPixel  = 64
	brightShare  = 100

	// maxBarShare is the thickest a bar can be, as a share of the frame; a
	// thicker dark band is a dark picture.
	maxBarShare = 0.35
	// minBarShare is the thinnest bar worth cropping, as a share of the frame
	// (encoders leave a few dark lines at the edge of many videos).
	minBarShare = 0.01
	// cropIntruderShare of the frames may show picture inside a bar (a logo or
	// a subtitle in the bar, a bright flash).
	cropIntruderShare = 0.1
	// cropAgreeShare of the frames must end their dark band on the bar's edge.
	cropAgreeShare = 0.5
)

// barEdges is how many dark lines a frame has at each edge.
type barEdges struct {
	top, bottom, left, right int
}

// measureBars measures the dark band at each edge of a grey frame of width ×
// height pixels (one byte each, rows top to bottom). It returns false for a
// frame that is dark throughout, which says nothing about where bars end.
func measureBars(pix []byte, width, height int) (barEdges, bool) {
	var e barEdges
	rowDark := func(y int) bool { return darkLine(pix, y*width, 1, width) }
	for e.top < height && rowDark(e.top) {
		e.top++
	}
	if e.top == height {
		return e, false
	}
	// Some row is lit, so these scans stop before they meet.
	for rowDark(height - 1 - e.bottom) {
		e.bottom++
	}
	// Columns are judged on the picture's rows only, so the bars above and
	// below do not darken them.
	rows := height - e.top - e.bottom
	colDark := func(x int) bool { return darkLine(pix, e.top*width+x, width, rows) }
	for e.left < width && colDark(e.left) {
		e.left++
	}
	for e.left < width && colDark(width-1-e.right) {
		e.right++
	}
	return e, true
}

// darkLine reports whether the n pixels from start, step apart, form a dark line.
func darkLine(pix []byte, start, step, n int) bool {
	sum, bright := 0, 0
	for i, p := 0, start; i < n; i, p = i+1, p+step {
		v := int(pix[p])
		sum += v
		if v > brightPixel {
			bright++
		}
	}
	return sum <= darkLineMean*n && bright*brightShare <= n
}

// decideCrop turns the bands measured in sampled frames into the picture's
// rectangle, or nil when the video has no bars to crop. Bars come in pairs: an
// axis is cropped only when both of its edges have a bar.
func decideCrop(width, height int, frames []barEdges) *model.VideoCrop {
	return consensusBars(width, height, frames).crop(width, height)
}

// Keep the measured edges until the live sample has been checked for
// wider pictures. Chroma alignment can move an odd edge by one pixel.
func consensusBars(width, height int, frames []barEdges) barEdges {
	if len(frames) < cropMinFrames || width <= 0 || height <= 0 {
		return barEdges{}
	}
	top := edgeBar(frames, height, func(e barEdges) int { return e.top })
	bottom := edgeBar(frames, height, func(e barEdges) int { return e.bottom })
	left := edgeBar(frames, width, func(e barEdges) int { return e.left })
	right := edgeBar(frames, width, func(e barEdges) int { return e.right })
	if top == 0 || bottom == 0 {
		top, bottom = 0, 0
	}
	if left == 0 || right == 0 {
		left, right = 0, 0
	}
	return barEdges{top: top, bottom: bottom, left: left, right: right}
}

func (e barEdges) crop(width, height int) *model.VideoCrop {
	if e == (barEdges{}) {
		return nil
	}
	// Even edges keep the crop on whole chroma samples, and rounding inwards
	// leaves out the half-dark line an encoder blends at a bar's edge.
	top, bottom, left, right := evenUp(e.top), evenUp(e.bottom), evenUp(e.left), evenUp(e.right)
	return &model.VideoCrop{X: left, Y: top, Width: width - left - right, Height: height - top - bottom}
}

// edgeBar returns the thickness of one edge's bar across the frames, or 0.
func edgeBar(frames []barEdges, size int, edge func(barEdges) int) int {
	values := make([]int, len(frames))
	for i, frame := range frames {
		values[i] = edge(frame)
	}
	slices.Sort(values)
	// Every frame is dark at least as far as the bar reaches, except the few
	// that show something inside it; dark scenes only add to their bands.
	bar := values[int(float64(len(values))*cropIntruderShare)]
	if float64(bar) < float64(size)*minBarShare || float64(bar) > float64(size)*maxBarShare {
		return 0
	}
	tolerance := max(2, size/200)
	agree := 0
	for _, v := range values {
		if v >= bar && v <= bar+tolerance {
			agree++
		}
	}
	if float64(agree) < math.Ceil(float64(len(values))*cropAgreeShare) {
		return 0
	}
	return bar
}

func evenUp(v int) int {
	return (v + 1) &^ 1
}

// packageOpener opens one file of an HLS package by name.
type packageOpener func(ctx context.Context, name string) (io.ReadCloser, error)

// detectCrop finds burned-in bars in a packaged video whose frames are width ×
// height pixels. It reads the package's video playlist (main.m3u8), its init
// segment and a sample of its media segments.
func detectCrop(ctx context.Context, open packageOpener, width, height int) (*model.VideoCrop, error) {
	frames, err := packageBars(ctx, open, width, height)
	if err != nil {
		return nil, err
	}
	return decideCrop(width, height, frames), nil
}

func packageBars(ctx context.Context, open packageOpener, width, height int) ([]barEdges, error) {
	if width <= 0 || height <= 0 {
		return nil, errors.New("video size unknown")
	}
	ctx, cancel := context.WithTimeout(ctx, cropTimeout)
	defer cancel()
	playlist, err := open(ctx, "main.m3u8")
	if err != nil {
		return nil, fmt.Errorf("open video playlist: %w", err)
	}
	sections, err := parseVideoPlaylistSections(playlist)
	_ = playlist.Close()
	if err != nil {
		return nil, err
	}
	var segments []string
	for _, section := range sections {
		segments = append(segments, section.segments...)
	}
	sampled := make(map[string]bool)
	for _, name := range sampleSegments(segments, cropSegments) {
		sampled[name] = true
	}
	var frames []barEdges
	for _, section := range sections {
		names := []string{section.init}
		for _, name := range section.segments {
			if sampled[name] {
				names = append(names, name)
			}
		}
		if len(names) == 1 {
			continue
		}
		batch, err := decodeBars(ctx, &chainReader{ctx: ctx, open: open, names: names}, width, height)
		if err != nil {
			return nil, err
		}
		frames = append(frames, batch...)
	}
	return frames, nil
}

// A growing worker source has a separate idle timeout. Fragmented uploads
// supply a shorter, already bounded opening and are sampled to its end.
const workerHeadSeconds = 75

// headCrop measures keyframes before any segment can be published.
func headCrop(ctx context.Context, input []string, source io.Reader, probe probeResult) (*model.VideoCrop, bool) {
	if dolbyVision(probe) {
		return nil, true
	}
	var width, height int
	for _, stream := range probe.Streams {
		if stream.Type == "video" && stream.Disposition.AttachedPic == 0 {
			// FFmpeg applies display transforms before the encoder's crop
			// filter. The measurements here use the original pixel coordinates.
			for _, side := range stream.SideData {
				if side.Type == "Display Matrix" {
					return nil, false
				}
			}
			width, height = stream.Width, stream.Height
			break
		}
	}
	if width <= 0 || height <= 0 || width > 8192 || height > 8192 {
		return nil, false
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Minute)
	defer cancel()
	args := []string{"-xerror", "-skip_frame", "nokey"}
	if source == nil {
		args = append(args, "-t", fmt.Sprint(workerHeadSeconds))
	}
	filter := "select='gte(t,10)*(isnan(prev_selected_t)+gte(t-prev_selected_t,3))',"
	frames, err := readBars(ctx, append(args, input...), source, width, height, filter)
	if err != nil || len(frames) < cropMinFrames {
		return nil, false
	}
	return decideHeadCrop(width, height, frames)
}

func decideHeadCrop(width, height int, frames []barEdges) (*model.VideoCrop, bool) {
	bars := consensusBars(width, height, frames)
	// Even one wider picture can mean the opening has a different shape.
	for _, e := range frames {
		if e.left < bars.left || e.right < bars.right || e.top < bars.top || e.bottom < bars.bottom {
			return nil, false
		}
	}
	return bars.crop(width, height), true
}

// A published package cannot change shape. Leave missed bars and uncertain
// decisions for trim-bars, which can later replace the whole package.
func checkLiveCrop(ctx context.Context, open packageOpener, video *model.VideoInfo, confident, keepBars bool) *time.Time {
	frames, err := packageBars(ctx, open, video.Width, video.Height)
	if err != nil || !confident || len(frames) < cropMinFrames {
		return nil
	}
	if !keepBars && decideCrop(video.Width, video.Height, frames) != nil {
		return nil
	}
	checked := time.Now()
	return &checked
}

func decodeBars(ctx context.Context, stream io.ReadCloser, width, height int) ([]barEdges, error) {
	defer func() { _ = stream.Close() }()
	return readBars(ctx, []string{"-skip_frame", "nokey", "-f", "mov", "-i", "pipe:0"}, stream, width, height, "")
}

func readBars(ctx context.Context, input []string, stream io.Reader, width, height int, filter string) ([]barEdges, error) {
	args := append([]string{"-nostdin", "-hide_banner", "-loglevel", "error", "-noautorotate"}, input...)
	args = append(args, "-map", "0:V:0", "-an", "-sn", "-fps_mode", "passthrough",
		"-vf", filter+fmt.Sprintf("scale=%d:%d,format=gray", width, height), "-f", "rawvideo", "pipe:1")
	//nolint:gosec // Fixed flags with a restricted source or the package on stdin.
	command := exec.CommandContext(ctx, "ffmpeg", args...)
	command.Stdin = stream
	stdout, err := command.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := command.Start(); err != nil {
		return nil, fmt.Errorf("start ffmpeg: %w", err)
	}
	frame := make([]byte, width*height)
	reader := bufio.NewReaderSize(stdout, 1<<20)
	var frames []barEdges
	for {
		if _, readErr := io.ReadFull(reader, frame); readErr != nil {
			break
		}
		if edges, ok := measureBars(frame, width, height); ok {
			frames = append(frames, edges)
		}
	}
	if err := command.Wait(); err != nil {
		return nil, errors.New("ffmpeg could not decode the sampled segments")
	}
	return frames, nil
}

type videoPlaylistSection struct {
	init     string
	segments []string
	// starts says where each of the segments begins, in seconds.
	starts []float64
}

// parseVideoPlaylistSections associates each media segment with its active initialization map.
func parseVideoPlaylistSections(source io.Reader) ([]videoPlaylistSection, error) {
	var sections []videoPlaylistSection
	var current videoPlaylistSection
	var at, length float64
	flush := func() {
		if len(current.segments) != 0 {
			sections = append(sections, current)
		}
	}
	scanner := bufio.NewScanner(source)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		switch {
		case strings.HasPrefix(line, "#EXT-X-MAP:"):
			_, rest, found := strings.Cut(line, `URI="`)
			name, _, closed := strings.Cut(rest, `"`)
			if !found || !closed || strings.ContainsAny(name, "/\\?#") || packageContentType(name) != "video/mp4" {
				return nil, errors.New("video playlist has an invalid init segment")
			}
			if name != current.init {
				flush()
				current = videoPlaylistSection{init: name}
			}
		case strings.HasPrefix(line, "#EXTINF:"):
			value, _, _ := strings.Cut(strings.TrimPrefix(line, "#EXTINF:"), ",")
			length, _ = strconv.ParseFloat(value, 64)
		case line == "" || strings.HasPrefix(line, "#"):
		default:
			if current.init == "" || strings.ContainsAny(line, "/\\?#") || packageContentType(line) != "video/iso.segment" {
				return nil, fmt.Errorf("unexpected package file %q in the video playlist", line)
			}
			current.segments = append(current.segments, line)
			current.starts = append(current.starts, at)
			at += length
		}
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	flush()
	if len(sections) == 0 {
		return nil, errors.New("video playlist lists no fragmented MP4 segments")
	}
	return sections, nil
}

// parseVideoPlaylist reads the single-map playlists produced by one muxer run.
func parseVideoPlaylist(source io.Reader) (string, []string, error) {
	sections, err := parseVideoPlaylistSections(source)
	if err != nil {
		return "", nil, err
	}
	if len(sections) != 1 {
		return "", nil, errors.New("video playlist has multiple initialization maps")
	}
	return sections[0].init, sections[0].segments, nil
}

// sampleSegments picks up to n segments spread evenly over the middle of the
// video, in order; a short video is sampled whole.
func sampleSegments(segments []string, n int) []string {
	middle := segments
	if skip := int(float64(len(segments)) * cropSkipShare); len(segments)-2*skip >= n {
		middle = segments[skip : len(segments)-skip]
	}
	if len(middle) <= n {
		return middle
	}
	picked := make([]string, 0, n)
	for i := range n {
		picked = append(picked, middle[i*len(middle)/n])
	}
	return picked
}

// chainReader reads package files one after another, opening each only when
// the one before it ends.
type chainReader struct {
	ctx     context.Context //nolint:containedctx // Bound to one detection.
	open    packageOpener
	names   []string
	current io.ReadCloser
}

func (r *chainReader) Read(p []byte) (int, error) {
	for {
		if r.current == nil {
			if len(r.names) == 0 {
				return 0, io.EOF
			}
			file, err := r.open(r.ctx, r.names[0])
			if err != nil {
				return 0, fmt.Errorf("open %s: %w", r.names[0], err)
			}
			r.current, r.names = file, r.names[1:]
		}
		n, err := r.current.Read(p)
		if errors.Is(err, io.EOF) {
			_ = r.current.Close()
			r.current = nil
			if n == 0 {
				continue
			}
			err = nil
		}
		return n, err
	}
}

func (r *chainReader) Close() error {
	r.names = nil
	if r.current == nil {
		return nil
	}
	err := r.current.Close()
	r.current = nil
	return err
}
