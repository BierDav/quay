// Package ratings looks up critic scores (the Rotten Tomatoes Tomatometer) for TMDB titles.
//
// Wikidata maps TMDB identifiers to Rotten Tomatoes pages, and the score is read from the page's structured data, so
// new releases and series have scores as soon as Rotten Tomatoes shows one. Wikidata's own recorded Tomatometer, which
// often lags by years or is missing, is the fallback when a page can't be read. No API key is needed. Lookups are
// batched into one SPARQL query and cached, including misses, because scores change slowly.
package ratings

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// DefaultEndpoint is the Wikidata Query Service SPARQL endpoint.
const DefaultEndpoint = "https://query.wikidata.org/sparql"

// DefaultSite is the Rotten Tomatoes site that Wikidata's page identifiers are relative to.
const DefaultSite = "https://www.rottentomatoes.com"

const (
	cacheTTL      = 24 * time.Hour
	missTTL       = 6 * time.Hour
	cacheLimit    = 8192
	maxBatch      = 60
	queryTimeout  = 20 * time.Second
	pageTimeout   = 10 * time.Second
	pageLimit     = 4 << 20
	pageWorkers   = 8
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
	site      string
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

// New creates a client for the given SPARQL endpoint and Rotten Tomatoes site (DefaultEndpoint and DefaultSite in
// production).
func New(endpoint, site, userAgent string) *Client {
	return &Client{
		endpoint:  endpoint,
		site:      strings.TrimSuffix(site, "/"),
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
			found, unread, err := c.lookup(qctx, batch)
			if err == nil {
				c.store(batch, found, unread, now)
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

// store caches a batch's scores and misses, except titles whose page couldn't be read, so the next request retries them.
func (c *Client) store(batch []Key, found map[Key]int, unread map[Key]bool, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.cache) > cacheLimit {
		clear(c.cache)
	}
	for _, k := range batch {
		if unread[k] {
			continue
		}
		score, ok := found[k]
		ttl := missTTL
		if ok {
			ttl = cacheTTL
		}
		c.cache[k] = entry{score: score, found: ok, expires: now.Add(ttl)}
	}
}

// lookup reads each title's score from its Rotten Tomatoes page, falling back to the score Wikidata records. It also
// returns the titles whose page couldn't be read, such as when it timed out.
func (c *Client) lookup(ctx context.Context, keys []Key) (map[Key]int, map[Key]bool, error) {
	recorded, pages, err := c.query(ctx, keys)
	if err != nil {
		return nil, nil, err
	}
	unread := map[Key]bool{}
	var mu sync.Mutex
	var wg sync.WaitGroup
	work := make(chan Key)
	for range min(pageWorkers, len(pages)) {
		wg.Go(func() {
			for k := range work {
				score, ok, err := c.page(ctx, pages[k])
				mu.Lock()
				if ok {
					recorded[k] = score
				}
				if err != nil {
					unread[k] = true
				}
				mu.Unlock()
			}
		})
	}
	for k := range pages {
		work <- k
	}
	close(work)
	wg.Wait()
	return recorded, unread, nil
}

// pagePath is a Rotten Tomatoes page identifier as Wikidata records it, such as "m/dune_part_three" or "tv/severance".
var pagePath = regexp.MustCompile(`^(m|tv)/[A-Za-z0-9_-]+$`)

var jsonLD = regexp.MustCompile(`(?s)<script[^>]*type="application/ld\+json"[^>]*>(.*?)</script>`)

// page reads the Tomatometer from a Rotten Tomatoes page's structured data. A page that doesn't exist has no score;
// any other failure is an error.
func (c *Client) page(ctx context.Context, path string) (int, bool, error) {
	ctx, cancel := context.WithTimeout(ctx, pageTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.site+"/"+path, nil)
	if err != nil {
		return 0, false, err
	}
	req.Header.Set("User-Agent", c.userAgent)
	req.Header.Set("Accept", "text/html")
	resp, err := c.http.Do(req)
	if err != nil {
		return 0, false, err
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusNotFound, http.StatusGone:
		return 0, false, nil
	default:
		return 0, false, fmt.Errorf("rotten tomatoes returned HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, pageLimit))
	if err != nil {
		return 0, false, err
	}
	score, ok := PageScore(body)
	return score, ok, nil
}

// PageScore finds the Tomatometer in a Rotten Tomatoes page's JSON-LD, which names its aggregate rating
// "Tomatometer". A title without enough reviews has no rating value.
func PageScore(html []byte) (int, bool) {
	for _, m := range jsonLD.FindAllSubmatch(html, -1) {
		var doc struct {
			AggregateRating struct {
				Name        string          `json:"name"`
				RatingValue json.RawMessage `json:"ratingValue"`
			} `json:"aggregateRating"`
		}
		if json.Unmarshal(m[1], &doc) != nil || doc.AggregateRating.Name != "Tomatometer" {
			continue
		}
		var value string
		if json.Unmarshal(doc.AggregateRating.RatingValue, &value) != nil {
			value = string(doc.AggregateRating.RatingValue)
		}
		if score, ok := ParsePercent(value); ok {
			return score, true
		}
	}
	return 0, false
}

// query returns the Tomatometer Wikidata records for each key and each key's Rotten Tomatoes page.
func (c *Client) query(ctx context.Context, keys []Key) (map[Key]int, map[Key]string, error) {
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
	sparql := fmt.Sprintf(`SELECT ?id ?page ?score ?method ?date WHERE {
  VALUES ?id { %s }
  ?item wdt:%s ?id .
  { ?item wdt:P1258 ?page }
  UNION
  {
    ?item p:P444 ?st .
    ?st ps:P444 ?score ; pq:P447 wd:%s .
    OPTIONAL { ?st pq:P459 ?method }
    OPTIONAL { ?st pq:P585 ?date }
  }
}`, strings.Join(ids, " "), property, rottenTomato)

	form := url.Values{"query": {sparql}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, nil, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/sparql-results+json")
	req.Header.Set("User-Agent", c.userAgent)
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, nil, errors.New("wikidata request failed")
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, nil, fmt.Errorf("wikidata returned HTTP %d", resp.StatusCode)
	}
	var result struct {
		Results struct {
			Bindings []map[string]struct {
				Value string `json:"value"`
			} `json:"bindings"`
		} `json:"results"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4<<20)).Decode(&result); err != nil {
		return nil, nil, errors.New("wikidata returned invalid JSON")
	}
	type dated struct {
		score int
		date  string
	}
	best := map[Key]dated{}
	pages := map[Key]string{}
	for _, b := range result.Results.Bindings {
		id, err := strconv.Atoi(b["id"].Value)
		if err != nil {
			continue
		}
		k := Key{Kind: kind, ID: int32(id)} //nolint:gosec // TMDB ids fit in int32.
		if page := b["page"].Value; page != "" {
			if pagePath.MatchString(page) {
				pages[k] = page
			}
			continue
		}
		if method := b["method"].Value; method != "" && !strings.HasSuffix(method, "/"+tomatometerID) {
			continue
		}
		score, ok := ParsePercent(b["score"].Value)
		if !ok {
			continue
		}
		d := b["date"].Value
		if prev, ok := best[k]; !ok || d > prev.date {
			best[k] = dated{score: score, date: d}
		}
	}
	out := make(map[Key]int, len(best))
	for k, v := range best {
		out[k] = v.score
	}
	return out, pages, nil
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
