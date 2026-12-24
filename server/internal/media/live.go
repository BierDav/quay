package media

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"
	"golang.org/x/sync/semaphore"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// A video is packaged while it uploads: once its first chunk is stored, a
// worker reads the chunks in order, waiting for each one to arrive, and feeds
// them to ffmpeg, which writes an EVENT playlist. Every segment ffmpeg
// finishes goes to S3 at once, then the playlists that list it, so players can
// play the start of the video while the rest is still on its way. Once the
// upload and ffmpeg are done, the playlists turn VOD and the video is ready as
// usual. Sources that cannot be read front to back wait for the whole upload.

const (
	// liveStall is how long a live package waits for the next chunk before it
	// gives up; the video is then packaged once its upload is complete.
	liveStall = 10 * time.Minute
	// A chunk can arrive just after the reader checks, and ffmpeg can finish
	// the next segment just after the publisher checks. Leave time for both
	// waits, storage and playlist reload within the playback latency budget.
	livePoll = 500 * time.Millisecond
	// Log when publishing a changed playlist consumes a substantial part of
	// the three-second budget, leaving less time for encoding and playback.
	slowLivePublication = time.Second
)

var (
	// errNotStreamable indicates a source ffmpeg must seek around in, which
	// cannot be packaged before the upload is complete.
	errNotStreamable = errors.New("source cannot be read front to back")
	// errUploadStalled indicates that no chunk arrived for liveStall.
	errUploadStalled = errors.New("upload stalled")
	// errUploadGone indicates that the upload was deleted or expired.
	errUploadGone = errors.New("upload is gone")
)

// uploadWatch knows how much of an upload is stored, asking PostgreSQL at
// most every livePoll, and fails a wait once nothing arrived for stall.
type uploadWatch struct {
	db    *store.Store
	id    uuid.UUID
	stall time.Duration
	poll  time.Duration

	mu       sync.Mutex
	received int64
	complete bool
	grew     time.Time
	failed   error
}

func newUploadWatch(db *store.Store, video sqlcgen.ClaimVideoRow) *uploadWatch {
	return &uploadWatch{
		db: db, id: video.ID, stall: liveStall, poll: livePoll, received: video.ReceivedBytes,
		complete: video.State != model.VideoStateUploading, grew: time.Now(),
	}
}

// wait returns once the upload's first end bytes are stored.
func (w *uploadWatch) wait(ctx context.Context, end int64) error {
	for {
		w.mu.Lock()
		done, failed := w.complete || w.received >= end, w.failed
		w.mu.Unlock()
		if done {
			return nil
		}
		if failed != nil {
			return failed
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(w.poll):
		}
		// An encoder can spend longer than the stall interval consuming
		// already stored chunks. Refresh the durable offset before timing out.
		video, err := w.db.Queries().GetVideo(ctx, w.id)
		switch {
		case store.IsNotFound(err) || (err == nil && video.State == model.VideoStateFailed):
			return w.fail(errUploadGone)
		case err != nil:
			if ctx.Err() != nil {
				return ctx.Err()
			}
			w.mu.Lock()
			expired := !w.complete && w.received < end && time.Since(w.grew) > w.stall
			w.mu.Unlock()
			if expired {
				return err
			}
			continue
		}
		w.mu.Lock()
		if video.ReceivedBytes > w.received {
			w.received, w.grew = video.ReceivedBytes, time.Now()
		}
		w.complete = w.complete || video.State != model.VideoStateUploading
		if !w.complete && w.received < end && time.Since(w.grew) > w.stall && w.failed == nil {
			w.failed = errUploadStalled
		}
		w.mu.Unlock()
	}
}

func (w *uploadWatch) fail(err error) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.failed == nil {
		w.failed = err
	}
	return w.failed
}

// err returns why a wait failed, if one did: ffmpeg can take a source that
// stopped early for one that ended.
func (w *uploadWatch) err() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.failed
}

