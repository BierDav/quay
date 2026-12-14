// Package drive stores archived video packs in one Google Drive folder.
//
// It talks to the Drive v3 API directly and addresses files by ID, so a
// read is one ranged GET without path lookups.
package drive

import (
	"bytes"
	"context"
	"crypto/md5" //nolint:gosec // Drive reports MD5; it checks transfer integrity only.
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"golang.org/x/oauth2"
)

const (
	// Upload chunks must be multiples of 256 KiB.
	chunkSize   = 32 << 20
	attempts    = 5
	defaultBase = "https://www.googleapis.com"
	tokenURL    = "https://oauth2.googleapis.com/token" //nolint:gosec // Public OAuth endpoint, not a credential.
)

// Client is a Google Drive folder that holds archive files.
type Client struct {
	http   *http.Client
	base   string
	folder string
	sleep  func(context.Context, time.Duration) error
}

// New returns a client that authorizes with an OAuth refresh token. ctx
// bounds token refreshes for the client's lifetime.
func New(ctx context.Context, clientID, clientSecret, refreshToken, folderID string) *Client {
	transport := &http.Transport{
		Proxy:                 http.ProxyFromEnvironment,
		DialContext:           (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
		TLSHandshakeTimeout:   10 * time.Second,
		ResponseHeaderTimeout: 60 * time.Second,
		IdleConnTimeout:       90 * time.Second,
		MaxIdleConnsPerHost:   32,
		ForceAttemptHTTP2:     true,
	}
	base := &http.Client{Transport: transport}
	ctx = context.WithValue(ctx, oauth2.HTTPClient, base)
	config := &oauth2.Config{
		ClientID: clientID, ClientSecret: clientSecret,
		Endpoint: oauth2.Endpoint{TokenURL: tokenURL, AuthStyle: oauth2.AuthStyleInParams},
	}
	source := config.TokenSource(ctx, &oauth2.Token{RefreshToken: refreshToken})
	return NewWithClient(oauth2.NewClient(ctx, source), defaultBase, folderID)
}

// NewWithClient uses an authorized HTTP client and API origin (tests use a fake).
func NewWithClient(client *http.Client, base, folderID string) *Client {
	return &Client{http: client, base: strings.TrimRight(base, "/"), folder: folderID, sleep: sleep}
}

func sleep(ctx context.Context, d time.Duration) error {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

// statusError is an unexpected Drive response.
type statusError struct {
	op     string
	status int
}

func (e *statusError) Error() string { return fmt.Sprintf("drive %s returned HTTP %d", e.op, e.status) }

// retryable reports whether a request may succeed if sent again.
func retryable(err error) bool {
	var status *statusError
	if errors.As(err, &status) {
		return status.status == http.StatusTooManyRequests || status.status >= 500 ||
			status.status == http.StatusForbidden // rate limits are reported as 403 too
	}
	return err != nil && !errors.Is(err, context.Canceled) && !errors.Is(err, context.DeadlineExceeded) &&
		!errors.Is(err, fs.ErrNotExist)
}

func backoff(attempt int) time.Duration {
	return time.Duration(1<<attempt) * 500 * time.Millisecond
}

func drain(response *http.Response) {
	_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 64<<10))
	_ = response.Body.Close()
}

type file struct {
	ID          string `json:"id"`
	Size        string `json:"size"`
	MD5Checksum string `json:"md5Checksum"`
}

// Upload stores size bytes from source as a new file and returns its ID. It
// verifies the size and MD5 that Drive reports against what it sent.
func (c *Client) Upload(ctx context.Context, name string, size int64, source io.Reader) (string, error) {
	if size <= 0 {
		return "", errors.New("drive upload needs a non-empty file")
	}
	session, err := c.startUpload(ctx, name, size)
	if err != nil {
		return "", err
	}
	hash := md5.New() //nolint:gosec // Integrity check against Drive's md5Checksum.
	reader := io.TeeReader(source, hash)
	buffer := make([]byte, 0, chunkSize)
	var sent int64 // bytes Drive has confirmed
	for stalls := 0; ; {
		if len(buffer) < chunkSize && sent+int64(len(buffer)) < size {
			n, readErr := io.ReadFull(reader, buffer[len(buffer):min(chunkSize, int(size-sent))])
			buffer = buffer[:len(buffer)+n]
			if readErr != nil && !errors.Is(readErr, io.ErrUnexpectedEOF) {
				return "", fmt.Errorf("read archive source: %w", readErr)
			}
			if sent+int64(len(buffer)) < size && len(buffer) < chunkSize {
				return "", errors.New("archive source ended early")
			}
		}
		received, done, err := c.putChunk(ctx, session, sent, buffer, size)
		if err != nil {
			return "", err
		}
		if done != nil {
			if done.Size != strconv.FormatInt(size, 10) || done.MD5Checksum != hex.EncodeToString(hash.Sum(nil)) {
				_ = c.Delete(context.WithoutCancel(ctx), done.ID)
				return "", errors.New("drive stored a different file than was sent")
			}
			return done.ID, nil
		}
		if received-sent > int64(len(buffer)) {
			return "", errors.New("drive confirmed bytes that were not sent")
		}
		if received == sent {
			if stalls++; stalls >= attempts {
				return "", errors.New("drive upload made no progress")
			}
		} else {
			stalls = 0
		}
		buffer = append(buffer[:0], buffer[received-sent:]...)
		sent = received
	}
}

