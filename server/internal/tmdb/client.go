package tmdb

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ErrNotFound indicates that TMDB has no matching title or season.
var ErrNotFound = errors.New("TMDB record not found")

// DefaultBaseURL is TMDB's v3 API root.
const DefaultBaseURL = "https://api.themoviedb.org/3"

// listCacheTTL bounds how long catalog lists (trending, discover, recommendations) are reused. Home feeds call
// many lists per page; caching keeps them fast and well inside TMDB's rate limits.
const (
	listCacheTTL   = 30 * time.Minute
	listCacheLimit = 2048
)

// Client reads television metadata from TMDB.
type Client struct {
	token   string
	baseURL string
	http    *http.Client

	mu    sync.Mutex
	cache map[string]cacheEntry
}

type cacheEntry struct {
	data    []byte
	expires time.Time
}

// New creates a TMDB client using a read access token.
func New(token string) *Client {
	return NewWithBaseURL(token, DefaultBaseURL)
}

// NewWithBaseURL creates a TMDB client against another API root (used by tests).
func NewWithBaseURL(token, baseURL string) *Client {
	return &Client{token: token, baseURL: baseURL, cache: map[string]cacheEntry{}, http: &http.Client{
		Timeout:       15 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
}

// Genre is a localized TMDB genre entry.
type Genre struct {
	ID   int32
	Name string
}

// SeasonSummary is a season stub returned on a TV show detail response.
type SeasonSummary struct {
	Number       int32  `json:"season_number"`
	EpisodeCount int32  `json:"episode_count"`
	Name         string `json:"name"`
	PosterPath   string `json:"poster_path"`
	AirDate      string `json:"air_date"`
}

// Show is the localized response for a TV series.
type Show struct {
	ID               int32
	Name             string
	OriginalName     string `json:"original_name"`
	OriginalLanguage string `json:"original_language"`
	Overview         string
	Tagline          string
	FirstAirDate     string `json:"first_air_date"`
	PosterPath       string `json:"poster_path"`
	BackdropPath     string `json:"backdrop_path"`
	Status           string
	Genres           []Genre
	Seasons          []SeasonSummary
	LastEpisode      struct {
		AirDate string `json:"air_date"`
	} `json:"last_episode_to_air"`
	ExternalIDs struct {
		IMDb string `json:"imdb_id"`
		TVDB int32  `json:"tvdb_id"`
	} `json:"external_ids"`
}

// Movie is the localized response for a film.
type Movie struct {
	ID               int32
	Title            string
	OriginalTitle    string `json:"original_title"`
	OriginalLanguage string `json:"original_language"`
	Overview         string
	Tagline          string
	ReleaseDate      string `json:"release_date"`
	PosterPath       string `json:"poster_path"`
	BackdropPath     string `json:"backdrop_path"`
	Status           string
	Runtime          *int32
	Genres           []Genre
}

// CatalogItem is a movie or TV show returned by TMDB search, trending, or recommendations.
type CatalogItem struct {
	ID            int32   `json:"id"`
	MediaType     string  `json:"media_type"`
	Title         string  `json:"title"`
	Name          string  `json:"name"`
	OriginalTitle string  `json:"original_title"`
	OriginalName  string  `json:"original_name"`
	Overview      string  `json:"overview"`
	PosterPath    string  `json:"poster_path"`
	BackdropPath  string  `json:"backdrop_path"`
	ReleaseDate   string  `json:"release_date"`
	FirstAirDate  string  `json:"first_air_date"`
	VoteAverage   float64 `json:"vote_average"`
	VoteCount     int32   `json:"vote_count"`
	Popularity    float64 `json:"popularity"`
	GenreIDs      []int32 `json:"genre_ids"`
	Language      string  `json:"original_language"`
}

// Page is one page of a paginated TMDB list.
type Page struct {
	Page       int32         `json:"page"`
	TotalPages int32         `json:"total_pages"`
	Results    []CatalogItem `json:"results"`
}

// Season includes the localized metadata for its episodes.
type Season struct {
	Number     int32 "json:\"season_number\""
	Name       string
	Overview   string
	PosterPath string "json:\"poster_path\""
	AirDate    string "json:\"air_date\""
	Episodes   []Episode
}

// Episode is one television episode as numbered by TMDB.
type Episode struct {
	Number    int32 "json:\"episode_number\""
	Name      string
	Overview  string
	StillPath string "json:\"still_path\""
	AirDate   string "json:\"air_date\""
	Runtime   *int32
}

// FindShow resolves the IMDb identifier of a television series.
func (c *Client) FindShow(ctx context.Context, imdbID string) (int32, error) {
	var result struct {
		TV []struct{ ID int32 } "json:\"tv_results\""
	}
	if err := c.get(ctx, "/find/"+url.PathEscape(imdbID), url.Values{"external_source": {"imdb_id"}}, &result); err != nil {
		return 0, err
	}
	if len(result.TV) != 1 || result.TV[0].ID <= 0 {
		return 0, ErrNotFound
	}
	return result.TV[0].ID, nil
}

// GetShow fetches a series in the requested language.
func (c *Client) GetShow(ctx context.Context, id int32, language string) (Show, error) {
	var show Show
	err := c.get(ctx, "/tv/"+strconv.Itoa(int(id)), url.Values{"language": {language}, "append_to_response": {"external_ids"}}, &show)
	return show, err
}

// GetMovie fetches a film in the requested language.
func (c *Client) GetMovie(ctx context.Context, id int32, language string) (Movie, error) {
	var movie Movie
	err := c.get(ctx, "/movie/"+strconv.Itoa(int(id)), url.Values{"language": {language}}, &movie)
	return movie, err
}

// GetSeason fetches a season and all of its episodes in the requested language.
func (c *Client) GetSeason(ctx context.Context, id, season int32, language string) (Season, error) {
	var result Season
	path := fmt.Sprintf("/tv/%d/season/%d", id, season)
	err := c.get(ctx, path, url.Values{"language": {language}}, &result)
	return result, err
}

// SearchMulti searches TMDB movies and TV shows.
func (c *Client) SearchMulti(ctx context.Context, query, language string) ([]CatalogItem, error) {
	var result struct {
		Results []CatalogItem `json:"results"`
	}
	err := c.get(ctx, "/search/multi", url.Values{
		"query":         {query},
		"language":      {language},
		"include_adult": {"false"},
	}, &result)
	return result.Results, err
}

// Trending fetches weekly trending movies and TV shows.
func (c *Client) Trending(ctx context.Context, language string) ([]CatalogItem, error) {
	var result struct {
		Results []CatalogItem `json:"results"`
	}
	err := c.get(ctx, "/trending/all/week", url.Values{"language": {language}}, &result)
	return result.Results, err
}

// Recommendations fetches recommended movies or TV shows for a given TMDB title.
func (c *Client) Recommendations(ctx context.Context, mediaType string, id int32, language string) ([]CatalogItem, error) {
	var result struct {
		Results []CatalogItem `json:"results"`
	}
	path := fmt.Sprintf("/%s/%d/recommendations", mediaType, id)
	err := c.get(ctx, path, url.Values{"language": {language}}, &result)
	for i := range result.Results {
		if result.Results[i].MediaType == "" {
			result.Results[i].MediaType = mediaType
		}
	}
	return result.Results, err
}

// List fetches one page of a TMDB list endpoint (for example "/trending/tv/day", "/discover/movie" or
// "/tv/1396/recommendations"). mediaType ("movie" or "tv") fills in results that omit their media type.
// Responses are cached for listCacheTTL.
func (c *Client) List(ctx context.Context, path string, query url.Values, mediaType string, page int32) (Page, error) {
	q := url.Values{}
	for k, v := range query {
		q[k] = v
	}
	if page > 1 {
		q.Set("page", strconv.Itoa(int(page)))
	}
	q.Set("include_adult", "false")
	var result Page
	if err := c.cachedGet(ctx, path, q, &result); err != nil {
		return Page{}, err
	}
	if result.TotalPages > 500 {
		result.TotalPages = 500 // TMDB refuses pages beyond 500.
	}
	for i := range result.Results {
		if result.Results[i].MediaType == "" {
			result.Results[i].MediaType = mediaType
		}
	}
	return result, nil
}

// Genres lists TMDB's genres for "movie" or "tv" in the requested language.
func (c *Client) Genres(ctx context.Context, mediaType, language string) ([]Genre, error) {
	var result struct {
		Genres []Genre `json:"genres"`
	}
	err := c.cachedGet(ctx, "/genre/"+mediaType+"/list", url.Values{"language": {language}}, &result)
	return result.Genres, err
}

// Image is one artwork entry from a TMDB images response.
type Image struct {
	FilePath    string  `json:"file_path"`
	Language    string  `json:"iso_639_1"`
	VoteAverage float64 `json:"vote_average"`
}

// Logo returns the best title logo for a movie or show, preferring the requested language, then English, then a
// language-neutral logo. It returns "" when TMDB has none.
func (c *Client) Logo(ctx context.Context, mediaType string, id int32, language string) (string, error) {
	lang, _, _ := strings.Cut(strings.ToLower(language), "-")
	if lang == "" {
		lang = "en"
	}
	var result struct {
		Logos []Image `json:"logos"`
	}
	path := fmt.Sprintf("/%s/%d/images", mediaType, id)
	err := c.cachedGet(ctx, path, url.Values{"include_image_language": {lang + ",en,null"}}, &result)
	if err != nil {
		return "", err
	}
	for _, want := range []string{lang, "en", ""} {
		for _, logo := range result.Logos {
			if logo.Language == want && logo.FilePath != "" {
				return logo.FilePath, nil
			}
		}
	}
	return "", nil
}

// Video is one clip TMDB lists for a title, such as a trailer on YouTube.
type Video struct {
	Key         string `json:"key"`
	Name        string `json:"name"`
	Site        string `json:"site"`
	Type        string `json:"type"`
	Language    string `json:"iso_639_1"`
	Official    bool   `json:"official"`
	PublishedAt string `json:"published_at"`
}

// Trailer picks the title's best YouTube trailer: an official trailer before any other, then a teaser, preferring
// the requested language, then English, then any. ok is false when TMDB lists none.
func (c *Client) Trailer(ctx context.Context, mediaType string, id int32, language string) (Video, bool, error) {
	lang, _, _ := strings.Cut(strings.ToLower(language), "-")
	if lang == "" {
		lang = "en"
	}
	var result struct {
		Results []Video `json:"results"`
	}
	path := fmt.Sprintf("/%s/%d/videos", mediaType, id)
	err := c.cachedGet(ctx, path, url.Values{"include_video_language": {lang + ",en,null"}}, &result)
	if err != nil {
		return Video{}, false, err
	}
	best, bestRank := Video{}, -1
	for _, v := range result.Results {
		if rank := trailerRank(v, lang); rank > bestRank {
			best, bestRank = v, rank
		}
	}
	return best, bestRank >= 0, nil
}

// trailerRank orders candidate videos; -1 means the video is no YouTube trailer or teaser at all.
func trailerRank(v Video, lang string) int {
	if v.Site != "YouTube" || v.Key == "" {
		return -1
	}
	rank := 0
	switch v.Type {
	case "Trailer":
		rank += 8
	case "Teaser":
		rank += 4
	default:
		return -1
	}
	if v.Official {
		rank += 16
	}
	switch v.Language {
	case lang:
		rank += 2
	case "en":
		rank++
	}
	return rank
}

// Person is a cast or crew member credited on a title.
type Person struct {
	ID         int32   `json:"id"`
	Name       string  `json:"name"`
	Job        string  `json:"job"`
	Order      int32   `json:"order"`
	Popularity float64 `json:"popularity"`
}

// Credits lists the billed cast and the directors of a movie or show.
func (c *Client) Credits(ctx context.Context, mediaType string, id int32) (cast, directors []Person, err error) {
	var result struct {
		Cast []Person `json:"cast"`
		Crew []Person `json:"crew"`
	}
	path := fmt.Sprintf("/%s/%d/credits", mediaType, id)
	if err := c.cachedGet(ctx, path, url.Values{}, &result); err != nil {
		return nil, nil, err
	}
	for _, p := range result.Crew {
		if p.Job == "Director" {
			directors = append(directors, p)
		}
	}
	return result.Cast, directors, nil
}

// PersonCredits lists the movies and shows a person appeared in or directed.
func (c *Client) PersonCredits(ctx context.Context, personID int32, language string) (name string, items []CatalogItem, err error) {
	var person struct {
		Name string `json:"name"`
	}
	if err := c.cachedGet(ctx, fmt.Sprintf("/person/%d", personID), url.Values{"language": {language}}, &person); err != nil {
		return "", nil, err
	}
	var result struct {
		Cast []CatalogItem `json:"cast"`
		Crew []struct {
			CatalogItem
			Job string `json:"job"`
		} `json:"crew"`
	}
	path := fmt.Sprintf("/person/%d/combined_credits", personID)
	if err := c.cachedGet(ctx, path, url.Values{"language": {language}}, &result); err != nil {
		return "", nil, err
	}
	items = append(items, result.Cast...)
	for _, crew := range result.Crew {
		if crew.Job == "Director" {
			items = append(items, crew.CatalogItem)
		}
	}
	return person.Name, items, nil
}

func (c *Client) cachedGet(ctx context.Context, path string, query url.Values, dst any) error {
	key := path + "?" + query.Encode()
	now := time.Now()
	c.mu.Lock()
	entry, ok := c.cache[key]
	c.mu.Unlock()
	if ok && now.Before(entry.expires) {
		return json.Unmarshal(entry.data, dst)
	}
	data, err := c.fetch(ctx, path, query)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, dst); err != nil {
		return errors.New("TMDB returned invalid JSON")
	}
	c.mu.Lock()
	if len(c.cache) >= listCacheLimit {
		for k, e := range c.cache {
			if now.After(e.expires) {
				delete(c.cache, k)
			}
		}
		if len(c.cache) >= listCacheLimit {
			clear(c.cache)
		}
	}
	c.cache[key] = cacheEntry{data: data, expires: now.Add(listCacheTTL)}
	c.mu.Unlock()
	return nil
}

func (c *Client) get(ctx context.Context, path string, query url.Values, dst any) error {
	data, err := c.fetch(ctx, path, query)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, dst); err != nil {
		return errors.New("TMDB returned invalid JSON")
	}
	return nil
}

func (c *Client) fetch(ctx context.Context, path string, query url.Values) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+path+"?"+query.Encode(), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set("Accept", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, errors.New("TMDB request failed")
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusNotFound:
		return nil, ErrNotFound
	default:
		return nil, fmt.Errorf("TMDB returned HTTP %d", resp.StatusCode)
	}
	const limit = 8 << 20
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || len(data) > limit {
		return nil, errors.New("could not read TMDB response")
	}
	return data, nil
}