// chunkSource serves an upload stored chunk by chunk to ffmpeg and ffprobe as
// one file over HTTP on the loopback interface, with byte ranges. A read past
// what is stored waits for the chunk to arrive.
type chunkSource struct {
	service *Service
	id      uuid.UUID
	size    int64
	watch   *uploadWatch

	url      string
	server   *http.Server
	listener net.Listener
	// read tracks the packaging request alone, excluding probes and crop samples.
	read atomic.Int64
}

func (s *Service) openChunkSource(ctx context.Context, video sqlcgen.ClaimVideoRow, watch *uploadWatch) (*chunkSource, error) {
	listener, err := (&net.ListenConfig{}).Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("listen for the source: %w", err)
	}
	// An unguessable path keeps other processes on the host out.
	secret := make([]byte, 16)
	_, _ = rand.Read(secret)
	path := "/" + hex.EncodeToString(secret) + "/source"
	source := &chunkSource{
		service: s, id: video.ID, size: video.SizeBytes, watch: watch,
		url: "http://" + listener.Addr().String() + path, listener: listener,
	}
	mux := http.NewServeMux()
	mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
		reader := &chunkReader{ctx: r.Context(), source: source, packaging: r.URL.Query().Has("package"), sampling: r.URL.Query().Has("sample")}
		defer reader.Close()
		http.ServeContent(w, r, "", time.Time{}, reader)
	})
	source.server = &http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	go func() { _ = source.server.Serve(listener) }()
	return source, nil
}

func (c *chunkSource) Close() error {
	return c.server.Close()
}

// readToEnd reports whether a reader got to the last byte of the file.
func (c *chunkSource) readToEnd() bool {
	return c.read.Load() >= c.size
}

// chunkReader reads one request's range of a chunkSource, chunk by chunk.
type chunkReader struct {
	ctx       context.Context //nolint:containedctx // One HTTP request's reader, which http.ServeContent drives.
	source    *chunkSource
	packaging bool
	sampling  bool
	pos       int64
	end       int64
	object    io.ReadSeekCloser
}

func (r *chunkReader) Seek(offset int64, whence int) (int64, error) {
	switch whence {
	case io.SeekStart:
	case io.SeekCurrent:
		offset += r.pos
	case io.SeekEnd:
		offset += r.source.size
	default:
		return 0, errors.New("invalid whence")
	}
	if offset < 0 {
		return 0, errors.New("negative position")
	}
	if offset != r.pos {
		r.closeObject()
		r.pos = offset
	}
	return offset, nil
}

func (r *chunkReader) Read(p []byte) (int, error) {
	if r.pos >= r.source.size {
		return 0, io.EOF
	}
	if r.object == nil {
		// A stalled sample must release playback without failing the shared
		// upload watch or shortening the packaging reader's normal wait.
		waitCtx := r.ctx
		if r.sampling {
			var cancel context.CancelFunc
			waitCtx, cancel = context.WithTimeout(r.ctx, 35*time.Second)
			defer cancel()
		}
		if err := r.source.watch.wait(waitCtx, r.pos+1); err != nil {
			return 0, err
		}
		key, start, end, err := r.source.service.uploadChunk(r.ctx, r.source.id, r.source.size, r.pos)
		if err != nil {
			return 0, err
		}
		object, size, _, err := r.source.service.Storage.Get(r.ctx, key)
		if err != nil {
			return 0, err
		}
		if size != end-start {
			_ = object.Close()
			return 0, fmt.Errorf("upload chunk at %d has %d bytes", start, size)
		}
		if _, err := object.Seek(r.pos-start, io.SeekStart); err != nil {
			_ = object.Close()
			return 0, err
		}
		r.object, r.end = object, end
	}
	n, err := r.object.Read(p[:min(int64(len(p)), r.end-r.pos)])
	r.pos += int64(n)
	for r.packaging {
		read := r.source.read.Load()
		if r.pos <= read || r.source.read.CompareAndSwap(read, r.pos) {
			break
		}
	}
	if r.pos == r.end {
		r.closeObject()
		return n, nil
	}
	if errors.Is(err, io.EOF) {
		return n, io.ErrUnexpectedEOF
	}
	return n, err
}

