// Package tvdb reads the episode lists of shows from TheTVDB, which fill the
// gaps in TMDB's.
package tvdb

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"sync"
	"time"
)

// DefaultBaseURL is the root of TheTVDB's v4 API.
const DefaultBaseURL = "https://api4.thetvdb.com/v4"

// showTTL bounds how long a show's episodes are reused: every visit to its page asks for them.
const showTTL = time.Hour

var errNotFound = errors.New("TheTVDB record not found")

// Text is what TheTVDB says of an episode in one language, empty without a translation.
type Text struct{ Name, Overview string }

// Episode is one episode in the order it aired.
type Episode struct {
	Season, Number int32
	AirDate        string // Empty while unknown.
	Runtime        *int32
	En, De         Text
}

// Client reads episodes with the API key of an account at TheTVDB.
type Client struct {
	key     string
	baseURL string
	http    *http.Client

	mu    sync.Mutex
	token string
	shows map[string]show
}

type show struct {
	episodes []Episode
	fetched  time.Time
}

// New creates a client for the API key.
func New(key string) *Client { return NewWithBaseURL(key, DefaultBaseURL) }

// NewWithBaseURL creates a client against another API root (used by tests).
func NewWithBaseURL(key, baseURL string) *Client {
	return &Client{key: key, baseURL: baseURL, shows: map[string]show{}, http: &http.Client{Timeout: 15 * time.Second}}
}

// Episodes lists the episodes of a show, named by its TheTVDB ID or, when that is 0, by its IMDb ID. It returns none
// for a show TheTVDB doesn't have. While TheTVDB fails it returns the last list it gave.
func (c *Client) Episodes(ctx context.Context, id int32, imdbID string) ([]Episode, error) {
	if id == 0 && imdbID == "" {
		return nil, nil
	}
	key := strconv.Itoa(int(id)) + imdbID
	c.mu.Lock()
	known, ok := c.shows[key]
	c.mu.Unlock()
	if ok && time.Since(known.fetched) < showTTL {
		return known.episodes, nil
	}
	episodes, err := c.fetchShow(ctx, id, imdbID)
	if err != nil && !errors.Is(err, errNotFound) {
		if ok {
			return known.episodes, nil
		}
		return nil, err
	}
	c.mu.Lock()
	c.shows[key] = show{episodes: episodes, fetched: time.Now()}
	c.mu.Unlock()
	return episodes, nil
}

func (c *Client) fetchShow(ctx context.Context, id int32, imdbID string) ([]Episode, error) {
	if id == 0 {
		var found []struct {
			Series *struct {
				ID int32 `json:"id"`
			} `json:"series"`
		}
		if err := c.get(ctx, "/search/remoteid/"+url.PathEscape(imdbID), &found); err != nil {
			return nil, err
		}
		for _, item := range found {
			if item.Series != nil {
				id = item.Series.ID
			}
		}
		if id == 0 {
			return nil, errNotFound
		}
	}
	episodes, err := c.fetchEpisodes(ctx, id, "eng")
	if err != nil {
		return nil, err
	}
	german, err := c.fetchEpisodes(ctx, id, "deu")
	if err != nil {
		return nil, err
	}
	texts := make(map[[2]int32]Text, len(german))
	for _, item := range german {
		texts[[2]int32{item.Season, item.Number}] = item.En
	}
	for i := range episodes {
		episodes[i].De = texts[[2]int32{episodes[i].Season, episodes[i].Number}]
	}
	return episodes, nil
}

// fetchEpisodes reads every episode with its text in language as En.
func (c *Client) fetchEpisodes(ctx context.Context, id int32, language string) ([]Episode, error) {
	var episodes []Episode
	for page := 0; ; page++ {
		var data struct {
			Episodes []struct {
				Season   int32  `json:"seasonNumber"`
				Number   int32  `json:"number"`
				Aired    string `json:"aired"`
				Runtime  *int32 `json:"runtime"`
				Name     string `json:"name"`
				Overview string `json:"overview"`
			} `json:"episodes"`
		}
		if err := c.get(ctx, fmt.Sprintf("/series/%d/episodes/official/%s?page=%d", id, language, page), &data); err != nil {
			return nil, err
		}
		for _, item := range data.Episodes {
			episodes = append(episodes, Episode{
				Season: item.Season, Number: item.Number, AirDate: item.Aired, Runtime: item.Runtime,
				En: Text{Name: item.Name, Overview: item.Overview},
			})
		}
		// TheTVDB's pages hold 500 episodes.
		if len(data.Episodes) < 500 {
			return episodes, nil
		}
	}
}

// get reads the data of an answer. A token lasts a month, so one TheTVDB refuses is replaced once.
func (c *Client) get(ctx context.Context, path string, dst any) error {
	c.mu.Lock()
	token := c.token
	c.mu.Unlock()
	if token != "" {
		if status, err := c.send(ctx, http.MethodGet, path, token, nil, dst); status != http.StatusUnauthorized {
			return err
		}
	}
	login, err := json.Marshal(map[string]string{"apikey": c.key})
	if err != nil {
		return err
	}
	var session struct {
		Token string `json:"token"`
	}
	if _, err = c.send(ctx, http.MethodPost, "/login", "", login, &session); err != nil {
		// Not wrapped: a missing login page is no missing show.
		return fmt.Errorf("signing in to TheTVDB: %s", err.Error())
	}
	c.mu.Lock()
	c.token = session.Token
	c.mu.Unlock()
	_, err = c.send(ctx, http.MethodGet, path, session.Token, nil, dst)
	return err
}

func (c *Client) send(ctx context.Context, method, path, token string, body []byte, dst any) (int, error) {
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.http.Do(req)
	if err != nil {
		return 0, errors.New("TheTVDB request failed")
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusNotFound:
		return resp.StatusCode, errNotFound
	default:
		return resp.StatusCode, fmt.Errorf("TheTVDB returned HTTP %d", resp.StatusCode)
	}
	answer := struct {
		Data any `json:"data"`
	}{Data: dst}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 16<<20)).Decode(&answer); err != nil {
		return resp.StatusCode, errors.New("TheTVDB returned invalid JSON")
	}
	return resp.StatusCode, nil
}
