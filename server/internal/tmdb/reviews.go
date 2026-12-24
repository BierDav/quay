package tmdb

import (
	"cmp"
	"context"
	"fmt"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

const (
	// maxReviews is how many reviews Reviews returns at most.
	maxReviews = 20
	// maxReviewPages bounds how many of TMDB's pages (20 reviews each) are read per language to find the newest.
	maxReviewPages = 5
)

// Review is one TMDB member's review of a title.
type Review struct {
	ID string
	// Author is the name the member goes by.
	Author string
	// Rating is what the author gave the title out of 10; nil when they gave none.
	Rating *float64
	// Text is the review as its author wrote it, with "\n" line ends. It comes from a stranger and may contain
	// Markdown or HTML: show it as plain text only.
	Text string
	// Spoilers says whether the author mentions spoilers. TMDB has no such mark of its own.
	Spoilers  bool
	CreatedAt time.Time
}

// URL is the review's page on TMDB.
func (r Review) URL() string {
	return "https://www.themoviedb.org/review/" + url.PathEscape(r.ID)
}

// Reviews returns what TMDB members wrote about a movie or show ("movie" or "tv"): reviews in the requested language
// first, then English ones, each newest first, and at most maxReviews. TMDB keeps reviews per language and most are
// in English.
func (c *Client) Reviews(ctx context.Context, mediaType string, id int32, language string) ([]Review, error) {
	languages := []string{language}
	if lang, _, _ := strings.Cut(strings.ToLower(language), "-"); lang != "en" {
		languages = append(languages, "en-US")
	}
	reviews := []Review{}
	seen := map[string]bool{}
	for _, lang := range languages {
		inLanguage, err := c.reviewsIn(ctx, mediaType, id, lang)
		if err != nil {
			return nil, err
		}
		for _, r := range inLanguage {
			if !seen[r.ID] {
				seen[r.ID] = true
				reviews = append(reviews, r)
			}
		}
	}
	return reviews[:min(len(reviews), maxReviews)], nil
}

// reviewsIn returns a title's reviews in one language, newest first.
func (c *Client) reviewsIn(ctx context.Context, mediaType string, id int32, language string) ([]Review, error) {
	var reviews []Review
	path := fmt.Sprintf("/%s/%d/reviews", mediaType, id)
	for page := 1; page <= maxReviewPages; page++ {
		query := url.Values{"language": {language}}
		if page > 1 {
			query.Set("page", strconv.Itoa(page))
		}
		var result struct {
			TotalPages int `json:"total_pages"`
			Results    []struct {
				ID            string `json:"id"`
				Author        string `json:"author"`
				AuthorDetails struct {
					Username string   `json:"username"`
					Rating   *float64 `json:"rating"`
				} `json:"author_details"`
				Content   string    `json:"content"`
				CreatedAt time.Time `json:"created_at"`
			} `json:"results"`
		}
		if err := c.cachedGet(ctx, path, query, &result); err != nil {
			return nil, err
		}
		for _, r := range result.Results {
			text := strings.TrimSpace(strings.ReplaceAll(r.Content, "\r\n", "\n"))
			if r.ID == "" || text == "" {
				continue
			}
			review := Review{
				ID: r.ID, Author: strings.TrimSpace(cmp.Or(r.Author, r.AuthorDetails.Username)), Text: text,
				Spoilers: MentionsSpoilers(text), CreatedAt: r.CreatedAt,
			}
			// TMDB's lowest rating is 0.5; it also writes 0 for none.
			if rating := r.AuthorDetails.Rating; rating != nil && *rating > 0 && *rating <= 10 {
				review.Rating = rating
			}
			reviews = append(reviews, review)
		}
		if page >= result.TotalPages {
			break
		}
	}
	slices.SortStableFunc(reviews, func(a, b Review) int { return b.CreatedAt.Compare(a.CreatedAt) })
	return reviews, nil
}

var (
	// spoilerFree matches how reviewers promise there are none, in English and German. "Without spoilers" isn't one:
	// as often it says that a film can't be discussed that way.
	spoilerFree = regexp.MustCompile(`(?i)\b(?:no|non|zero|keine)[ -]spoilers?\b|\bspoiler[ -]?(?:free|frei\w*)\b`)
	// notSpoilerFree matches the opposite, a warning in the same words, with up to three between ("not a completely")
	// and Markdown's emphasis around them.
	notSpoilerFree = regexp.MustCompile(`(?i)(?:\b(?:can)?not|n['’]t|\bnicht|\bkeine?[nrms]?)[*_]*` +
		`(?:\s+[^\s.,;:!?]+){0,3}\s+[*_]*spoiler[ -]?(?:free|frei)`)
)

// MentionsSpoilers says whether a review speaks of spoilers other than to promise there are none.
func MentionsSpoilers(text string) bool {
	return notSpoilerFree.MatchString(text) ||
		strings.Contains(strings.ToLower(spoilerFree.ReplaceAllString(text, "")), "spoiler")
}
