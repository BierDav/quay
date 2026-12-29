package catalog

import (
	"cmp"
	"fmt"
	"slices"
	"time"

	"github.com/BierDav/quay/server/internal/tmdb"
	"github.com/BierDav/quay/server/internal/tvdb"
)

// complete fills the gaps in a season of TMDB's from TheTVDB's episodes: names, plots, dates and lengths TMDB lacks,
// and the episodes that follow its last one while the season is running. What TMDB has stays, and so does its
// numbering: a season the two number differently is left alone.
func complete(show tmdb.Show, en, de *tmdb.Season, others []tvdb.Episode) {
	// Everyone numbers specials their own way.
	if en.Number == 0 {
		return
	}
	others = slices.DeleteFunc(slices.Clone(others), func(item tvdb.Episode) bool { return item.Season != en.Number })
	slices.SortFunc(others, func(a, b tvdb.Episode) int { return cmp.Compare(a.Number, b.Number) })
	if !sameNumbering(en.Episodes, others) {
		return
	}
	last, lastAired := int32(0), show.LastEpisode.AirDate
	english := make(map[int32]tmdb.Episode, len(en.Episodes))
	for _, item := range en.Episodes {
		english[item.Number] = item
		last, lastAired = max(last, item.Number), max(lastAired, item.AirDate)
	}
	german := make(map[int32]tmdb.Episode, len(de.Episodes))
	for _, item := range de.Episodes {
		german[item.Number] = item
	}
	for _, other := range others {
		if _, listed := english[other.Number]; !listed {
			// An earlier date means that TMDB lists the episode elsewhere, such as in another season.
			if !running(show, en.Number) || other.Number != last+1 || other.AirDate == "" || other.AirDate < lastAired {
				continue
			}
			last, lastAired = other.Number, other.AirDate
		}
		english[other.Number] = fill(english[other.Number], other, other.En, "Episode %d")
		german[other.Number] = fill(german[other.Number], other, other.De, "Folge %d")
	}
	en.Episodes, de.Episodes = byNumber(english), byNumber(german)
}

func fill(item tmdb.Episode, other tvdb.Episode, text tvdb.Text, unnamed string) tmdb.Episode {
	item.Number = other.Number
	if nameless(item.Name, other.Number) {
		item.Name = text.Name
		if nameless(item.Name, other.Number) {
			item.Name = fmt.Sprintf(unnamed, other.Number)
		}
	}
	item.Overview = cmp.Or(item.Overview, text.Overview)
	item.AirDate = cmp.Or(item.AirDate, other.AirDate)
	item.Runtime = cmp.Or(item.Runtime, other.Runtime)
	return item
}

// nameless reports whether name is only what a source puts in place of a name it doesn't know.
func nameless(name string, number int32) bool {
	return name == "" || name == "TBA" || name == fmt.Sprintf("Episode %d", number) || name == fmt.Sprintf("Folge %d", number)
}

// sameNumbering reports whether at least half of the episodes both sources date aired on the same day, give or take
// one for the time zone.
func sameNumbering(listed []tmdb.Episode, others []tvdb.Episode) bool {
	dates := make(map[int32]time.Time, len(others))
	for _, item := range others {
		if date := metadataDate(item.AirDate); date.Valid {
			dates[item.Number] = date.Time
		}
	}
	both, same := 0, 0
	for _, item := range listed {
		date := metadataDate(item.AirDate)
		other, ok := dates[item.Number]
		if !date.Valid || !ok {
			continue
		}
		both++
		if date.Time.Sub(other).Abs() <= 24*time.Hour {
			same++
		}
	}
	return 2*same >= both
}

// running reports whether season can get episodes TMDB doesn't list yet: it is the show's newest, or the next one.
func running(show tmdb.Show, season int32) bool {
	return season > 0 && season >= newestSeason(show) && show.Status != "Ended" && show.Status != "Canceled"
}

// newestSeason is the newest one with episodes: TMDB lists the next as soon as it is announced.
func newestSeason(show tmdb.Show) int32 {
	newest := int32(0)
	for _, season := range show.Seasons {
		if season.EpisodeCount > 0 {
			newest = max(newest, season.Number)
		}
	}
	return newest
}

func byNumber(episodes map[int32]tmdb.Episode) []tmdb.Episode {
	sorted := make([]tmdb.Episode, 0, len(episodes))
	for _, item := range episodes {
		sorted = append(sorted, item)
	}
	slices.SortFunc(sorted, func(a, b tmdb.Episode) int { return cmp.Compare(a.Number, b.Number) })
	return sorted
}
