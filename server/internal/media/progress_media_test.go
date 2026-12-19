package media

import (
	"log/slog"
	"testing"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// TestRemuxReportsFFmpegProgress packages a clip as the worker does and checks
// that the stage and ffmpeg's progress through it are recorded.
func TestRemuxReportsFFmpegProgress(t *testing.T) {
	t.Parallel()
	needTools(t)
	ctx := t.Context()
	source := synthesize(ctx, t, t.TempDir(), false)
	input := sourceInput(source, true)
	probe, err := probeSource(ctx, input)
	if err != nil {
		t.Fatal(err)
	}
	for _, test := range []struct {
		crop  *model.VideoCrop
		stage string
	}{
		{nil, stageEncoding}, // The original is copied, but the fallback is encoded.
		{&model.VideoCrop{Width: 640, Height: 272, Y: 44}, stageEncoding},
	} {
		var recorder progressRecorder
		clock := &fakeClock{now: time.Unix(1_700_000_000, 0)}
		progress := newPackagingProgress(recorder.save, slog.New(slog.DiscardHandler))
		// Every report is far enough from the last one to be stored.
		progress.now = func() time.Time {
			clock.Advance(progressInterval)
			return clock.Now()
		}
		var out sqlcgen.FinishPackagedVideoParams
		if err := remux(ctx, t.TempDir(), input, probe, &out, test.crop, progress, nil); err != nil {
			t.Fatal(err)
		}
		writes := recorder.recorded()
		if len(writes) < 2 || writes[0] != (progressWrite{test.stage, 0}) {
			t.Fatalf("%s: stored progress %v, want the stage at 0 and then ffmpeg's progress", test.stage, writes)
		}
		last := 0.0
		for _, write := range writes[1:] {
			if write.stage != test.stage || write.fraction < last || write.fraction > 1 {
				t.Fatalf("%s: stored progress %v does not move forward through the stage", test.stage, writes)
			}
			last = write.fraction
		}
		if last < 0.9 {
			t.Fatalf("%s: progress ended at %.2f, want the whole clip", test.stage, last)
		}
	}
}
