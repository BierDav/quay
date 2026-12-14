package home

import (
	"cmp"
	"hash/fnv"
	"math/rand/v2"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/BierDav/quay/server/internal/model"
)

// Style tells the apps how to draw a row.
type Style string

const (
	// StylePoster is a row of 2:3 posters.
	StylePoster Style = "poster"
	// StyleLandscape is a row of 16:9 backdrops with the title underneath.
	StyleLandscape Style = "landscape"
	// StyleTop10 is a ranked row of posters with large numerals.
	StyleTop10 Style = "top10"
	// StyleSpotlight is a row of wide cards with the synopsis, for a slower, editorial break in the feed.
	StyleSpotlight Style = "spotlight"
)

// Spec is one planned home row before its items are fetched. A Title containing "%s" is completed with the name
// of the person behind a person source.
type Spec struct {
	Title  string
	Style  Style
	Source Source
	// Ranked rows (top 10) keep titles the profile already finished; suggestion rows drop them.
	Ranked bool
	// Exclude is a title the row is about ("Because you watched X" should not suggest X).
	Exclude string
	// CastOf asks the planner to resolve a person row for the n-th billed actor (or director when < 0) of the
	// title in Source; Source.Kind is then "castof".
	CastOf int
}

// Seed is a library title that steers suggestions.
type Seed struct {
	Media  string // movie or tv
	TmdbID int32
	Name   string
}

func (s Seed) key() string { return s.Media + "/" + strconv.Itoa(int(s.TmdbID)) }

// Signals summarizes what a profile watched, liked, disliked and saved.
type Signals struct {
	Recent      []Seed // most recently played first
	Liked       []Seed
	Watchlisted []Seed
	// Hidden holds "movie/123"-style keys of titles that should not be suggested again (disliked or finished).
	Hidden map[string]bool
	// Disliked holds keys of disliked titles, hidden everywhere including ranked rows.
	Disliked map[string]bool
	// GenreWeight scores English TMDB genre names by how much the profile engages with them.
	GenreWeight map[string]float64
}

// SignalRow is one library title with the profile's interactions (mirrors the store row).
type SignalRow struct {
	Kind          model.TitleKind
	TmdbID        int32
	Name          string
	Genres        []string // English genre names
	Watchlisted   bool
	MarkedWatched bool
	Rating        int
	LastWatchedAt time.Time // zero when never played
	Finished      bool
}

// BuildSignals turns per-title interactions into seeds, exclusions and genre affinity.
func BuildSignals(rows []SignalRow) Signals {
	s := Signals{Hidden: map[string]bool{}, Disliked: map[string]bool{}, GenreWeight: map[string]float64{}}
	played := make([]SignalRow, 0, len(rows))
	for _, r := range rows {
		media := MediaOf(r.Kind)
		seed := Seed{Media: media, TmdbID: r.TmdbID, Name: r.Name}
		weight := 0.0
		switch {
		case r.Rating < 0:
			s.Disliked[seed.key()] = true
			s.Hidden[seed.key()] = true
			weight -= 3
		case r.Rating > 0:
			s.Liked = append(s.Liked, seed)
			weight += 3
		}
		if r.Finished || r.MarkedWatched {
			s.Hidden[seed.key()] = true
			weight++
		}
		if r.Watchlisted {
			s.Watchlisted = append(s.Watchlisted, seed)
			weight += 1.5
		}
		if !r.LastWatchedAt.IsZero() && r.LastWatchedAt.Unix() > 0 {
			played = append(played, r)
			weight += 2
		}
		for _, g := range r.Genres {
			s.GenreWeight[g] += weight
		}
	}
	slices.SortStableFunc(played, func(a, b SignalRow) int { return b.LastWatchedAt.Compare(a.LastWatchedAt) })
	for i, r := range played {
		if r.Rating < 0 {
			continue
		}
		s.Recent = append(s.Recent, Seed{Media: MediaOf(r.Kind), TmdbID: r.TmdbID, Name: r.Name})
		// Recency boosts genres of what is being watched right now.
		if i < 5 {
			for _, g := range r.Genres {
				s.GenreWeight[g] += float64(5-i) / 2
			}
		}
	}
	return s
}

// MediaOf maps a Quay title kind to TMDB's media type.
func MediaOf(k model.TitleKind) string {
	if k == model.TitleKindShow {
		return "tv"
	}
	return "movie"
}