// uploadChunk finds a committed tus range, or the aligned range of an upload begun before tus.
func (s *Service) uploadChunk(ctx context.Context, id uuid.UUID, size, position int64) (key string, start, end int64, err error) {
	row, err := s.DB.Queries().FindUploadChunk(ctx, sqlcgen.FindUploadChunkParams{VideoID: id, Position: position})
	if err == nil && position < row.StartBytes+row.LengthBytes {
		return offsetChunkKey(id, row.StartBytes), row.StartBytes, row.StartBytes + row.LengthBytes, nil
	}
	if err != nil && !store.IsNotFound(err) {
		return "", 0, 0, err
	}
	chunk := s.chunkSize()
	start = position / chunk * chunk
	return chunkKey(id, start/chunk), start, min(start+chunk, size), nil
}

func (r *chunkReader) closeObject() {
	if r.object != nil {
		_ = r.object.Close()
		r.object = nil
	}
}

func (r *chunkReader) Close() {
	r.closeObject()
}

// liveInput is ffmpeg's input options for a source read while it uploads:
// front to back (a demuxer that may seek would jump to an index at the end and
// wait for the whole upload), and patient while the next chunk is on its way.
func liveInput(source string) []string {
	return []string{
		"-protocol_whitelist", "http,tcp", "-format_whitelist", "mov,matroska,mpegts",
		"-seekable", "0", "-rw_timeout", strconv.FormatInt((liveStall + time.Minute).Microseconds(), 10), "-i", source,
	}
}

// streamable reports whether the source whose start is head (at most a
// chunk, and size bytes in all) can be packaged front to back: Matroska and
// WebM, MPEG-TS, and MP4 with its index (moov) before its media (mdat).
func streamable(head io.ReaderAt, size int64) bool {
	var start [8]byte
	if _, err := head.ReadAt(start[:], 0); err != nil {
		return false
	}
	if bytes.Equal(start[:4], []byte{0x1a, 0x45, 0xdf, 0xa3}) {
		return true
	}
	// MPEG-TS packets of 188 bytes, or 192 in M2TS (Blu-ray).
	for _, packet := range []struct{ first, size int64 }{{0, 188}, {4, 192}} {
		var sync [1]byte
		if _, err := head.ReadAt(sync[:], packet.first+packet.size); err == nil && start[packet.first] == 0x47 && sync[0] == 0x47 {
			return true
		}
	}
	if string(start[4:8]) != "ftyp" {
		return false
	}
	for pos := int64(0); pos+8 <= size; {
		var header [16]byte
		if _, err := head.ReadAt(header[:8], pos); err != nil {
			return false
		}
		length := int64(binary.BigEndian.Uint32(header[:4]))
		switch string(header[4:8]) {
		case "moov":
			return true
		case "mdat", "moof":
			return false
		}
		if length == 1 {
			if _, err := head.ReadAt(header[8:], pos+8); err != nil {
				return false
			}
			length = int64(binary.BigEndian.Uint64(header[8:])) //nolint:gosec // Checked against the header size below.
		}
		if length < 8 {
			return false
		}
		pos += length
	}
	return false
}

// livePublisher stores what ffmpeg has written of a package so far: each
// segment and init section a playlist lists (ffmpeg lists a segment once it
// is complete), then the playlists, then the master playlist once every
// playlist it names is stored. It records how much of the video can play.
type livePublisher struct {
	service *Service
	dir     string
	prefix  string
	id      uuid.UUID
	attempt uuid.UUID
	// out has the duration of the whole video, from the probe, and its tracks.
	out         *sqlcgen.FinishPackagedVideoParams
	sourceBytes int64
	logger      *slog.Logger
	fallback    *model.VideoInfo
	audio       audioPlan

	// stored holds the size of every file stored, by name, and the text of
	// every playlist as stored.
	storedMu  sync.Mutex
	stored    map[string]int64
	playlists map[string]string
	playable  float64
}

