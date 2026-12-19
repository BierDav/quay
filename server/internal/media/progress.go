package media

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"math"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
)

// The stages of a packaging job, as clients name them (video_processing.stage).
const (
	stageProbing    = "probing"
	stagePackaging  = "packaging"
	stageEncoding   = "encoding"
	stageAnalyzing  = "analyzing"
	stagePublishing = "publishing"
)

const (
	// progressInterval is the least time between two stored progress updates of one stage.
	progressInterval = 2 * time.Second
	// progressStep is the least change of the fraction worth storing.
	progressStep = 0.01
	// progressTimeout bounds one write, so a slow database never holds up packaging.
	progressTimeout = 5 * time.Second
)

// progressSink stores a job's stage and how far along it is: a fraction from 0
// to 1, or nil while that is unknown.
type progressSink func(ctx context.Context, stage string, fraction *float64) error

// packagingProgress records the stage of one packaging job and its progress,
// at most every progressInterval and only when it moved by progressStep, so
// clients see packaging move along without a write per ffmpeg report. A nil
// packagingProgress records nothing. Failed writes are logged and dropped:
// progress is never worth failing a package for.
type packagingProgress struct {
	save   progressSink
	logger *slog.Logger
	now    func() time.Time

	mu      sync.Mutex
	stage   string
	saved   float64
	savedAt time.Time
}

func newPackagingProgress(save progressSink, logger *slog.Logger) *packagingProgress {
	return &packagingProgress{save: save, logger: logger, now: time.Now}
}

type packagingUpdate struct {
	ID              uuid.UUID
	Attempt         uuid.UUID
	Stage           string
	Progress        *float64
	PlayableSeconds *float64
}

// recordPackaging publishes progress to API processes without updating a row.
func (s *Service) recordPackaging(id, attempt uuid.UUID) progressSink {
	return func(ctx context.Context, stage string, fraction *float64) error {
		return s.notifyPackaging(ctx, packagingUpdate{ID: id, Attempt: attempt, Stage: stage, Progress: fraction})
	}
}

func (s *Service) notifyPackaging(ctx context.Context, update packagingUpdate) error {
	payload, err := json.Marshal(update)
	if err != nil {
		return err
	}
	return s.DB.Queries().NotifyPackagingProgress(ctx, string(payload))
}

// Stage starts a stage, right away: at 0 when it reports progress, or with
// unknown progress when not.
func (p *packagingProgress) Stage(ctx context.Context, stage string, measured bool) {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.stage = stage
	var fraction *float64
	if measured {
		fraction = new(float64)
	}
	p.write(ctx, fraction)
}

// Update reports how far the current stage is, from 0 to 1.
func (p *packagingProgress) Update(ctx context.Context, fraction float64) {
	if p == nil {
		return
	}
	fraction = min(max(fraction, 0), 1)
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.stage == "" || fraction-p.saved < progressStep || p.now().Sub(p.savedAt) < progressInterval {
		return
	}
	p.write(ctx, &fraction)
}

func (p *packagingProgress) write(ctx context.Context, fraction *float64) {
	p.saved, p.savedAt = 0, p.now()
	if fraction != nil {
		p.saved = *fraction
	}
	if ctx.Err() != nil {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, progressTimeout)
	defer cancel()
	if err := p.save(ctx, p.stage, fraction); err != nil && ctx.Err() == nil {
		p.logger.Warn("could not record packaging progress", "stage", p.stage, "error", err)
	}
}

// readFFmpegProgress reads ffmpeg's `-progress` reports from r and passes
// each position, in seconds, to report until r ends; once ffmpeg reports its
// end, +Inf, as the position may lag behind: newer ffmpeg reports the position
// of the stream furthest behind, such as subtitles whose last cue came early.
func readFFmpegProgress(r io.Reader, report func(float64)) {
	scanner := bufio.NewScanner(r)
	for scanner.Scan() {
		if scanner.Text() == "progress=end" {
			report(math.Inf(1))
			continue
		}
		// out_time_us is the position in microseconds; "N/A" before the first frame.
		value, ok := strings.CutPrefix(scanner.Text(), "out_time_us=")
		if !ok {
			continue
		}
		micros, err := strconv.ParseInt(value, 10, 64)
		if err != nil || micros < 0 {
			continue
		}
		report(float64(micros) / 1e6)
	}
	// Keep ffmpeg from blocking on a full pipe should a report not scan.
	_, _ = io.Copy(io.Discard, r)
}
