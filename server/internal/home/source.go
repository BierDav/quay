// Package home builds Quay's personalized home screen: a featured hero carousel and a nearly endless list of
// varied suggestion rows, each backed by a pageable catalog "source" that the apps can open as a full list.
package home

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"slices"
	"strconv"
	"strings"

	"github.com/BierDav/quay/server/internal/tmdb"
)

// ErrInvalidSource reports a catalog source string that is not part of the supported grammar.
var ErrInvalidSource = errors.New("invalid catalog source")

// A Source names one pageable TMDB list. Its string form is what rows hand to the apps for "see all":
//
//	trending/{all|movie|tv}/{day|week}
//	chart/movie/{popular|top_rated|now_playing|upcoming}
//	chart/tv/{popular|top_rated|on_the_air|airing_today}
//	recs/{movie|tv}/{tmdbId}       TMDB recommendations for a title
//	similar/{movie|tv}/{tmdbId}    TMDB "similar" titles
//	discover/{movie|tv}?{filters}  TMDB discover with allow-listed filters
//	person/{personId}              a person's films and shows
type Source struct {
	Kind   string // trending, chart, recs, similar, discover, person
	Media  string // movie, tv, all ("" for person)
	Arg    string // window, chart name, or numeric id
	Params url.Values
}

var (
	charts = map[string][]string{
		"movie": {"popular", "top_rated", "now_playing", "upcoming"},
		"tv":    {"popular", "top_rated", "on_the_air", "airing_today"},
	}
	discoverParams = []string{
		"with_genres", "without_genres", "with_original_language", "with_origin_country", "with_networks",
		"with_companies", "with_keywords", "sort_by", "vote_average.gte", "vote_count.gte", "vote_count.lte",
		"primary_release_date.gte", "primary_release_date.lte", "first_air_date.gte", "first_air_date.lte",
		"with_runtime.gte", "with_runtime.lte",
	}
)

// ParseSource validates and decodes a source string.
func ParseSource(raw string) (Source, error) {
	path, query, _ := strings.Cut(raw, "?")
	parts := strings.Split(path, "/")
	bad := fmt.Errorf("%w: %q", ErrInvalidSource, raw)
	if len(parts) < 2 {
		return Source{}, bad
	}
	s := Source{Kind: parts[0]}
	switch s.Kind {
	case "trending":
		if len(parts) != 3 || !slices.Contains([]string{"all", "movie", "tv"}, parts[1]) ||
			(parts[2] != "day" && parts[2] != "week") {
			return Source{}, bad
		}
		s.Media, s.Arg = parts[1], parts[2]
	case "chart":
		if len(parts) != 3 || !slices.Contains(charts[parts[1]], parts[2]) {
			return Source{}, bad
		}
		s.Media, s.Arg = parts[1], parts[2]
	case "recs", "similar":
		if len(parts) != 3 || !validMedia(parts[1]) || !validID(parts[2]) {
			return Source{}, bad
		}
		s.Media, s.Arg = parts[1], parts[2]
	case "discover":
		if len(parts) != 2 || !validMedia(parts[1]) {
			return Source{}, bad
		}
		s.Media = parts[1]
		values, err := url.ParseQuery(query)
		if err != nil {
			return Source{}, bad
		}
		for k, v := range values {
			if !slices.Contains(discoverParams, k) || len(v) != 1 || len(v[0]) > 64 {
				return Source{}, bad
			}
		}
		s.Params = values
	case "person":
		if len(parts) != 2 || !validID(parts[1]) {
			return Source{}, bad
		}
		s.Arg = parts[1]
	default:
		return Source{}, bad
	}
	if s.Kind != "discover" && query != "" {
		return Source{}, bad
	}
	return s, nil
}

func validMedia(m string) bool { return m == "movie" || m == "tv" }

func validID(v string) bool {
	n, err := strconv.ParseInt(v, 10, 32)
	return err == nil && n > 0
}

// String encodes the source back into its canonical string form.
func (s Source) String() string {
	switch s.Kind {
	case "person":
		return "person/" + s.Arg
	case "discover":
		if len(s.Params) == 0 {
			return "discover/" + s.Media
		}
		return "discover/" + s.Media + "?" + s.Params.Encode()
	default:
		return s.Kind + "/" + s.Media + "/" + s.Arg
	}
}

// Discover builds a discover source from filter pairs.
func Discover(media string, kv ...string) Source {
	params := url.Values{}
	for i := 0; i+1 < len(kv); i += 2 {
		params.Set(kv[i], kv[i+1])
	}
	return Source{Kind: "discover", Media: media, Params: params}
}

// Fetch reads one page of the source from TMDB.
func Fetch(ctx context.Context, client *tmdb.Client, s Source, language string, page int32) (tmdb.Page, error) {
	if page < 1 {
		page = 1
	}
	lang := url.Values{"language": {language}}
	switch s.Kind {
	case "trending":
		return client.List(ctx, "/trending/"+s.Media+"/"+s.Arg, lang, mediaOrEmpty(s.Media), page)
	case "chart":
		return client.List(ctx, "/"+s.Media+"/"+s.Arg, lang, s.Media, page)
	case "recs":
		return client.List(ctx, "/"+s.Media+"/"+s.Arg+"/recommendations", lang, s.Media, page)
	case "similar":
		return client.List(ctx, "/"+s.Media+"/"+s.Arg+"/similar", lang, s.Media, page)
	case "discover":
		q := url.Values{"language": {language}}
		for k, v := range s.Params {
			q[k] = v
		}
		if q.Get("sort_by") == "" {
			q.Set("sort_by", "popularity.desc")
		}
		return client.List(ctx, "/discover/"+s.Media, q, s.Media, page)
	case "person":
		if page > 1 {
			return tmdb.Page{Page: page, TotalPages: 1}, nil
		}
		id, _ := strconv.ParseInt(s.Arg, 10, 32)
		_, items, err := client.PersonCredits(ctx, int32(id), language)
		if err != nil {
			return tmdb.Page{}, err
		}
		return tmdb.Page{Page: 1, TotalPages: 1, Results: rankPersonCredits(items)}, nil
	}
	return tmdb.Page{}, ErrInvalidSource
}

func mediaOrEmpty(m string) string {
	if m == "all" {
		return ""
	}
	return m
}

// rankPersonCredits drops duplicates, talk-show style appearances and titles without artwork, most popular first.
func rankPersonCredits(items []tmdb.CatalogItem) []tmdb.CatalogItem {
	seen := map[string]bool{}
	out := make([]tmdb.CatalogItem, 0, len(items))
	for _, it := range items {
		key := it.MediaType + "/" + strconv.Itoa(int(it.ID))
		if seen[key] || (it.PosterPath == "" && it.BackdropPath == "") || it.VoteCount < 20 {
			continue
		}
		// Talk shows (10767) and news (10763) list everyone who ever sat on the couch.
		if slices.Contains(it.GenreIDs, 10767) || slices.Contains(it.GenreIDs, 10763) {
			continue
		}
		seen[key] = true
		out = append(out, it)
	}
	slices.SortStableFunc(out, func(a, b tmdb.CatalogItem) int {
		switch {
		case a.Popularity > b.Popularity:
			return -1
		case a.Popularity < b.Popularity:
			return 1
		}
		return 0
	})
	return out
}
