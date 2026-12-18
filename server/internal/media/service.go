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
	// ChunkSize is the resumable upload part size. Only the last part can be shorter.
	ChunkSize = 64 * 1024 * 1024
	maxUpload = 256 << 30
)

var (
	// ErrUploadInput indicates an invalid slot, name, size or chunk.
	ErrUploadInput = errors.New("invalid video upload")
	// ErrUploadConflict indicates a conflicting file, offset or slot.
	ErrUploadConflict = errors.New("upload state changed or slot already has a pending upload")
	// ErrStorageLimit indicates there is insufficient capacity for the upload.
	ErrStorageLimit = errors.New("media storage limit reached")
)

// Storage provides the private source and package object operations.
type Storage interface {
	Begin(ctx context.Context, key string) (string, error)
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
	DB        *store.Store
	Storage   Storage
	Limit     int64
	StreamKey []byte
	PublicURL string
	// Archive, when set, keeps every package on Google Drive as well; S3
	// then holds a cache of them within Limit.
	Archive Archive
	// PackageOnly makes RunWorker package videos and clean up S3 objects
	// only, leaving archiving, restoring and evicting to the one worker
	// without it: two would upload a pack twice, restore a package twice, or
	// evict one the other is restoring.
	PackageOnly bool
}

// UploadRequest identifies one video file and its catalogue slot.
type UploadRequest struct {
	TitleID   uuid.UUID
	EpisodeID *uuid.UUID
	ProfileID uuid.UUID
	FileName  string
	Size      int64
	Key       *string
}

func sourceKey(id uuid.UUID) string {
	return "uploads/" + id.String()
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

// Create validates the slot and creates or resumes a multipart upload reservation.
func (s *Service) Create(ctx context.Context, in UploadRequest) (sqlcgen.Video, error) {
	fileName := strings.TrimSpace(in.FileName)
	if fileName == "" || len(fileName) > 512 || strings.ContainsAny(fileName, "/\\\x00\r\n") ||
		in.Size < 1 || in.Size > maxUpload || (in.Key != nil && (len(*in.Key) < 1 || len(*in.Key) > 128)) {
		return sqlcgen.Video{}, ErrUploadInput
	}

	id := uuid.New()
	var uploadID string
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
				video = existing
				return nil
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
		busy, err := q.HasOtherActiveUpload(ctx, sqlcgen.HasOtherActiveUploadParams{TitleID: in.TitleID, EpisodeID: in.EpisodeID})
		if err != nil {
			return err
		}
		if busy {
			return ErrUploadConflict
		}
		if s.Limit > 0 {
			reserved, budgetErr := q.ReservedMediaBytes(ctx)
			if budgetErr != nil {
				return budgetErr
			}
			if in.Size*2 > s.Limit-reserved {
				return ErrStorageLimit
			}
		}
		uploadID, err = s.Storage.Begin(ctx, sourceKey(id))
		if err != nil {
			return err
		}
		video, err = q.InsertUpload(ctx, sqlcgen.InsertUploadParams{
			ID: id, TitleID: in.TitleID, EpisodeID: in.EpisodeID, S3UploadID: &uploadID,
			FileName: fileName, SizeBytes: in.Size, UploadedBy: &in.ProfileID, ClientKey: in.Key,
		})
		return err
	})
	if err != nil && uploadID != "" {
		cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		// If COMMIT succeeded but its acknowledgement was lost, preserve that upload.
		if _, lookupErr := s.DB.Queries().GetVideo(cleanupCtx, id); store.IsNotFound(lookupErr) {
			_ = s.Storage.Abort(cleanupCtx, sourceKey(id), uploadID)
		}
	}
	return video, err
}

// UploadStatus returns the durable upload offset to its uploader.
func (s *Service) UploadStatus(ctx context.Context, id, profileID uuid.UUID) (sqlcgen.Video, error) {
	video, err := s.DB.Queries().GetVideo(ctx, id)
	if err == nil && (video.UploadedBy == nil || *video.UploadedBy != profileID) {
		return sqlcgen.Video{}, pgx.ErrNoRows
	}
	return video, err
}

// Append writes one complete part and queues the file if the last part arrived.
func (s *Service) Append(
	ctx context.Context, id, profileID uuid.UUID, offset, length int64, body io.Reader,
) (sqlcgen.Video, error) {
	var video sqlcgen.Video
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		current, err := q.LockVideo(ctx, id)
		if err != nil {
			return err
		}
		if current.UploadedBy == nil || *current.UploadedBy != profileID {
			return pgx.ErrNoRows
		}
		video = current
		if current.State != model.VideoStateUploading || current.ReceivedBytes != offset || current.S3UploadID == nil {
			return ErrUploadConflict
		}
		want := min(int64(ChunkSize), current.SizeBytes-offset)
		if offset < 0 || offset%ChunkSize != 0 || want <= 0 || length != want {
			return ErrUploadInput
		}
		uploadID := *current.S3UploadID
		complete := offset+length == current.SizeBytes
		if complete {
			// A previous attempt can have committed the object but not its database state.
			if exists := s.completedSource(ctx, current); exists {
				video, err = q.QueueCompletedUpload(ctx, id)
				return err
			}
		}
		if putErr := s.Storage.PutPart(ctx, sourceKey(id), uploadID, int(offset/ChunkSize)+1, length, body); putErr != nil {
			return putErr
		}
		if !complete {
			video, err = q.RaiseUploadOffset(ctx, sqlcgen.RaiseUploadOffsetParams{ID: id, ReceivedBytes: offset + length})
			return err
		}
		if completeErr := s.Storage.Complete(ctx, sourceKey(id), uploadID, current.SizeBytes, ChunkSize); completeErr != nil {
			return completeErr
		}
		video, err = q.QueueCompletedUpload(ctx, id)
		return err
	})
	return video, err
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
	if err := q.ScheduleArchiveCleanup(ctx, video.ID); err != nil {
		return fmt.Errorf("schedule archive cleanup: %w", err)
	}
	if err := q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{
		ObjectKey: sourceKey(video.ID), UploadID: video.S3UploadID,
	}); err != nil {
		return fmt.Errorf("schedule source cleanup: %w", err)
	}
	return q.ScheduleMediaCleanup(ctx, sqlcgen.ScheduleMediaCleanupParams{ObjectKey: videoPrefix(video.ID), Prefix: true})
}