func (s *Service) newLivePublisher(dir string, out *sqlcgen.FinishPackagedVideoParams, sourceBytes int64, logger *slog.Logger) *livePublisher {
	return &livePublisher{
		service: s, dir: dir, prefix: *out.S3Prefix, id: out.ID, attempt: *out.PackagingID, out: out,
		sourceBytes: sourceBytes, logger: logger, stored: map[string]int64{}, playlists: map[string]string{},
	}
}

// provisionalFallbackBandwidth is what the smaller rendition takes with
// stereo sound, until its segments can be measured.
const provisionalFallbackBandwidth = fallbackBitrate + 400_000

// sourceBandwidth estimates what the original rendition takes from its source.
func sourceBandwidth(out *sqlcgen.FinishPackagedVideoParams, sourceBytes int64) int64 {
	if out.DurationSeconds != nil && *out.DurationSeconds > 0 {
		return int64(float64(sourceBytes) * 8 / *out.DurationSeconds * 1.1)
	}
	return 8_000_000
}

// surroundMaster is the master playlist of a package with surround sound
// while it is made, or an fs.ErrNotExist error before one can be written.
func (p *livePublisher) surroundMaster(root *os.Root, mainReady bool) ([]byte, error) {
	var surround int64
	for _, rendition := range p.audio {
		if rendition.surround() {
			surround = max(surround, rendition.Bitrate*11/10)
		}
	}
	estimate := func(stereo int64) func(string) int64 {
		return func(group string) int64 {
			if group == surroundGroup {
				return stereo + surround
			}
			return stereo
		}
	}
	var variants []masterVariant
	if p.fallback != nil {
		variants = append(variants, masterVariant{stem: "fallback", video: p.fallback, bandwidth: estimate(provisionalFallbackBandwidth)})
	}
	if mainReady {
		variants = append(variants, masterVariant{stem: "main", video: p.out.Video, bandwidth: estimate(sourceBandwidth(p.out, p.sourceBytes))})
	}
	return surroundMaster(root, p.audio, variants)
}

// provisionalMaster is the master playlist ffmpeg writes for the package of
// out (see appendPlaylists), with a bandwidth estimated from the size and
// duration of its source.
func provisionalMaster(out *sqlcgen.FinishPackagedVideoParams, sourceBytes int64, fallback *model.VideoInfo, mainReady bool) []byte {
	bandwidth := sourceBandwidth(out, sourceBytes)
	var b strings.Builder
	b.WriteString("#EXTM3U\n#EXT-X-VERSION:7\n")
	group := ""
	if len(out.Audio) >= 2 || (fallback != nil && len(out.Audio) > 0) {
		group = `,AUDIO="group_audio"`
		for i, track := range out.Audio {
			defaultFlag := "NO"
			if track.Default {
				defaultFlag = "YES"
			}
			channels := ""
			if track.Channels != nil {
				channels = fmt.Sprintf(`,CHANNELS="%d"`, *track.Channels)
			}
			fmt.Fprintf(&b, `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_%d",DEFAULT=%s,LANGUAGE="%s"%s,URI="audio-%d.m3u8"`+"\n",
				i+1, defaultFlag, track.Language, channels, i)
		}
	}
	resolution := ""
	if out.Video != nil {
		resolution = fmt.Sprintf(",RESOLUTION=%dx%d", out.Video.Width, out.Video.Height)
	}
	if fallback != nil {
		fmt.Fprintf(&b, "#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%dx%d%s\nfallback.m3u8\n",
			provisionalFallbackBandwidth, fallback.Width, fallback.Height, group)
	}
	if mainReady {
		fmt.Fprintf(&b, "#EXT-X-STREAM-INF:BANDWIDTH=%d%s%s\nmain.m3u8\n", bandwidth, resolution, group)
	}
	return []byte(b.String())
}

