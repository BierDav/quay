// Package drivetest is an in-memory Google Drive API for tests.
package drivetest

import (
	"crypto/md5" //nolint:gosec // Mirrors Drive's md5Checksum.
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Server is a fake Drive with resumable uploads, ranged reads and deletes.
type Server struct {
	*httptest.Server
	mu       sync.Mutex
	files    map[string][]byte
	sessions map[string]*session
	next     int
	// FailChunks makes that many upload PUTs keep half their bytes and
	// answer 503, as a dropped connection would.
	FailChunks atomic.Int32
	// CorruptUploads stores a different byte than was sent.
	CorruptUploads atomic.Bool
	// Reads counts ranged reads.
	Reads atomic.Int64
	// HideFiles answers every read with 404.
	HideFiles atomic.Bool
}

type session struct {
	name string
	size int64
	data []byte
}

// New starts a fake Drive that the test closes.
func New(t testing.TB) *Server {
	t.Helper()
	s := &Server{files: map[string][]byte{}, sessions: map[string]*session{}}
	s.Server = httptest.NewServer(http.HandlerFunc(s.serve))
	t.Cleanup(s.Close)
	return s
}

// Files returns a copy of the stored files by ID.
func (s *Server) Files() map[string][]byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	files := make(map[string][]byte, len(s.files))
	for id, data := range s.files {
		files[id] = append([]byte(nil), data...)
	}
	return files
}

func (s *Server) serve(w http.ResponseWriter, r *http.Request) {
	switch {
	case r.Method == http.MethodPost && r.URL.Path == "/upload/drive/v3/files" && r.URL.Query().Get("uploadType") == "resumable":
		s.start(w, r)
	case r.Method == http.MethodPut && strings.HasPrefix(r.URL.Path, "/upload/session/"):
		s.put(w, r, strings.TrimPrefix(r.URL.Path, "/upload/session/"))
	case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/drive/v3/files/") && r.URL.Query().Get("alt") == "media":
		s.read(w, r, strings.TrimPrefix(r.URL.Path, "/drive/v3/files/"))
	case r.Method == http.MethodDelete && strings.HasPrefix(r.URL.Path, "/drive/v3/files/"):
		s.mu.Lock()
		_, ok := s.files[strings.TrimPrefix(r.URL.Path, "/drive/v3/files/")]
		delete(s.files, strings.TrimPrefix(r.URL.Path, "/drive/v3/files/"))
		s.mu.Unlock()
		if !ok {
			http.NotFound(w, r)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	default:
		http.Error(w, "unexpected request", http.StatusBadRequest)
	}
}

func (s *Server) start(w http.ResponseWriter, r *http.Request) {
	var metadata struct {
		Name    string   `json:"name"`
		Parents []string `json:"parents"`
	}
	size, err := strconv.ParseInt(r.Header.Get("X-Upload-Content-Length"), 10, 64)
	if json.NewDecoder(r.Body).Decode(&metadata) != nil || err != nil || metadata.Name == "" || len(metadata.Parents) != 1 {
		http.Error(w, "invalid upload start", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	s.next++
	id := strconv.Itoa(s.next)
	s.sessions[id] = &session{name: metadata.Name, size: size}
	s.mu.Unlock()
	w.Header().Set("Location", s.URL+"/upload/session/"+id)
	w.WriteHeader(http.StatusOK)
}

func (s *Server) put(w http.ResponseWriter, r *http.Request, id string) {
	body, err := io.ReadAll(r.Body)
	if err != nil {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	upload, ok := s.sessions[id]
	if !ok {
		http.NotFound(w, r)
		return
	}
	var start, end, total int64
	contentRange := r.Header.Get("Content-Range")
	if _, scanErr := fmt.Sscanf(contentRange, "bytes */%d", &total); scanErr == nil && len(body) == 0 {
		writeProgress(w, int64(len(upload.data)))
		return
	}
	if _, scanErr := fmt.Sscanf(contentRange, "bytes %d-%d/%d", &start, &end, &total); scanErr != nil ||
		total != upload.size || end-start+1 != int64(len(body)) || start > int64(len(upload.data)) {
		http.Error(w, "invalid content range", http.StatusBadRequest)
		return
	}
	body = body[int64(len(upload.data))-start:]
	if s.FailChunks.Load() > 0 {
		s.FailChunks.Add(-1)
		keep := len(body) / 2 / (256 << 10) * (256 << 10)
		upload.data = append(upload.data, body[:keep]...)
		http.Error(w, "backend error", http.StatusServiceUnavailable)
		return
	}
	upload.data = append(upload.data, body...)
	if int64(len(upload.data)) < upload.size {
		if int64(len(body))%(256<<10) != 0 {
			http.Error(w, "chunk is not a multiple of 256 KiB", http.StatusBadRequest)
			return
		}
		writeProgress(w, int64(len(upload.data)))
		return
	}
	stored := upload.data
	if s.CorruptUploads.Load() {
		stored = append([]byte(nil), stored...)
		stored[0]++
	}
	s.next++
	fileID := "file-" + strconv.Itoa(s.next)
	s.files[fileID] = stored
	delete(s.sessions, id)
	sum := md5.Sum(stored) //nolint:gosec // Mirrors Drive.
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]string{
		"id": fileID, "size": strconv.Itoa(len(stored)), "md5Checksum": hex.EncodeToString(sum[:]),
	})
}

func writeProgress(w http.ResponseWriter, received int64) {
	if received > 0 {
		w.Header().Set("Range", fmt.Sprintf("bytes=0-%d", received-1))
	}
	w.WriteHeader(http.StatusPermanentRedirect)
}

func (s *Server) read(w http.ResponseWriter, r *http.Request, id string) {
	s.Reads.Add(1)
	s.mu.Lock()
	data, ok := s.files[id]
	s.mu.Unlock()
	if !ok || s.HideFiles.Load() {
		http.NotFound(w, r)
		return
	}
	http.ServeContent(w, r, id, timeZero, strings.NewReader(string(data)))
}

var timeZero = time.Time{}
