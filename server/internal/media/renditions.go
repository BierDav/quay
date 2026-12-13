package media

import (
	"fmt"
	"math"
	"os"
	"regexp"
	"strconv"
	"strings"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

var languageTag = regexp.MustCompile("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

func trackLanguage(language string) string {
	if languageTag.MatchString(language) {
		return strings.ToLower(language)
	}
	return "und"
}

func setPackageMetadata(out *sqlcgen.FinishPackagedVideoParams, probe probeResult) []int {
	out.Audio, out.Subtitles = model.TrackList{}, model.TrackList{}
	if seconds, err := strconv.ParseFloat(probe.Format.Duration, 64); err == nil && seconds > 0 && !math.IsInf(seconds, 0) {
		out.DurationSeconds = &seconds
	}
	var subtitleIndexes []int
	defaultAudio := -1
	for _, stream := range probe.Streams {
		language := trackLanguage(stream.Tags.Language)
		switch {
		case stream.Type == "video" && stream.Disposition.AttachedPic == 0 && out.Video == nil:
			out.Video = &model.VideoInfo{Codec: stream.Codec, Width: stream.Width, Height: stream.Height}
		case stream.Type == "audio":
			if defaultAudio == -1 && stream.Disposition.Default != 0 {
				defaultAudio = len(out.Audio)
			}
			out.Audio = append(out.Audio, model.Track{Codec: stream.Codec, Language: language, Channels: &stream.Channels})
		case stream.Type == "subtitle" && out.DurationSeconds != nil && isTextSubtitle(stream.Codec):
			subtitleIndexes = append(subtitleIndexes, stream.Index)
			out.Subtitles = append(out.Subtitles, model.Track{
				Codec: "webvtt", Language: language, Forced: stream.Disposition.Forced != 0,
			})
		}
	}
	if len(out.Audio) > 0 {
		out.Audio[max(0, defaultAudio)].Default = true
	}
	return subtitleIndexes
}

func isTextSubtitle(codec string) bool {
	switch codec {
	case "subrip", "ass", "ssa", "mov_text", "webvtt", "text":
		return true
	default:
		return false
	}
}

func appendAudioCodecs(args []string, audio model.TrackList) []string {
	for i := range audio {
		track := &audio[i]
		stream := ":a:" + strconv.Itoa(i)
		if track.Codec == "aac" && track.Channels != nil && *track.Channels > 0 && *track.Channels <= 2 {
			args = append(args, "-c"+stream, "copy")
			continue
		}
		channels := 2
		if track.Channels != nil && *track.Channels == 1 {
			channels = 1
		}
		track.Codec, track.Channels = "aac", &channels
		args = append(args, "-c"+stream, "aac", "-ac"+stream, strconv.Itoa(channels), "-b"+stream, "160k")
	}
	return args
}

func appendPlaylists(args []string, audio model.TrackList, subtitles []int) []string {
	args = append(args, "-f", "hls", "-hls_playlist_type", "vod", "-hls_time", "6",
		"-hls_segment_type", "fmp4", "-master_pl_name", "master.m3u8")
	if len(audio) < 2 {
		args = append(args, "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", "segment-%06d.m4s", "main.m3u8")
	} else {
		var variants strings.Builder
		variants.WriteString("v:0,agroup:audio,name:main")
		for i, track := range audio {
			defaultFlag := "no"
			if track.Default {
				defaultFlag = "yes"
			}
			fmt.Fprintf(&variants, " a:%d,agroup:audio,name:audio-%d,language:%s,default:%s", i, i, track.Language, defaultFlag)
		}
		args = append(args, "-var_stream_map", variants.String(),
			"-hls_fmp4_init_filename", "init-%v.mp4", "-hls_segment_filename", "segment-%v-%06d.m4s", "%v.m3u8")
	}
	for i, index := range subtitles {
		args = append(args, "-map", fmt.Sprintf("0:%d", index), "-map_metadata", "-1", "-c:s", "webvtt", subtitleStem(i)+".vtt")
	}
	return args
}

func subtitleStem(i int) string {
	return fmt.Sprintf("subtitles-%d", i)
}

func addSubtitlePlaylists(dir string, out *sqlcgen.FinishPackagedVideoParams) error {
	if len(out.Subtitles) == 0 {
		return nil
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	master, err := root.ReadFile("master.m3u8")
	if err != nil {
		return err
	}
	duration := *out.DurationSeconds
	var renditions strings.Builder
	for i, track := range out.Subtitles {
		stem := subtitleStem(i)
		playlist := fmt.Sprintf("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:%.0f\n#EXT-X-PLAYLIST-TYPE:VOD\n"+
			"#EXTINF:%.3f,\n%s.vtt\n#EXT-X-ENDLIST\n", math.Ceil(duration), duration, stem)
		if writeErr := root.WriteFile(stem+".m3u8", []byte(playlist), 0o600); writeErr != nil {
			return writeErr
		}
		forced := "NO"
		if track.Forced {
			forced = "YES"
		}
		fmt.Fprintf(&renditions, "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subtitles\",NAME=\"Track %d\","+
			"LANGUAGE=\"%s\",AUTOSELECT=YES,DEFAULT=NO,FORCED=%s,URI=\"%s.m3u8\"\n", i+1, track.Language, forced, stem)
	}
	var updated strings.Builder
	declared := false
	for line := range strings.SplitSeq(string(master), "\n") {
		if strings.HasPrefix(line, "#EXT-X-STREAM-INF:") {
			if !declared {
				updated.WriteString(renditions.String())
				declared = true
			}
			line += ",SUBTITLES=\"subtitles\""
		}
		if line != "" {
			updated.WriteString(line + "\n")
		}
	}
	return root.WriteFile("master.m3u8", []byte(updated.String()), 0o600)
}