// Genre is a TMDB genre for one media type.
type Genre struct {
	ID   int32
	Name string // English
}

// tvAlias maps movie genre names to the combined TV genre TMDB uses instead.
var tvAlias = map[string]string{
	"Action": "Action & Adventure", "Adventure": "Action & Adventure",
	"Science Fiction": "Sci-Fi & Fantasy", "Fantasy": "Sci-Fi & Fantasy",
	"War": "War & Politics",
}

func noun(media string) string {
	if media == "tv" {
		return "series"
	}
	return "movies"
}

// Plan lays out every row of the feed for a profile: a hand-ordered opening that mirrors what streaming apps put
// first, followed by a long, interleaved tail of personalized and editorial rows. The tail is shuffled per
// profile and day so the feed changes from one day to the next but stays stable while scrolling.
func Plan(sig Signals, salt string, now time.Time) []Spec {
	h := fnv.New64a()
	_, _ = h.Write([]byte(salt + now.UTC().Format("2006-01-02")))
	seed := h.Sum64()
	rng := rand.New(rand.NewPCG(seed, seed^0x9e3779b97f4a7c15)) //nolint:gosec // Shuffling rows, not secrets.

	favMovie := rankGenres(sig.GenreWeight, movieGenres, nil)
	favTV := rankGenres(sig.GenreWeight, tvGenres, tvAlias)

	seeds := uniqueSeeds(sig.Recent, sig.Liked, sig.Watchlisted)
	used := map[string]bool{}
	add := func(out *[]Spec, s Spec) {
		key := s.Source.String() + "|" + strconv.Itoa(s.CastOf)
		if used[key] {
			return
		}
		used[key] = true
		*out = append(*out, s)
	}

	var plan []Spec
	add(&plan, Spec{
		Title: "Top 10 series today", Style: StyleTop10, Ranked: true,
		Source: Source{Kind: "trending", Media: "tv", Arg: "day"},
	})
	if len(sig.Recent) > 0 {
		r := sig.Recent[0]
		add(&plan, recsSpec("Because you watched "+r.Name, r))
	}
	add(&plan, Spec{
		Title: "Trending movies this week", Style: StylePoster,
		Source: Source{Kind: "trending", Media: "movie", Arg: "week"},
	})
	if len(favTV) > 0 {
		g := favTV[0]
		add(&plan, Spec{
			Title: g.Name + " series for you", Style: StylePoster,
			Source: Discover("tv", "with_genres", itoa(g.ID), "vote_count.gte", "150"),
		})
	}
	add(&plan, Spec{
		Title: "New episodes this week", Style: StyleLandscape,
		Source: Source{Kind: "chart", Media: "tv", Arg: "on_the_air"},
	})
	add(&plan, Spec{Title: "Hidden gems", Style: StyleSpotlight, Source: Discover("movie",
		"vote_average.gte", "7.4", "vote_count.gte", "300", "vote_count.lte", "2500", "sort_by", "vote_average.desc")})
	add(&plan, Spec{
		Title: "Top 10 movies today", Style: StyleTop10, Ranked: true,
		Source: Source{Kind: "trending", Media: "movie", Arg: "day"},
	})
	switch {
	case len(sig.Liked) > 0:
		add(&plan, recsSpec("Because you liked "+sig.Liked[0].Name, sig.Liked[0]))
	case len(sig.Watchlisted) > 0:
		add(&plan, recsSpec("Inspired by your watchlist: "+sig.Watchlisted[0].Name, sig.Watchlisted[0]))
	}
	add(&plan, Spec{
		Title: "Critically acclaimed series", Style: StylePoster,
		Source: Source{Kind: "chart", Media: "tv", Arg: "top_rated"},
	})
	if len(sig.Recent) > 0 {
		r := sig.Recent[0]
		add(&plan, Spec{
			Title: "More with %s", Style: StylePoster, CastOf: 1,
			Source: Source{Kind: "castof", Media: r.Media, Arg: itoa(r.TmdbID)},
		})
	}
	if len(favMovie) > 0 {
		g := favMovie[0]
		add(&plan, Spec{
			Title: g.Name + " movies for you", Style: StyleLandscape,
			Source: Discover("movie", "with_genres", itoa(g.ID), "vote_count.gte", "300"),
		})
	}
	add(&plan, Spec{
		Title: "Coming soon", Style: StyleLandscape,
		Source: Source{Kind: "chart", Media: "movie", Arg: "upcoming"},
	})

	// The tail: independent generators interleaved so consecutive rows feel different. Genres are the deepest
	// pool, so they appear twice per cycle.
	genre := genreRows(favMovie, favTV, now, rng)
	half := len(genre) / 2
	gens := [][]Spec{
		seedRows(seeds, rng),
		genre[:half],
		shuffled(worldRows(), rng),
		genre[half:],
		shuffled(decadeRows(), rng),
		shuffled(brandRows(), rng),
		personRows(seeds),
		shuffled(chartRows(), rng),
	}
	for progressed := true; progressed; {
		progressed = false
		for i := range gens {
			if len(gens[i]) == 0 {
				continue
			}
			add(&plan, gens[i][0])
			gens[i] = gens[i][1:]
			progressed = true
		}
	}
	return plan
}

