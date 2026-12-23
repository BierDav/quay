package skipdb

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"time"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Status is what SkipDB did with a contributed skip.
type Status string

const (
	// StatusApproved means everyone gets the skip from now on.
	StatusApproved Status = "approved"
	// StatusPending means a moderator looks at it first.
	StatusPending Status = "pending"
)

// ErrNotListed indicates a video SkipDB cannot name: its title has no IMDb ID,
// or its length is unknown.
var ErrNotListed = errors.New("SkipDB needs the title's IMDb ID and the video's length")

// RejectedError is SkipDB's own reason for not taking a skip, such as one that
// is too long or overlaps another.
type RejectedError struct{ Reason string }

func (e *RejectedError) Error() string { return "SkipDB: " + e.Reason }

// Contributor sends skips to SkipDB with the API key of an account there.
type Contributor struct {
	key      string
	endpoint string
	client   *http.Client
}

// NewContributor returns a contributor for key, or nil without one.
func NewContributor(key string) *Contributor {
	if key == "" {
		return nil
	}
	return &Contributor{key: key, endpoint: segmentsURL, client: &http.Client{Timeout: 10 * time.Second}}
}

type submission struct {
	IMDb       string           `json:"imdb_id"`
	Season     *int32           `json:"season,omitempty"`
	Episode    *int32           `json:"episode,omitempty"`
	Kind       model.MarkerKind `json:"segment_type"`
	StartMS    int64            `json:"start_ms"`
	EndMS      int64            `json:"end_ms"`
	DurationMS int64            `json:"duration_ms"`
}

// Contribute submits skip. Sent again within a day, SkipDB takes it as a
// correction of the first.
func (c *Contributor) Contribute(ctx context.Context, kind model.MarkerKind, skip sqlcgen.GetManualSkipRow) (Status, error) {
	if skip.ImdbID == nil || !imdbID.MatchString(*skip.ImdbID) || skip.DurationSeconds == nil {
		return "", ErrNotListed
	}
	milliseconds := func(seconds float64) int64 { return int64(math.Round(seconds * 1_000)) }
	body := submission{
		IMDb: *skip.ImdbID, Kind: kind,
		StartMS: milliseconds(skip.StartSeconds), EndMS: milliseconds(skip.EndSeconds), DurationMS: milliseconds(*skip.DurationSeconds),
	}
	if skip.IsEpisode {
		body.Season, body.Episode = &skip.Season, &skip.Episode
	}
	data, err := json.Marshal(body)
	if err != nil {
		return "", err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(data))
	if err != nil {
		return "", err
	}
	req.Header.Set("Authorization", "Bearer "+c.key)
	req.Header.Set("Content-Type", "application/json")
	response, err := c.client.Do(req)
	if err != nil {
		return "", err
	}
	defer func() { _ = response.Body.Close() }()
	var answer struct {
		Status string `json:"status"`
		Error  string `json:"error"`
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&answer); err != nil {
		return "", fmt.Errorf("SkipDB returned HTTP %d: %w", response.StatusCode, err)
	}
	switch {
	// The very same skip is there already, which is a conflict to SkipDB.
	case answer.Status == "approved", answer.Status == "already_approved":
		return StatusApproved, nil
	case answer.Status != "" && response.StatusCode < http.StatusBadRequest:
		return StatusPending, nil
	case answer.Error != "" && (response.StatusCode == http.StatusConflict || response.StatusCode == http.StatusUnprocessableEntity):
		return "", &RejectedError{Reason: answer.Error}
	default:
		return "", fmt.Errorf("SkipDB returned HTTP %d", response.StatusCode)
	}
}
