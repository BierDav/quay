package media

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"math"
	"path"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Archive keeps a copy of every packaged video outside S3 (Google Drive).
// Each package is one pack file: its files back to back, in name order.
type Archive interface {
	Upload(ctx context.Context, name string, size int64, source io.Reader) (string, error)
	Range(ctx context.Context, id string, offset, length int64) (io.ReadCloser, error)
	Delete(ctx context.Context, id string) error
}

const (
	archiveRetryDelay  = 10 * time.Minute
	restoreConcurrency = 16
	cachePollInterval  = 2 * time.Second
	// A restore never evicts a package played (or archived) this recently:
	// with room for only one of them, the episode someone plays and the next
	// one restored for it evicted each other in turn, copying 1.7 GB from
	// Drive every 90 seconds (2026-12-17). Without room, it plays from Drive.
	restoreSparesPlayed = 2 * time.Hour
)

var packageContentTypes = map[string]string{
	".m3u8": "application/vnd.apple.mpegurl", ".mp4": "video/mp4", ".m4s": "video/iso.segment", ".vtt": "text/vtt",
}

func packageContentType(name string) string {
	return packageContentTypes[path.Ext(name)]
}

type packEntry struct {
	name         string
	offset, size int64
}

// runArchive copies ready packages to the archive and deletes archived files
// of removed videos.
func (s *Service) runArchive(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	retryAt := map[uuid.UUID]time.Time{}
	for ctx.Err() == nil {
		s.cleanArchive(ctx, logger)
		var skip []uuid.UUID
		for id, at := range retryAt {
			if time.Now().Before(at) {
				skip = append(skip, id)
			} else {
				delete(retryAt, id)
			}
		}
		id, worked, err := s.archiveNext(ctx, skip, logger)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not archive package, will retry", "video_id", id, "error", err)
			retryAt[id] = time.Now().Add(archiveRetryDelay)
		}
		if worked && err == nil {
			continue
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// runRestore restores evicted packages someone plays.
func (s *Service) runRestore(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(cachePollInterval)
	defer ticker.Stop()
	for ctx.Err() == nil {
		restored, err := s.restoreNext(ctx, logger)
		if err != nil && ctx.Err() == nil {
			logger.Warn("could not restore package", "error", err)
		}
		if restored && err == nil {
			continue
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// runEvict evicts archived packages, least recently played first, to keep
// S3 within the storage limits. It runs apart from restores, which can take
// minutes, so uploads never wait on one.
func (s *Service) runEvict(ctx context.Context, logger *slog.Logger) {
	ticker := time.NewTicker(cachePollInterval)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if _, err := s.evictFor(ctx, 0, uuid.Nil, time.Time{}, logger); err != nil && ctx.Err() == nil {
			logger.Warn("could not evict packages", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// packEntries lists a package's files in pack order.
func (s *Service) packEntries(ctx context.Context, prefix string) ([]packEntry, int64, error) {
	objects, err := s.Storage.List(ctx, prefix)
	if err != nil {
		return nil, 0, fmt.Errorf("list package: %w", err)
	}
	entries := make([]packEntry, 0, len(objects))
	for key, size := range objects {
		name := strings.TrimPrefix(key, prefix+"/")
		if name == key || name == "" || strings.Contains(name, "/") || packageContentType(name) == "" {
			return nil, 0, fmt.Errorf("unexpected package object %q", key)
		}
		entries = append(entries, packEntry{name: name, size: size})
	}
	if len(entries) == 0 {
		return nil, 0, errors.New("package has no files")
	}
	slices.SortFunc(entries, func(a, b packEntry) int { return strings.Compare(a.name, b.name) })
	var total int64
	for i := range entries {
		entries[i].offset = total
		total += entries[i].size
	}
	return entries, total, nil
}

// archiveNext uploads the oldest ready package that has no archive yet.
func (s *Service) archiveNext(ctx context.Context, skip []uuid.UUID, logger *slog.Logger) (uuid.UUID, bool, error) {
	video, err := s.DB.Queries().FindUnarchivedVideo(ctx, skip)
	if store.IsNotFound(err) {
		return uuid.Nil, false, nil
	}
	if err != nil {
		return uuid.Nil, false, err
	}
	started := time.Now()
	prefix := *video.S3Prefix
	entries, total, err := s.packEntries(ctx, prefix)
	if err != nil {
		return video.ID, true, err
	}

	reader, writer := io.Pipe()
	copied := make(chan error, 1)
	go func() {
		copied <- s.writePack(ctx, prefix, entries, writer)
	}()
	fileID, err := s.Archive.Upload(ctx, video.ID.String()+".pack", total, reader)
	_ = reader.CloseWithError(errors.New("archive upload ended"))
	if copyErr := <-copied; err == nil && copyErr != nil {
		err = copyErr
	}
	if err != nil {
		return video.ID, true, fmt.Errorf("upload pack: %w", err)
	}

	err = s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		current, lockErr := q.LockVideo(ctx, video.ID)
		if lockErr != nil && !store.IsNotFound(lockErr) {
			return lockErr
		}
		if lockErr == nil && current.State == video.State && current.S3Prefix != nil && *current.S3Prefix == prefix {
			count, insertErr := q.InsertVideoArchive(ctx, sqlcgen.InsertVideoArchiveParams{
				VideoID: video.ID, ArchiveFileID: fileID, SizeBytes: total,
			})
			if insertErr != nil {
				return insertErr
			}
			if count == 1 {
				params := sqlcgen.InsertArchiveEntriesParams{VideoID: video.ID}
				for _, entry := range entries {
					params.Names = append(params.Names, entry.name)
					params.Offsets = append(params.Offsets, entry.offset)
					params.Sizes = append(params.Sizes, entry.size)
				}
				return q.InsertArchiveEntries(ctx, params)
			}
		}
		// The video changed or another worker archived it first.
		return q.ScheduleArchiveFileCleanup(ctx, fileID)
	})
	if err != nil {
		// COMMIT can succeed with its acknowledgement lost, so the pack may be
		// recorded. Leave it in Drive rather than risk deleting the only copy.
		return video.ID, true, fmt.Errorf("record archive (pack %s kept in Drive): %w", fileID, err)
	}
	logger.Info("archived package", "video_id", video.ID, "bytes", total, "files", len(entries),
		"archive_ms", time.Since(started).Milliseconds())
	return video.ID, true, nil
}

func (s *Service) writePack(ctx context.Context, prefix string, entries []packEntry, writer *io.PipeWriter) error {
	err := func() error {
		for _, entry := range entries {
			object, size, _, err := s.Storage.Get(ctx, prefix+"/"+entry.name)
			if err != nil {
				return fmt.Errorf("read %s: %w", entry.name, err)
			}
			if size != entry.size {
				_ = object.Close()
				return fmt.Errorf("package file %s changed size", entry.name)
			}
			_, err = io.CopyN(writer, object, size)
			_ = object.Close()
			if err != nil {
				return fmt.Errorf("copy %s: %w", entry.name, err)
			}
		}
		return nil
	}()
	_ = writer.CloseWithError(err)
	return err
}

var evictMu sync.Mutex

// evictFor removes archived packages from S3, least recently played first,
// until need more bytes fit within the storage limits. keep is never evicted,
// nor, when spare is set, a package played (or archived) since then.
func (s *Service) evictFor(ctx context.Context, need int64, keep uuid.UUID, spare time.Time, logger *slog.Logger) (bool, error) {
	if s.Limit <= 0 && s.CacheLimit <= 0 {
		return true, nil
	}
	playedBefore := spare
	if playedBefore.IsZero() {
		playedBefore = time.Now().Add(24 * time.Hour)
	}
	// The restore and eviction loops both evict; one at a time, so neither
	// removes a package the other has just restored.
	evictMu.Lock()
	defer evictMu.Unlock()
	used, err := s.DB.Queries().HotMediaBytes(ctx)
	if err != nil {
		return false, err
	}
	if need > 0 && s.full(used, need) {
		// Evict nothing for a restore that cannot fit even then.
		evictable, evictableErr := s.DB.Queries().EvictableMediaBytes(ctx, sqlcgen.EvictableMediaBytesParams{
			Keep: keep, PlayedBefore: playedBefore,
		})
		if evictableErr != nil {
			return false, evictableErr
		}
		if s.full(used, need-evictable) {
			return false, nil
		}
	}
	for ; s.full(used, need); used, err = s.DB.Queries().HotMediaBytes(ctx) {
		if err != nil {
			return false, err
		}
		var candidate sqlcgen.FindEvictionCandidateRow
		candidate, err = s.DB.Queries().FindEvictionCandidate(ctx, sqlcgen.FindEvictionCandidateParams{
			Keep: keep, PlayedBefore: playedBefore, CacheLimit: cmp.Or(s.CacheLimit, math.MaxInt64),
		})
		if store.IsNotFound(err) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		evicted, evictErr := s.evict(ctx, candidate)
		if evictErr != nil {
			return false, evictErr
		}
		if evicted {
			logger.Info("evicted package to the archive", "video_id", candidate.ID, "bytes", candidate.PackageBytes,
				"hot_bytes", used.Total-candidate.PackageBytes, "limit", s.Limit,
				"cached_bytes", used.Packages-candidate.PackageBytes, "cache_limit", s.CacheLimit)
		}
	}
	return err == nil, err
}

// full reports whether S3 is past a limit with more bytes of packages than used.
func (s *Service) full(used sqlcgen.HotMediaBytesRow, more int64) bool {
	return (s.Limit > 0 && used.Total+more > s.Limit) || (s.CacheLimit > 0 && used.Packages+more > s.CacheLimit)
}

// evict marks the candidate package evicted and, in the same transaction,
// queues the removal of its S3 files, which runs only after the commit:
// playback reads the package from the archive before its files go (a file
// removed under a reader that still took it for S3 came back as an empty 200
// response), and a crash cannot leave files that no longer count against the
// limit. It reports false if the package was evicted or replaced since it was
// chosen.
func (s *Service) evict(ctx context.Context, candidate sqlcgen.FindEvictionCandidateRow) (bool, error) {
	var evicted bool
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if _, err := q.LockVideo(ctx, candidate.ID); err != nil { // as a package swap does
			if store.IsNotFound(err) {
				return nil
			}
			return err
		}
		count, err := q.MarkVideoEvicted(ctx, sqlcgen.MarkVideoEvictedParams{
			VideoID: candidate.ID, ArchiveFileID: candidate.ArchiveFileID, S3Prefix: candidate.S3Prefix,
		})
		if err != nil || count == 0 {
			return err
		}
		evicted = true
		if err := q.ResetFallbackWarm(ctx, candidate.ID); err != nil {
			return err
		}
		if candidate.S3Prefix == nil {
			return nil
		}
		return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: *candidate.S3Prefix, Prefix: true})
	})
	if err != nil {
		return false, fmt.Errorf("evict %s: %w", candidate.ID, err)
	}
	return evicted, nil
}

// restoreNext copies the most recently requested evicted package back to S3.
// Playback reads each file from the archive until its copy is complete.
func (s *Service) restoreNext(ctx context.Context, logger *slog.Logger) (bool, error) {
	q := s.DB.Queries()
	request, err := q.FindRestoreRequest(ctx)
	if store.IsNotFound(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	clear := func() error {
		return q.ClearRestoreRequest(ctx, sqlcgen.ClearRestoreRequestParams{
			VideoID: request.VideoID, RequestedAt: *request.RestoreRequestedAt,
		})
	}
	if request.S3Prefix == nil {
		return true, clear()
	}
	prefix := *request.S3Prefix
	// abandon removes a partial copy before it stops counting against the
	// limit; if removal fails, the restore stays marked and is tried again.
	abandon := func() error {
		cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Minute)
		defer cancel()
		if removeErr := s.Storage.Remove(cleanupCtx, prefix, true); removeErr != nil {
			return fmt.Errorf("remove partial restore: %w", removeErr)
		}
		return clear()
	}
	need := request.PackageBytes
	if request.RestoreStartedAt != nil { // already counted as in S3
		need = 0
	}
	fits, err := s.evictFor(ctx, need, request.VideoID, time.Now().Add(-restoreSparesPlayed), logger)
	if err != nil {
		return true, err
	}
	if !fits {
		logger.Info("no room to restore package; it plays from the archive", "video_id", request.VideoID)
		if request.RestoreStartedAt != nil { // an interrupted copy may have left objects
			return true, abandon()
		}
		return true, clear()
	}
	// From here the copy counts against the limit, for uploads and eviction alike.
	if startErr := q.MarkRestoreStarted(ctx, request.VideoID); startErr != nil {
		return true, startErr
	}
	started := time.Now()
	entries, err := q.ListArchiveEntries(ctx, sqlcgen.ListArchiveEntriesParams{
		VideoID: request.VideoID, ArchiveFileID: request.ArchiveFileID, PackagePrefix: prefix,
	})
	if err != nil {
		return true, err
	}
	sortForPlayback(entries)
	if copyErr := s.copyArchiveEntries(ctx, prefix, entries); copyErr != nil {
		return true, errors.Join(fmt.Errorf("restore %s: %w", request.VideoID, copyErr), abandon())
	}
	count, err := q.MarkVideoRestored(ctx, request.VideoID)
	if err != nil {
		return true, err
	}
	if count == 0 { // deleted while it was restored
		return true, s.Storage.Remove(ctx, prefix, true)
	}
	logger.Info("restored package from the archive", "video_id", request.VideoID, "files", len(entries),
		"bytes", request.PackageBytes, "restore_ms", time.Since(started).Milliseconds())
	return true, nil
}

func (s *Service) copyArchiveEntries(ctx context.Context, prefix string, entries []sqlcgen.ListArchiveEntriesRow) error {
	copies, copyCtx := errgroup.WithContext(ctx)
	copies.SetLimit(restoreConcurrency)
	for _, entry := range entries {
		if copyCtx.Err() != nil {
			break
		}
		copies.Go(func() error {
			body, readErr := s.Archive.Range(copyCtx, entry.ArchiveFileID, entry.ByteOffset, entry.SizeBytes)
			if readErr != nil {
				return fmt.Errorf("read %s: %w", entry.Name, readErr)
			}
			defer func() { _ = body.Close() }()
			return s.Storage.Put(copyCtx, prefix+"/"+entry.Name, body, entry.SizeBytes, packageContentType(entry.Name))
		})
	}
	if err := copies.Wait(); err != nil {
		return err
	}
	return ctx.Err()
}

// sortForPlayback orders a package's files the way a player reads them:
// playlists, init segments and subtitles first, then media segments by their
// place in the video, every rendition side by side. In name order all of one
// audio track's segments would come before the first video segment.
func sortForPlayback(entries []sqlcgen.ListArchiveEntriesRow) {
	slices.SortStableFunc(entries, func(a, b sqlcgen.ListArchiveEntriesRow) int {
		return cmp.Or(cmp.Compare(segmentNumber(a.Name), segmentNumber(b.Name)), strings.Compare(a.Name, b.Name))
	})
}

// segmentNumber is the number of a media segment ("segment-main-000042.m4s"
// is 42), or -1 for any other file.
func segmentNumber(name string) int {
	stem, ok := strings.CutSuffix(name, ".m4s")
	if !ok {
		return -1
	}
	number, err := strconv.Atoi(stem[strings.LastIndexByte(stem, '-')+1:])
	if err != nil {
		return -1
	}
	return number
}

// cleanArchive deletes archive files of removed videos.
func (s *Service) cleanArchive(ctx context.Context, logger *slog.Logger) {
	rows, err := s.DB.Queries().ListArchiveCleanup(ctx)
	if err != nil {
		if ctx.Err() == nil {
			logger.Warn("could not list archive cleanup", "error", err)
		}
		return
	}
	for _, row := range rows {
		if err := s.Archive.Delete(ctx, row.ArchiveFileID); err != nil {
			if ctx.Err() == nil {
				logger.Warn("archive cleanup will retry", "file", row.ArchiveFileID, "error", err)
			}
			continue
		}
		if err := s.DB.Queries().RemoveArchiveCleanup(ctx, row.ArchiveFileID); err != nil && ctx.Err() == nil {
			logger.Warn("could not record archive cleanup", "error", err)
		}
	}
}

// markPlayed keeps a played package in S3, restores it if it was evicted,
// and restores the next episode of the title as well.
func (s *Service) markPlayed(ctx context.Context, video sqlcgen.Video) error {
	q := s.DB.Queries()
	if err := q.MarkVideoPlayed(ctx, video.ID); err != nil {
		return err
	}
	if video.EpisodeID == nil {
		return nil
	}
	videos, err := q.ListReadyTitleVideos(ctx, video.TitleID)
	if err != nil {
		return err
	}
	for i, candidate := range videos {
		if candidate.ID == video.ID && i+1 < len(videos) {
			return q.PrefetchVideo(ctx, videos[i+1].ID)
		}
	}
	return nil
}

// openStreamFile reads one package file from S3, or from the archive while
// the package is evicted (or was evicted after the lookup).
func (s *Service) openStreamFile(ctx context.Context, video sqlcgen.Video, name string, start StreamStart) (io.ReadSeekCloser, time.Time, error) {
	key := *video.S3Prefix + "/" + name
	var archived *sqlcgen.GetStreamArchiveRow
	if s.Archive != nil {
		row, err := s.DB.Queries().GetStreamArchive(ctx, video.ID)
		switch {
		case err == nil:
			archived = &row
		case !store.IsNotFound(err):
			return nil, time.Time{}, err
		}
	}
	if archived == nil || archived.EvictedAt == nil {
		object, _, modified, err := s.openObject(ctx, key, start)
		if err == nil || archived == nil || !errors.Is(err, fs.ErrNotExist) {
			return object, modified, err
		}
	}
	entry, err := s.DB.Queries().GetArchiveEntry(ctx, sqlcgen.GetArchiveEntryParams{VideoID: video.ID, Name: name})
	if store.IsNotFound(err) {
		return nil, time.Time{}, fs.ErrNotExist
	}
	if err != nil {
		return nil, time.Time{}, err
	}
	if archived.EvictedAt != nil && archived.RestoreStartedAt != nil {
		// A restore copies files back one at a time. Serve completed copies
		// from S3 while the rest of the package still plays from Drive.
		object, size, modified, getErr := s.openObject(ctx, key, start)
		if getErr == nil && size == entry.SizeBytes {
			return object, modified, nil
		}
		if getErr == nil {
			_ = object.Close()
		}
	}
	return s.openArchivedFile(ctx, archived.ArchiveFileID, entry.ByteOffset, entry.SizeBytes, archived.ArchivedAt, start)
}

func (s *Service) openArchivedFile(ctx context.Context, id string, offset, size int64, modified time.Time, start StreamStart) (io.ReadSeekCloser, time.Time, error) {
	file := &archiveFile{ctx: ctx, archive: s.Archive, id: id, base: offset, size: size}
	// Open the read where the response starts, before its headers go out, so
	// a Drive failure is an error status rather than a truncated body.
	if at := start.at(file.size, modified); at > 0 && at < file.size {
		file.pos = at
	}
	if err := file.open(); err != nil {
		return nil, time.Time{}, err
	}
	return file, modified, nil
}

func (start StreamStart) at(size int64, modified time.Time) int64 {
	if start == nil {
		return 0
	}
	return start(size, modified)
}

// openedObjectBytes is how much of an S3 object openObject reads ahead.
const openedObjectBytes = 4 << 10

// openObject opens an S3 object and reads its first bytes from where the
// response begins. An object removed since the lookup (an eviction) then
// fails here, before the response status goes out, rather than after a 200
// with Content-Length set, which left the body empty and the connection
// broken.
func (s *Service) openObject(ctx context.Context, key string, at StreamStart) (io.ReadSeekCloser, int64, time.Time, error) {
	object, size, modified, err := s.Storage.Get(ctx, key)
	if err != nil {
		return nil, 0, time.Time{}, err
	}
	start := at.at(size, modified)
	if start < 0 || start >= size { // http.ServeContent answers 416, or the whole file
		start = 0
	}
	opened := &openedObject{ReadSeekCloser: object, size: size, headAt: start}
	if size > 0 {
		if start > 0 {
			_, err = object.Seek(start, io.SeekStart)
		}
		if err == nil {
			opened.head = make([]byte, min(size-start, openedObjectBytes))
			_, err = io.ReadFull(object, opened.head)
		}
		if err != nil {
			_ = object.Close()
			return nil, 0, time.Time{}, err
		}
		opened.next = start + int64(len(opened.head))
	}
	return opened, size, modified, nil
}

// openedObject serves the bytes openObject read ahead, then continues the
// object's own read; it seeks the object only for a read elsewhere.
type openedObject struct {
	io.ReadSeekCloser
	size   int64
	head   []byte
	headAt int64
	pos    int64
	next   int64 // where the object's own read continues
}

func (o *openedObject) Read(p []byte) (int, error) {
	if o.pos >= o.size {
		return 0, io.EOF
	}
	if o.pos >= o.headAt && o.pos < o.headAt+int64(len(o.head)) {
		n := copy(p, o.head[o.pos-o.headAt:])
		o.pos += int64(n)
		return n, nil
	}
	if o.pos != o.next {
		if _, err := o.ReadSeekCloser.Seek(o.pos, io.SeekStart); err != nil {
			return 0, err
		}
		o.next = o.pos
	}
	n, err := o.ReadSeekCloser.Read(p)
	o.pos += int64(n)
	o.next = o.pos
	return n, err
}

func (o *openedObject) Seek(offset int64, whence int) (int64, error) {
	next := offset
	switch whence {
	case io.SeekStart:
	case io.SeekCurrent:
		next += o.pos
	case io.SeekEnd:
		next += o.size
	default:
		return o.pos, errors.New("invalid whence")
	}
	if next < 0 {
		return o.pos, errors.New("negative position")
	}
	o.pos = next
	return next, nil
}

// archiveFile reads one file of a pack, opening a ranged read lazily so
// http.ServeContent can seek without network round trips.
type archiveFile struct {
	ctx        context.Context //nolint:containedctx // Bound to one HTTP request.
	archive    Archive
	id         string
	base, size int64
	pos        int64
	body       io.ReadCloser
	bodyPos    int64 // where body continues
}

func (f *archiveFile) open() error {
	body, err := f.archive.Range(f.ctx, f.id, f.base+f.pos, f.size-f.pos)
	if err != nil {
		return err
	}
	f.body, f.bodyPos = body, f.pos
	return nil
}

func (f *archiveFile) Read(p []byte) (int, error) {
	if f.pos >= f.size {
		return 0, io.EOF
	}
	if f.body != nil && f.bodyPos != f.pos {
		_ = f.body.Close()
		f.body = nil
	}
	if f.body == nil {
		if err := f.open(); err != nil {
			return 0, err
		}
	}
	n, err := f.body.Read(p)
	f.pos += int64(n)
	f.bodyPos = f.pos
	if errors.Is(err, io.EOF) && f.pos < f.size {
		err = io.ErrUnexpectedEOF
	}
	return n, err
}

func (f *archiveFile) Seek(offset int64, whence int) (int64, error) {
	next := offset
	switch whence {
	case io.SeekStart:
	case io.SeekCurrent:
		next += f.pos
	case io.SeekEnd:
		next += f.size
	default:
		return f.pos, errors.New("invalid whence")
	}
	if next < 0 {
		return f.pos, errors.New("negative position")
	}
	f.pos = next
	return next, nil
}

func (f *archiveFile) Close() error {
	if f.body == nil {
		return nil
	}
	return f.body.Close()
}
