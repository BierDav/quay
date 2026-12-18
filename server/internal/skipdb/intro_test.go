package skipdb

import "testing"

func TestMatchUsesReleaseDuration(t *testing.T) {
	t.Parallel()
	source := segment{Start: 10_000, End: 30_000, Duration: 2_500_000}
	for _, test := range []struct {
		name      string
		length    float64
		start     float64
		end       float64
		available bool
	}{
		{"same duration", 2_501_000, 10_000, 30_000, true},
		{"added opening", 2_505_000, 15_000, 35_000, true},
		{"PAL release", 2_397_600, 9_590.4, 28_771.2, true},
		{"unrelated duration", 2_200_000, 0, 0, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			start, end, ok := match([]segment{source}, test.length)
			if abs(start-test.start) > 0.01 || abs(end-test.end) > 0.01 || ok != test.available {
				t.Fatalf("matched %v, %v, %v", start, end, ok)
			}
		})
	}
}

func TestMatchOutroRunsToTheEnd(t *testing.T) {
	t.Parallel()
	source := segment{Start: 2_400_000, End: 2_500_000, Duration: 2_500_000}
	for _, test := range []struct {
		name      string
		length    float64
		start     float64
		end       float64
		available bool
	}{
		{"same duration", 2_500_000, 2_400_000, 2_500_000, true},
		{"a second shorter", 2_499_000, 2_400_000, 2_499_000, true},
		{"added opening", 2_505_000, 2_405_000, 2_505_000, true},
		{"unrelated duration", 2_200_000, 0, 0, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			start, end, ok := matchOutro([]segment{source}, test.length)
			if abs(start-test.start) > 0.01 || abs(end-test.end) > 0.01 || ok != test.available {
				t.Fatalf("matched %v, %v, %v", start, end, ok)
			}
		})
	}
	// An intro may not run to the end: it would hide the end of the video.
	if _, _, ok := match([]segment{source}, 2_500_000); ok {
		t.Fatal("an intro ending with the video matched")
	}
}

func abs(n float64) float64 {
	return max(n, -n)
}
