// Package web serves the browser app (the Kotlin/Wasm build of the Quay client) from a directory.
package web

import (
	"io/fs"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"
)

// pairPage is the approval page for signing in a TV; it is the app itself.
const pairPage = "/pair"

// Handler serves the files in dir. Webpack's content-hashed assets (`<hash>.wasm`, `<hash>.js`) are cached
// forever; everything else (index.html, quay.js, resources) is revalidated on every load so a new image shows up
// at once. A precompressed `<file>.gz` next to a file is sent to clients that accept gzip.
func Handler(dir string) http.Handler {
	root := os.DirFS(dir)
	files := http.FileServerFS(root)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.Header().Set("Allow", "GET, HEAD")
			http.Error(w, http.StatusText(http.StatusMethodNotAllowed), http.StatusMethodNotAllowed)
			return
		}
		if path.Clean("/"+r.URL.Path) == pairPage {
			// The TV pairing QR code opens /pair?code=…; the app reads the code from the address.
			page := r.Clone(r.Context())
			page.URL.Path = "/"
			r = page
		}
		name := path.Clean("/" + r.URL.Path)
		if strings.HasSuffix(r.URL.Path, "/") {
			name = path.Join(name, "index.html")
		}
		if hashedAsset(path.Base(name)) {
			w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
		} else {
			w.Header().Set("Cache-Control", "no-cache")
		}
		w.Header().Add("Vary", "Accept-Encoding")
		if strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") && name != "/index.html" {
			if info, err := fs.Stat(root, strings.TrimPrefix(name, "/")+".gz"); err == nil && !info.IsDir() {
				w.Header().Set("Content-Encoding", "gzip")
				if ctype := contentType(name); ctype != "" {
					w.Header().Set("Content-Type", ctype)
				}
				gz := r.Clone(r.Context())
				gz.URL.Path = name + ".gz"
				// Range requests against the compressed body would return the wrong bytes.
				gz.Header.Del("Range")
				files.ServeHTTP(w, gz)
				return
			}
		}
		files.ServeHTTP(w, r)
	})
}

// Available reports whether dir holds a browser build.
func Available(dir string) bool {
	if dir == "" {
		return false
	}
	info, err := os.Stat(filepath.Join(dir, "index.html"))
	return err == nil && !info.IsDir()
}

func contentType(name string) string {
	switch path.Ext(name) {
	case ".wasm":
		return "application/wasm"
	case ".js", ".mjs":
		return "text/javascript; charset=utf-8"
	case ".css":
		return "text/css; charset=utf-8"
	case ".ttf":
		return "font/ttf"
	default:
		return ""
	}
}

// hashedAsset matches webpack's `[contenthash].ext` names: 20 hex digits, then the extension.
func hashedAsset(base string) bool {
	stem, _, found := strings.Cut(base, ".")
	if !found || len(stem) != 20 {
		return false
	}
	for _, c := range stem {
		if !strings.ContainsRune("0123456789abcdef", c) {
			return false
		}
	}
	return true
}