// run publishes every livePoll until ctx ends.
func (p *livePublisher) run(ctx context.Context) {
	ticker := time.NewTicker(livePoll)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if err := p.publish(ctx); err != nil && ctx.Err() == nil {
			p.logger.Warn("could not publish the package so far", "video_id", p.id, "error", err)
		}
	}
}

// publish stores what is new since the last call.
func (p *livePublisher) publish(ctx context.Context) error {
	started := time.Now()
	root, err := os.OpenRoot(p.dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	entries, err := os.ReadDir(p.dir)
	if err != nil {
		return err
	}
	type mediaPlaylist struct {
		name  string
		text  []byte
		files []string
		err   error
	}
	var changed []*mediaPlaylist
	for _, entry := range entries {
		name := entry.Name()
		if name == "master.m3u8" || !strings.HasSuffix(name, ".m3u8") || !entry.Type().IsRegular() {
			continue
		}
		// ffmpeg replaces playlists by renaming a finished one over them.
		text, readErr := root.ReadFile(name)
		if readErr != nil {
			continue
		}
		// Only end the playlists after the worker verifies the source read.
		text = withoutEndList(text)
		files, _ := playlistFiles(string(text))
		if len(files) == 0 {
			continue
		}
		if strings.HasPrefix(name, "eac3-") && p.playlists[name] == "" {
			// Before its init segment is stored.
			if _, atmosErr := completeAtmos(root, string(text)); atmosErr != nil {
				return fmt.Errorf("%s: %w", name, atmosErr)
			}
		}
		if p.playlists[name] != string(text) {
			changed = append(changed, &mediaPlaylist{name: name, text: text, files: files})
		}
	}

	// A slow rendition must not hold up an already playable rendition. Each
	// playlist waits for its own media, sharing the package's write limit.
	var workers sync.WaitGroup
	// Reserve one write for playlists so a backlog of slice writes cannot
	// stop a player from discovering the slices that are already stored.
	mediaWrites := semaphore.NewWeighted(packageWriteConcurrency - 1)
	playlistWrites := semaphore.NewWeighted(1)
	for _, playlist := range changed {
		workers.Go(func() {
			filesStarted := time.Now()
			playlist.err = p.publishPlaylistFiles(ctx, root, playlist.name, playlist.files, mediaWrites, func() error {
				p.storedMu.Lock()
				ready := storedPlaylistPrefix(playlist.text, p.stored)
				p.storedMu.Unlock()
				if len(ready) == 0 {
					return nil
				}
				if acquireErr := playlistWrites.Acquire(ctx, 1); acquireErr != nil {
					return acquireErr
				}
				defer playlistWrites.Release(1)
				if string(ready) == p.playlists[playlist.name] {
					return nil
				}
				playlistStarted := time.Now()
				if err := p.service.Storage.Put(ctx, p.prefix+"/"+playlist.name, bytes.NewReader(ready), int64(len(ready)), packageContentType(playlist.name)); err != nil {
					return errors.New("could not store the HLS package")
				}
				p.playlists[playlist.name] = string(ready)
				if elapsed := time.Since(started); elapsed >= slowLivePublication {
					_, playable := playlistFiles(string(ready))
					p.logger.Warn("slow live playlist publication", "video_id", p.id, "playlist", playlist.name,
						"elapsed_ms", elapsed.Milliseconds(), "slice_store_ms", playlistStarted.Sub(filesStarted).Milliseconds(),
						"playlist_store_ms", time.Since(playlistStarted).Milliseconds(), "playable_seconds", playable)
				}
				// Retry availability at the end of the pass if this update fails.
				if err := p.publishMaster(ctx, root); err != nil && ctx.Err() == nil {
					p.logger.Warn("could not update live playback availability", "video_id", p.id, "error", err)
				}
				return nil
			})
		})
	}
	workers.Wait()
	var publicationErr error
	for _, playlist := range changed {
		publicationErr = errors.Join(publicationErr, playlist.err)
	}
	if ctx.Err() != nil {
		return errors.Join(publicationErr, ctx.Err())
	}
	return errors.Join(publicationErr, p.publishMaster(ctx, root))
}

// masterSoFar returns the master playlist of what ffmpeg has written. With a
// fallback, the smaller rendition can start while ffmpeg is still closing the
// first main segment (mainReady is false).
func (p *livePublisher) masterSoFar(root *os.Root, mainReady bool) ([]byte, error) {
	if p.audio.hasSurround() {
		return p.surroundMaster(root, mainReady || p.fallback == nil)
	}
	if p.fallback != nil && !mainReady {
		return provisionalMaster(p.out, p.sourceBytes, p.fallback, false), nil
	}
	// ffmpeg writes its master playlist once it knows each variant's
	// bandwidth, which for a copied stream is at the end; until then players
	// get one that estimates it from the source.
	master, err := root.ReadFile("master.m3u8")
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	switch {
	case !bytes.Contains(master, []byte("#EXT-X-STREAM-INF:")) || (p.fallback != nil && !hasBothVideoPlaylists(master)):
		return provisionalMaster(p.out, p.sourceBytes, p.fallback, true), nil
	case p.fallback != nil:
		return preferFallbackVariant(master), nil
	}
	return master, nil
}

// publishMaster advertises only playlists that have been stored. Calls are
// serialized with media playlist writes so availability follows storage order.
func (p *livePublisher) publishMaster(ctx context.Context, root *os.Root) error {
	_, mainReady := p.playlists["main.m3u8"]
	if p.fallback != nil && !mainReady && hasBothVideoPlaylists([]byte(p.playlists["master.m3u8"])) {
		return nil // keep advertising the main rendition once published
	}
	master, err := p.masterSoFar(root, mainReady)
	if errors.Is(err, fs.ErrNotExist) {
		return nil // a rendition has no segment yet
	}
	if err != nil {
		return err
	}
	playable, ok := 0.0, false
	for _, name := range masterPlaylists(string(master)) {
		text, stored := p.playlists[name]
		if !stored {
			return nil
		}
		_, length := playlistFiles(text)
		if !ok || length < playable {
			playable, ok = length, true
		}
	}
	if !ok {
		return nil
	}
	if p.playlists["master.m3u8"] != string(master) {
		if err := p.service.Storage.Put(ctx, p.prefix+"/master.m3u8", bytes.NewReader(master), int64(len(master)), packageContentType("master.m3u8")); err != nil {
			return errors.New("could not store the HLS package")
		}
		p.playlists["master.m3u8"] = string(master)
	}
	if playable > p.playable {
		// Persist the first playable publication so any API replica can start playback.
		if p.playable == 0 {
			count, err := p.service.DB.Queries().RecordLivePackage(ctx, sqlcgen.RecordLivePackageParams{
				ID: p.id, PackagingID: p.attempt, DurationSeconds: p.out.DurationSeconds, PlayableSeconds: playable,
			})
			if err != nil {
				return err
			}
			if count == 0 {
				return errLeaseLost
			}
		}
		if err := p.service.notifyPackaging(ctx, packagingUpdate{ID: p.id, Attempt: p.attempt, PlayableSeconds: &playable}); err != nil {
			return err
		}
		p.playable = playable
	}
	return nil
}

// publishPlaylistFiles stores the new files referenced by one playlist. A
// partial batch records its successful writes for the next publication pass.
func (p *livePublisher) publishPlaylistFiles(ctx context.Context, root *os.Root, playlist string, names []string, permits *semaphore.Weighted, publishReady func() error) error {
	var pending []os.FileInfo
	seen := make(map[string]bool)
	// The init section and the first segment stay: finishAudio looks there for
	// Atmos once ffmpeg has ended.
	reread := names[:min(2, len(names))]
	for _, name := range names {
		p.storedMu.Lock()
		_, done := p.stored[name]
		p.storedMu.Unlock()
		if done || seen[name] {
			continue
		}
		info, err := root.Stat(name)
		if err != nil || !info.Mode().IsRegular() || packageContentType(name) == "" {
			return fmt.Errorf("%s lists %q, which is not in the package", playlist, name)
		}
		seen[name] = true
		pending = append(pending, info)
	}
	uploadCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	writes, writeCtx := errgroup.WithContext(uploadCtx)
	writes.SetLimit(packageWriteConcurrency - 1)
	updated := make(chan struct{}, 1)
	finished := make(chan error, 1)
	go func() {
		for _, info := range pending {
			if writeCtx.Err() != nil {
				break
			}
			writes.Go(func() error {
				if err := permits.Acquire(writeCtx, 1); err != nil {
					return err
				}
				defer permits.Release(1)
				if err := p.service.publishFile(writeCtx, root, p.prefix, info, packageContentType(info.Name())); err != nil {
					return err
				}
				if !slices.Contains(reread, info.Name()) {
					if err := freeSegment(root, info); err != nil {
						// The package is still whole; it only takes more scratch.
						p.logger.Warn("could not free a stored segment", "video_id", p.id, "file", info.Name(), "error", err)
					}
				}
				p.storedMu.Lock()
				p.stored[info.Name()] = info.Size()
				p.storedMu.Unlock()
				select {
				case updated <- struct{}{}:
				default:
				}
				return nil
			})
		}
		finished <- writes.Wait()
	}()
	for {
		select {
		case <-updated:
			if err := publishReady(); err != nil {
				cancel()
				return errors.Join(err, <-finished)
			}
		case err := <-finished:
			return errors.Join(err, publishReady(), ctx.Err())
		}
	}
}

// freeSegment gives back the disk space of a stored segment, so that a film may
// be larger than the scratch volume. The file keeps its size, without content:
// the bandwidths of the master playlist and the size of the package are
// measured from it.
func freeSegment(root *os.Root, segment os.FileInfo) error {
	empty := segment.Name() + ".empty"
	file, err := root.OpenFile(empty, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	err = errors.Join(file.Truncate(segment.Size()), file.Close())
	if err == nil {
		// At no point does the segment have another size.
		err = root.Rename(empty, segment.Name())
	}
	if err != nil {
		return errors.Join(err, root.Remove(empty))
	}
	return nil
}

// opener reads the files of the package: stored segments from storage, where
// they still have their content (see freeSegment), and the rest from disk.
func (p *livePublisher) opener() packageOpener {
	local := dirOpener(p.dir)
	return func(ctx context.Context, name string) (io.ReadCloser, error) {
		p.storedMu.Lock()
		_, stored := p.stored[name]
		p.storedMu.Unlock()
		if !stored {
			return local(ctx, name)
		}
		file, _, _, err := p.service.Storage.Get(ctx, p.prefix+"/"+name)
		return file, err
	}
}

// storedPlaylistPrefix ends at the last consecutive stored segment. Its
// initialization section must also be stored before the segment is listed.
func storedPlaylistPrefix(text []byte, stored map[string]int64) []byte {
	var offset, end int
	for line := range bytes.SplitAfterSeq(text, []byte("\n")) {
		offset += len(line)
		value := strings.TrimSpace(string(line))
		if strings.HasPrefix(value, "#EXT-X-MAP:") {
			_, uri, _ := strings.Cut(value, "URI=\"")
			name, _, _ := strings.Cut(uri, "\"")
			if _, ok := stored[name]; !ok {
				break
			}
		}
		if value == "" || strings.HasPrefix(value, "#") {
			continue
		}
		if _, ok := stored[value]; !ok {
			break
		}
		end = offset
	}
	return text[:end]
}

// published returns the size of every segment and init section stored so far,
// by name, which need not be stored again.
func (p *livePublisher) published() map[string]int64 {
	return maps.Clone(p.stored)
}

// withoutEndList returns a media playlist without its #EXT-X-ENDLIST tag.
func withoutEndList(text []byte) []byte {
	var kept []byte
	for line := range bytes.SplitAfterSeq(text, []byte("\n")) {
		if string(bytes.TrimSpace(line)) != "#EXT-X-ENDLIST" {
			kept = append(kept, line...)
		}
	}
	return kept
}

// playlistFiles returns the init sections and segments a media playlist
// names, and how many seconds its segments last.
func playlistFiles(text string) ([]string, float64) {
	var files []string
	var seconds float64
	scanner := bufio.NewScanner(strings.NewReader(text))
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		switch {
		case strings.HasPrefix(line, "#EXT-X-MAP:"):
			_, rest, _ := strings.Cut(line, `URI="`)
			name, _, _ := strings.Cut(rest, `"`)
			files = append(files, name)
		case strings.HasPrefix(line, "#EXTINF:"):
			value, _, _ := strings.Cut(strings.TrimPrefix(line, "#EXTINF:"), ",")
			if duration, err := strconv.ParseFloat(value, 64); err == nil {
				seconds += duration
			}
		case line != "" && !strings.HasPrefix(line, "#"):
			files = append(files, line)
		}
	}
	return files, seconds
}

// masterPlaylists returns the media playlists a master playlist names, each
// once: with surround sound, it names the video for either audio group.
func masterPlaylists(text string) []string {
	var names []string
	add := func(name string) {
		if !slices.Contains(names, name) {
			names = append(names, name)
		}
	}
	for line := range strings.SplitSeq(text, "\n") {
		line = strings.TrimSpace(line)
		switch {
		case line == "":
		case strings.HasPrefix(line, "#"):
			if _, rest, found := strings.Cut(line, `URI="`); found {
				name, _, _ := strings.Cut(rest, `"`)
				add(name)
			}
		default:
			add(line)
		}
	}
	return names
}

// finishPlaylists turns the EVENT playlists of a finished live package into
// the VOD playlists ffmpeg writes otherwise.
func finishPlaylists(dir string) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer func() { _ = root.Close() }()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !strings.HasSuffix(entry.Name(), ".m3u8") || entry.Name() == "master.m3u8" {
			continue
		}
		text, err := root.ReadFile(entry.Name())
		if err != nil {
			return err
		}
		if !bytes.Contains(text, []byte("#EXT-X-ENDLIST")) {
			return fmt.Errorf("%s did not end", entry.Name())
		}
		text = bytes.Replace(text, []byte("#EXT-X-PLAYLIST-TYPE:EVENT"), []byte("#EXT-X-PLAYLIST-TYPE:VOD"), 1)
		if err := root.WriteFile(entry.Name(), text, 0o600); err != nil {
			return err
		}
	}
	return nil
}

// liveDuration is how long a package's video playlist lasts, for a source
// whose probe, read front to back, did not say (MPEG-TS).
func liveDuration(dir string) (*float64, error) {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, err
	}
	defer func() { _ = root.Close() }()
	text, err := root.ReadFile("main.m3u8")
	if err != nil {
		return nil, err
	}
	_, seconds := playlistFiles(string(text))
	if seconds <= 0 {
		return nil, errors.New("the package has no segments")
	}
	return &seconds, nil
}

// readerAt reads at an offset of a seekable object, one read at a time.
type readerAt struct{ io.ReadSeeker }

func (r readerAt) ReadAt(p []byte, offset int64) (int, error) {
	if _, err := r.Seek(offset, io.SeekStart); err != nil {
		return 0, err
	}
	return io.ReadFull(r.ReadSeeker, p)
}
