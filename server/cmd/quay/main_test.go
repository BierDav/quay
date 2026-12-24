package main

import (
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestShutdownEndsRequestsThatOutlastIt(t *testing.T) {
	started, ended := make(chan struct{}), make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		close(started)
		<-r.Context().Done()
		close(ended)
	}))
	defer server.Close()
	request, err := http.NewRequestWithContext(t.Context(), http.MethodGet, server.URL, nil)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		if response, doErr := server.Client().Do(request); doErr == nil {
			_ = response.Body.Close()
		}
	}()
	<-started
	if err := shutdown(t.Context(), server.Config, 20*time.Millisecond, slog.New(slog.DiscardHandler)); err != nil {
		t.Fatalf("shutdown with an open request = %v", err)
	}
	select {
	case <-ended:
	case <-time.After(5 * time.Second):
		t.Fatal("the request went on after shutdown")
	}
}
