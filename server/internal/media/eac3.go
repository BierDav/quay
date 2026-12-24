package media

import (
	"encoding/binary"
	"errors"
)

var errEAC3 = errors.New("invalid E-AC-3 data")

// atmosComplexity returns the complexity index of the Dolby Atmos in E-AC-3
// frames (the first ones of a track), or 0 when they carry none. Atmos in
// E-AC-3 (Joint Object Coding) sits beside an ordinary 5.1 track, and says so
// in the additional information at the end of a frame's header (ETSI TS 103
// 420, 8.3).
func atmosComplexity(frames []byte) int {
	// A track of 7.1 channels splits each moment over two frames; a few frames see them all.
	for range 8 {
		size, complexity, err := parseEAC3Frame(frames)
		if err != nil || complexity > 0 {
			return complexity
		}
		if size >= len(frames) {
			break
		}
		frames = frames[size:]
	}
	return 0
}

// parseEAC3Frame reads the header of one frame (ETSI TS 102 366, annex E.1.2:
// syncinfo and bsi) up to its additional information.
func parseEAC3Frame(frame []byte) (size, complexity int, err error) {
	bits := bitReader{data: frame}
	if bits.read(16) != 0x0b77 {
		return 0, 0, errEAC3
	}
	streamType := bits.read(2)
	bits.skip(3) // substreamid
	size = (bits.read(11) + 1) * 2
	blocks := 6
	sampleRate := bits.read(2)
	if sampleRate == 3 {
		bits.skip(2) // fscod2
	} else {
		blocks = [4]int{1, 2, 3, 6}[bits.read(2)]
	}
	mode := bits.read(3)
	lfe := bits.read(1) == 1
	// Up to 10 the frame is AC-3, with another header.
	if version := bits.read(5); version <= 10 || version > 16 {
		return 0, 0, errEAC3
	}
	dualMono := mode == 0
	programs := 1
	if dualMono {
		programs = 2
	}
	for range programs {
		bits.skip(5) // dialnorm
		bits.skipIf(8)
	}
	if streamType == 1 {
		bits.skipIf(16) // chanmap
	}
	if bits.read(1) == 1 {
		skipEAC3Mixing(&bits, streamType, mode, lfe, blocks)
	}
	if bits.read(1) == 1 { // infomdate
		bits.skip(3 + 1 + 1) // bsmod, copyrightb, origbs
		if mode == 2 {
			bits.skip(2 + 2) // dsurmod, dheadphonmod
		}
		if mode >= 6 {
			bits.skip(2) // dsurexmod
		}
		for range programs {
			bits.skipIf(5 + 2 + 1) // mixlevel, roomtyp, adconvtyp
		}
		if sampleRate < 3 {
			bits.skip(1) // sourcefscod
		}
	}
	if streamType == 0 && blocks != 6 {
		bits.skip(1) // convsync
	}
	if streamType == 2 && (blocks == 6 || bits.read(1) == 1) {
		bits.skip(6) // frmsizecod
	}
	if bits.read(1) == 1 && bits.read(6) >= 1 { // addbsie, addbsil: one byte less than there are
		bits.skip(7)
		if bits.read(1) == 1 { // flag_ec3_extension_type_a
			complexity = bits.read(8)
		}
	}
	if bits.overrun {
		return 0, 0, errEAC3
	}
	return size, complexity, nil
}

// skipEAC3Mixing skips the mixing metadata of a frame's header.
func skipEAC3Mixing(bits *bitReader, streamType, mode int, lfe bool, blocks int) {
	if mode > 2 {
		bits.skip(2) // dmixmod
		if mode&1 == 1 {
			bits.skip(3 + 3) // ltrtcmixlev, lorocmixlev
		}
	}
	if mode&4 != 0 {
		bits.skip(3 + 3) // ltrtsurmixlev, lorosurmixlev
	}
	if lfe {
		bits.skipIf(5) // lfemixlevcod
	}
	if streamType != 0 {
		return
	}
	bits.skipIf(6) // pgmscl
	if mode == 0 {
		bits.skipIf(6) // pgmscl2
	}
	bits.skipIf(6) // extpgmscl
	switch bits.read(2) {
	case 1:
		bits.skip(5)
	case 2:
		bits.skip(12)
	case 3:
		bits.skip((bits.read(5) + 2) * 8)
	}
	if mode < 2 {
		bits.skipIf(8 + 6) // panmean, paninfo
		if mode == 0 {
			bits.skipIf(8 + 6)
		}
	}
	if bits.read(1) == 1 { // frmmixcfginfoe
		if blocks == 1 {
			bits.skip(5)
		} else {
			for range blocks {
				bits.skipIf(5)
			}
		}
	}
}

