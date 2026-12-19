package media

import (
	"encoding/binary"
	"errors"
)

// maxFragmentInitBytes bounds the initialization data retained for retries.
const maxFragmentInitBytes = 8 << 20

var errFragmentInput = errors.New("expected a fragmented MP4 initialization segment or complete media fragments")

// splitFragmentInput identifies complete top-level boxes in a bounded tus body.
// A checkpoint may cover an initialization segment or one or more complete
// moof/mdat pairs. Size-zero boxes are ambiguous at a retry boundary.
func splitFragmentInput(body []byte, initialization bool) (int, error) {
	if initialization && len(body) > maxFragmentInitBytes {
		return 0, errFragmentInput
	}
	count := 0
	for len(body) != 0 {
		kind, rest, err := nextFragmentBox(body)
		if err != nil {
			return 0, err
		}
		first, second := "moof", "mdat"
		if initialization {
			first, second = "ftyp", "moov"
		}
		expected := first
		if count%2 != 0 {
			expected = second
		}
		if kind != expected {
			return 0, errFragmentInput
		}
		count++
		body = rest
	}
	if count == 0 || count%2 != 0 || (initialization && count != 2) {
		return 0, errFragmentInput
	}
	return count / 2, nil
}

func nextFragmentBox(data []byte) (string, []byte, error) {
	if len(data) < 8 {
		return "", nil, errFragmentInput
	}
	size := uint64(binary.BigEndian.Uint32(data[:4]))
	header := uint64(8)
	if size == 1 {
		header = 16
		if len(data) < int(header) {
			return "", nil, errFragmentInput
		}
		size = binary.BigEndian.Uint64(data[8:16])
	}
	if size <= header || size > uint64(len(data)) {
		return "", nil, errFragmentInput
	}
	return string(data[4:8]), data[size:], nil
}
