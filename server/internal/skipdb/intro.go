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

// segments holds SkipDB's best match for each kind of skip; nil for none.
type segments map[model.MarkerKind]*segment

var kinds = []model.MarkerKind{
	model.MarkerKindIntro, model.MarkerKindRecap, model.MarkerKindOutro, model.MarkerKindPreview,
}

type cachedSegments struct {
	segments  segments
	refreshAt time.Time
	failed    bool
}

// Run refreshes skip times for ready videos through the live SkipDB API.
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
		return nil, err
	}
	response, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = response.Body.Close() }()
	if response.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("SkipDB API returned HTTP %d", response.StatusCode)
	}
	var payload struct {
		Segments segments `json:"segments"`
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&payload); err != nil {
		return nil, err
	}
	_, hasIntro := payload.Segments[model.MarkerKindIntro]
	_, hasOutro := payload.Segments[model.MarkerKindOutro]
	if !hasIntro || !hasOutro {
		return nil, errors.New("SkipDB response is missing intro or outro data")
	}
	return payload.Segments, nil
}

func syncMarkers(ctx context.Context, q *sqlcgen.Queries, client *http.Client, pace <-chan time.Time,
	cache map[lookup]cachedSegments,
) error {
	slots, err := q.ListSkipSlots(ctx)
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
	slices.SortStableFunc(slots, func(a, b sqlcgen.ListSkipSlotsRow) int {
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

func slotLookup(slot sqlcgen.ListSkipSlotsRow) lookup {
	return lookup{
		imdb:      *slot.ImdbID,
		season:    slot.Season,
		episode:   slot.Episode,
		isEpisode: slot.IsEpisode,
		duration:  int64(math.Round(*slot.DurationSeconds)),
	}
}

func syncSlot(ctx context.Context, q *sqlcgen.Queries, slot sqlcgen.ListSkipSlotsRow, data segments,
	duration int64,
) error {
	length := *slot.DurationSeconds * 1_000
	for _, kind := range kinds {
		start, end, ok := match(data[kind], length, duration, kind.RunsToEnd())
		var err error
		if ok {
			err = q.UpsertCommunityMarker(ctx, sqlcgen.UpsertCommunityMarkerParams{
				VideoID: slot.ID, Kind: kind, StartSeconds: start / 1_000, EndSeconds: end / 1_000,
			})
		} else if slices.Contains(slot.CommunityKinds, string(kind)) {
			err = q.RemoveMarkerBySource(ctx, sqlcgen.RemoveMarkerBySourceParams{
				VideoID: slot.ID, Kind: kind, Source: model.MarkerSourceSkipDB,
			})
		}
		if err != nil {
			return err
		}
	}
	return nil
}

func match(s *segment, length float64, duration int64, toEnd bool) (start, end float64, ok bool) {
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
	if toEnd {
		end = min(end, length)
	}
	if start >= end || (!toEnd && end >= length) {
		return 0, 0, false
	}
	return start, end, true
}