func recsSpec(title string, s Seed) Spec {
	return Spec{
		Title: title, Style: StylePoster, Exclude: s.key(),
		Source: Source{Kind: "recs", Media: s.Media, Arg: itoa(s.TmdbID)},
	}
}

func itoa(v int32) string { return strconv.Itoa(int(v)) }

func uniqueSeeds(lists ...[]Seed) []Seed {
	seen := map[string]bool{}
	var out []Seed
	for _, l := range lists {
		for _, s := range l {
			if !seen[s.key()] {
				seen[s.key()] = true
				out = append(out, s)
			}
		}
	}
	return out
}

func rankGenres(weight map[string]float64, list []Genre, alias map[string]string) []Genre {
	score := map[int32]float64{}
	for name, w := range weight {
		if a, ok := alias[name]; ok {
			name = a
		}
		for _, g := range list {
			if strings.EqualFold(g.Name, name) {
				score[g.ID] += w
			}
		}
	}
	out := slices.Clone(list)
	slices.SortStableFunc(out, func(a, b Genre) int { return cmp.Compare(score[b.ID], score[a.ID]) })
	// Only genres the profile actually engages with count as favourites.
	n := 0
	for n < len(out) && score[out[n].ID] > 0 {
		n++
	}
	return out[:n]
}

func shuffled(specs []Spec, rng *rand.Rand) []Spec {
	rng.Shuffle(len(specs), func(i, j int) { specs[i], specs[j] = specs[j], specs[i] })
	return specs
}

// seedRows suggests from each library title the profile engaged with, alternating recommendations and similar
// titles.
func seedRows(seeds []Seed, rng *rand.Rand) []Spec {
	var out []Spec
	for i, s := range seeds {
		if i == 0 {
			out = append(out, Spec{
				Title: "More like " + s.Name, Style: StyleLandscape, Exclude: s.key(),
				Source: Source{Kind: "similar", Media: s.Media, Arg: itoa(s.TmdbID)},
			})
			continue
		}
		titles := []string{"Because you watched %s", "If you enjoyed %s", "Fans of %s also love"}
		out = append(out, Spec{
			Title: strings.Replace(titles[rng.IntN(len(titles))], "%s", s.Name, 1),
			Style: StylePoster, Exclude: s.key(), Source: Source{Kind: "recs", Media: s.Media, Arg: itoa(s.TmdbID)},
		})
	}
	for i, s := range seeds {
		if i == 0 {
			continue
		}
		out = append(out, Spec{
			Title: "More like " + s.Name, Style: StylePoster, Exclude: s.key(),
			Source: Source{Kind: "similar", Media: s.Media, Arg: itoa(s.TmdbID)},
		})
	}
	return out
}

