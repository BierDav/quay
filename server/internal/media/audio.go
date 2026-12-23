package media

import (
	"errors"
	"fmt"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"

	"github.com/BierDav/quay/server/internal/model"
)

// The groups of a package's audio renditions. Every track is in the stereo
// one, which every device plays. Tracks with more channels also have a
// surround rendition.
const (
	stereoGroup   = "stereo"
	surroundGroup = "surround"
)

// The groups' names in a master playlist. The first is what FFmpeg calls its own.
const (
	stereoGroupID   = "group_audio"
	surroundGroupID = "group_surround"
)

// surroundBitrate is what surround sound is encoded with: what streaming
// services use for 5.1 in E-AC-3 at its best, or twice that.
const surroundBitrate = 640_000

// audioRendition is one audio playlist of a package.
type audioRendition struct {
	// Source is the track it comes from, counted among the source's audio tracks.
	Source int
	// Copy says that the source's sound is kept as it is.
	Copy bool
	// Bitrate is what a surround rendition takes, as far as known before it is made.
	Bitrate int64
	Track   model.Track
	// samples is how many an encoded rendition gets, or 0 for all there are.
	samples int64
}

// stem names the rendition's playlist, segments and init segment.
func (r audioRendition) stem() string {
	kind := "audio"
	if r.surround() {
		kind = r.Track.Codec
	}
	return kind + "-" + strconv.Itoa(r.Source)
}

func (r audioRendition) surround() bool {
	return r.Track.Group != nil && *r.Track.Group == surroundGroup
}

// audioPlan lists a package's audio renditions: stereo for every track of
// the source, then surround for the tracks that have it.
type audioPlan []audioRendition

// planAudio decides what becomes of the source's audio tracks.
func planAudio(probe probeResult, surround bool) audioPlan {
	var streams []probeStream
	for _, stream := range probe.Streams {
		if stream.Type == "audio" {
			streams = append(streams, stream)
		}
	}
	defaultTrack := max(0, slices.IndexFunc(streams, func(s probeStream) bool { return s.Disposition.Default != 0 }))
	var stereo, multichannel audioPlan
	for source, stream := range streams {
		track := func(group, codec string, channels int) model.Track {
			return model.Track{
				Language: trackLanguage(stream.Tags.Language), Group: &group, Codec: codec,
				Channels: &channels, Default: source == defaultTrack,
			}
		}
		channels := 2
		if stream.Channels == 1 {
			channels = 1
		}
		stereo = append(stereo, audioRendition{
			Source: source, Copy: stream.Codec == "aac" && stream.Channels > 0 && stream.Channels <= 2,
			Track: track(stereoGroup, "aac", channels),
		})
		if !surround || stream.Channels <= 2 {
			continue
		}
		rendition := audioRendition{Source: source, Bitrate: surroundBitrate, Track: track(surroundGroup, "eac3", min(stream.Channels, 6))}
		if stream.Codec == "ac3" || stream.Codec == "eac3" {
			rendition.Copy = true
			rendition.Track = track(surroundGroup, stream.Codec, stream.Channels)
			if bitrate, err := strconv.ParseInt(stream.BitRate, 10, 64); err == nil && bitrate > 0 {
				rendition.Bitrate = bitrate
			}
		}
		multichannel = append(multichannel, rendition)
	}
	return append(stereo, multichannel...)
}

func (p audioPlan) tracks() model.TrackList {
	tracks := make(model.TrackList, 0, len(p))
	for _, rendition := range p {
		tracks = append(tracks, rendition.Track)
	}
	return tracks
}

func (p audioPlan) hasSurround() bool { return slices.ContainsFunc(p, audioRendition.surround) }

// surroundOf returns the surround rendition of a source track.
func (p audioPlan) surroundOf(source int) (audioRendition, bool) {
	i := slices.IndexFunc(p, func(r audioRendition) bool { return r.surround() && r.Source == source })
	if i < 0 {
		return audioRendition{}, false
	}
	return p[i], true
}

// appendAudioCodecs maps and encodes the plan's renditions, in its order.
func appendAudioCodecs(args []string, plan audioPlan) []string {
	for i, rendition := range plan {
		stream := ":a:" + strconv.Itoa(i)
		args = append(args, "-map", "0:a:"+strconv.Itoa(rendition.Source))
		if rendition.samples > 0 {
			args = append(args, "-filter"+stream, fmt.Sprintf("aresample=%d,atrim=end_sample=%d,apad=whole_len=%d",
				encodedAudioRate, rendition.samples, rendition.samples))
		}
		switch {
		case rendition.Copy:
			args = append(args, "-c"+stream, "copy")
		case rendition.surround():
			// HLS players take neither DTS nor TrueHD. FFmpeg's encoder stops at 5.1.
			args = append(args, "-c"+stream, "eac3", "-ar"+stream, strconv.Itoa(encodedAudioRate), "-b"+stream, strconv.Itoa(surroundBitrate))
			if *rendition.Track.Channels == 6 {
				args = append(args, "-ac"+stream, "6")
			}
		default:
			args = append(args, "-c"+stream, "aac", "-ac"+stream, strconv.Itoa(*rendition.Track.Channels), "-b"+stream, "160k")
		}
	}
	return args
}

