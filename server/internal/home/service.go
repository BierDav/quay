package home

import (
	"context"
	"errors"
	"math/rand/v2"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/ratings"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
)

const (
	// RowsPerPage is how many rows one feed page holds.
	RowsPerPage = 6
	minRowItems = 5
	maxRowItems = 20
	heroSize    = 6
	heroLibrary = 3
)

// Queries is the part of the store the home feed reads.
type Queries interface {
	ListProfileTitleSignals(ctx context.Context, profileID uuid.UUID) ([]sqlcgen.ListProfileTitleSignalsRow, error)
	ListHeroCandidates(ctx context.Context) ([]sqlcgen.ListHeroCandidatesRow, error)
}

// Service builds home feeds.
type Service struct {
	Queries Queries
	TMDB    *tmdb.Client
	Ratings *ratings.Client // optional
	Now     func() time.Time
}

// Row is a filled home row.
type Row struct {
	Title  string
	Style  Style
	Source string
	Items  []tmdb.CatalogItem
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) signals(ctx context.Context, profileID uuid.UUID, language string) (Signals, error) {
	rows, err := s.Queries.ListProfileTitleSignals(ctx, profileID)
	if err != nil {
		return Signals{}, err
	}
	in := make([]SignalRow, 0, len(rows))
	for _, r := range rows {
		genres := make([]string, 0, len(r.Genres))
		for _, g := range r.Genres {
			genres = append(genres, g.En)
		}
		rating := 0
		if r.Rating != nil {
			rating = int(*r.Rating)
		}
		in = append(in, SignalRow{
			Kind: r.Kind, TmdbID: r.TmdbID, Name: localize(r.Name, language, r.OriginalTitle), Genres: genres,
			Watchlisted: r.Watchlisted, MarkedWatched: r.MarkedWatched, Rating: rating,
			LastWatchedAt: r.LastWatchedAt, Finished: r.Finished,
		})
	}
	return BuildSignals(in), nil
}

// Feed returns one page of home rows and whether more pages follow.
func (s *Service) Feed(ctx context.Context, profileID uuid.UUID, language string, page int) ([]Row, bool, error) {
	sig, err := s.signals(ctx, profileID, language)
	if err != nil {
		return nil, false, err
	}
	plan := Plan(sig, profileID.String(), s.now())
	start := page * RowsPerPage
	if page < 0 || start >= len(plan) {
		return []Row{}, false, nil
	}
	specs := plan[start:min(start+RowsPerPage, len(plan))]
	filled := make([]*Row, len(specs))
	fetchErrors := make([]error, len(specs))
	var wg sync.WaitGroup
	for i, spec := range specs {
		wg.Go(func() { filled[i], fetchErrors[i] = s.fill(ctx, spec, sig, language) })
	}
	wg.Wait()
	if !slices.ContainsFunc(filled, func(row *Row) bool { return row != nil }) {
		if err := errors.Join(fetchErrors...); err != nil {
			return nil, false, err
		}
	}
	rows := make([]Row, 0, len(filled))
	seen := map[string]int{}
	for _, r := range filled {
		if r == nil {
			continue
		}
		// Within a page, a title may appear in at most two rows.
		kept := r.Items[:0]
		for _, it := range r.Items {
			k := itemKey(it)
			if seen[k] < 2 || r.Style == StyleTop10 {
				seen[k]++
				kept = append(kept, it)
			}
		}
		r.Items = kept
		if len(r.Items) >= minRowItems {
			rows = append(rows, *r)
		}
	}
	return rows, start+RowsPerPage < len(plan), nil
}

func itemKey(it tmdb.CatalogItem) string { return it.MediaType + "/" + strconv.Itoa(int(it.ID)) }

