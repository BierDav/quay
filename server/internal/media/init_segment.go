package media

import (
	"fmt"
	"io/fs"
	"math/bits"
	"os"
	"slices"
	"strings"

	"github.com/BierDav/quay/server/internal/model"
)

// initTracks is what the init segment of a rendition says about its tracks,
// which is all a player learns of them.
type initTracks struct {
	// codecs are their RFC 6381 names, for CODECS in a master playlist; none
	// when a track has a codec without one here.
	codecs []string
	// hdr is the kind of HDR the picture has, if any.
	hdr *string
	// complexity is the complexity index of Dolby Atmos in E-AC-3, or 0.
	complexity int
}

// readPlaylistInit reads the init segment of a package's playlist. Its error
// is fs.ErrNotExist while FFmpeg has not written both.
func readPlaylistInit(root *os.Root, stem string) (initTracks, error) {
	playlist, err := root.ReadFile(stem + ".m3u8")
	if err != nil {
		return initTracks{}, err
	}
	files, _ := playlistFiles(string(playlist))
	if len(files) == 0 {
		return initTracks{}, fmt.Errorf("%s has no init segment yet: %w", stem, fs.ErrNotExist)
	}
	init, err := root.ReadFile(files[0])
	if err != nil {
		return initTracks{}, err
	}
	return readInitTracks(init)
}

func readInitTracks(init []byte) (initTracks, error) {
	var tracks initTracks
	var transfer byte
	var dolbyVision bool
	unnamed := 0
	_, err := mapMP4Boxes(init, func(kind string, box []byte) ([]byte, error) {
		codec := ""
		switch kind {
		case "tkhd":
			unnamed++
		case "avcC":
			if len(box) < 4 {
				return nil, errFragmentTimeline
			}
			codec = fmt.Sprintf("avc1.%02x%02x%02x", box[1], box[2], box[3])
		case "hvcC":
			if len(box) < 13 {
				return nil, errFragmentTimeline
			}
			codec = hevcCodec(box)
		case "esds":
			codec = aacCodec(box)
		case "dac3":
			codec = "ac-3"
		case "dec3":
			codec = "ec-3"
			config, err := parseDEC3(box)
			if err != nil {
				return nil, err
			}
			tracks.complexity = config.complexity
		case "colr":
			if len(box) >= 8 && string(box[:4]) == "nclx" {
				transfer = box[7]
			}
		case "dvcC", "dvvC":
			dolbyVision = true
		}
		if codec != "" {
			unnamed--
			if !slices.Contains(tracks.codecs, codec) {
				tracks.codecs = append(tracks.codecs, codec)
			}
		}
		return box, nil
	})
	if err != nil {
		return initTracks{}, err
	}
	if unnamed > 0 {
		tracks.codecs = nil
	}
	// Transfer characteristics as numbered in ITU-T H.273.
	hdr := ""
	switch {
	case dolbyVision:
		hdr = model.HDRDolbyVision
	case transfer == 16:
		hdr = model.HDR10
	case transfer == 18:
		hdr = model.HDRHLG
	default:
		return tracks, nil
	}
	tracks.hdr = &hdr
	return tracks, nil
}

// aacCodec names an AAC track by its audio object type, which the esds box
// keeps in nested descriptors (ISO/IEC 14496-1, 7.2.6). FFmpeg writes a
// descriptor's length in four bytes.
func aacCodec(esds []byte) string {
	object := byte(2) // AAC-LC
	const config = 4 + (5 + 3) + (5 + 13) + 5
	if len(esds) > config && esds[config-5] == 5 {
		object = esds[config] >> 3
		if object == 31 && len(esds) > config+1 {
			// The escape value: the type follows in six more bits.
			object = 32 + (esds[config]&7)<<3 + esds[config+1]>>5
		}
	}
	return fmt.Sprintf("mp4a.40.%d", object)
}

// hevcCodec names an HEVC track by its configuration (ISO/IEC 14496-15, E.3).
func hevcCodec(config []byte) string {
	compatibility := uint32(config[2])<<24 | uint32(config[3])<<16 | uint32(config[4])<<8 | uint32(config[5])
	tier := "L"
	if config[1]&0x20 != 0 {
		tier = "H"
	}
	var b strings.Builder
	b.WriteString("hvc1.")
	if space := config[1] >> 6; space > 0 {
		b.WriteByte('A' + space - 1)
	}
	fmt.Fprintf(&b, "%d.%X.%s%d", config[1]&0x1f, bits.Reverse32(compatibility), tier, config[12])
	constraints := config[6:12]
	for len(constraints) > 0 && constraints[len(constraints)-1] == 0 {
		constraints = constraints[:len(constraints)-1]
	}
	for _, constraint := range constraints {
		fmt.Fprintf(&b, ".%X", constraint)
	}
	return b.String()
}