// genreRows crosses every genre with a few flavours. Favourite genres come first; the rest are shuffled.
func genreRows(favMovie, favTV []Genre, now time.Time, rng *rand.Rand) []Spec {
	lastYear := now.AddDate(-1, 0, 0).Format("2006-01-02")
	type flavour struct {
		title  string
		style  Style
		params func(media string) []string
	}
	flavours := []flavour{
		{"Popular %s %s", StylePoster, func(string) []string { return []string{"vote_count.gte", "200"} }},
		{"Critically acclaimed %s %s", StylePoster, func(m string) []string {
			return []string{
				"vote_average.gte", "7.5", "vote_count.gte", map[string]string{"movie": "800", "tv": "250"}[m],
				"sort_by", "vote_average.desc",
			}
		}},
		{"New %s %s", StyleLandscape, func(m string) []string {
			date := map[string]string{"movie": "primary_release_date.gte", "tv": "first_air_date.gte"}[m]
			return []string{date, lastYear, "vote_count.gte", "40"}
		}},
		{"Underrated %s %s", StylePoster, func(string) []string {
			return []string{
				"vote_average.gte", "7.1", "vote_count.gte", "80", "vote_count.lte", "1200",
				"sort_by", "vote_average.desc",
			}
		}},
	}
	build := func(media string, gs []Genre) []Spec {
		var out []Spec
		for _, f := range flavours {
			for _, g := range gs {
				params := append([]string{"with_genres", itoa(g.ID)}, f.params(media)...)
				out = append(out, Spec{
					Title: strings.TrimSpace(fmtTitle(f.title, g.Name, noun(media))), Style: f.style,
					Source: Discover(media, params...),
				})
			}
		}
		return out
	}
	fav := interleave(build("movie", favMovie), build("tv", favTV))
	rest := interleave(build("movie", allGenresExcept(movieGenres, favMovie)), build("tv", allGenresExcept(tvGenres, favTV)))
	return append(fav, shuffled(rest, rng)...)
}

func fmtTitle(tpl, genre, noun string) string {
	out := strings.Replace(tpl, "%s", genre, 1)
	return strings.Replace(out, "%s", noun, 1)
}

func interleave(a, b []Spec) []Spec {
	out := make([]Spec, 0, len(a)+len(b))
	for i := 0; i < max(len(a), len(b)); i++ {
		if i < len(a) {
			out = append(out, a[i])
		}
		if i < len(b) {
			out = append(out, b[i])
		}
	}
	return out
}

// TMDB's genre ids are stable, so the planner keeps its own English copy of the lists.
var (
	movieGenres = []Genre{
		{28, "Action"},
		{12, "Adventure"},
		{16, "Animation"},
		{35, "Comedy"},
		{80, "Crime"},
		{99, "Documentary"},
		{18, "Drama"},
		{10751, "Family"},
		{14, "Fantasy"},
		{36, "History"},
		{27, "Horror"},
		{10402, "Music"},
		{9648, "Mystery"},
		{10749, "Romance"},
		{878, "Science Fiction"},
		{53, "Thriller"},
		{10752, "War"},
		{37, "Western"},
	}
	tvGenres = []Genre{
		{10759, "Action & Adventure"},
		{16, "Animation"},
		{35, "Comedy"},
		{80, "Crime"},
		{99, "Documentary"},
		{18, "Drama"},
		{10751, "Family"},
		{10762, "Kids"},
		{9648, "Mystery"},
		{10765, "Sci-Fi & Fantasy"},
		{10768, "War & Politics"},
		{37, "Western"},
	}
)

func allGenresExcept(all, skip []Genre) []Genre {
	var out []Genre
	for _, g := range all {
		if !slices.ContainsFunc(skip, func(s Genre) bool { return s.ID == g.ID }) {
			out = append(out, g)
		}
	}
	return out
}

func worldRows() []Spec {
	return []Spec{
		{Title: "Korean dramas", Style: StylePoster, Source: Discover("tv", "with_original_language", "ko", "with_genres", "18", "vote_count.gte", "50")},
		{Title: "Anime series", Style: StyleLandscape, Source: Discover("tv", "with_original_language", "ja", "with_genres", "16", "vote_count.gte", "100")},
		{Title: "Anime films", Style: StylePoster, Source: Discover("movie", "with_original_language", "ja", "with_genres", "16", "vote_count.gte", "200")},
		{Title: "German-language series", Style: StylePoster, Source: Discover("tv", "with_original_language", "de", "vote_count.gte", "20")},
		{Title: "German-language films", Style: StylePoster, Source: Discover("movie", "with_original_language", "de", "vote_count.gte", "100")},
		{Title: "British series", Style: StyleLandscape, Source: Discover("tv", "with_origin_country", "GB", "vote_count.gte", "150")},
		{Title: "Spanish-language series", Style: StylePoster, Source: Discover("tv", "with_original_language", "es", "vote_count.gte", "60")},
		{Title: "French cinema", Style: StylePoster, Source: Discover("movie", "with_original_language", "fr", "vote_count.gte", "300")},
		{Title: "Nordic noir", Style: StyleLandscape, Source: Discover("tv", "with_genres", "80", "with_origin_country", "SE|DK|NO|IS|FI", "vote_count.gte", "20")},
		{Title: "Bollywood hits", Style: StylePoster, Source: Discover("movie", "with_original_language", "hi", "vote_count.gte", "150")},
		{Title: "Korean cinema", Style: StylePoster, Source: Discover("movie", "with_original_language", "ko", "vote_count.gte", "300")},
	}
}