func (s *Service) fill(ctx context.Context, spec Spec, sig Signals, language string) (*Row, error) {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	title := spec.Title
	src := spec.Source
	if src.Kind == "castof" {
		person, err := s.resolvePerson(ctx, src, spec.CastOf)
		if err != nil || person == nil {
			return nil, err
		}
		title = strings.Replace(title, "%s", person.Name, 1)
		src = Source{Kind: "person", Arg: itoa(person.ID)}
	}
	page, err := Fetch(ctx, s.TMDB, src, language, 1)
	if err != nil {
		return nil, err
	}
	items := Filter(page.Results, sig, spec)
	if spec.Style != StyleTop10 && len(items) < minRowItems*2 && page.TotalPages > 1 {
		// Filtering can thin a row out; pull one more page so it stays worth scrolling.
		if more, err := Fetch(ctx, s.TMDB, src, language, 2); err == nil {
			items = append(items, Filter(more.Results, sig, spec)...)
		}
	}
	limit := maxRowItems
	if spec.Style == StyleTop10 {
		limit = 10
	}
	if len(items) > limit {
		items = items[:limit]
	}
	return &Row{Title: title, Style: spec.Style, Source: src.String(), Items: items}, nil
}

func (s *Service) resolvePerson(ctx context.Context, src Source, which int) (*tmdb.Person, error) {
	id, err := strconv.ParseInt(src.Arg, 10, 32)
	if err != nil {
		return nil, err
	}
	cast, directors, err := s.TMDB.Credits(ctx, src.Media, int32(id))
	if err != nil {
		return nil, err
	}
	if which < 0 {
		if len(directors) == 0 {
			return nil, nil
		}
		return &directors[0], nil
	}
	slices.SortStableFunc(cast, func(a, b tmdb.Person) int { return int(a.Order - b.Order) })
	if which-1 >= len(cast) {
		return nil, nil
	}
	return &cast[which-1], nil
}

// Filter drops titles the profile should not be offered in a row and titles without the artwork the row's style
// needs.
func Filter(items []tmdb.CatalogItem, sig Signals, spec Spec) []tmdb.CatalogItem {
	out := make([]tmdb.CatalogItem, 0, len(items))
	for _, it := range items {
		k := itemKey(it)
		if it.MediaType != "movie" && it.MediaType != "tv" {
			continue
		}
		if k == spec.Exclude || sig.Disliked[k] || (!spec.Ranked && sig.Hidden[k]) {
			continue
		}
		switch spec.Style {
		case StyleLandscape, StyleSpotlight:
			if it.BackdropPath == "" {
				continue
			}
		case StylePoster, StyleTop10:
			if it.PosterPath == "" {
				continue
			}
		default:
			if it.PosterPath == "" && it.BackdropPath == "" {
				continue
			}
		}
		out = append(out, it)
	}
	return out
}

// List returns one page of any source for the "see all" screen, without the profile's hidden titles.
func (s *Service) List(ctx context.Context, profileID uuid.UUID, raw, language string, page int32) (tmdb.Page, error) {
	src, err := ParseSource(raw)
	if err != nil {
		return tmdb.Page{}, err
	}
	sig, err := s.signals(ctx, profileID, language)
	if err != nil {
		return tmdb.Page{}, err
	}
	result, err := Fetch(ctx, s.TMDB, src, language, page)
	if err != nil {
		return tmdb.Page{}, err
	}
	result.Results = Filter(result.Results, sig, Spec{Ranked: src.Kind == "trending" && src.Arg == "day"})
	return result, nil
}

// HeroItem is one featured title for the home carousel.
type HeroItem struct {
	Media          string
	TmdbID         int32
	Name           string
	OriginalTitle  string
	Overview       string
	Tagline        string
	Year           *int32
	Poster         string
	Backdrop       string
	Logo           string
	Genres         []string
	VoteAverage    float64
	RottenTomatoes *int
	// AgeRating is the title's age rating in the first of CertificationRegions that has one.
	AgeRating *tmdb.Certification
	// TitleID is set when the title is in the library.
	TitleID *uuid.UUID
	// PreviewVideoID and PreviewStartSeconds pick a muted, in-place preview from the title's own video.
	PreviewVideoID      *uuid.UUID
	PreviewStartSeconds float64
}

