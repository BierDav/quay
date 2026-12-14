// Package ratings looks up critic scores (the Rotten Tomatoes Tomatometer) for TMDB titles.
//
// Scores come from Wikidata, which records the Tomatometer for most films (and some series) together with the
// film's TMDB identifier, so no API key is needed. Lookups are batched into one SPARQL query and cached, including
// misses, because scores change slowly.
package ratings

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

// DefaultEndpoint is the Wikidata Query Service SPARQL endpoint.
const DefaultEndpoint = "https://query.wikidata.org/sparql"

const (
	cacheTTL      = 24 * time.Hour
	missTTL       = 6 * time.Hour
	cacheLimit    = 8192
	maxBatch      = 60
	queryTimeout  = 20 * time.Second
	tomatometerID = "Q108403393" // Wikidata item "Tomatometer score"
	rottenTomato  = "Q105584"    // Wikidata item "Rotten Tomatoes"
)

// Kind is TMDB's media type of a title.
type Kind string

const (
	// Movie is a TMDB movie id.
	Movie Kind = "movie"
	// TV is a TMDB TV series id.
	TV Kind = "tv"
)

// Key identifies a TMDB title.
type Key struct {
	Kind Kind
	ID   int32
}

// Client resolves Tomatometer scores.
type Client struct {
	endpoint  string
	userAgent string
	http      *http.Client

	mu    sync.Mutex
	cache map[Key]entry
}

type entry struct {
	score   int
	found   bool
	expires time.Time
}

// New creates a client for the given SPARQL endpoint (DefaultEndpoint in production).
func New(endpoint, userAgent string) *Client {
	return &Client{
		endpoint:  endpoint,
		userAgent: userAgent,
		http:      &http.Client{Timeout: queryTimeout},
		cache:     map[Key]entry{},
	}
}

// Tomatometer returns the latest Tomatometer percentage for each key that has one. Keys without a score are
// absent from the result. A failed lookup returns the cached scores it has and the error.
func (c *Client) Tomatometer(ctx context.Context, keys []Key) (map[Key]int, error) {
	out := make(map[Key]int, len(keys))
	var missing []Key
	now := time.Now()
	c.mu.Lock()
	seen := map[Key]bool{}
	for _, k := range keys {
		if k.ID <= 0 || seen[k] || (k.Kind != Movie && k.Kind != TV) {
			continue
		}
		seen[k] = true
		if e, ok := c.cache[k]; ok && now.Before(e.expires) {
			if e.found {
				out[k] = e.score
			}
			continue
		}
		missing = append(missing, k)
	}
	c.mu.Unlock()

	// Lookups finish in the background even when the caller stops waiting, so the next request finds them cached.
	type result struct {
		found map[Key]int
		batch []Key
		err   error
	}
	var batches [][]Key
	for _, kind := range []Kind{Movie, TV} {
		var ofKind []Key
		for _, k := range missing {
			if k.Kind == kind {
				ofKind = append(ofKind, k)
			}
		}
		for start := 0; start < len(ofKind); start += maxBatch {
			batches = append(batches, ofKind[start:min(start+maxBatch, len(ofKind))])
		}
	}
	results := make(chan result, len(batches))
	for _, batch := range batches {
		go func() {
			qctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), queryTimeout)
			defer cancel()
			found, err := c.query(qctx, batch)
			if err == nil {
				c.store(batch, found, now)
			}
			results <- result{found: found, batch: batch, err: err}
		}()
	}
	var errs []error
	for range batches {
		select {
		case r := <-results:
			if r.err != nil {
				errs = append(errs, r.err)
			}
			for k, v := range r.found {
				out[k] = v
			}
		case <-ctx.Done():
			return out, errors.Join(append(errs, ctx.Err())...)
		}
	}
	return out, errors.Join(errs...)
}

func (c *Client) store(batch []Key, found map[Key]int, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.cache) > cacheLimit {
		clear(c.cache)
	}
	for _, k := range batch {
		score, ok := found[k]
		ttl := missTTL
		if ok {
			ttl = cacheTTL
		}
		c.cache[k] = entry{score: score, found: ok, expires: now.Add(ttl)}
	}
}

func (c *Client) query(ctx context.Context, keys []Key) (map[Key]int, error) {
	ids := make([]string, 0, len(keys))
	for _, k := range keys {
		ids = append(ids, strconv.Quote(strconv.Itoa(int(k.ID))))
	}
	kind := keys[0].Kind
	property := "P4947" // TMDB movie ID
	if kind == TV {
		property = "P4983" // TMDB TV series ID
	}
	// Older statements carry no determination method; a bare percentage from Rotten Tomatoes is the Tomatometer.
	// Statements with another method (audience score, average rating) are skipped below. One query per kind:
	// a UNION over both TMDB properties is an order of magnitude slower on the query service.
	sparql := fmt.Sprintf(`SELECT ?id ?score ?method ?date WHERE {
  VALUES ?id { %s }
  ?item wdt:%s ?id .
  ?item p:P444 ?st .
  ?st ps:P444 ?score ; pq:P447 wd:%s .
  OPTIONAL { ?st pq:P459 ?method }
  OPTIONAL { ?st pq:P585 ?date }
}`, strings.Join(ids, " "), property, rottenTomato)

	form := url.Values{"query": {sparql}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/sparql-results+json")
	req.Header.Set("User-Agent", c.userAgent)
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, errors.New("wikidata request failed")
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("wikidata returned HTTP %d", resp.StatusCode)
	}
	var result struct {
		Results struct {
			Bindings []map[string]struct {
				Value string `json:"value"`
			} `json:"bindings"`
		} `json:"results"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4<<20)).Decode(&result); err != nil {
		return nil, errors.New("wikidata returned invalid JSON")
	}
	type dated struct {
		score int
		date  string
	}
	best := map[Key]dated{}
	for _, b := range result.Results.Bindings {
		id, err := strconv.Atoi(b["id"].Value)
		if err != nil {
			continue
		}
		if method := b["method"].Value; method != "" && !strings.HasSuffix(method, "/"+tomatometerID) {
			continue
		}
		score, ok := ParsePercent(b["score"].Value)
		if !ok {
			continue
		}
		k := Key{Kind: kind, ID: int32(id)} //nolint:gosec // TMDB ids fit in int32.
		d := b["date"].Value
		if prev, ok := best[k]; !ok || d > prev.date {
			best[k] = dated{score: score, date: d}
		}
	}
	out := make(map[Key]int, len(best))
	for k, v := range best {
		out[k] = v.score
	}
	return out, nil
}

// ParsePercent reads a Tomatometer value such as "87%" or "87 %".
func ParsePercent(value string) (int, bool) {
	v := strings.TrimSpace(strings.TrimSuffix(strings.TrimSpace(value), "%"))
	n, err := strconv.Atoi(v)
	if err != nil || n < 0 || n > 100 {
		return 0, false
	}
	return n, true
}
