package web_test

import (
	"compress/gzip"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/web"
)

func TestHandlerServesTheBrowserBuild(t *testing.T) {
	dir := t.TempDir()
	write := func(name, body string) {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write("index.html", "<!doctype html>")
	write("quay.js", "console.log('quay')")
	write("5c8ef1ecb7c94b747a1a.wasm", "wasm-bytes")
	var compressed strings.Builder
	zw := gzip.NewWriter(&compressed)
	if _, err := zw.Write([]byte("wasm-bytes")); err != nil {
		t.Fatal(err)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	write("5c8ef1ecb7c94b747a1a.wasm.gz", compressed.String())
	if !web.Available(dir) || web.Available(t.TempDir()) || web.Available("") {
		t.Fatal("Available does not match the presence of index.html")
	}
	handler := web.Handler(dir)

	get := func(target, encoding string) *httptest.ResponseRecorder {
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, target, nil)
		if encoding != "" {
			req.Header.Set("Accept-Encoding", encoding)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	root := get("/", "gzip")
	if root.Code != http.StatusOK || root.Body.String() != "<!doctype html>" || root.Header().Get("Cache-Control") != "no-cache" {
		t.Fatalf("GET / = %d %q (%s)", root.Code, root.Body, root.Header().Get("Cache-Control"))
	}
	if pair := get("/pair?code=ABCD-EFGH", "gzip"); pair.Code != http.StatusOK || pair.Body.String() != "<!doctype html>" {
		t.Fatalf("GET /pair = %d %q", pair.Code, pair.Body)
	}
	if script := get("/quay.js", ""); script.Header().Get("Cache-Control") != "no-cache" {
		t.Fatalf("quay.js Cache-Control = %q", script.Header().Get("Cache-Control"))
	}

	plain := get("/5c8ef1ecb7c94b747a1a.wasm", "")
	if plain.Body.String() != "wasm-bytes" || plain.Header().Get("Content-Encoding") != "" ||
		!strings.Contains(plain.Header().Get("Cache-Control"), "immutable") {
		t.Fatalf("plain wasm = %q, headers %v", plain.Body, plain.Header())
	}
	gz := get("/5c8ef1ecb7c94b747a1a.wasm", "gzip, br")
	if gz.Header().Get("Content-Encoding") != "gzip" || gz.Header().Get("Content-Type") != "application/wasm" {
		t.Fatalf("gzip wasm headers %v", gz.Header())
	}
	zr, err := gzip.NewReader(gz.Body)
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(zr)
	if err != nil || string(body) != "wasm-bytes" {
		t.Fatalf("gzip wasm body = %q, %v", body, err)
	}
	if missing := get("/nope.js", ""); missing.Code != http.StatusNotFound {
		t.Fatalf("missing file = %d", missing.Code)
	}
}

func TestHandlerRejectsWrites(t *testing.T) {
	rec := httptest.NewRecorder()
	web.Handler(t.TempDir()).ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/", nil))
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST / = %d", rec.Code)
	}
}