func (c *Client) startUpload(ctx context.Context, name string, size int64) (string, error) {
	metadata, err := json.Marshal(map[string]any{"name": name, "parents": []string{c.folder}})
	if err != nil {
		return "", err
	}
	for attempt := 0; ; attempt++ {
		req, reqErr := http.NewRequestWithContext(ctx, http.MethodPost,
			c.base+"/upload/drive/v3/files?uploadType=resumable&supportsAllDrives=true&fields=id,size,md5Checksum",
			bytes.NewReader(metadata))
		if reqErr != nil {
			return "", reqErr
		}
		req.Header.Set("Content-Type", "application/json; charset=UTF-8")
		req.Header.Set("X-Upload-Content-Type", "application/octet-stream")
		req.Header.Set("X-Upload-Content-Length", strconv.FormatInt(size, 10))
		response, err := c.http.Do(req)
		if err == nil {
			location := response.Header.Get("Location")
			drain(response)
			if response.StatusCode == http.StatusOK && location != "" {
				return location, nil
			}
			err = &statusError{op: "upload start", status: response.StatusCode}
		}
		if !retryable(err) || attempt+1 >= attempts {
			return "", err
		}
		if sleepErr := c.sleep(ctx, backoff(attempt)); sleepErr != nil {
			return "", sleepErr
		}
	}
}

// putChunk sends buffer at offset and returns how many bytes Drive holds, or
// the finished file. A failed send asks Drive where to resume.
func (c *Client) putChunk(ctx context.Context, session string, offset int64, buffer []byte, size int64) (int64, *file, error) {
	for attempt := 0; ; attempt++ {
		received, done, err := c.sendRange(ctx, session, offset, buffer, size)
		if err == nil {
			return received, done, nil
		}
		if !retryable(err) || attempt+1 >= attempts {
			return 0, nil, err
		}
		if sleepErr := c.sleep(ctx, backoff(attempt)); sleepErr != nil {
			return 0, nil, sleepErr
		}
		// Resume from what Drive has; the rest of the buffer is sent again.
		received, done, err = c.sendRange(ctx, session, offset, nil, size)
		if err != nil {
			continue
		}
		if done != nil || received > offset {
			return received, done, nil
		}
	}
}

// sendRange PUTs buffer at offset; with a nil buffer it only asks for the status.
func (c *Client) sendRange(ctx context.Context, session string, offset int64, buffer []byte, size int64) (int64, *file, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPut, session, bytes.NewReader(buffer))
	if err != nil {
		return 0, nil, err
	}
	req.ContentLength = int64(len(buffer))
	if buffer == nil {
		req.Header.Set("Content-Range", fmt.Sprintf("bytes */%d", size))
	} else {
		req.Header.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", offset, offset+int64(len(buffer))-1, size))
	}
	response, err := c.http.Do(req)
	if err != nil {
		return 0, nil, err
	}
	switch response.StatusCode {
	case http.StatusOK, http.StatusCreated:
		defer func() { _ = response.Body.Close() }()
		var done file
		if decodeErr := json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&done); decodeErr != nil || done.ID == "" {
			return 0, nil, errors.New("drive returned an invalid upload response")
		}
		return size, &done, nil
	case http.StatusPermanentRedirect: // "Resume Incomplete"
		drain(response)
		received := int64(0)
		if value := response.Header.Get("Range"); value != "" {
			end, parseErr := strconv.ParseInt(strings.TrimPrefix(value, "bytes=0-"), 10, 64)
			if parseErr != nil || !strings.HasPrefix(value, "bytes=0-") {
				return 0, nil, errors.New("drive returned an invalid upload range")
			}
			received = end + 1
		}
		if received < offset || received > offset+int64(len(buffer)) && buffer != nil {
			return 0, nil, errors.New("drive upload offset moved unexpectedly")
		}
		return received, nil, nil
	default:
		drain(response)
		return 0, nil, &statusError{op: "upload", status: response.StatusCode}
	}
}

// Range opens length bytes of a file starting at offset.
func (c *Client) Range(ctx context.Context, id string, offset, length int64) (io.ReadCloser, error) {
	if offset < 0 || length <= 0 {
		return nil, errors.New("invalid drive range")
	}
	for attempt := 0; ; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet,
			c.base+"/drive/v3/files/"+url.PathEscape(id)+"?alt=media&supportsAllDrives=true", http.NoBody)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", offset, offset+length-1))
		response, err := c.http.Do(req)
		if err == nil {
			switch {
			case response.StatusCode == http.StatusPartialContent ||
				(response.StatusCode == http.StatusOK && offset == 0 && response.ContentLength == length):
				return &limitedBody{Reader: io.LimitReader(response.Body, length), body: response.Body}, nil
			case response.StatusCode == http.StatusNotFound:
				drain(response)
				return nil, fs.ErrNotExist
			default:
				drain(response)
				err = &statusError{op: "read", status: response.StatusCode}
			}
		}
		if !retryable(err) || attempt+1 >= attempts {
			return nil, err
		}
		if sleepErr := c.sleep(ctx, backoff(attempt)/2); sleepErr != nil {
			return nil, sleepErr
		}
	}
}

type limitedBody struct {
	io.Reader
	body io.Closer
}

func (b *limitedBody) Close() error { return b.body.Close() }

// Delete removes a file for good. A file that is already gone counts as deleted.
func (c *Client) Delete(ctx context.Context, id string) error {
	for attempt := 0; ; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodDelete,
			c.base+"/drive/v3/files/"+url.PathEscape(id)+"?supportsAllDrives=true", http.NoBody)
		if err != nil {
			return err
		}
		response, err := c.http.Do(req)
		if err == nil {
			drain(response)
			if response.StatusCode == http.StatusNoContent || response.StatusCode == http.StatusOK ||
				response.StatusCode == http.StatusNotFound {
				return nil
			}
			err = &statusError{op: "delete", status: response.StatusCode}
		}
		if !retryable(err) || attempt+1 >= attempts {
			return err
		}
		if sleepErr := c.sleep(ctx, backoff(attempt)); sleepErr != nil {
			return sleepErr
		}
	}
}
