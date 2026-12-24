package tmdb_test

import (
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"

	"github.com/BierDav/quay/server/internal/tmdb"
)

// reviewClient answers TMDB's reviews of movie 7 by "language" or "language/page"; anything else is not found.
func reviewClient(t *testing.T, bodies map[string]string) *tmdb.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := r.URL.Query().Get("language")
		if page := r.URL.Query().Get("page"); page != "" {
			key += "/" + page
		}
		body, ok := bodies[key]
		if r.URL.Path != "/movie/7/reviews" || !ok {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return tmdb.NewWithBaseURL("tok", srv.URL)
}

func ids(reviews []tmdb.Review) []string {
	out := make([]string, 0, len(reviews))
	for _, r := range reviews {
		out = append(out, r.ID)
	}
	return out
}

func TestReviewsInLanguageFirstThenEnglishNewestFirst(t *testing.T) {
	t.Parallel()
	client := reviewClient(t, map[string]string{
		"de-DE": `{"page":1,"total_pages":1,"results":[
			{"id":"de1","author":"Anna","author_details":{"username":"anna","rating":8.0},"content":"Schön.","created_at":"2020-12-24T10:00:00.000Z"}
		]}`,
		"en-US": `{"page":1,"total_pages":2,"results":[
			{"id":"old","author":"Ben","author_details":{"username":"ben","rating":null},"content":"Fine.","created_at":"2018-06-09T17:51:53.359Z"},
			{"id":"de1","author":"Anna","author_details":{"username":"anna","rating":8.0},"content":"Schön.","created_at":"2020-12-24T10:00:00.000Z"}
		]}`,
		"en-US/2": `{"page":2,"total_pages":2,"results":[
			{"id":"new","author":"","author_details":{"username":"cleo","rating":0},"content":" One.\r\n\r\n<b>Two</b> ","created_at":"2024-01-02T00:00:00.000Z"},
			{"id":"blank","author":"Dan","author_details":{"username":"dan","rating":1},"content":" \r\n ","created_at":"2025-01-02T00:00:00.000Z"}
		]}`,
	})
	reviews, err := client.Reviews(t.Context(), "movie", 7, "de-DE")
	if err != nil {
		t.Fatal(err)
	}
	if got, want := ids(reviews), []string{"de1", "new", "old"}; !slices.Equal(got, want) {
		t.Fatalf("Reviews() = %v, want %v", got, want)
	}
	if r := reviews[0]; r.Rating == nil || *r.Rating != 8 || r.URL() != "https://www.themoviedb.org/review/de1" {
		t.Errorf("unexpected German review: %+v (%s)", r, r.URL())
	}
	// The user name stands in for a missing name, 0 is no rating, and the text stays as written.
	if r := reviews[1]; r.Author != "cleo" || r.Rating != nil || r.Text != "One.\n\n<b>Two</b>" {
		t.Errorf("unexpected English review: %+v", r)
	}
}

func TestReviewsOfATitleWithoutAny(t *testing.T) {
	t.Parallel()
	client := reviewClient(t, map[string]string{"en-US": `{"page":1,"total_pages":0,"results":[]}`})
	reviews, err := client.Reviews(t.Context(), "movie", 7, "en-US")
	if err != nil || reviews == nil || len(reviews) != 0 {
		t.Fatalf("Reviews() = %v, %v; want an empty list", reviews, err)
	}
}

func TestReviewsReportAFailedLookup(t *testing.T) {
	t.Parallel()
	client := reviewClient(t, map[string]string{"de-DE": `{"page":1,"total_pages":0,"results":[]}`})
	if _, err := client.Reviews(t.Context(), "movie", 7, "de-DE"); err == nil {
		t.Fatal("Reviews() hides that the English reviews could not be read")
	}
}

func TestMentionsSpoilers(t *testing.T) {
	t.Parallel()
	for text, want := range map[string]bool{
		"A warm film for the whole family.":                               false,
		"SPOILERS ahead: he gets home.":                                   true,
		"Achtung, Spoiler! Am Ende schneit es.":                           true,
		"If you enjoy reading my Spoiler-Free reviews, follow my blog.":   false,
		"No spoilers here, just go and see it.":                           false,
		"Eine spoilerfreie Kritik.":                                       false,
		"My spoiler-free take is above. Below, a spoiler: the dog lives.": true,
		"This is not a spoiler-free review. He gets home.":                true,
		"This review isn’t spoiler free: he gets home.":                   true,
		"I cannot keep this entirely spoiler-free.":                       true,
		"This review is not 100% spoiler-free.":                           true,
		"This review is **not** spoiler-free.":                            true,
		"I did not like it. Spoiler-free review below.":                   false,
		"Diese Kritik ist nicht spoilerfrei.":                             true,
		"Diese Kritik ist nicht völlig spoilerfrei.":                      true,
		"Das ist kein spoilerfreier Text.":                                true,
		"It can't be discussed without spoilers, so stop here.":           true,
		"Ohne Spoiler geht es nicht: Am Ende schneit es.":                 true,
	} {
		if got := tmdb.MentionsSpoilers(text); got != want {
			t.Errorf("MentionsSpoilers(%q) = %v, want %v", text, got, want)
		}
	}
}
