package media

import (
	"context"
	"encoding/json"
	"io"
	"io/fs"
	"math"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// uploadStorage takes uploads and forgets their bytes.
type uploadStorage struct {
	Storage
}

func (uploadStorage) Put(_ context.Context, _ string, source io.Reader, _ int64, _ string) error {
	_, err := io.Copy(io.Discard, source)
	return err
}

func (uploadStorage) PutPart(_ context.Context, _, _ string, _ int, _ int64, source io.Reader) error {
	_, err := io.Copy(io.Discard, source)
	return err
}

func (uploadStorage) Complete(context.Context, string, string, int64, int64) error { return nil }

func (uploadStorage) Get(context.Context, string) (io.ReadSeekCloser, int64, time.Time, error) {
	return nil, 0, time.Time{}, fs.ErrNotExist
}

func (uploadStorage) Abort(context.Context, string, string) error { return nil }

func (uploadStorage) Remove(context.Context, string, bool) error { return nil }

// processingOf returns what clients see of video id while it is not ready, or nil once it has no row.
func processingOf(ctx context.Context, t *testing.T, db *store.Store, id uuid.UUID) *sqlcgen.VideoProcessing {
	t.Helper()
	row, err := db.Queries().GetVideoProcessing(ctx, id)
	if store.IsNotFound(err) {
		return nil
	}
	if err != nil {
		t.Fatal(err)
	}
	return &row
}

func wantProcessing(
	ctx context.Context, t *testing.T, db *store.Store, id uuid.UUID, state model.VideoState, fraction float64,
) {
	t.Helper()
	row := processingOf(ctx, t, db, id)
	if row == nil {
		t.Fatalf("video %s has no processing row, want %s", id, state)
	}
	gotStage, gotFraction := "", -1.0
	if row.Stage != nil {
		gotStage = *row.Stage
	}
	if row.Progress != nil {
		gotFraction = *row.Progress
	}
	if row.State != state || gotStage != "" || math.Abs(gotFraction-fraction) > 1e-9 {
		t.Fatalf("processing is %s/%q at %v, want %s with no stage at %v", row.State, gotStage, gotFraction, state, fraction)
	}
}

// uploadAll appends every part of video, checking the upload progress clients see after each.
func uploadAll(ctx context.Context, t *testing.T, db *store.Store, service *Service, video sqlcgen.Video, profile uuid.UUID) {
	t.Helper()
	for offset := int64(0); offset < video.SizeBytes; offset += ChunkSize {
		length := min(ChunkSize, video.SizeBytes-offset)
		if _, err := service.Append(ctx, video.ID, profile, offset, length, io.LimitReader(zeros{}, length)); err != nil {
			t.Fatal(err)
		}
		if offset+length < video.SizeBytes {
			wantProcessing(ctx, t, db, video.ID, model.VideoStateUploading, float64(offset+length)/float64(video.SizeBytes))
		}
	}
	wantProcessing(ctx, t, db, video.ID, model.VideoStateQueued, -1)
}

type zeros struct{}

func (zeros) Read(p []byte) (int, error) {
	clear(p)
	return len(p), nil
}

func TestProcessingFollowsAVideoUntilItIsReady(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	service := &Service{DB: db, Storage: uploadStorage{}}

	profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "ferry", Username: "ferry"})
	if err != nil {
		t.Fatal(err)
	}
	show, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 1, OriginalTitle: "Show", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	season, err := q.UpsertSeason(ctx, sqlcgen.UpsertSeasonParams{TitleID: show.ID, Number: 1})
	if err != nil {
		t.Fatal(err)
	}
	episode, err := q.UpsertEpisode(ctx, sqlcgen.UpsertEpisodeParams{SeasonID: season, TitleID: show.ID, Number: 1})
	if err != nil {
		t.Fatal(err)
	}
	upload := func(name string) sqlcgen.Video {
		video, createErr := service.Create(ctx, UploadRequest{
			TitleID: show.ID, EpisodeID: &episode, ProfileID: profile.ID, FileName: name, Size: 2*ChunkSize + 1000,
		})
		if createErr != nil {
			t.Fatal(createErr)
		}
		// The file has arrived: clients see it from now on.
		wantProcessing(ctx, t, db, video.ID, model.VideoStateUploading, 0)
		if row := processingOf(ctx, t, db, video.ID); row.TitleID != show.ID || row.EpisodeID == nil || *row.EpisodeID != episode {
			t.Fatalf("processing row is for %s/%v, want episode %s", row.TitleID, row.EpisodeID, episode)
		}
		uploadAll(ctx, t, db, service, video, profile.ID)
		return video
	}
	claim := func(id uuid.UUID) uuid.UUID {
		attempt := uuid.New()
		job, claimErr := q.ClaimVideo(ctx, attempt)
		if claimErr != nil || job.ID != id {
			t.Fatalf("claim %s: got %s, %v", id, job.ID, claimErr)
		}
		wantProcessing(ctx, t, db, id, model.VideoStatePackaging, -1)
		return attempt
	}

	first := upload("first.mkv")
	for attempt := 1; attempt <= 3; attempt++ {
		packaging := claim(first.ID)

		if _, failErr := q.MarkPackagingFailure(ctx, sqlcgen.MarkPackagingFailureParams{
			ID: first.ID, PackagingID: &packaging, Reason: "Video packaging failed", Final: attempt == 3,
		}); failErr != nil {
			t.Fatal(failErr)
		}
		if attempt < 3 {
			wantProcessing(ctx, t, db, first.ID, model.VideoStateQueued, -1)
		}
	}
	wantProcessing(ctx, t, db, first.ID, model.VideoStateFailed, -1)

	// Sent again, the episode is ready: its processing row and the failed one go.
	second := upload("second.mkv")
	wantProcessing(ctx, t, db, first.ID, model.VideoStateFailed, -1)
	packaging := claim(second.ID)
	prefix := videoPrefix(second.ID) + "/" + packaging.String()
	job := sqlcgen.ClaimVideoRow{ID: second.ID, TitleID: show.ID, EpisodeID: &episode}
	out := sqlcgen.FinishPackagedVideoParams{
		ID: second.ID, PackagingID: &packaging, S3Prefix: &prefix, PackageBytes: 1,
		Audio: model.TrackList{}, Subtitles: model.TrackList{},
	}
	if err = service.finishPackage(ctx, job, out); err != nil {
		t.Fatal(err)
	}
	if processingOf(ctx, t, db, second.ID) != nil || processingOf(ctx, t, db, first.ID) != nil {
		t.Fatal("a ready episode still shows processing")
	}

	// A film's upload shows without an episode and goes with the video.
	movie, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindMovie, TmdbID: 2, OriginalTitle: "Film", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	film, err := service.Create(ctx, UploadRequest{TitleID: movie.ID, ProfileID: profile.ID, FileName: "film.mkv", Size: 10})
	if err != nil {
		t.Fatal(err)
	}
	if row := processingOf(ctx, t, db, film.ID); row == nil || row.TitleID != movie.ID || row.EpisodeID != nil {
		t.Fatalf("film processing row %+v", row)
	}
	if err = service.Delete(ctx, film.ID); err != nil {
		t.Fatal(err)
	}
	if processingOf(ctx, t, db, film.ID) != nil {
		t.Fatal("a deleted upload still shows processing")
	}
}

