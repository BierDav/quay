package media

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"testing"
)

func TestFragmentTimelineWithMissingAACPacketDuration(t *testing.T) {
	t.Parallel()
	const probe = `{"streams":[{"index":0,"id":"0x1"}],"packets":[
		{"stream_index":0,"pts":0,"dts":0},
		{"stream_index":0,"pts":1024,"dts":1024,"duration":1024},
		{"stream_index":0,"pts":2048,"dts":2048,"duration":1024}
	]}`
	ranges, err := parseFragmentTrackRanges([]byte(probe))
	want := fragmentTrackRange{First: 0, End: 3072, Packets: 3}
	if err != nil || len(ranges) != 1 || ranges[1] != want {
		t.Fatalf("track ranges = %v, %v, want %v", ranges, err, want)
	}

	const missingEnd = `{"streams":[{"index":0,"id":"0x1"}],"packets":[
		{"stream_index":0,"pts":0,"dts":0,"duration":1024},
		{"stream_index":0,"pts":1024,"dts":1024}
	]}`
	if _, parseErr := parseFragmentTrackRanges([]byte(missingEnd)); !errors.Is(parseErr, errFragmentTimeline) {
		t.Fatalf("unknown final packet duration returned %v", parseErr)
	}

	const cropped = `{"streams":[{"index":0,"id":"0x1"}],"packets":[
		{"stream_index":0,"pts":2002,"dts":0},
		{"stream_index":0,"pts":4004,"dts":1008},
		{"stream_index":0,"pts":3003,"dts":2009}
	]}`
	want = fragmentTrackRange{First: 0, End: 3010, Shown: 2002, Packets: 3}
	if ranges, err = parseFragmentTrackRanges([]byte(cropped)); err != nil || ranges[1] != want {
		t.Fatalf("track ranges without a duration = %v, %v, want %v", ranges, err, want)
	}
}

func TestFragmentInitCompatibility(t *testing.T) {
	t.Parallel()
	box := testFragmentBox
	identity := func(edit, defaults byte, codec, timeBase string) string {
		t.Helper()
		track := box("trak", box("edts", []byte{edit}))
		init := box("moov", append(track, box("mvex", box("trex", []byte{defaults}))...))
		stream, err := json.Marshal(map[string]string{"extradata_hash": codec, "time_base": timeBase, "id": "0x1"})
		if err != nil {
			t.Fatal(err)
		}
		id, err := fragmentInitID(init, []json.RawMessage{stream})
		if err != nil {
			t.Fatal(err)
		}
		return id
	}
	base := identity(1, 1, "aac-a", "1/48000")
	if base == "" || base != identity(2, 1, "aac-a", "1/48000") {
		t.Fatal("an edit list changed decoder compatibility")
	}
	for _, different := range []string{identity(1, 2, "aac-a", "1/48000"), identity(1, 1, "aac-b", "1/48000"), identity(1, 1, "aac-a", "1/44100")} {
		if different == base {
			t.Fatal("incompatible initialization reused")
		}
	}
	if identity(1, 1, "", "1/48000") != "" {
		t.Fatal("missing decoder configuration allowed reuse")
	}
}

func testFragmentBox(kind string, data []byte) []byte {
	header := make([]byte, 8)
	binary.BigEndian.PutUint32(header, 8+uint32(len(data))) //nolint:gosec // Tiny fixed test boxes.
	copy(header[4:], kind)
	return append(header, data...)
}

func TestFragmentSequence(t *testing.T) {
	t.Parallel()
	box := testFragmentBox
	header := box("mfhd", make([]byte, 8))
	fragment := box("moof", header)
	data := append(append([]byte{}, fragment...), fragment...)
	seq := uint32(4)
	if err := shiftSegmentTimeline(data, nil, &seq); err != nil || seq != 6 || binary.BigEndian.Uint32(data[20:]) != 5 || binary.BigEndian.Uint32(data[44:]) != 6 {
		t.Fatalf("multi-fragment sequence %d, %v, %x", seq, err, data)
	}
	for _, invalid := range [][]byte{nil, box("moof", nil), box("moof", box("mfhd", make([]byte, 7))), box("moof", append(header, header...)), box("moof", box("mfhd", []byte{1, 0, 0, 0, 0, 0, 0, 1}))} {
		if err := shiftSegmentTimeline(invalid, nil, &seq); !errors.Is(err, errFragmentTimeline) || seq != 6 {
			t.Fatalf("invalid fragment %x advanced to %d, %v", invalid, seq, err)
		}
	}
	seq = ^uint32(0) - 1
	if err := shiftSegmentTimeline(data, nil, &seq); !errors.Is(err, errFragmentTimeline) || seq != ^uint32(0)-1 {
		t.Fatalf("overflow advanced to %d, %v", seq, err)
	}
}
