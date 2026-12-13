package watchsync

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/PuerkitoBio/goquery"
)

const serienStreamOrigin = "https://serienstream.to"

var (
	episodePath = regexp.MustCompile(`^/serie/([a-z0-9-]+)/staffel-([0-9]+)/episode-([0-9]+)$`)
	seriesPath  = regexp.MustCompile(`^/serie/([a-z0-9-]+)/?$`)
	imdbPath    = regexp.MustCompile(`^/title/(tt[0-9]+)(?:/|$)`)
	seriesID    = regexp.MustCompile(`"seriesId"\s*:\s*([0-9]+)|id="series-desc-(?:episode-)?([0-9]+)"`)
	episodeID   = regexp.MustCompile(`"episodeId"\s*:\s*([0-9]+)|id="desc-([0-9]+)"`)
	errSession  = errors.New("SerienStream login required or expired")
)

type episode struct {
	slug   string
	season int32
	number int32
}

type webClient struct {
	base        *url.URL
	http        *http.Client
	email       string
	password    string
	csrf        string
	nextRequest time.Time
	spacing     time.Duration
}

func newWebClient(origin, email, password string, spacing time.Duration) (*webClient, error) {
	base, err := url.Parse(origin)
	if err != nil {
		return nil, err
	}
	jar, err := cookiejar.New(nil)
	if err != nil {
		return nil, err
	}
	return &webClient{
		base: base, email: email, password: password, spacing: spacing,
		http: &http.Client{
			Jar: jar, Timeout: 30 * time.Second,
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				if req.URL.Scheme != base.Scheme || req.URL.Host != base.Host || len(via) >= 5 {
					return http.ErrUseLastResponse
				}
				// Return control to the caller before submitting credentials again.
				if req.URL.Path == "/login" {
					return http.ErrUseLastResponse
				}
				return nil
			},
		},
	}, nil
}

func (c *webClient) request(
	ctx context.Context, method, path, contentType string, body io.Reader, jsonResponse bool,
) ([]byte, error) {
	ref, err := url.Parse(path)
	if err != nil {
		return nil, errors.New("invalid SerienStream request URL")
	}
	target := c.base.ResolveReference(ref)
	if target.Scheme != c.base.Scheme || target.Host != c.base.Host || target.User != nil {
		return nil, errors.New("unexpected SerienStream request origin")
	}
	if wait := time.Until(c.nextRequest); wait > 0 {
		timer := time.NewTimer(wait)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-timer.C:
		}
	}
	c.nextRequest = time.Now().Add(c.spacing)

	req, err := http.NewRequestWithContext(ctx, method, target.String(), body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "Quay/1.0 (watch history sync)")
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
		req.Header.Set("Origin", c.base.Scheme+"://"+c.base.Host)
		req.Header.Set("Referer", target.String())
	}
	if jsonResponse {
		req.Header.Set("Accept", "application/json")
		req.Header.Set("X-Requested-With", "XMLHttpRequest")
		if method == http.MethodPost {
			req.Header.Set("X-CSRF-TOKEN", c.csrf)
		}
	}

	resp, err := c.http.Do(req)
	if err != nil {
		var requestErr *url.Error
		if errors.As(err, &requestErr) {
			err = requestErr.Err
		}
		return nil, fmt.Errorf("SerienStream request to %s failed: %w", target.Path, err)
	}
	defer func() { _ = resp.Body.Close() }()

	switch {
	case resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == 419:
		return nil, errSession
	case resp.StatusCode >= 300 && resp.StatusCode < 400:
		location, locationErr := resp.Location()
		if locationErr == nil && location.Path == "/login" {
			return nil, errSession
		}
		return nil, fmt.Errorf("unexpected SerienStream redirect from %s", target.Path)
	case resp.StatusCode >= 400:
		return nil, &httpStatus{code: resp.StatusCode, path: target.Path}
	}
	if jsonResponse && !strings.Contains(resp.Header.Get("Content-Type"), "json") {
		return nil, errors.New("SerienStream returned an unexpected response type")
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, err
	}
	return data, nil
}

type httpStatus struct {
	code int
	path string
}

func (e *httpStatus) Error() string {
	return fmt.Sprintf("SerienStream returned HTTP %d on %s", e.code, e.path)
}

func missing(err error) bool {
	var status *httpStatus
	return errors.As(err, &status) && status.code == http.StatusNotFound
}

func document(data []byte) (*goquery.Document, error) {
	return goquery.NewDocumentFromReader(bytes.NewReader(data))
}

func (c *webClient) login(ctx context.Context) error {
	c.csrf = ""
	page, err := c.request(ctx, http.MethodGet, "/login", "", nil, false)
	if err != nil {
		return err
	}
	doc, err := document(page)
	if err != nil {
		return err
	}
	token := doc.Find(`input[name="_token"]`).First().AttrOr("value", "")
	if token == "" {
		return errors.New("SerienStream login form did not contain a CSRF token")
	}
	form := url.Values{"_token": {token}, "email": {c.email}, "password": {c.password}}
	_, err = c.request(ctx, http.MethodPost, "/login", "application/x-www-form-urlencoded", strings.NewReader(form.Encode()), false)
	if err != nil {
		return fmt.Errorf("SerienStream sign-in: %w", err)
	}

	account, err := c.request(ctx, http.MethodGet, "/account", "", nil, false)
	if err != nil {
		return err
	}
	doc, err = document(account)
	if err != nil {
		return err
	}
	if doc.Find(`form[action$="/logout"]`).Length() == 0 {
		return errSession
	}
	c.csrf = doc.Find(`meta[name="csrf-token"]`).First().AttrOr("content", "")
	if c.csrf == "" {
		return errors.New("SerienStream account page did not contain a CSRF token")
	}
	return nil
}

