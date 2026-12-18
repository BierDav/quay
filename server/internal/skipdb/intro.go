package skipdb

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net/http"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const dumpURL = "https://github.com/SkipDB-TV/skipdb/releases/download/data-latest/skipdb-dump.json"

type episodeKey struct {
	IMDB    string
	Season  int32
	Episode int32
}

type segment struct {
	IMDB     string  `json:"imdb_id"`
	Season   int32   `json:"season"`
	Episode  int32   `json:"episode"`
	Kind     string  `json:"segment_type"`
	Status   string  `json:"status"`
	Start    float64 `json:"start_ms"`
	End      float64 `json:"end_ms"`
	Duration float64 `json:"duration_ms"`
	Score    float64 `json:"score"`
}

type introIndex map[episodeKey][]segment

// index holds the approved intros and outros of each episode slot.
type index struct {
	intros introIndex
	outros introIndex
}

// Run refreshes the public intro and outro index and matches ready videos
// without sending library or viewing activity to SkipDB.
func Run(ctx context.Context, db *store.Store, logger *slog.Logger) {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	var index *index
	var nextFetch time.Time
	for ctx.Err() == nil {
		if time.Now().After(nextFetch) {
			fresh, err := fetch(ctx)
			if err == nil {
				index = fresh
				nextFetch = time.Now().Add(24 * time.Hour)
			} else if ctx.Err() == nil {
				logger.Warn("could not refresh SkipDB intros", "error", err)
				nextFetch = time.Now().Add(15 * time.Minute)
			}
		}
		if index != nil {
			if err := syncIntros(ctx, db.Queries(), index); err != nil && ctx.Err() == nil {
				logger.Warn("could not update intro markers", "error", err)
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func fetch(ctx context.Context) (*index, error) {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, dumpURL, nil)
	if err != nil {
		return nil, err
	}
	response, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = response.Body.Close() }()
	if response.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("SkipDB dump returned HTTP %d", response.StatusCode)
	}
	var dump struct {
		Segments []segment `json:"segments"`
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 64<<20)).Decode(&dump); err != nil {
		return nil, err
	}
	if len(dump.Segments) == 0 {
		return nil, errors.New("SkipDB dump has no segments")
	}
	found := &index{intros: make(introIndex), outros: make(introIndex)}
	for _, s := range dump.Segments {
		if s.Status != "approved" || s.Start < 0 || s.End <= s.Start || s.Duration < s.End {
			continue
		}
		key := episodeKey{s.IMDB, s.Season, s.Episode}
		switch s.Kind {
		case "intro":
			found.intros[key] = append(found.intros[key], s)
		case "outro":
			found.outros[key] = append(found.outros[key], s)
		}
	}
	if len(found.intros) == 0 {
		return nil, errors.New("SkipDB dump has no usable intros")
	}
	return found, nil
}

func syncIntros(ctx context.Context, q *sqlcgen.Queries, index *index) error {
	slots, err := q.ListIntroSlots(ctx)
	if err != nil {
		return err
	}
	for _, slot := range slots {
		key := episodeKey{*slot.ImdbID, slot.Season, slot.Episode}
		length := *slot.DurationSeconds * 1_000
		if err = syncOutro(ctx, q, slot, index.outros[key], length); err != nil {
			return err
		}
		start, end, ok := match(index.intros[key], length)
		if ok {
			err = q.UpsertCommunityIntro(ctx, sqlcgen.UpsertCommunityIntroParams{
				VideoID: slot.ID, StartSeconds: start / 1_000, EndSeconds: end / 1_000,
			})
		} else if slot.HasCommunityIntro {
			err = q.RemoveIntroBySource(ctx, sqlcgen.RemoveIntroBySourceParams{VideoID: slot.ID, Source: model.MarkerSourceSkipDB})
		}
		if err != nil {
			return err
		}
	}
	return nil
}

// syncOutro keeps the SkipDB outro of slot in step with the dump; a manual
// one is never touched.
func syncOutro(ctx context.Context, q *sqlcgen.Queries, slot sqlcgen.ListIntroSlotsRow, candidates []segment,
	length float64,
) error {
	start, end, ok := matchOutro(candidates, length)
	switch {
	case ok:
		return q.UpsertCommunityOutro(ctx, sqlcgen.UpsertCommunityOutroParams{
			VideoID: slot.ID, StartSeconds: start / 1_000, EndSeconds: end / 1_000,
		})
	case slot.HasCommunityOutro:
		return q.RemoveCommunityOutro(ctx, slot.ID)
	}
	return nil
}

// matchOutro matches like match, except that credits may run to the video's
// very end: an outro that ends at or past it after aligning ends with it.
func matchOutro(candidates []segment, length float64) (start, end float64, found bool) {
	return matchSegment(candidates, length, true)
}

func match(candidates []segment, length float64) (start, end float64, found bool) {
	return matchSegment(candidates, length, false)
}

func matchSegment(candidates []segment, length float64, toEnd bool) (start, end float64, found bool) {
	const palScale = 23.976 / 25
	bestDistance := math.Inf(1)
	bestScore := math.Inf(-1)
	for _, s := range candidates {
		offset := length - s.Duration
		distance := math.Abs(offset)
		in, out := s.Start, s.End
		switch {
		case distance <= 2_000:
		case math.Abs(length-s.Duration*palScale) <= 2_000:
			in, out = in*palScale, out*palScale
			distance = math.Abs(length - s.Duration*palScale)
		case distance <= 30_000:
			in, out = max(0, in+offset), out+offset
		default:
			continue
		}
		if toEnd {
			out = min(out, length)
		}
		outside := in >= out || (!toEnd && out >= length)
		if outside || distance > bestDistance || (distance == bestDistance && s.Score <= bestScore) {
			continue
		}
		start, end, found = in, out, true
		bestDistance, bestScore = distance, s.Score
	}
	return start, end, found
}
