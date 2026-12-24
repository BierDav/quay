package api_test

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// A film uploaded in HEVC has its small rendition in H.264 until it is converted. Its master playlist comes from the
// package, where the codecs may be missing, until the database has the corrected one.
func TestStreamInOneVideoCodec(t *testing.T) {
	t.Parallel()
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg is needed for a film in two codecs")
	}
	ctx := t.Context()
	folder := t.TempDir()
	//nolint:gosec // Fixed synthetic fixture and test-owned path.
	command := exec.CommandContext(ctx, "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-t", "1",
		"-map", "0:v", "-map", "0:v", "-c:v:0", "libx265", "-tag:v:0", "hvc1", "-x265-params", "log-level=error", "-c:v:1", "libx264",
		"-f", "hls", "-hls_playlist_type", "vod", "-hls_segment_type", "fmp4", "-master_pl_name", "master.m3u8",
		"-var_stream_map", "v:0,name:main v:1,name:fallback", "-hls_fmp4_init_filename", "init-%v.mp4",
		"-hls_segment_filename", "segment-%v-%06d.m4s", "%v.m3u8")
	command.Dir = folder
	if output, err := command.CombinedOutput(); err != nil {
		t.Fatalf("make the film: %v: %s", err, output)
	}

	db := storetest.OpenTestStore(t)
	q := db.Queries()
	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "codec-fixture", Username: "codec-fixture"})
	if err != nil {
		t.Fatal(err)
	}
	credential := uuid.NewString()
	if _, err = q.CreateToken(ctx, sqlcgen.CreateTokenParams{
		ProfileID: profile.ID, Kind: model.TokenKindSession, Name: "fixture", Hash: auth.HashToken(credential),
	}); err != nil {
		t.Fatal(err)
	}
	movie, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 3, OriginalTitle: "Two codecs", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	video, err := q.InsertUpload(ctx, sqlcgen.InsertUploadParams{ID: uuid.New(), TitleID: movie.ID, FileName: "film.mkv", SizeBytes: 1})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = q.QueueCompletedUpload(ctx, video.ID); err != nil {
		t.Fatal(err)
	}
	attempt := uuid.New()
	if _, err = q.ClaimVideo(ctx, attempt); err != nil {
		t.Fatal(err)
	}
	prefix, seconds := "videos/"+video.ID.String()+"/"+attempt.String(), 1.0
	bucket := &memoryMediaBucket{objects: make(map[string][]byte)}
	files, err := os.ReadDir(folder)
	if err != nil {
		t.Fatal(err)
	}
	for _, file := range files {
		data, readErr := os.ReadFile(filepath.Join(folder, file.Name())) //nolint:gosec // Test-owned path.
		if readErr != nil {
			t.Fatal(readErr)
		}
		bucket.objects[prefix+"/"+file.Name()] = data
	}
	// As FFmpeg writes it for some films.
	unnamed := regexp.MustCompile(`,CODECS="[^"]*"`).ReplaceAllString(string(bucket.objects[prefix+"/master.m3u8"]), "")
	bucket.objects[prefix+"/master.m3u8"] = []byte(unnamed)
	if _, err = q.FinishPackagedVideo(ctx, sqlcgen.FinishPackagedVideoParams{
		ID: video.ID, PackagingID: &attempt, S3Prefix: &prefix, PackageBytes: 1, DurationSeconds: &seconds,
		Video: &model.VideoInfo{Codec: "hevc", Width: 320, Height: 180}, Audio: model.TrackList{}, Subtitles: model.TrackList{},
	}); err != nil {
		t.Fatal(err)
	}

	service := &media.Service{DB: db, Storage: bucket, Limit: 1 << 30, PublicURL: "https://quay.example.test", StreamKey: []byte(uuid.NewString())}
	handler, _ := api.New(api.Dependencies{Store: db, Auth: auth.NewTokenAuthenticator(db), Media: service})
	request := func(method, path string) string {
		t.Helper()
		req := httptest.NewRequestWithContext(ctx, method, path, nil)
		req.Header.Set("Authorization", "Bearer "+credential)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("%s returned %d: %s", method, rec.Code, rec.Body)
		}
		return rec.Body.String()
	}
	var response struct{ StreamURL string }
	if err = json.Unmarshal([]byte(request(http.MethodPost, "/v1/videos/"+video.ID.String()+"/playback")), &response); err != nil {
		t.Fatal(err)
	}
	stream, err := url.Parse(response.StreamURL)
	if err != nil {
		t.Fatal(err)
	}

	check := func(source, all string) {
		t.Helper()
		if got := request(http.MethodGet, stream.Path); got != all {
			t.Fatalf("the playlist does not come from the %s:\n%s", source, got)
		}
		for codec, want := range map[string][2]string{"hevc": {"main.m3u8", "fallback.m3u8"}, "h264": {"fallback.m3u8", "main.m3u8"}} {
			for _, more := range []string{"", "&surround=only"} {
				got := request(http.MethodGet, stream.Path+"?video="+codec+more)
				if !strings.Contains(got, "\n"+want[0]+"\n") || strings.Contains(got, want[1]) {
					t.Errorf("%s%s from the %s:\n%s", codec, more, source, got)
				}
			}
		}
	}
	check("package", unnamed)
	named := "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=320x180,CODECS=\"hvc1.1.6.L60.90\"\nmain.m3u8\n\n" +
		"#EXT-X-STREAM-INF:BANDWIDTH=200000,RESOLUTION=320x180,CODECS=\"avc1.64000d\"\nfallback.m3u8\n"
	if err = q.PublishMaster(ctx, sqlcgen.PublishMasterParams{VideoID: video.ID, PackagePrefix: prefix, MasterPlaylist: []byte(named)}); err != nil {
		t.Fatal(err)
	}
	check("database", named)
}
