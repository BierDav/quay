package tmdb_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/BierDav/quay/server/internal/tmdb"
)

func certificationClient(t *testing.T, path, body string) *tmdb.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != path {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return tmdb.NewWithBaseURL("tok", srv.URL)
}

func TestMovieCertificationPrefersRegionOrderAndTheatricalRelease(t *testing.T) {
	client := certificationClient(t, "/movie/7/release_dates", `{"results":[
		{"iso_3166_1":"US","release_dates":[{"certification":"PG-13","type":3}]},
		{"iso_3166_1":"DE","release_dates":[{"certification":"16","type":3}]},
		{"iso_3166_1":"AT","release_dates":[
			{"certification":"","type":1},
			{"certification":"14","type":4},
			{"certification":"12","type":3}
		]}
	]}`)
	cert, ok, err := client.Certification(context.Background(), "movie", 7, []string{"AT", "DE", "US"})
	if err != nil || !ok {
		t.Fatalf("Certification() = %v, %v", ok, err)
	}
	if cert.Region != "AT" || cert.Label != "12" || cert.MinimumAge == nil || *cert.MinimumAge != 12 {
		t.Fatalf("Certification() = %+v, want Austria's theatrical 12", cert)
	}
}

func TestShowCertificationFallsBackPastMissingRegions(t *testing.T) {
	client := certificationClient(t, "/tv/9/content_ratings", `{"results":[
		{"iso_3166_1":"AT","rating":""},
		{"iso_3166_1":"US","rating":"TV-MA"},
		{"iso_3166_1":"DE","rating":"16"}
	]}`)
	cert, ok, err := client.Certification(context.Background(), "tv", 9, []string{"AT", "DE", "US"})
	if err != nil || !ok || cert.Region != "DE" || cert.Label != "16" || *cert.MinimumAge != 16 {
		t.Fatalf("Certification() = %+v, %v, %v; want Germany's 16", cert, ok, err)
	}

	cert, ok, err = client.Certification(context.Background(), "tv", 9, []string{"AT", "US"})
	if err != nil || !ok || cert.Region != "US" || cert.Label != "TV-MA" || *cert.MinimumAge != 17 {
		t.Fatalf("Certification() = %+v, %v, %v; want the US TV-MA as 17", cert, ok, err)
	}
}

func TestCertificationReportsNoneWithoutRatingInRegions(t *testing.T) {
	client := certificationClient(t, "/tv/9/content_ratings", `{"results":[{"iso_3166_1":"US","rating":"NR"}]}`)
	if _, ok, err := client.Certification(context.Background(), "tv", 9, []string{"AT", "DE", "US"}); err != nil || ok {
		t.Fatalf("Certification() = %v, %v; want none", ok, err)
	}
}

func TestPickCertificationKeepsLabelWithoutAge(t *testing.T) {
	cert, ok := tmdb.PickCertification(map[string][]string{"US": {"PG"}}, []string{"AT", "US"})
	if !ok || cert.Label != "PG" || cert.MinimumAge != nil {
		t.Fatalf("PickCertification() = %+v, %v; want the raw PG label without an age", cert, ok)
	}
}

func TestMinimumAge(t *testing.T) {
	cases := map[string]int{
		"0": 0, "6": 6, "12": 12, "FSK 16": 16, "ab 6": 6, "16+": 16, "6 Jahre": 6, "o.Al.": 0,
		"G": 0, "PG-13": 13, "R": 17, "NC-17": 18, "TV-Y7": 7, "TV-14": 14, "TV-MA": 17,
	}
	for label, want := range cases {
		if got, ok := tmdb.MinimumAge(label); !ok || got != want {
			t.Errorf("MinimumAge(%q) = %d, %v; want %d", label, got, ok, want)
		}
	}
	for _, label := range []string{"PG", "TV-PG", "L", "", "99"} {
		if got, ok := tmdb.MinimumAge(label); ok {
			t.Errorf("MinimumAge(%q) = %d; want no age", label, got)
		}
	}
}