func TestPackagingProgressIsDeliveredWithoutUpdatingTheRow(t *testing.T) {
	t.Parallel()
	f := newUploadFixture(t)
	video := f.create(t, "test.mkv", []byte{1})
	f.send(t, video, []byte{1}, 0, 1, 0)
	attempt := uuid.New()
	if _, err := f.db.Queries().ClaimVideo(f.ctx, attempt); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(f.ctx, 5*time.Second)
	defer cancel()
	conn, err := pgx.ConnectConfig(ctx, f.db.Pool().Config().ConnConfig)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close(ctx) }()
	if _, listenErr := conn.Exec(ctx, "LISTEN quay_packaging_progress"); listenErr != nil {
		t.Fatal(listenErr)
	}
	fraction := 0.61
	if recordErr := f.service.recordPackaging(video.ID, attempt)(ctx, stageEncoding, &fraction); recordErr != nil {
		t.Fatal(recordErr)
	}
	notification, err := conn.WaitForNotification(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var update packagingUpdate
	if err := json.Unmarshal([]byte(notification.Payload), &update); err != nil {
		t.Fatal(err)
	}
	feed := NewProcessingFeed()
	feed.updates[attempt] = update
	if err := feed.refresh(ctx, f.db); err != nil {
		t.Fatal(err)
	}
	snapshot, _ := feed.Current()
	var rows []processingStatus
	if err := json.Unmarshal(snapshot, &rows); err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].ID != video.ID || rows[0].Stage == nil || *rows[0].Stage != stageEncoding ||
		rows[0].Progress == nil || *rows[0].Progress != fraction {
		t.Fatalf("processing snapshot = %s", snapshot)
	}
	wantProcessing(ctx, t, f.db, video.ID, model.VideoStatePackaging, -1)
}
