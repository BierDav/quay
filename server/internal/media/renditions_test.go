package media

import (
	"strings"
	"testing"
)

func TestFailoverMasterListsTheSmallerRenditionAgain(t *testing.T) {
	t.Parallel()
	const master = `#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",URI="subtitles-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=16202311,RESOLUTION=1920x1080,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
`
	const want = `#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio_retry",NAME="audio_1",DEFAULT=YES,LANGUAGE="de",URI="audio-0.m3u8?retry=1"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio_retry",NAME="audio_2",DEFAULT=NO,LANGUAGE="en",URI="audio-1.m3u8?retry=1"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subtitles",NAME="Track 1",URI="subtitles-0.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio",SUBTITLES="subtitles"
fallback.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2425902,RESOLUTION=1280x720,AUDIO="group_audio_retry",SUBTITLES="subtitles"
fallback.m3u8?retry=1
#EXT-X-STREAM-INF:BANDWIDTH=16202311,RESOLUTION=1920x1080,AUDIO="group_audio",SUBTITLES="subtitles"
main.m3u8
`
	for name, c := range map[string]struct{ master, want string }{
		"audio of its own":   {master, want},
		"sound in the video": {"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nfallback.m3u8?retry=1\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n"},
		"one rendition":      {"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9\nmain.m3u8\n"},
	} {
		got, err := MasterFor(strings.NewReader(c.master), StereoSound, true)
		if err != nil || string(got) != c.want {
			t.Errorf("%s: %v\n%s", name, err, got)
		}
	}
}