// bitReader reads big-endian bit fields. Past the end it returns zeros and
// records that it did.
type bitReader struct {
	data    []byte
	at      int
	overrun bool
}

func (r *bitReader) read(n int) int {
	value := 0
	for range n {
		value <<= 1
		if r.at>>3 >= len(r.data) {
			r.overrun = true
			continue
		}
		value |= int(r.data[r.at>>3]>>(7-r.at&7)) & 1
		r.at++
	}
	return value
}

func (r *bitReader) skip(n int) { r.read(n) }

// skipIf skips a field of n bits that is there only when the bit before it is set.
func (r *bitReader) skipIf(n int) {
	if r.read(1) == 1 {
		r.skip(n)
	}
}

// dec3 is what the box describing an E-AC-3 track says (ETSI TS 102 366, F.6).
type dec3 struct {
	// substreams is the box without the Atmos extension after them.
	substreams []byte
	complexity int
}

func parseDEC3(box []byte) (dec3, error) {
	if len(box) < 5 {
		return dec3{}, errEAC3
	}
	end := 2
	for range int(box[1]&7) + 1 {
		if len(box) < end+3 {
			return dec3{}, errEAC3
		}
		if box[end+2]>>1&15 > 0 { // num_dep_sub: their channels follow
			end++
		}
		end += 3
	}
	if len(box) < end {
		return dec3{}, errEAC3
	}
	parsed := dec3{substreams: box[:end:end]}
	if len(box) >= end+2 && box[end]&1 == 1 {
		parsed.complexity = int(box[end+1])
	}
	return parsed, nil
}

// signalAtmos adds the Atmos extension to the E-AC-3 track in an init
// segment, which FFmpeg only writes from version 7 on. Without it, players
// take the track for plain 5.1.
func signalAtmos(init []byte, complexity int) ([]byte, error) {
	return mapMP4Boxes(init, func(kind string, payload []byte) ([]byte, error) {
		if kind != "dec3" {
			return payload, nil
		}
		config, err := parseDEC3(payload)
		if err != nil {
			return nil, err
		}
		return append(config.substreams, 1, byte(complexity)), nil //nolint:gosec // An 8-bit field.
	})
}

// mp4Containers are the boxes on the way to a track's decoder configuration,
// with the bytes before the boxes in them.
var mp4Containers = map[string]int{
	"moov": 0, "trak": 0, "mdia": 0, "minf": 0, "stbl": 0, "stsd": 8,
	"avc1": 78, "hvc1": 78, "hev1": 78, "dvh1": 78, "mp4a": 28, "ac-3": 28, "ec-3": 28,
}

// mapMP4Boxes rebuilds an init segment with the payload of each box in
// mp4Containers replaced by what visit returns for it.
func mapMP4Boxes(data []byte, visit func(kind string, payload []byte) ([]byte, error)) ([]byte, error) {
	var out []byte
	err := walkMP4Boxes(data, func(kind string, payload []byte) error {
		var err error
		if fields, ok := mp4Containers[kind]; ok {
			if len(payload) < fields {
				return errFragmentTimeline
			}
			var children []byte
			if children, err = mapMP4Boxes(payload[fields:], visit); err == nil {
				payload = append(payload[:fields:fields], children...)
			}
		} else {
			payload, err = visit(kind, payload)
		}
		if err != nil {
			return err
		}
		out = binary.BigEndian.AppendUint32(out, uint32(len(payload)+8)) //nolint:gosec // An init segment is a few kilobytes.
		out = append(append(out, kind...), payload...)
		return nil
	})
	return out, err
}
