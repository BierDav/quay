package tmdb_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/BierDav/quay/server/internal/tmdb"
)

func trailerClient(t *testing.T, body string) *tmdb.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/movie/7/videos" || r.URL.Query().Get("include_video_language") != "de,en,null" {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return tmdb.NewWithBaseURL("tok", srv.URL)
}

func TestTrailerPrefersOfficialTrailerInLanguage(t *testing.T) {
	client := trailerClient(t, `{"results":[
		{"key":"featurette1","site":"YouTube","type":"Featurette","iso_639_1":"de","official":true},
		{"key":"vimeoTrailer","site":"Vimeo","type":"Trailer","iso_639_1":"de","official":true},
		{"key":"fanTrailerDE","site":"YouTube","type":"Trailer","iso_639_1":"de","official":false},
		{"key":"teaserDE_123","site":"YouTube","type":"Teaser","iso_639_1":"de","official":true},
		{"key":"trailerEN_12","site":"YouTube","type":"Trailer","iso_639_1":"en","official":true},
		{"key":"trailerDE_12","site":"YouTube","type":"Trailer","iso_639_1":"de","official":true,"name":"Offizieller Trailer"}
	]}`)
	video, ok, err := client.Trailer(context.Background(), "movie", 7, "de-AT")
	if err != nil || !ok {
		t.Fatalf("Trailer() = %v, %v", ok, err)
	}
	if video.Key != "trailerDE_12" || video.Name != "Offizieller Trailer" {
		t.Fatalf("picked %q (%q), want the official German trailer", video.Key, video.Name)
	}
}

func TestTrailerReportsNoneWithoutYouTubeTrailer(t *testing.T) {
	client := trailerClient(t, `{"results":[{"key":"clip","site":"YouTube","type":"Clip","iso_639_1":"de"}]}`)
	if _, ok, err := client.Trailer(context.Background(), "movie", 7, "de"); err != nil || ok {
		t.Fatalf("Trailer() = %v, %v; want none", ok, err)
	}
}
