package api

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// firstRead records where http.ServeContent first reads its content.
type firstRead struct {
	*bytes.Reader
	at int64
}

func (r *firstRead) Read(p []byte) (int, error) {
	if r.at < 0 {
		r.at, _ = r.Seek(0, io.SeekCurrent)
	}
	return r.Reader.Read(p)
}

// TestStreamStartIsWhereServeContentReads covers a stream file opened at
// one offset while http.ServeContent served another: the read ahead missed,
// and a file removed in between broke the response after its headers.
func TestStreamStartIsWhereServeContentReads(t *testing.T) {
	t.Parallel()
	const size = 12000
	modified := time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)
	for _, c := range []struct {
		name    string
		header  http.Header
		want    int64
		code    int
		noRange bool
	}{
		{name: "whole file", want: 0, code: http.StatusOK},
		{name: "range", header: http.Header{"Range": {"bytes=8192-"}}, want: 8192, code: http.StatusPartialContent},
		{name: "bounded range", header: http.Header{"Range": {"bytes= 100-199"}}, want: 100, code: http.StatusPartialContent},
		{name: "suffix range past the read ahead", header: http.Header{"Range": {"bytes=-5000"}}, want: size - 5000, code: http.StatusPartialContent},
		{name: "suffix longer than the file", header: http.Header{"Range": {"bytes=-20000"}}, want: 0, code: http.StatusPartialContent},
		{name: "stale If-Range", header: http.Header{
			"Range": {"bytes=8192-"}, "If-Range": {modified.Add(time.Hour).Format(http.TimeFormat)},
		}, want: 0, code: http.StatusOK},
		{name: "entity tag If-Range", header: http.Header{"Range": {"bytes=8192-"}, "If-Range": {`"v1"`}}, want: 0, code: http.StatusOK},
		{name: "current If-Range", header: http.Header{
			"Range": {"bytes=8192-"}, "If-Range": {modified.Format(http.TimeFormat)},
		}, want: 8192, code: http.StatusPartialContent},
		{name: "several ranges", header: http.Header{"Range": {"bytes=0-9,8192-"}}, want: 0, code: http.StatusOK, noRange: true},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			request := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/stream/token/segment.m4s", nil)
			for key, values := range c.header {
				request.Header[key] = values
			}
			start := streamStart(request)(size, modified)
			if start != c.want {
				t.Errorf("streamStart = %d; want %d", start, c.want)
			}
			if c.noRange && request.Header.Get("Range") != "" {
				t.Error("streamStart kept a request for several ranges")
			}
			content := &firstRead{Reader: bytes.NewReader(make([]byte, size)), at: -1}
			response := httptest.NewRecorder()
			// As the stream handler does: without a Content-Type, ServeContent
			// would sniff the file's start wherever .m4s has no registered type.
			response.Header().Set("Content-Type", "video/iso.segment")
			http.ServeContent(response, request, "segment.m4s", modified, content)
			if response.Code != c.code || content.at != start {
				t.Errorf("ServeContent answered %d from %d; want %d from %d", response.Code, content.at, c.code, start)
			}
		})
	}
}
