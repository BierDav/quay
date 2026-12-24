package api_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

type memoryMediaBucket struct {
	mu               sync.Mutex
	objects          map[string][]byte
	url              string
	beforePackagePut func(context.Context) error
}

func (*memoryMediaBucket) Complete(context.Context, string, string, int64, int64) error { return nil }

func (*memoryMediaBucket) Abort(context.Context, string, string) error { return nil }

func (b *memoryMediaBucket) PutPart(ctx context.Context, key, _ string, _ int, size int64, source io.Reader) error {
	return b.Put(ctx, key, source, size, "")
}

func (b *memoryMediaBucket) Put(ctx context.Context, key string, source io.Reader, size int64, _ string) error {
	if strings.HasPrefix(key, "videos/") && b.beforePackagePut != nil {
		if err := b.beforePackagePut(ctx); err != nil {
			return err
		}
	}
	data, err := io.ReadAll(source)
	if err != nil {
		return err
	}
	if int64(len(data)) != size {
		return io.ErrUnexpectedEOF
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.objects[key] = data
	return nil
}

func (b *memoryMediaBucket) OpenSource(_ context.Context, key string) (*url.URL, error) {
	return url.Parse(b.url + "/" + key)
}

type mediaObject struct{ *bytes.Reader }

func (mediaObject) Close() error { return nil }

func (b *memoryMediaBucket) Get(_ context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	data, ok := b.objects[key]
	if !ok {
		return nil, 0, time.Time{}, fs.ErrNotExist
	}
	return mediaObject{bytes.NewReader(data)}, int64(len(data)), time.Time{}, nil
}

func (b *memoryMediaBucket) List(_ context.Context, prefix string) (map[string]int64, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	objects := map[string]int64{}
	for key, data := range b.objects {
		if strings.HasPrefix(key, prefix+"/") {
			objects[key] = int64(len(data))
		}
	}
	return objects, nil
}

func (b *memoryMediaBucket) Remove(_ context.Context, key string, prefix bool) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if prefix {
		for object := range b.objects {
			if strings.HasPrefix(object, key+"/") {
				delete(b.objects, object)
			}
		}
	} else {
		delete(b.objects, key)
	}
	return nil
}