// Hero picks featured titles: playable library titles the profile has not finished, which can preview their own
// footage, alternating with what is trending today.
func (s *Service) Hero(ctx context.Context, profileID uuid.UUID, language string) ([]HeroItem, error) {
	sig, err := s.signals(ctx, profileID, language)
	if err != nil {
		return nil, err
	}
	candidates, err := s.Queries.ListHeroCandidates(ctx)
	if err != nil {
		return nil, err
	}
	day := s.now().UTC().Format("2006-01-02")
	seed := uint64(0)
	for _, b := range []byte(profileID.String() + day) {
		seed = seed*31 + uint64(b)
	}
	rng := rand.New(rand.NewPCG(seed, 7)) //nolint:gosec // Rotating featured titles, not secrets.

	var library, fallbackLibrary []HeroItem
	for _, c := range candidates {
		key := MediaOf(c.Kind) + "/" + itoa(c.TmdbID)
		if sig.Disliked[key] || c.Backdrop == nil {
			continue
		}
		id, video := c.ID, c.VideoID
		genres := make([]string, 0, len(c.Genres))
		for _, g := range c.Genres {
			if name := localize(g, language, ""); name != "" {
				genres = append(genres, name)
			}
		}
		item := HeroItem{
			Media: MediaOf(c.Kind), TmdbID: c.TmdbID, Name: localize(c.Name, language, c.OriginalTitle),
			OriginalTitle: c.OriginalTitle, Overview: localize(c.Overview, language, ""),
			Tagline: localize(c.Tagline, language, ""), Year: c.Year, Poster: localize(c.Poster, language, ""),
			Backdrop: *c.Backdrop, Logo: localize(c.Logo, language, ""), Genres: genres,
			TitleID: &id, PreviewVideoID: &video, PreviewStartSeconds: previewStart(c.DurationSeconds),
		}
		if sig.Hidden[key] {
			fallbackLibrary = append(fallbackLibrary, item)
		} else {
			library = append(library, item)
		}
	}
	rng.Shuffle(len(library), func(i, j int) { library[i], library[j] = library[j], library[i] })
	if len(library) < heroLibrary && len(fallbackLibrary) > 0 {
		rng.Shuffle(len(fallbackLibrary), func(i, j int) { fallbackLibrary[i], fallbackLibrary[j] = fallbackLibrary[j], fallbackLibrary[i] })
		library = append(library, fallbackLibrary...)
	}
	if len(library) > heroLibrary {
		library = library[:heroLibrary]
	}

	var trending []HeroItem
	if page, err := Fetch(ctx, s.TMDB, Source{Kind: "trending", Media: "all", Arg: "day"}, language, 1); err == nil {
		inLibrary := map[string]bool{}
		for _, l := range library {
			inLibrary[l.Media+"/"+itoa(l.TmdbID)] = true
		}
		for _, it := range Filter(page.Results, sig, Spec{Style: StyleLandscape}) {
			if inLibrary[itemKey(it)] || it.Overview == "" {
				continue
			}
			trending = append(trending, heroFromCatalog(it))
			if len(trending) >= heroSize-len(library) {
				break
			}
		}
	}

	out := make([]HeroItem, 0, heroSize)
	for i := 0; len(out) < heroSize && (i < len(library) || i < len(trending)); i++ {
		if i < len(library) {
			out = append(out, library[i])
		}
		if i < len(trending) && len(out) < heroSize {
			out = append(out, trending[i])
		}
	}
	s.decorateHero(ctx, out, language)
	return out, nil
}

// decorateHero adds missing logos, age ratings and Rotten Tomatoes scores, within a short budget so the hero never
// waits long.
func (s *Service) decorateHero(ctx context.Context, items []HeroItem, language string) {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	var wg sync.WaitGroup
	regions := CertificationRegions(language)
	for i := range items {
		wg.Go(func() {
			if cert, ok, err := s.TMDB.Certification(ctx, items[i].Media, items[i].TmdbID, regions); err == nil && ok {
				items[i].AgeRating = &cert
			}
		})
		if items[i].Logo != "" {
			continue
		}
		wg.Go(func() {
			if logo, err := s.TMDB.Logo(ctx, items[i].Media, items[i].TmdbID, language); err == nil {
				items[i].Logo = logo
			}
		})
	}
	if s.Ratings != nil {
		wg.Go(func() {
			keys := make([]ratings.Key, len(items))
			for i := range items {
				keys[i] = ratings.Key{Kind: ratings.Kind(items[i].Media), ID: items[i].TmdbID}
			}
			scores, _ := s.Ratings.Tomatometer(ctx, keys)
			for i := range items {
				if v, ok := scores[keys[i]]; ok {
					items[i].RottenTomatoes = &v
				}
			}
		})
	}
	wg.Wait()
}

