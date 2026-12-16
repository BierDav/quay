package media

import (
	"context"
	"errors"
	"log/slog"
	"math"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

// progressWrite is one stored stage and fraction; fraction -1 stands for unknown.
type progressWrite struct {
	stage    string
	fraction float64
}

type progressRecorder struct {
	mu     sync.Mutex
	writes []progressWrite
	err    error
}

func (r *progressRecorder) save(_ context.Context, stage string, fraction *float64) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	write := progressWrite{stage: stage, fraction: -1}
	if fraction != nil {
		write.fraction = *fraction
	}
	r.writes = append(r.writes, write)
	return r.err
}

func (r *progressRecorder) recorded() []progressWrite {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]progressWrite(nil), r.writes...)
}

// fakeClock is a time source tests move by hand.
type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

func TestPackagingProgressThrottlesUpdates(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	var recorder progressRecorder
	clock := &fakeClock{now: time.Unix(1_700_000_000, 0)}
	progress := newPackagingProgress(recorder.save, slog.New(slog.DiscardHandler))
	progress.now = clock.Now

	progress.Update(ctx, 0.5) // No stage yet: nothing to report on.
	progress.Stage(ctx, stageProbing, false)
	progress.Stage(ctx, stageEncoding, true) // Stage changes are stored right away.
	progress.Update(ctx, 0.3)                // Within 2 s of the last write.
	clock.Advance(progressInterval)
	progress.Update(ctx, 0.3)
	clock.Advance(time.Second)
	progress.Update(ctx, 0.9) // Only a second later.
	clock.Advance(progressInterval)
	progress.Update(ctx, 0.305) // Less than 1 % on.
	progress.Update(ctx, 0.9)
	clock.Advance(10 * time.Second)
	progress.Update(ctx, 7) // Clamped to done.
	progress.Stage(ctx, stagePublishing, true)

	want := []progressWrite{
		{stageProbing, -1},
		{stageEncoding, 0},
		{stageEncoding, 0.3},
		{stageEncoding, 0.9},
		{stageEncoding, 1},
		{stagePublishing, 0},
	}
	if got := recorder.recorded(); !reflect.DeepEqual(got, want) {
		t.Fatalf("stored progress %v, want %v", got, want)
	}
}

func TestPackagingProgressToleratesFailuresAndNil(t *testing.T) {
	t.Parallel()
	var none *packagingProgress
	none.Stage(t.Context(), stageProbing, false)
	none.Update(t.Context(), 0.5)

	recorder := progressRecorder{err: errors.New("database is away")}
	progress := newPackagingProgress(recorder.save, slog.New(slog.DiscardHandler))
	progress.Stage(t.Context(), stagePackaging, true)
	if got := recorder.recorded(); len(got) != 1 {
		t.Fatalf("stored progress %v, want one attempt", got)
	}

	canceled, cancel := context.WithCancel(t.Context())
	cancel()
	progress.Stage(canceled, stagePublishing, true)
	if got := recorder.recorded(); len(got) != 1 {
		t.Fatalf("stored progress after the job ended: %v", got)
	}
}

func TestReadFFmpegProgress(t *testing.T) {
	t.Parallel()
	report := strings.Join([]string{
		"frame=0", "out_time_us=N/A", "out_time=N/A", "progress=continue",
		"frame=250", "out_time_us=10000000", "out_time_ms=10000000", "progress=continue",
		"out_time_us=-3", "out_time_us=36000000", "progress=end",
	}, "\n")
	var positions []float64
	readFFmpegProgress(strings.NewReader(report), func(seconds float64) { positions = append(positions, seconds) })
	if want := []float64{10, 36, math.Inf(1)}; !reflect.DeepEqual(positions, want) {
		t.Fatalf("positions %v, want %v", positions, want)
	}
}
