package tmdb

import (
	"context"
	"fmt"
	"net/url"
	"slices"
	"strconv"
	"strings"
)

// Certification is a title's age rating as one country certifies it.
type Certification struct {
	// Region is the ISO 3166-1 country the rating comes from, such as "AT".
	Region string
	// Label is the rating as certified, such as "12", "FSK 16" or "PG-13".
	Label string
	// MinimumAge is the youngest age the rating admits, when the label names one.
	MinimumAge *int
}

// Certification returns a movie's or show's age rating in the first of regions that has one: a movie's
// release_dates certification, a show's content_ratings rating. ok is false when none of regions has a rating.
func (c *Client) Certification(ctx context.Context, mediaType string, id int32, regions []string) (Certification, bool, error) {
	byRegion := map[string][]string{}
	switch mediaType {
	case "movie":
		var result struct {
			Results []struct {
				Region       string        `json:"iso_3166_1"`
				ReleaseDates []releaseDate `json:"release_dates"`
			} `json:"results"`
		}
		if err := c.cachedGet(ctx, fmt.Sprintf("/movie/%d/release_dates", id), url.Values{}, &result); err != nil {
			return Certification{}, false, err
		}
		for _, r := range result.Results {
			dates := slices.Clone(r.ReleaseDates)
			// A theatrical release's rating first, then the limited, digital, physical, TV and premiere ones.
			slices.SortStableFunc(dates, func(a, b releaseDate) int { return releaseRank(a.Type) - releaseRank(b.Type) })
			for _, d := range dates {
				byRegion[r.Region] = append(byRegion[r.Region], d.Certification)
			}
		}
	case "tv":
		var result struct {
			Results []struct {
				Region string `json:"iso_3166_1"`
				Rating string `json:"rating"`
			} `json:"results"`
		}
		if err := c.cachedGet(ctx, fmt.Sprintf("/tv/%d/content_ratings", id), url.Values{}, &result); err != nil {
			return Certification{}, false, err
		}
		for _, r := range result.Results {
			byRegion[r.Region] = append(byRegion[r.Region], r.Rating)
		}
	default:
		return Certification{}, false, fmt.Errorf("unknown TMDB media type %q", mediaType)
	}
	cert, ok := PickCertification(byRegion, regions)
	return cert, ok, nil
}

// releaseDate is one of a movie's releases in a country, with the rating it was released under.
type releaseDate struct {
	Certification string `json:"certification"`
	Type          int    `json:"type"`
}

// releaseRank orders TMDB release types for picking a movie's rating: theatrical (3) first, premiere (1) last.
func releaseRank(releaseType int) int {
	switch releaseType {
	case 3:
		return 0
	case 2:
		return 1
	case 4:
		return 2
	case 5:
		return 3
	case 6:
		return 4
	default:
		return 5
	}
}

// PickCertification takes the first rating in the first of regions that has one, in each region's own order.
// Blank labels and "not rated" ones do not count.
func PickCertification(byRegion map[string][]string, regions []string) (Certification, bool) {
	for _, region := range regions {
		for _, label := range byRegion[region] {
			label = strings.TrimSpace(label)
			if label == "" || unrated[strings.ToUpper(label)] {
				continue
			}
			cert := Certification{Region: region, Label: label}
			if age, ok := MinimumAge(label); ok {
				cert.MinimumAge = &age
			}
			return cert, true
		}
	}
	return Certification{}, false
}

var unrated = map[string]bool{"NR": true, "UR": true, "NOT RATED": true, "UNRATED": true}

// usAges maps the US film and TV ratings that name an age. PG and TV-PG only advise parental guidance and keep
// their label.
var usAges = map[string]int{
	"G": 0, "PG-13": 13, "R": 17, "NC-17": 18,
	"TV-Y": 0, "TV-Y7": 7, "TV-G": 0, "TV-14": 14, "TV-MA": 17,
}

// MinimumAge reads the youngest admitted age from an age rating: a number with or without a prefix or suffix
// ("12", "FSK 16", "ab 6", "16+", "6 Jahre"), or a US rating that names one ("PG-13", "TV-MA"). ok is false for a
// label without an age, such as "PG".
func MinimumAge(label string) (int, bool) {
	upper := strings.ToUpper(strings.TrimSpace(label))
	if age, ok := usAges[upper]; ok {
		return age, true
	}
	if upper == "O.AL." || upper == "OHNE ALTERSBESCHRÄNKUNG" {
		return 0, true
	}
	for _, prefix := range []string{"FSK", "AB", "FSF", "JMK"} {
		upper = strings.TrimSpace(strings.TrimPrefix(upper, prefix))
	}
	for _, suffix := range []string{"JAHRE", "+"} {
		upper = strings.TrimSpace(strings.TrimSuffix(upper, suffix))
	}
	age, err := strconv.Atoi(upper)
	if err != nil || age < 0 || age > 21 {
		return 0, false
	}
	return age, true
}