// finishAudio completes what the packaged surround renditions say about
// themselves (see signalAtmos) and records it in the plan.
func finishAudio(root *os.Root, plan audioPlan) error {
	for i := range plan {
		rendition := &plan[i]
		if !rendition.surround() || rendition.Track.Codec != "eac3" {
			continue
		}
		playlist, err := root.ReadFile(rendition.stem() + ".m3u8")
		if err != nil {
			return err
		}
		complexity, err := completeAtmos(root, string(playlist))
		if err != nil {
			return fmt.Errorf("%s: %w", rendition.stem(), err)
		}
		if complexity > 0 {
			rendition.Track.Atmos = true
		}
	}
	return nil
}

// completeAtmos looks for Dolby Atmos in the first segment of an E-AC-3
// playlist and makes its init segment say so. It returns the complexity index.
func completeAtmos(root *os.Root, playlist string) (int, error) {
	files, _ := playlistFiles(playlist)
	if len(files) < 2 {
		return 0, errors.New("the playlist has no segments")
	}
	init, err := root.ReadFile(files[0])
	if err != nil {
		return 0, err
	}
	tracks, err := readInitTracks(init)
	if err != nil || tracks.complexity > 0 {
		return tracks.complexity, err
	}
	segment, err := root.ReadFile(files[1])
	if err != nil {
		return 0, err
	}
	complexity := 0
	err = walkMP4Boxes(segment, func(kind string, payload []byte) error {
		if kind == "mdat" && complexity == 0 {
			complexity = atmosComplexity(payload)
		}
		return nil
	})
	if err != nil || complexity == 0 {
		return 0, err
	}
	if init, err = signalAtmos(init, complexity); err != nil {
		return 0, err
	}
	return complexity, root.WriteFile(files[0], init, 0o600)
}

// masterVariant is a video playlist of a package.
type masterVariant struct {
	stem  string
	video *model.VideoInfo
	// bandwidth is what it takes with the sound of a group.
	bandwidth func(group string) int64
}

// surroundMaster writes the master playlist of a package with surround sound:
// every video playlist with either audio group. In the surround group, tracks
// that have none take their stereo rendition, so both offer every language
// under the same name. root holds the playlists and init segments so far.
//
// masterWith serves it to players that did not ask for surround sound.
func surroundMaster(root *os.Root, plan audioPlan, variants []masterVariant) ([]byte, error) {
	inits := make(map[string]initTracks)
	read := func(stem string) (initTracks, error) {
		if tracks, ok := inits[stem]; ok {
			return tracks, nil
		}
		tracks, err := readPlaylistInit(root, stem)
		inits[stem] = tracks
		return tracks, err
	}
	var master strings.Builder
	master.WriteString("#EXTM3U\n#EXT-X-VERSION:7\n")
	codecs := map[string][]string{}
	for _, group := range []string{stereoGroup, surroundGroup} {
		id := stereoGroupID
		if group == surroundGroup {
			id = surroundGroupID
		}
		for _, rendition := range plan {
			if rendition.surround() {
				continue
			}
			if surround, ok := plan.surroundOf(rendition.Source); ok && group == surroundGroup {
				rendition = surround
			}
			tracks, err := read(rendition.stem())
			if err != nil {
				return nil, err
			}
			for _, codec := range tracks.codecs {
				if !slices.Contains(codecs[group], codec) {
					codecs[group] = append(codecs[group], codec)
				}
			}
			channels := strconv.Itoa(*rendition.Track.Channels)
			if tracks.complexity > 0 {
				channels = strconv.Itoa(tracks.complexity) + "/JOC"
			}
			isDefault := "NO"
			if rendition.Track.Default {
				isDefault = "YES"
			}
			fmt.Fprintf(&master, `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="%s",NAME="audio_%d",DEFAULT=%s,LANGUAGE="%s",CHANNELS="%s",URI="%s.m3u8"`+"\n",
				id, rendition.Source+1, isDefault, rendition.Track.Language, channels, rendition.stem())
		}
		// Surround codecs sort before mp4a: some players judge a variant by its first audio codec.
		slices.Sort(codecs[group])
	}
	for _, variant := range variants {
		tracks, err := read(variant.stem)
		if err != nil {
			return nil, err
		}
		for _, group := range []string{stereoGroup, surroundGroup} {
			id := stereoGroupID
			if group == surroundGroup {
				id = surroundGroupID
			}
			fmt.Fprintf(&master, "#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%dx%d,CODECS=\"%s\",AUDIO=\"%s\"\n%s.m3u8\n",
				variant.bandwidth(group), variant.video.Width, variant.video.Height,
				strings.Join(slices.Concat(tracks.codecs, codecs[group]), ","), id, variant.stem)
		}
	}
	return []byte(master.String()), nil
}

