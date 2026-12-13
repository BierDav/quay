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
	"time"
)

// ErrNotFound indicates that TMDB has no matching title or season.
var ErrNotFound = errors.New("TMDB record not found")

// Client reads television metadata from TMDB.
type Client struct {
	token string
	http  *http.Client
}

// New creates a TMDB client using a read access token.
func New(token string) *Client {
	return &Client{token: token, http: &http.Client{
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
	err := c.get(ctx, "/tv/"+strconv.Itoa(int(id)), url.Values{"language": {language}}, &show)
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

func (c *Client) get(ctx context.Context, path string, query url.Values, dst any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://api.themoviedb.org/3"+path+"?"+query.Encode(), nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set("Accept", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return errors.New("TMDB request failed")
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusNotFound:
		return ErrNotFound
	default:
		return fmt.Errorf("TMDB returned HTTP %d", resp.StatusCode)
	}
	const limit = 8 << 20
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || len(data) > limit {
		return errors.New("could not read TMDB response")
	}
	if err := json.Unmarshal(data, dst); err != nil {
		return errors.New("TMDB returned invalid JSON")
	}
	return nil
}
