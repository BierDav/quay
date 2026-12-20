package media

import (
	"errors"
	"testing"
)

func TestFragmentTimelineWithMissingAACPacketDuration(t *testing.T) {
	t.Parallel()
	const probe = `{"streams":[{"index":0,"id":"0x1"}],"packets":[
		{"stream_index":0,"dts":0},
		{"stream_index":0,"dts":1024,"duration":1024},
		{"stream_index":0,"dts":2048,"duration":1024}
	]}`
	ranges, err := parseFragmentTrackRanges([]byte(probe))
	want := fragmentTrackRange{First: 0, End: 3072}
	if err != nil || len(ranges) != 1 || ranges[1] != want {
		t.Fatalf("track ranges = %v, %v, want %v", ranges, err, want)
	}

	const missingEnd = `{"streams":[{"index":0,"id":"0x1"}],"packets":[
		{"stream_index":0,"dts":0,"duration":1024},
		{"stream_index":0,"dts":1024}
	]}`
	if _, parseErr := parseFragmentTrackRanges([]byte(missingEnd)); !errors.Is(parseErr, errFragmentTimeline) {
		t.Fatalf("unknown final packet duration returned %v", parseErr)
	}
}