func (c *webClient) authenticated(
	ctx context.Context, method, path string, body []byte, jsonResponse bool,
) ([]byte, error) {
	if c.csrf == "" {
		if err := c.login(ctx); err != nil {
			return nil, err
		}
	}
	contentType := ""
	if body != nil {
		contentType = "application/json"
	}
	data, err := c.request(ctx, method, path, contentType, bytes.NewReader(body), jsonResponse)
	if !errors.Is(err, errSession) {
		return data, err
	}
	if err := c.login(ctx); err != nil {
		return nil, err
	}
	return c.request(ctx, method, path, contentType, bytes.NewReader(body), jsonResponse)
}

func (c *webClient) history(ctx context.Context, path string) ([]episode, string, error) {
	data, err := c.authenticated(ctx, http.MethodGet, path, nil, false)
	if err != nil {
		return nil, "", err
	}
	doc, err := document(data)
	if err != nil {
		return nil, "", err
	}
	if doc.Find(`form[action$="/logout"]`).Length() == 0 {
		c.csrf = ""
		return nil, "", errSession
	}

	var episodes []episode
	seen := map[episode]bool{}
	for _, link := range doc.Find(`a[href^="/serie/"]`).EachIter() {
		match := episodePath.FindStringSubmatch(link.AttrOr("href", ""))
		if match == nil {
			continue
		}
		season, seasonErr := strconv.ParseInt(match[2], 10, 32)
		number, numberErr := strconv.ParseInt(match[3], 10, 32)
		if seasonErr != nil || numberErr != nil || number == 0 {
			continue
		}
		value := episode{slug: match[1], season: int32(season), number: int32(number)}
		if !seen[value] {
			seen[value] = true
			episodes = append(episodes, value)
		}
	}
	next := doc.Find(`a.page-link[rel="next"][href]`).First().AttrOr("href", "")
	if next == "" {
		return episodes, "", nil
	}
	current, err := c.base.Parse(path)
	if err != nil {
		return nil, "", err
	}
	target, err := current.Parse(next)
	if err != nil || target.Scheme != c.base.Scheme || target.Host != c.base.Host ||
		target.Path != "/account/watch-history" || target.Query().Get("cursor") == "" {
		return nil, "", errors.New("invalid SerienStream history pagination link")
	}
	return episodes, target.RequestURI(), nil
}

func (c *webClient) imdb(ctx context.Context, slug string) (*string, error) {
	data, err := c.request(ctx, http.MethodGet, "/serie/"+url.PathEscape(slug), "", nil, false)
	if err != nil {
		return nil, err
	}
	doc, err := document(data)
	if err != nil {
		return nil, err
	}
	for _, link := range doc.Find(`a[href*="imdb.com/title/"]`).EachIter() {
		target, err := url.Parse(link.AttrOr("href", ""))
		if err == nil && (target.Hostname() == "www.imdb.com" || target.Hostname() == "imdb.com") {
			if match := imdbPath.FindStringSubmatch(target.Path); match != nil {
				return &match[1], nil
			}
		}
	}
	return nil, nil
}

func (c *webClient) suggestions(ctx context.Context, name string) ([]string, error) {
	data, err := c.request(ctx, http.MethodGet, "/api/search/suggest?"+url.Values{"term": {name}}.Encode(), "", nil, true)
	if err != nil {
		return nil, err
	}
	var reply struct {
		Shows []struct{ URL string } `json:"shows"`
	}
	if err := json.Unmarshal(data, &reply); err != nil {
		return nil, err
	}
	var slugs []string
	for _, hit := range reply.Shows {
		if match := seriesPath.FindStringSubmatch(hit.URL); match != nil {
			slugs = append(slugs, match[1])
		}
	}
	return slugs, nil
}

func firstID(pattern *regexp.Regexp, page []byte) int64 {
	for _, match := range pattern.FindSubmatch(page) {
		if id, err := strconv.ParseInt(string(match), 10, 64); err == nil {
			return id
		}
	}
	return 0
}

func (c *webClient) markWatched(ctx context.Context, e episode) error {
	path := fmt.Sprintf("/serie/%s/staffel-%d/episode-%d", url.PathEscape(e.slug), e.season, e.number)
	page, err := c.request(ctx, http.MethodGet, path, "", nil, false)
	if err != nil {
		return err
	}
	series, id := firstID(seriesID, page), firstID(episodeID, page)
	if series == 0 || id == 0 {
		return errors.New("SerienStream episode page did not contain episode identifiers")
	}
	payload, err := json.Marshal(map[string]any{
		"series_id": series, "episode_id": id, "season_no": e.season, "episode_no": e.number, "seen": true,
	})
	if err != nil {
		return err
	}
	reply, err := c.authenticated(ctx, http.MethodPost, "/api/episodes/watched", payload, true)
	if err != nil {
		return err
	}
	var result struct{ Seen json.RawMessage }
	if err := json.Unmarshal(reply, &result); err != nil {
		return err
	}
	switch string(result.Seen) {
	case "true", "1", `"true"`, `"1"`:
		return nil
	default:
		return errors.New("SerienStream did not confirm the watched update")
	}
}
