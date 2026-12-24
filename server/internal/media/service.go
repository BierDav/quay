package media

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/url"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	// ChunkSize is the maximum size of a tus PATCH and the part size of legacy uploads.
	ChunkSize = 64 * 1024 * 1024
	// MaxUploadSize is the largest supported source in bytes.
	MaxUploadSize = 256 << 30
)

var (
	// ErrUploadInput indicates an invalid slot, name, size or chunk.
	ErrUploadInput = errors.New("invalid video upload")
	// ErrUploadConflict indicates a conflicting file, offset or slot.
	ErrUploadConflict = errors.New("upload state changed or slot already has a pending upload")
	// ErrSlotBusy means another upload currently owns this slot.
	ErrSlotBusy = fmt.Errorf("upload slot busy: %w", ErrUploadConflict)
	// ErrAlreadyReady indicates a conditional upload found a playable video.
	ErrAlreadyReady = errors.New("video already available")
	// ErrStorageLimit indicates there is insufficient capacity for the upload.
	ErrStorageLimit = errors.New("media storage limit reached")
)

// Storage provides the private source and package object operations.
type Storage interface {
	PutPart(ctx context.Context, key, uploadID string, part int, size int64, source io.Reader) error
	Complete(ctx context.Context, key, uploadID string, total, chunkSize int64) error
	Abort(ctx context.Context, key, uploadID string) error
	Put(ctx context.Context, key string, source io.Reader, size int64, contentType string) error
	OpenSource(ctx context.Context, key string) (*url.URL, error)
	Get(ctx context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error)
	Remove(ctx context.Context, key string, prefix bool) error
	// List returns the size of every object under a package prefix, by key.
	List(ctx context.Context, prefix string) (map[string]int64, error)
}

// Service handles uploads, packages and playback.
type Service struct {
	DB      *store.Store
	Storage Storage
	// Limit bounds what S3 holds: packages, unfinished uploads and the
	// package of a running conversion. 0 is no limit.
	Limit     int64
	StreamKey []byte
	PublicURL string
	// Archive, when set, keeps every package on Google Drive as well; S3
	// then holds a cache of them within Limit and CacheLimit.
	Archive Archive
	// CacheLimit bounds the archived packages in S3 alone, so that Limit can
	// leave room for a large upload without the cache filling it. 0 is no limit.
	CacheLimit int64
	// PackageOnly makes RunWorker package videos only, leaving S3 cleanup,
	// archiving, restoring and evicting to the one worker without it: two
	// would upload a pack twice, restore a package twice, evict one the other
	// is restoring, or delete files a restore just wrote back.
	PackageOnly bool
	// VAAPIDevice is the graphics chip RunConverter encodes on, such as
	// /dev/dri/renderD128; empty encodes on the processor.
	VAAPIDevice string
	// FragmentScratch holds the staged opening and the current HLS output.
	FragmentScratch string

	// chunkBytes replaces ChunkSize in tests, so a live package can be made
	// from a small video sent in several chunks.
	chunkBytes int64
	// fallbackTime replaces maxFallbackTime in tests.
	fallbackTime time.Duration
}

func (s *Service) chunkSize() int64 {
	if s.chunkBytes > 0 {
		return s.chunkBytes
	}
	return ChunkSize
}

// UploadRequest identifies one video file and its catalogue slot.
type UploadRequest struct {
	TitleID       uuid.UUID
	EpisodeID     *uuid.UUID
	ProfileID     uuid.UUID
	FileName      string
	Size          int64
	Key           *string
	Metadata      string
	Fragmented    bool
	OnlyIfMissing bool
}

// sourceKey is where an upload made of one S3 multipart upload (before
// uploads were stored chunk by chunk) is assembled.
func sourceKey(id uuid.UUID) string {
	return "uploads/" + id.String()
}

// chunkPrefix holds an upload chunk by chunk, each chunk an object of its own
// that the worker can read as soon as it is stored. Not under sourceKey: on
// SeaweedFS an object and a folder cannot share a name.
func chunkPrefix(id uuid.UUID) string {
	return "uploads/" + id.String() + ".chunks"
}

func chunkKey(id uuid.UUID, index int64) string {
	return fmt.Sprintf("%s/%06d", chunkPrefix(id), index)
}

// offsetChunkKey keeps tus byte offsets distinct from the original aligned part indices.
func offsetChunkKey(id uuid.UUID, offset int64) string {
	return fmt.Sprintf("%s/offset-%012d", chunkPrefix(id), offset)
}

func videoPrefix(id uuid.UUID) string {
	return "videos/" + id.String()
}

func slotID(titleID uuid.UUID, episodeID *uuid.UUID) uuid.UUID {
	if episodeID != nil {
		return *episodeID
	}
	return titleID
}