func TestUploadPackagesSyntheticVideoAndServesPrivateRanges(t *testing.T) {
	t.Parallel()
	for _, executable := range []string{"ffmpeg", "ffprobe"} {
		if _, err := exec.LookPath(executable); err != nil {
			t.Skipf("%s is needed for the packaging integration test", executable)
		}
	}
	ctx := t.Context()
	scratch := t.TempDir()
	input := filepath.Join(scratch, "source.mp4")
	root, err := os.OpenRoot(scratch)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = root.Close() }()
	if writeErr := root.WriteFile("source.srt", []byte("1\n00:00:00,100 --> 00:00:01,900\nSynthetic caption\n"), 0o600); writeErr != nil {
		t.Fatal(writeErr)
	}
	//nolint:gosec // Fixed synthetic fixture and test-owned paths.
	command := exec.CommandContext(ctx, "ffmpeg", "-v", "error",
		"-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i", "sine=frequency=440",
		"-f", "lavfi", "-i", "sine=frequency=550:sample_rate=48000,aformat=channel_layouts=5.1", "-i", filepath.Join(scratch, "source.srt"),
		"-map", "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:s",
		"-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=deu", "-metadata:s:s:0", "language=eng",
		"-t", "2", "-c:v", "libx264", "-c:a:0", "aac", "-c:a:1", "ac3", "-c:s", "mov_text", input)
	if output, runErr := command.CombinedOutput(); runErr != nil {
		t.Fatalf("generate synthetic video: %v: %s", runErr, output)
	}
	data, err := root.ReadFile("source.mp4")
	if err != nil {
		t.Fatal(err)
	}

	db := storetest.OpenTestStore(t)
	q := db.Queries()
	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "media-fixture", Username: "media-fixture"})
	if err != nil {
		t.Fatal(err)
	}
	movie, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 1, OriginalTitle: "Synthetic clip", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	credential := uuid.NewString()
	token, err := q.CreateToken(ctx, sqlcgen.CreateTokenParams{ProfileID: profile.ID, Kind: model.TokenKindSession, Name: "fixture", Hash: auth.HashToken(credential)})
	if err != nil {
		t.Fatal(err)
	}

	bucket := &memoryMediaBucket{objects: make(map[string][]byte)}
	storage := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		object, _, modified, getErr := bucket.Get(r.Context(), strings.TrimPrefix(r.URL.Path, "/"))
		if getErr != nil {
			http.NotFound(w, r)
			return
		}
		defer func() { _ = object.Close() }()
		http.ServeContent(w, r, "source.mp4", modified, object)
	}))
	defer storage.Close()
	bucket.url = storage.URL
	service := &media.Service{DB: db, Storage: bucket, Limit: 1 << 30, PublicURL: "https://quay.example.test", StreamKey: []byte(uuid.NewString())}
	handler, _ := api.New(api.Dependencies{Store: db, Auth: auth.NewTokenAuthenticator(db), Media: service})
	request := func(method, path, authHeader string, body io.Reader, headers map[string]string, want int) *httptest.ResponseRecorder {
		t.Helper()
		req := httptest.NewRequestWithContext(ctx, method, path, body)
		if authHeader != "" {
			req.Header.Set("Authorization", "Bearer "+authHeader)
		}
		for name, value := range headers {
			req.Header.Set(name, value)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != want {
			t.Fatalf("%s %s returned %d, want %d: %s", method, strings.Split(path, "/")[1], rec.Code, want, rec.Body)
		}
		return rec
	}

	headers := tusCreationHeaders(movie.ID, len(data), "fixture")
	options := request(http.MethodOptions, "/v1/uploads", "", nil, nil, http.StatusNoContent)
	if options.Header().Get("Tus-Version") != "1.0.0" || options.Header().Get("Tus-Extension") != "creation" {
		t.Fatalf("tus capabilities: %v", options.Header())
	}
	request(http.MethodPost, "/v1/uploads", "", nil, headers, http.StatusUnauthorized)
	request(http.MethodPost, "/v1/uploads", credential, nil, nil, http.StatusPreconditionFailed)
	created := request(http.MethodPost, "/v1/uploads", credential, nil, headers, http.StatusCreated)
	uploadPath := created.Header().Get("Location")
	video := tusUploadVideo(t, created)
	repeated := request(http.MethodPost, "/v1/uploads", credential, nil, headers, http.StatusCreated)
	if repeated.Header().Get("Location") != uploadPath {
		t.Fatal("repeating creation with the same client key returned a different upload")
	}
	tus := map[string]string{"Tus-Resumable": "1.0.0"}
	busy := request(http.MethodPost, "/v1/uploads", credential, nil, tusCreationHeaders(movie.ID, len(data), "other"), http.StatusConflict)
	if busy.Header().Get("Quay-Upload-Result") != "slot-busy" || busy.Header().Get("Retry-After") != "60" {
		t.Fatalf("missing retry indication for busy slot: %v", busy.Header())
	}
	mismatch := request(http.MethodPost, "/v1/uploads", credential, nil, tusCreationHeaders(movie.ID, len(data)+1, "fixture"), http.StatusConflict)
	if mismatch.Header().Get("Quay-Upload-Result") != "" {
		t.Fatal("same-key mismatch marked retryable")
	}
	initial := request(http.MethodHead, uploadPath, credential, nil, tus, http.StatusNoContent)
	if initial.Header().Get("Upload-Offset") != "0" || initial.Header().Get("Cache-Control") != "no-store" ||
		initial.Header().Get("Upload-Length") != headers["Upload-Length"] ||
		initial.Header().Get("Upload-Metadata") != headers["Upload-Metadata"] {
		t.Fatalf("initial tus HEAD: %v", initial.Header())
	}
	appendHeaders := map[string]string{"Tus-Resumable": "1.0.0", "Content-Type": "application/offset+octet-stream", "Upload-Offset": "0"}
	split := len(data) / 3
	request(http.MethodPatch, uploadPath, "", bytes.NewReader(data[:split]), appendHeaders, http.StatusUnauthorized)
	request(http.MethodPatch, uploadPath, credential, bytes.NewReader(data[:split]), appendHeaders, http.StatusNoContent)
	request(http.MethodPatch, uploadPath, credential, bytes.NewReader(data[:split]), appendHeaders, http.StatusConflict)
	resumed := request(http.MethodHead, uploadPath, credential, nil, tus, http.StatusNoContent)
	if got := resumed.Header().Get("Upload-Offset"); got != strconv.Itoa(split) {
		t.Fatalf("resumed tus offset = %q, want %d", got, split)
	}
	appendHeaders["Upload-Offset"] = strconv.Itoa(split)
	queued := request(http.MethodPatch, uploadPath, credential, bytes.NewReader(data[split:]), appendHeaders, http.StatusNoContent)
	if queued.Header().Get("Upload-State") != "queued" || queued.Header().Get("Upload-Offset") != strconv.Itoa(len(data)) {
		t.Fatalf("completed tus upload: %v", queued.Header())
	}

	startWorker := func() func() {
		workerContext, stop := context.WithCancel(ctx)
		done := make(chan struct{})
		go func() {
			defer close(done)
			service.RunWorker(workerContext, scratch, slog.New(slog.NewTextHandler(io.Discard, nil)))
		}()
		return func() { stop(); <-done }
	}
	writes := make(chan struct{}, 2)
	bucket.beforePackagePut = func(ctx context.Context) error {
		select {
		case writes <- struct{}{}:
		default:
		}
		<-ctx.Done()
		return ctx.Err()
	}
	stopInterruptedWorker := startWorker()
	defer stopInterruptedWorker()
	for range 2 {
		select {
		case <-writes:
		case <-time.After(5 * time.Second):
			t.Fatal("package writes did not overlap")
		}
	}
	// Publication progress is transient. Only the lifecycle state is written here.
	publishing, err := q.GetVideoProcessing(ctx, video.ID)
	if err != nil {
		t.Fatal(err)
	}
	if publishing.State != model.VideoStatePackaging || publishing.Stage != nil || publishing.Progress != nil {
		t.Fatalf("stored processing state = %+v", publishing)
	}
	stopInterruptedWorker()
	requeued, err := q.GetVideo(ctx, video.ID)
	if err != nil {
		t.Fatal(err)
	}
	if requeued.State != model.VideoStateQueued || requeued.Attempts != 0 || requeued.LeaseUntil != nil {
		t.Fatalf("interrupted upload has state %s, attempts %d and lease %v", requeued.State, requeued.Attempts, requeued.LeaseUntil)
	}
	bucket.beforePackagePut = nil
	stopWorker := startWorker()
	defer stopWorker()
	deadline := time.NewTimer(15 * time.Second)
	defer deadline.Stop()
	ticker := time.NewTicker(50 * time.Millisecond)
	defer ticker.Stop()
waitForReady:
	for {
		select {
		case <-deadline.C:
			t.Fatal("packaging and source cleanup did not complete")
		case <-ticker.C:
			stored, readErr := q.GetVideo(ctx, video.ID)
			if readErr != nil {
				t.Fatal(readErr)
			}
			if stored.State == model.VideoStateFailed {
				t.Fatalf("packaging failed after %d attempts", stored.Attempts)
			}
			if stored.State == model.VideoStateReady {
				bucket.mu.Lock()
				_, sourceExists := bucket.objects["uploads/"+video.ID.String()+".chunks/offset-000000000000"]
				bucket.mu.Unlock()
				if !sourceExists {
					break waitForReady
				}
			}
		}
	}

	if _, processingErr := q.GetVideoProcessing(ctx, video.ID); !store.IsNotFound(processingErr) {
		t.Fatalf("a ready video still shows processing: %v", processingErr)
	}

	// A different upload completed after the client planned its download.
	guarded := tusCreationHeaders(movie.ID, len(data), "automatic")
	guarded["Upload-Metadata"] += ",quayIfExists " + base64.StdEncoding.EncodeToString([]byte("skip"))
	skipped := request(http.MethodPost, "/v1/uploads", credential, nil, guarded, http.StatusPreconditionFailed)
	if skipped.Header().Get("Quay-Upload-Result") != "already-ready" || skipped.Header().Get("Location") != "" {
		t.Fatalf("unexpected conditional upload response: %v", skipped.Header())
	}
	guarded["Upload-Metadata"] += ",quayFormat " + base64.StdEncoding.EncodeToString([]byte(media.FragmentUploadFormat))
	request(http.MethodPost, "/v1/uploads", credential, nil, guarded, http.StatusPreconditionFailed)
	retry := tusCreationHeaders(movie.ID, len(data), "fixture")
	retry["Upload-Metadata"] += ",quayIfExists " + base64.StdEncoding.EncodeToString([]byte("skip"))
	if got := request(http.MethodPost, "/v1/uploads", credential, nil, retry, http.StatusCreated).Header().Get("Location"); got != uploadPath {
		t.Fatalf("same-key retry lost the original upload: %s", got)
	}
	replacement := tusCreationHeaders(movie.ID, len(data), "replacement")
	replacement["Upload-Metadata"] += ",quayIfExists " + base64.StdEncoding.EncodeToString([]byte("invalid"))
	request(http.MethodPost, "/v1/uploads", credential, nil, replacement, http.StatusBadRequest)
	replacement = tusCreationHeaders(movie.ID, len(data), "replacement")
	replacement["Upload-Metadata"] += ",quayIfExists " + base64.StdEncoding.EncodeToString([]byte("replace"))
	request(http.MethodPost, "/v1/uploads", credential, nil, replacement, http.StatusCreated)
	// The original must remain playable while the replacement is pending.
	playbackPath := "/v1/videos/" + video.ID.String() + "/playback"
	request(http.MethodPost, playbackPath, "", nil, nil, http.StatusUnauthorized)
	play := request(http.MethodPost, playbackPath, credential, nil, nil, http.StatusOK)
	var response struct{ StreamURL string }
	if decodeErr := json.Unmarshal(play.Body.Bytes(), &response); decodeErr != nil {
		t.Fatal(decodeErr)
	}
	stream, err := url.Parse(response.StreamURL)
	if err != nil || stream.Host != "quay.example.test" {
		t.Fatal("invalid playback URL")
	}
	master := request(http.MethodGet, stream.Path, "", nil, nil, http.StatusOK)
	for _, rendition := range []string{"main.m3u8", "fallback.m3u8", "audio-0.m3u8", "audio-1.m3u8", "subtitles-0.m3u8"} {
		if !strings.Contains(master.Body.String(), rendition) {
			t.Fatalf("master does not reference %s", rendition)
		}
	}
	base := strings.TrimSuffix(stream.Path, "master.m3u8")
	if strings.Contains(master.Body.String(), "ac3") || strings.Contains(master.Body.String(), "surround") {
		t.Fatalf("a player that did not ask for surround sound got it:\n%s", master.Body)
	}
	surround := request(http.MethodGet, stream.Path+"?surround=true", "", nil, nil, http.StatusOK).Body.String()
	if !strings.Contains(surround, `LANGUAGE="deu",CHANNELS="6",URI="ac3-1.m3u8"`) || !strings.Contains(surround, `,SUBTITLES="subtitles"`) ||
		strings.Count(surround, "\nmain.m3u8\n") != 2 || strings.Contains(surround, "retry") {
		t.Fatalf("unexpected master playlist with surround sound:\n%s", surround)
	}
	if both := request(http.MethodGet, stream.Path+"?surround=true&failover=true", "", nil, nil, http.StatusOK).Body.String(); !strings.Contains(both, `URI="ac3-1.m3u8?retry=1"`) {
		t.Fatalf("unexpected master playlist for failing over with surround sound:\n%s", both)
	}
	// The film's surround sound is all AC-3: a browser with only that decoder gets it, one with only E-AC-3 gets stereo.
	if ac3 := request(http.MethodGet, stream.Path+"?surround=ac3", "", nil, nil, http.StatusOK).Body.String(); !strings.Contains(ac3, `URI="ac3-1.m3u8"`) {
		t.Fatalf("unexpected master playlist for an AC-3 decoder:\n%s", ac3)
	}
	if eac3 := request(http.MethodGet, stream.Path+"?surround=eac3", "", nil, nil, http.StatusOK).Body.String(); strings.Contains(eac3, "ac3-1") {
		t.Fatalf("unexpected master playlist for an E-AC-3 decoder:\n%s", eac3)
	}
	if only := request(http.MethodGet, stream.Path+"?surround=only", "", nil, nil, http.StatusOK).Body.String(); !strings.Contains(only, `URI="ac3-1.m3u8"`) ||
		strings.Contains(only, `URI="audio-1.m3u8"`) || !strings.Contains(only, `URI="audio-0.m3u8"`) || strings.Count(only, "\nmain.m3u8\n") != 1 {
		t.Fatalf("unexpected master playlist with surround sound only:\n%s", only)
	}
	// Both renditions are H.264, so a player that wants HEVC gets them too.
	for _, codec := range []string{"hevc", "h264"} {
		if one := request(http.MethodGet, stream.Path+"?video="+codec, "", nil, nil, http.StatusOK).Body.String(); one != master.Body.String() {
			t.Fatalf("unexpected master playlist for %s only:\n%s", codec, one)
		}
	}
	request(http.MethodGet, base+"init-ac3-1.mp4", "", nil, nil, http.StatusOK)
	request(http.MethodGet, base+"segment-ac3-1-000000.m4s", "", nil, nil, http.StatusOK)
	failover := request(http.MethodGet, stream.Path+"?failover=true", "", nil, nil, http.StatusOK).Body.String()
	if strings.Contains(master.Body.String(), "retry") || !strings.Contains(failover, "\nfallback.m3u8?retry=1\n") ||
		!strings.Contains(failover, `URI="audio-1.m3u8?retry=1"`) {
		t.Fatalf("unexpected master playlist for failing over:\n%s", failover)
	}
	request(http.MethodGet, base+"fallback.m3u8?retry=1", "", nil, nil, http.StatusOK)
	fallback := request(http.MethodGet, base+"fallback.m3u8", "", nil, nil, http.StatusOK)
	if !strings.Contains(fallback.Body.String(), "segment-fallback-000000.m4s") {
		t.Fatal("fallback playlist is missing its first slice")
	}
	fallbackSlice := request(http.MethodGet, base+"segment-fallback-000000.m4s", "", nil, nil, http.StatusOK)
	if fallbackSlice.Body.Len() == 0 || fallbackSlice.Body.Len() > 700_000 {
		t.Fatalf("unexpected fallback slice size: %d bytes", fallbackSlice.Body.Len())
	}
	subtitle := request(http.MethodGet, base+"subtitles-0.vtt", "", nil, nil, http.StatusOK)
	if !strings.Contains(subtitle.Body.String(), "Synthetic caption") {
		t.Fatal("packaged subtitle is missing its caption")
	}
	segmentPath := base + "segment-main-000000.m4s"
	segment := request(http.MethodGet, segmentPath, "", nil, map[string]string{"Range": "bytes=0-15"}, http.StatusPartialContent)
	if segment.Body.Len() != 16 || !strings.HasPrefix(segment.Header().Get("Content-Range"), "bytes 0-15/") {
		t.Fatal("incorrect range response")
	}
	if !strings.HasPrefix(segment.Header().Get("Server-Timing"), "quay-open;dur=") {
		t.Fatal("the segment response did not report time spent opening storage")
	}
	markersPath := "/v1/videos/" + video.ID.String() + "/markers/"
	introPath := markersPath + "intro"
	introHeaders := map[string]string{"Content-Type": "application/json"}
	introBody := "{\"startSeconds\":0.2,\"endSeconds\":1.2}"
	request(http.MethodPut, introPath, "", strings.NewReader(introBody), introHeaders, http.StatusUnauthorized)
	request(http.MethodPut, introPath, credential, strings.NewReader("{\"startSeconds\":1,\"endSeconds\":3}"),
		introHeaders, http.StatusBadRequest)
	request(http.MethodPut, introPath, credential, strings.NewReader(introBody), introHeaders, http.StatusNoContent)
	if err := q.UpsertCommunityMarker(ctx, sqlcgen.UpsertCommunityMarkerParams{
		VideoID: video.ID, Kind: model.MarkerKindIntro, StartSeconds: 0.1, EndSeconds: 1.8,
	}); err != nil {
		t.Fatal(err)
	}
	var start, end float64
	if err := db.Pool().QueryRow(ctx, "SELECT start_seconds, end_seconds FROM markers WHERE video_id = $1", video.ID).
		Scan(&start, &end); err != nil || start != 0.2 || end != 1.2 {
		t.Fatalf("manual intro was not preserved: %v, %v, %v", start, end, err)
	}
	request(http.MethodPost, introPath+"/contribution", credential, nil, nil, http.StatusConflict)
	request(http.MethodDelete, introPath, credential, nil, nil, http.StatusNoContent)
	// Credits may last until the end, which a player can place a little past the probe's.
	request(http.MethodPut, markersPath+"outro", credential, strings.NewReader("{\"startSeconds\":1.5,\"endSeconds\":2.1}"),
		introHeaders, http.StatusNoContent)
	if err := db.Pool().QueryRow(ctx, "SELECT start_seconds, end_seconds FROM markers WHERE video_id = $1", video.ID).
		Scan(&start, &end); err != nil || start != 1.5 || end != 2 {
		t.Fatalf("credits were stored as %v to %v: %v", start, end, err)
	}
	request(http.MethodPut, markersPath+"trailer", credential, strings.NewReader(introBody), introHeaders, http.StatusUnprocessableEntity)
	// Apps from before the other kinds.
	request(http.MethodPut, "/v1/videos/"+video.ID.String()+"/intro", credential, strings.NewReader(introBody), introHeaders, http.StatusNoContent)
	request(http.MethodDelete, "/v1/videos/"+video.ID.String()+"/intro", credential, nil, nil, http.StatusNoContent)
	request(http.MethodGet, "/stream/invalid/segment-000000.m4s", "", nil, nil, http.StatusUnauthorized)
	if err := q.RevokeSession(ctx, token.ID); err != nil {
		t.Fatal(err)
	}
	request(http.MethodGet, segmentPath, "", nil, nil, http.StatusUnauthorized)
}

func tusCreationHeaders(title uuid.UUID, size int, key string) map[string]string {
	encode := func(value string) string { return base64.StdEncoding.EncodeToString([]byte(value)) }
	return map[string]string{
		"Tus-Resumable": "1.0.0", "Upload-Length": strconv.Itoa(size),
		"Upload-Metadata": "titleId " + encode(title.String()) + ",filename " + encode("source.mp4") + ",clientKey " + encode(key),
	}
}

func tusUploadVideo(t *testing.T, response *httptest.ResponseRecorder) struct{ ID uuid.UUID } {
	t.Helper()
	location := response.Header().Get("Location")
	rest, ok := strings.CutPrefix(location, "/v1/uploads/")
	id, err := uuid.Parse(rest)
	if !ok || err != nil || id == uuid.Nil || response.Header().Get("Tus-Resumable") != "1.0.0" || response.Body.Len() != 0 {
		t.Fatalf("invalid tus creation response: %v %q", response.Header(), response.Body)
	}
	return struct{ ID uuid.UUID }{ID: id}
}
