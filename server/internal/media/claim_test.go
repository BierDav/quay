package media

import (
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

// TestClaimPutsSeasonsWithNothingReadyFirst: the first episode of a season
// with nothing ready yet is packaged before older uploads of a season that
// already plays, so it does not wait for the whole batch ahead of it.
func TestClaimPutsSeasonsWithNothingReadyFirst(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()

	show, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: 1, OriginalTitle: "Show", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
	})
	if err != nil {
		t.Fatal(err)
	}
	episodeOf := func(season, number int32) uuid.UUID {
		t.Helper()
		seasonID, seasonErr := q.UpsertSeason(ctx, sqlcgen.UpsertSeasonParams{TitleID: show.ID, Number: season})
		if seasonErr != nil {
			t.Fatal(seasonErr)
		}
		id, episodeErr := q.UpsertEpisode(ctx, sqlcgen.UpsertEpisodeParams{SeasonID: seasonID, TitleID: show.ID, Number: number})
		if episodeErr != nil {
			t.Fatal(episodeErr)
		}
		return id
	}
	video := func(episode uuid.UUID, state string, age string) uuid.UUID {
		t.Helper()
		var id uuid.UUID
		if insertErr := db.Pool().QueryRow(ctx, `INSERT INTO videos (title_id, episode_id, state, size_bytes, file_name, created_at)
			VALUES ($1, $2, $3, 1000, 'episode.mkv', now() - $4::interval) RETURNING id`,
			show.ID, episode, state, age).Scan(&id); insertErr != nil {
			t.Fatal(insertErr)
		}
		return id
	}
	claim := func() uuid.UUID {
		t.Helper()
		job, claimErr := q.ClaimVideo(ctx, uuid.New())
		if claimErr != nil {
			t.Fatal(claimErr)
		}
		return job.ID
	}

	video(episodeOf(1, 1), "ready", "3 hours")
	secondOfFirst := video(episodeOf(1, 2), "queued", "2 hours")
	thirdOfFirst := video(episodeOf(1, 3), "queued", "90 minutes")
	firstOfSecond := video(episodeOf(2, 1), "queued", "1 hour")

	if got := claim(); got != firstOfSecond {
		t.Fatalf("claimed %s first, want the new season's first episode %s", got, firstOfSecond)
	}
	if got := claim(); got != secondOfFirst {
		t.Fatalf("claimed %s second, want the oldest upload %s", got, secondOfFirst)
	}
	if got := claim(); got != thirdOfFirst {
		t.Fatalf("claimed %s third, want %s", got, thirdOfFirst)
	}
}

func TestClaimVideoMixesCompleteAndGrowingSources(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	add := func(n int32, state string, received int64) uuid.UUID {
		t.Helper()
		title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: model.TitleKindMovie, TmdbID: n, OriginalTitle: "Film", OriginalLanguage: "en", Genres: model.LocalizedTextList{},
		})
		if err != nil {
			t.Fatal(err)
		}
		var id uuid.UUID
		err = db.Pool().QueryRow(ctx, `INSERT INTO videos (title_id, state, size_bytes, received_bytes, file_name, created_at)
            VALUES ($1, $2, 1000, $3, 'film.mkv', now() - $4::int * interval '1 hour') RETURNING id`,
			title.ID, state, received, n).Scan(&id)
		if err != nil {
			t.Fatal(err)
		}
		return id
	}
	add(5, "uploading", 0)
	fragment := add(4, "uploading", 100)
	if err := q.CreateFragmentUpload(ctx, fragment); err != nil {
		t.Fatal(err)
	}
	growing := add(3, "uploading", 100)
	complete := add(2, "queued", 1000)
	first, err := q.ClaimVideo(ctx, uuid.New())
	if err != nil || first.ID != growing || first.State != model.VideoStateUploading || first.LivePackaging == nil || !*first.LivePackaging {
		t.Fatalf("growing claim: %v %v %v", first.ID, first.State, err)
	}
	second, err := q.ClaimVideo(ctx, uuid.New())
	if err != nil || second.ID != complete || second.State != model.VideoStatePackaging {
		t.Fatalf("complete claim: %v %v %v", second.ID, second.State, err)
	}
	if extra, claimErr := q.ClaimVideo(ctx, uuid.New()); !store.IsNotFound(claimErr) {
		t.Fatalf("unexpected claim: %v %v", extra.ID, claimErr)
	}
}