// Create validates the slot and creates or resumes an upload reservation.
func (s *Service) Create(ctx context.Context, in UploadRequest) (sqlcgen.Video, error) {
	fileName := strings.TrimSpace(in.FileName)
	if fileName == "" || len(fileName) > 512 || strings.ContainsAny(fileName, "/\\\x00\r\n") ||
		in.Size < 1 || in.Size > MaxUploadSize || (in.Key != nil && (len(*in.Key) < 1 || len(*in.Key) > 128)) {
		return sqlcgen.Video{}, ErrUploadInput
	}

	id := uuid.New()
	var video sqlcgen.Video
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.LockMediaBudget(ctx); err != nil {
			return err
		}
		if err := q.LockMediaSlot(ctx, slotID(in.TitleID, in.EpisodeID)); err != nil {
			return err
		}
		if in.Key != nil {
			existing, err := q.GetUploadByClientKey(ctx, sqlcgen.GetUploadByClientKeyParams{UploadedBy: &in.ProfileID, ClientKey: in.Key})
			switch {
			case err == nil:
				if existing.TitleID != in.TitleID || slotID(in.TitleID, existing.EpisodeID) != slotID(in.TitleID, in.EpisodeID) ||
					existing.SizeBytes != in.Size || existing.FileName != fileName {
					return ErrUploadConflict
				}
				if existing.State == model.VideoStateUploading {
					_, modeErr := q.GetFragmentUpload(ctx, existing.ID)
					if modeErr != nil && !store.IsNotFound(modeErr) {
						return modeErr
					}
					if (modeErr == nil) != in.Fragmented {
						return ErrUploadConflict
					}
				}
				video = existing
				return saveUploadMetadata(ctx, q, video.ID, in.Metadata)
			case !store.IsNotFound(err):
				return err
			}
		}

		kind, err := q.GetTitleKind(ctx, in.TitleID)
		if err != nil {
			return err
		}
		if (kind == model.TitleKindShow) != (in.EpisodeID != nil) {
			return ErrUploadInput
		}
		if in.EpisodeID != nil {
			episodeTitle, lookupErr := q.GetEpisodeTitleID(ctx, *in.EpisodeID)
			if lookupErr != nil {
				return lookupErr
			}
			if episodeTitle != in.TitleID {
				return ErrUploadInput
			}
		}
		// Resolve retries first. The slot lock serializes this check with both
		// ordinary and fragmented publication until the reservation commits.
		if in.OnlyIfMissing {
			_, lookupErr := q.FindReadyVideoForSlot(ctx, sqlcgen.FindReadyVideoForSlotParams{TitleID: in.TitleID, EpisodeID: in.EpisodeID})
			if lookupErr == nil {
				return ErrAlreadyReady
			}
			if !store.IsNotFound(lookupErr) {
				return lookupErr
			}
		}
		busy, err := q.HasOtherActiveUpload(ctx, sqlcgen.HasOtherActiveUploadParams{TitleID: in.TitleID, EpisodeID: in.EpisodeID})
		if err != nil {
			return err
		}
		if busy {
			return ErrSlotBusy
		}
		if s.Limit > 0 {
			reserved, budgetErr := q.ReservedMediaBytes(ctx)
			if budgetErr != nil {
				return budgetErr
			}
			// Reserve the opening alongside the package until it can be published.
			staged := in.Size
			if in.Fragmented {
				staged = min(staged, maxFragmentHeadBytes)
			}
			need := in.Size + staged
			if need > s.Limit-reserved {
				return ErrStorageLimit
			}
		}
		video, err = q.InsertUpload(ctx, sqlcgen.InsertUploadParams{
			ID: id, TitleID: in.TitleID, EpisodeID: in.EpisodeID,
			FileName: fileName, SizeBytes: in.Size, UploadedBy: &in.ProfileID, ClientKey: in.Key,
		})
		if err != nil {
			return err
		}
		if in.Fragmented {
			if err := q.CreateFragmentUpload(ctx, video.ID); err != nil {
				return err
			}
		}
		return saveUploadMetadata(ctx, q, video.ID, in.Metadata)
	})
	return video, err
}

func saveUploadMetadata(ctx context.Context, q *sqlcgen.Queries, id uuid.UUID, metadata string) error {
	if metadata == "" {
		return nil
	}
	return q.SaveUploadMetadata(ctx, sqlcgen.SaveUploadMetadataParams{VideoID: id, Metadata: metadata})
}

// UploadStatus returns the durable upload offset to its uploader.
func (s *Service) UploadStatus(ctx context.Context, id, profileID uuid.UUID) (sqlcgen.Video, error) {
	video, err := s.DB.Queries().GetVideo(ctx, id)
	if err == nil && (video.UploadedBy == nil || *video.UploadedBy != profileID) {
		return sqlcgen.Video{}, pgx.ErrNoRows
	}
	return video, err
}