// Tomatometer returns the Rotten Tomatoes score for one title, or nil when unknown.
func (s *Service) Tomatometer(ctx context.Context, kind model.TitleKind, tmdbID int32) (*int, error) {
	if s.Ratings == nil {
		return nil, nil
	}
	key := ratings.Key{Kind: ratings.Kind(MediaOf(kind)), ID: tmdbID}
	scores, err := s.Ratings.Tomatometer(ctx, []ratings.Key{key})
	if v, ok := scores[key]; ok {
		return &v, nil
	}
	return nil, err
}

// AgeRating returns a title's age rating in the first of CertificationRegions that has one, or nil when none has.
func (s *Service) AgeRating(ctx context.Context, kind model.TitleKind, tmdbID int32, language string) (*tmdb.Certification, error) {
	cert, ok, err := s.TMDB.Certification(ctx, MediaOf(kind), tmdbID, CertificationRegions(language))
	if err != nil || !ok {
		return nil, err
	}
	return &cert, nil
}

// homeRegions are the countries whose age ratings Quay shows, in order: the server's own audience is in Austria,
// and TMDB often lists only Germany's or the US's rating.
var homeRegions = []string{"AT", "DE", "US"}

// CertificationRegions orders the countries to take an age rating from for a TMDB language tag. Clients send their
// content language (de-DE, en-US), not where the viewer lives, so Austria, Germany and the US lead; a tag naming another country
// (en-GB, de-CH) puts that country first.
func CertificationRegions(language string) []string {
	_, region, _ := strings.Cut(language, "-")
	region = strings.ToUpper(region)
	if len(region) != 2 || slices.Contains(homeRegions, region) {
		return slices.Clone(homeRegions)
	}
	return append([]string{region}, homeRegions...)
}

func heroFromCatalog(it tmdb.CatalogItem) HeroItem {
	name, orig, date := it.Title, it.OriginalTitle, it.ReleaseDate
	if it.MediaType == "tv" {
		name, orig, date = it.Name, it.OriginalName, it.FirstAirDate
	}
	if name == "" {
		name = orig
	}
	var year *int32
	if len(date) >= 4 {
		if y, err := strconv.ParseInt(date[:4], 10, 32); err == nil {
			v := int32(y)
			year = &v
		}
	}
	return HeroItem{
		Media: it.MediaType, TmdbID: it.ID, Name: name, OriginalTitle: orig, Overview: it.Overview, Year: year,
		Poster: it.PosterPath, Backdrop: it.BackdropPath, Genres: GenreNames(it.MediaType, it.GenreIDs),
		VoteAverage: it.VoteAverage,
	}
}

// GenreNames maps TMDB genre ids to their English names.
func GenreNames(media string, ids []int32) []string {
	list := movieGenres
	if media == "tv" {
		list = tvGenres
	}
	out := make([]string, 0, len(ids))
	for _, id := range ids {
		for _, g := range list {
			if g.ID == id {
				out = append(out, g.Name)
			}
		}
	}
	return out
}

// previewStart skips past cold opens and opening titles: a fifth into the video, at least a minute in, and never
// so late that less than two minutes remain.
func previewStart(duration *float64) float64 {
	if duration == nil || *duration <= 0 {
		return 0
	}
	d := *duration
	start := max(d*0.2, 60)
	if start > d-120 {
		start = max(d/3, 0)
	}
	return float64(int(start))
}

func localize(t model.LocalizedText, language, fallback string) string {
	first, second := t.En, t.De
	if strings.HasPrefix(language, "de") {
		first, second = t.De, t.En
	}
	switch {
	case first != "":
		return first
	case second != "":
		return second
	}
	return fallback
}
