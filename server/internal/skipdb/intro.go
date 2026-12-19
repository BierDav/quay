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
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

const (
	segmentsURL       = "https://api.skipdb.tv/api/segments"
	refreshInterval   = 30 * time.Minute
	retryInterval     = 10 * time.Minute
	scanInterval      = 2 * time.Minute
	maxLookupsPerScan = 100
)

var imdbID = regexp.MustCompile("^tt[0-9]{6,10}$")

type lookup struct {
	imdb            string
	season, episode int32
	isEpisode       bool
	duration        int64 // SkipDB rounds the requested duration to whole seconds.
}

type segment struct {
	Start  float64 `json:"start_ms"`
	End    float64 `json:"end_ms"`
	Offset float64 `json:"offset_ms"`
	Match  string  `json:"match"`
}

type segments struct {
	Intro *segment `json:"intro"`
	Outro *segment `json:"outro"`
}

type cachedSegments struct {
	segments  segments
	refreshAt time.Time
	failed    bool
}

// Run refreshes intro and outro timings for ready videos through the live SkipDB API.
func Run(ctx context.Context, db *store.Store, logger *slog.Logger) {
	scan := time.NewTicker(scanInterval)
	defer scan.Stop()
	// Pace requests below SkipDB's published limit of 120 per minute.
	pace := time.NewTicker(time.Second)
	defer pace.Stop()
	client := &http.Client{Timeout: 10 * time.Second}
	cache := make(map[lookup]cachedSegments)
	for ctx.Err() == nil {
		if err := syncMarkers(ctx, db.Queries(), client, pace.C, cache); err != nil && ctx.Err() == nil {
			logger.Warn("could not refresh SkipDB markers", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-scan.C:
		}
	}
}

func fetch(ctx context.Context, client *http.Client, endpoint string, key lookup) (segments, error) {
	params := url.Values{
		"imdb_id":  {key.imdb},
		"duration": {strconv.FormatInt(key.duration, 10)},
		"adjust":   {"greedy"},
	}
	if key.isEpisode {
		params.Set("season", strconv.Itoa(int(key.season)))
		params.Set("episode", strconv.Itoa(int(key.episode)))
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint+"?"+params.Encode(), nil)
	if err != nil {
		return segments{}, err
	}
	response, err := client.Do(req)
	if err != nil {
		return segments{}, err
	}
	defer func() { _ = response.Body.Close() }()
	if response.StatusCode != http.StatusOK {
		return segments{}, fmt.Errorf("SkipDB API returned HTTP %d", response.StatusCode)
	}
	var payload struct {
		Segments map[string]*segment `json:"segments"`
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&payload); err != nil {
		return segments{}, err
	}
	intro, hasIntro := payload.Segments["intro"]
	outro, hasOutro := payload.Segments["outro"]
	if !hasIntro || !hasOutro {
		return segments{}, errors.New("SkipDB response is missing intro or outro data")
	}
	return segments{Intro: intro, Outro: outro}, nil
}

func syncMarkers(ctx context.Context, q *sqlcgen.Queries, client *http.Client, pace <-chan time.Time,
	cache map[lookup]cachedSegments,
) error {
	slots, err := q.ListIntroSlots(ctx)
	if err != nil {
		return err
	}
	keys := make(map[lookup]bool)
	for _, slot := range slots {
		keys[slotLookup(slot)] = true
	}
	for key := range cache {
		if !keys[key] {
			delete(cache, key)
		}
	}
	// Refresh the oldest lookups first, including newly discovered videos.
	slices.SortStableFunc(slots, func(a, b sqlcgen.ListIntroSlotsRow) int {
		return cache[slotLookup(a)].refreshAt.Compare(cache[slotLookup(b)].refreshAt)
	})
	remaining := maxLookupsPerScan
	for _, slot := range slots {
		key := slotLookup(slot)
		if !imdbID.MatchString(key.imdb) || key.season > 100_000 || key.episode > 100_000 {
			continue
		}
		entry := cache[key]
		if !time.Now().Before(entry.refreshAt) {
			if remaining == 0 {
				continue
			}
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-pace:
			}
			data, err := fetch(ctx, client, segmentsURL, key)
			if err != nil {
				// Leave the stored markers alone and let other videos go first on the next scan.
				cache[key] = cachedSegments{refreshAt: time.Now().Add(retryInterval), failed: true}
				return err
			}
			remaining--
			entry = cachedSegments{segments: data, refreshAt: time.Now().Add(refreshInterval)}
			cache[key] = entry
		}
		if entry.failed {
			continue
		}
		if err := syncSlot(ctx, q, slot, entry.segments, key.duration); err != nil {
			return err
		}
	}
	return nil
}

func slotLookup(slot sqlcgen.ListIntroSlotsRow) lookup {
	return lookup{
		imdb:      *slot.ImdbID,
		season:    slot.Season,
		episode:   slot.Episode,
		isEpisode: slot.IsEpisode,
		duration:  int64(math.Round(*slot.DurationSeconds)),
	}
}

func syncSlot(ctx context.Context, q *sqlcgen.Queries, slot sqlcgen.ListIntroSlotsRow, data segments,
	duration int64,
) error {
	length := *slot.DurationSeconds * 1_000
	start, end, ok := match(data.Intro, length, duration, false)
	var err error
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
	start, end, ok = match(data.Outro, length, duration, true)
	if ok {
		return q.UpsertCommunityOutro(ctx, sqlcgen.UpsertCommunityOutroParams{
			VideoID: slot.ID, StartSeconds: start / 1_000, EndSeconds: end / 1_000,
		})
	}
	if slot.HasCommunityOutro {
		return q.RemoveCommunityOutro(ctx, slot.ID)
	}
	return nil
}

func match(s *segment, length float64, duration int64, outro bool) (start, end float64, ok bool) {
	if s == nil {
		return 0, 0, false
	}
	start, end = s.Start, s.End
	switch s.Match {
	case "exact", "shifted":
		// These timestamps are already aligned by SkipDB.
	case "out-of-range":
		// For an unadjusted match the offset gives us the original cut's duration.
		const palScale = 23.976 / 25
		sourceLength := float64(duration)*1_000 - s.Offset
		offset := length - sourceLength
		switch {
		case math.Abs(length-sourceLength*palScale) <= 2_000:
			start, end = start*palScale, end*palScale
		case math.Abs(offset) <= 30_000:
			start, end = start+offset, end+offset
		default:
			return 0, 0, false
		}
	default: // No comparable source duration.
		return 0, 0, false
	}
	start = max(0, start)
	if outro {
		end = min(end, length)
	}
	if start >= end || (!outro && end >= length) {
		return 0, 0, false
	}
	return start, end, true
}