// Append stores one complete chunk and queues the file if the last chunk
// arrived. Each chunk is an object of its own, which a worker can read (and
// package) as soon as the offset past it is committed.
func (s *Service) Append(
	ctx context.Context, id, profileID uuid.UUID, offset, length int64, body io.Reader,
) (sqlcgen.Video, error) {
	upload, statusErr := s.UploadStatus(ctx, id, profileID)
	if statusErr != nil {
		return sqlcgen.Video{}, statusErr
	}
	_, modeErr := s.DB.Queries().GetFragmentUpload(ctx, id)
	if modeErr == nil {
		return s.appendFragments(ctx, upload, offset, length, body)
	}
	if !store.IsNotFound(modeErr) {
		return sqlcgen.Video{}, modeErr
	}
	var video sqlcgen.Video
	chunk := s.chunkSize()
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		// Serialize writes to the same chunk key without blocking the packager
		// from renewing its lease while the request body streams to S3.
		if lockErr := q.LockUpload(ctx, id); lockErr != nil {
			return lockErr
		}
		current, err := q.GetVideo(ctx, id)
		if err != nil {
			return err
		}
		if current.UploadedBy == nil || *current.UploadedBy != profileID {
			return pgx.ErrNoRows
		}
		video = current
		if current.State != model.VideoStateUploading || current.ReceivedBytes != offset {
			return ErrUploadConflict
		}
		remaining := current.SizeBytes - offset
		if offset < 0 || length < 0 || length > min(chunk, remaining) {
			return ErrUploadInput
		}
		if length == 0 {
			return nil
		}
		if current.S3UploadID != nil {
			if offset%ChunkSize != 0 || length != min(ChunkSize, remaining) {
				return ErrUploadInput
			}
			video, err = s.appendPart(ctx, q, current, offset, length, body)
			return err
		}
		// The range and offset commit together. Retrying an uncommitted write replaces the same object.
		if putErr := s.Storage.Put(ctx, offsetChunkKey(id, offset), body, length, "application/octet-stream"); putErr != nil {
			return putErr
		}
		if saveErr := q.SaveUploadChunk(ctx, sqlcgen.SaveUploadChunkParams{VideoID: id, StartBytes: offset, LengthBytes: length}); saveErr != nil {
			return saveErr
		}
		if offset+length == current.SizeBytes {
			video, err = q.QueueCompletedUpload(ctx, id)
			return err
		}
		video, err = q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: id, ReceivedBytes: offset + length})
		return err
	})
	return video, err
}

// appendPart continues an upload begun as one S3 multipart upload, before
// uploads were stored chunk by chunk, the way it began.
func (s *Service) appendPart(
	ctx context.Context, q *sqlcgen.Queries, current sqlcgen.Video, offset, length int64, body io.Reader,
) (sqlcgen.Video, error) {
	id, uploadID := current.ID, *current.S3UploadID
	complete := offset+length == current.SizeBytes
	// A previous attempt can have committed the object but not its database state.
	if complete && s.completedSource(ctx, current) {
		return q.QueueCompletedUpload(ctx, id)
	}
	if err := s.Storage.PutPart(ctx, sourceKey(id), uploadID, int(offset/ChunkSize)+1, length, body); err != nil {
		return current, err
	}
	if !complete {
		return q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: id, ReceivedBytes: offset + length})
	}
	if err := s.Storage.Complete(ctx, sourceKey(id), uploadID, current.SizeBytes, ChunkSize); err != nil {
		return current, err
	}
	return q.QueueCompletedUpload(ctx, id)
}

func (s *Service) completedSource(ctx context.Context, v sqlcgen.Video) bool {
	object, length, _, err := s.Storage.Get(ctx, sourceKey(v.ID))
	if err != nil {
		return false
	}
	_ = object.Close()
	return length == v.SizeBytes
}

// Delete removes a video from the catalogue and persists cleanup for its objects.
func (s *Service) Delete(ctx context.Context, id uuid.UUID) error {
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		video, err := q.GetVideo(ctx, id)
		if err != nil {
			return err
		}
		if lockErr := q.LockMediaSlot(ctx, slotID(video.TitleID, video.EpisodeID)); lockErr != nil {
			return lockErr
		}
		if lockErr := q.LockUpload(ctx, id); lockErr != nil {
			return lockErr
		}
		video, err = q.LockVideo(ctx, id)
		if err != nil {
			return err
		}
		if err := scheduleDelete(ctx, q, video); err != nil {
			return err
		}
		return q.DeleteVideo(ctx, id)
	})
}

func scheduleDelete(ctx context.Context, q *sqlcgen.Queries, video sqlcgen.Video) error {
	if err := q.RemoveFallback(ctx, video.ID); err != nil {
		return fmt.Errorf("schedule fallback cleanup: %w", err)
	}
	if err := q.ScheduleArchiveCleanup(ctx, video.ID); err != nil {
		return fmt.Errorf("schedule archive cleanup: %w", err)
	}
	if err := scheduleSourceCleanup(ctx, q, video.ID, video.S3UploadID); err != nil {
		return fmt.Errorf("schedule source cleanup: %w", err)
	}
	if err := q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: thumbnailRoot + video.ID.String(), Prefix: true}); err != nil {
		return fmt.Errorf("schedule thumbnail cleanup: %w", err)
	}
	return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: videoPrefix(video.ID), Prefix: true})
}

// scheduleSourceCleanup removes an upload: its chunks, or the multipart upload
// (uploadID, while unfinished) and object of one begun before chunks.
func scheduleSourceCleanup(ctx context.Context, q *sqlcgen.Queries, id uuid.UUID, uploadID *string) error {
	if err := q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: sourceKey(id), UploadID: uploadID}); err != nil {
		return err
	}
	return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: chunkPrefix(id), Prefix: true})
}