func decadeRows() []Spec {
	decades := []struct{ title, from, to string }{
		{"Eighties classics", "1980-01-01", "1989-12-31"},
		{"Nineties favourites", "1990-01-01", "1999-12-31"},
		{"Big hits of the 2000s", "2000-01-01", "2009-12-31"},
		{"Modern classics of the 2010s", "2010-01-01", "2019-12-31"},
		{"Golden-age cinema", "1940-01-01", "1969-12-31"},
	}
	out := make([]Spec, 0, len(decades)+1)
	for _, d := range decades {
		out = append(out, Spec{Title: d.title, Style: StylePoster, Source: Discover("movie",
			"primary_release_date.gte", d.from, "primary_release_date.lte", d.to,
			"vote_count.gte", "1500", "sort_by", "vote_average.desc")})
	}
	out = append(out, Spec{Title: "Series from the 2000s", Style: StylePoster, Source: Discover("tv",
		"first_air_date.gte", "2000-01-01", "first_air_date.lte", "2009-12-31", "vote_count.gte", "300",
		"sort_by", "vote_average.desc")})
	return out
}

func brandRows() []Spec {
	networks := []struct {
		name string
		id   string
	}{{"HBO", "49"}, {"Netflix", "213"}, {"Apple TV+", "2552"}, {"Disney+", "2739"}, {"Prime Video", "1024"}, {"FX", "88"}, {"AMC", "174"}, {"the BBC", "4"}}
	studios := []struct {
		name string
		id   string
	}{{"A24", "41077"}, {"Pixar", "3"}, {"Studio Ghibli", "10342"}, {"Marvel Studios", "420"}, {"Blumhouse", "3172"}}
	var out []Spec
	for _, n := range networks {
		out = append(out, Spec{
			Title: "Series from " + n.name, Style: StyleLandscape,
			Source: Discover("tv", "with_networks", n.id, "vote_count.gte", "100"),
		})
	}
	for _, s := range studios {
		out = append(out, Spec{
			Title: "From " + s.name, Style: StylePoster,
			Source: Discover("movie", "with_companies", s.id, "vote_count.gte", "100"),
		})
	}
	return out
}

// personRows features the stars and directors of the titles the profile watches.
func personRows(seeds []Seed) []Spec {
	var out []Spec
	for i, s := range seeds {
		if i >= 8 {
			break
		}
		src := Source{Kind: "castof", Media: s.Media, Arg: itoa(s.TmdbID)}
		if i > 0 {
			out = append(out, Spec{Title: "More with %s", Style: StylePoster, Source: src, CastOf: 1})
		}
		out = append(out, Spec{Title: "Starring %s", Style: StylePoster, Source: src, CastOf: 2})
		if s.Media == "movie" {
			out = append(out, Spec{Title: "Directed by %s", Style: StyleLandscape, Source: src, CastOf: -1})
		}
	}
	return out
}

func chartRows() []Spec {
	return []Spec{
		{Title: "Popular series", Style: StylePoster, Source: Source{Kind: "chart", Media: "tv", Arg: "popular"}},
		{Title: "Popular movies", Style: StylePoster, Source: Source{Kind: "chart", Media: "movie", Arg: "popular"}},
		{Title: "All-time great movies", Style: StylePoster, Source: Source{Kind: "chart", Media: "movie", Arg: "top_rated"}},
		{Title: "Now in cinemas", Style: StyleLandscape, Source: Source{Kind: "chart", Media: "movie", Arg: "now_playing"}},
		{Title: "Airing today", Style: StyleLandscape, Source: Source{Kind: "chart", Media: "tv", Arg: "airing_today"}},
		{Title: "Trending series this week", Style: StylePoster, Source: Source{Kind: "trending", Media: "tv", Arg: "week"}},
	}
}
