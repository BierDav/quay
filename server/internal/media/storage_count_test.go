package media

import (
	"testing"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestStorageOfArchivedPackages(t *testing.T) {
	t.Parallel()
	f := newConverterFixture(t)
	q, ctx := f.q, t.Context()
	seconds := 60.0
	ready := func(tmdb int32) sqlcgen.Video {
		out := sqlcgen.FinishPackagedVideoParams{
			DurationSeconds: &seconds, Video: &model.VideoInfo{Codec: "hevc", Width: 1920, Height: 1080},
			Audio: model.TrackList{}, Subtitles: model.TrackList{},
		}
		return storeReady(ctx, t, q, f.root, t.TempDir(), out, tmdb)
	}
	archive := func(video sqlcgen.Video, files map[string]int64) {
		t.Helper()
		if _, err := q.InsertVideoArchive(ctx, sqlcgen.InsertVideoArchiveParams{VideoID: video.ID, ArchiveFileID: uuid.NewString(), SizeBytes: 1}); err != nil {
			t.Fatal(err)
		}
		entries := sqlcgen.InsertArchiveEntriesParams{VideoID: video.ID}
		for name, size := range files {
			entries.Names, entries.Sizes = append(entries.Names, name), append(entries.Sizes, size)
			entries.Offsets = append(entries.Offsets, 0)
		}
		if err := q.InsertArchiveEntries(ctx, entries); err != nil {
			t.Fatal(err)
		}
	}
	full, single, unarchived := ready(1), ready(2), ready(3)
	archive(full, map[string]int64{
		"master.m3u8": 1, "main.m3u8": 2, "init-main.mp4": 4, "segment-main-000000.m4s": 1000,
		"fallback.m3u8": 1, "segment-fallback-000000.m4s": 200, "audio-0.m3u8": 1, "segment-audio-0-000000.m4s": 30,
		"eac3-0.m3u8": 1, "segment-eac3-0-000000.m4s": 60, "init-ac3-1.mp4": 5,
		"subtitles-0.vtt": 3, "subtitles-0.m3u8": 1,
	})
	// A fragmented upload puts the batch before the names; a package with one track keeps it with the picture.
	archive(single, map[string]int64{"part-0-segment-main-000000.m4s": 7, "part-0-segment-audio-0-000000.m4s": 2, "segment-000001.m4s": 5, "init.mp4": 1})

	if count, err := q.FillVideoStorage(ctx); err != nil || count != 2 {
		t.Fatalf("added up %d videos, %v", count, err)
	}
	for _, test := range []struct {
		video sqlcgen.Video
		want  *model.VideoStorage
	}{
		{full, &model.VideoStorage{Video: 1007, Small: 201, Stereo: 31, Surround: 66, Subtitles: 4}},
		{single, &model.VideoStorage{Video: 13, Stereo: 2}},
		{unarchived, nil},
	} {
		video, err := q.GetVideo(ctx, test.video.ID)
		if err != nil {
			t.Fatal(err)
		}
		if (video.Storage == nil) != (test.want == nil) || (test.want != nil && *video.Storage != *test.want) {
			t.Errorf("storage is %+v, want %+v", video.Storage, test.want)
		}
	}

	// Another package has other sizes, unknown until it is archived.
	if err := f.service.swapPackage(ctx, full, videoPrefix(full.ID)+"/new", 5, sqlcgen.FinishPackagedVideoParams{
		Video: full.Video, Audio: full.Audio, Subtitles: full.Subtitles,
	}, nil, nil, nil); err != nil {
		t.Fatal(err)
	}
	if video, err := q.GetVideo(ctx, full.ID); err != nil || video.Storage != nil {
		t.Errorf("the new package takes %+v, %v", video.Storage, err)
	}
	if count, err := q.FillVideoStorage(ctx); err != nil || count != 0 {
		t.Errorf("added up %d videos that are not archived, %v", count, err)
	}
}