// finalSurroundMaster is surroundMaster of a finished package, with the
// bandwidths its files have.
func finalSurroundMaster(root *os.Root, plan audioPlan, video, fallback *model.VideoInfo) ([]byte, error) {
	peaks := map[string]int64{}
	for _, rendition := range plan {
		peak, err := peakSegmentBitrate(root, rendition.stem()+".m3u8")
		if err != nil {
			return nil, err
		}
		group := *rendition.Track.Group
		peaks[group] = max(peaks[group], peak)
		// Only the stereo tracks without a surround counterpart are in both groups.
		if _, ok := plan.surroundOf(rendition.Source); !ok {
			peaks[surroundGroup] = max(peaks[surroundGroup], peak)
		}
	}
	var variants []masterVariant
	add := func(stem string, info *model.VideoInfo) error {
		peak, err := peakSegmentBitrate(root, stem+".m3u8")
		variants = append(variants, masterVariant{stem: stem, video: info, bandwidth: func(group string) int64 { return peak + peaks[group] }})
		return err
	}
	if fallback != nil {
		if err := add("fallback", fallback); err != nil {
			return nil, err
		}
	}
	if err := add("main", video); err != nil {
		return nil, err
	}
	return surroundMaster(root, plan, variants)
}

// Sound is the sound a player asks a master playlist for.
type Sound string

const (
	// StereoSound leaves the surround sound out, as does any unknown value.
	// AVPlayer settles on one audio group when it opens a stream and keeps to it
	// on a weak connection, and apps from before surround sound would list its
	// tracks twice, so only a player that asks for it is told about it.
	StereoSound Sound = ""
	// SurroundSound lists both versions of each track.
	SurroundSound Sound = "true"
	// SurroundOnly leaves out the stereo version of the tracks that have
	// surround sound. hls.js picks the variants of one set of codecs when it
	// starts and prefers the one with fewer codecs, which is stereo.
	SurroundOnly Sound = "only"
	// AC3Sound is for a browser that decodes only AC-3: hls.js can play a
	// surround group only when every track in it is supported.
	AC3Sound Sound = "ac3"
	// EAC3Sound is the same for a browser that decodes only E-AC-3.
	EAC3Sound Sound = "eac3"
)

// masterWith drops the audio group from a master playlist that sound does not
// ask for, with the variants that play it. A package without surround sound has
// only one.
func masterWith(master []byte, sound Sound) []byte {
	unwanted := surroundGroupID
	switch sound {
	case SurroundSound:
		return master
	case SurroundOnly:
		unwanted = stereoGroupID
	case AC3Sound, EAC3Sound:
		other := "eac3"
		if sound == EAC3Sound {
			other = "ac3"
		}
		if !strings.Contains(string(master), `URI="`+other+"-") {
			unwanted = stereoGroupID
		}
	case StereoSound:
	}
	if !strings.Contains(string(master), `"`+surroundGroupID+`"`) {
		return master
	}
	var kept []string
	lines := strings.Split(string(master), "\n")
	for i := 0; i < len(lines); i++ {
		switch {
		case strings.HasPrefix(lines[i], "#EXT-X-MEDIA:") && strings.Contains(lines[i], `GROUP-ID="`+unwanted+`"`):
		case strings.HasPrefix(lines[i], "#EXT-X-STREAM-INF:") && strings.Contains(lines[i], `AUDIO="`+unwanted+`"`):
			i++ // and the URI after it
		default:
			kept = append(kept, lines[i])
		}
	}
	return []byte(strings.Join(kept, "\n"))
}

// sourceTracks returns a package's audio tracks without the second entry a
// track has for its surround rendition.
func sourceTracks(audio model.TrackList) model.TrackList {
	return slices.DeleteFunc(slices.Clone(audio), func(track model.Track) bool {
		return track.Group != nil && *track.Group == surroundGroup
	})
}

var audioPlaylistName = regexp.MustCompile(`^(audio|ac3|eac3)-([0-9]+)\.m3u8$`)

// bestRenditions picks, of a package's audio playlists, the one closest to the
// source for each track: its surround rendition when it has one.
func bestRenditions(playlists []string) []string {
	var best []string
	bySource := map[string]int{}
	for _, playlist := range playlists {
		match := audioPlaylistName.FindStringSubmatch(playlist)
		if match == nil {
			best = append(best, playlist)
			continue
		}
		if i, ok := bySource[match[2]]; !ok {
			bySource[match[2]] = len(best)
			best = append(best, playlist)
		} else if match[1] != "audio" {
			best[i] = playlist
		}
	}
	return best
}
