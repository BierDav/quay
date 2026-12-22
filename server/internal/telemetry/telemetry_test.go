package telemetry

import (
	"bytes"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"testing"

	"github.com/getsentry/sentry-go"

	"github.com/BierDav/quay/server/internal/config"
)

// Sentry's client is one per process, so what it sends is checked in one test.
//
//nolint:paralleltest // Starts the process-wide Sentry client.
func TestErrorsAreReportedWithoutStreamTokens(t *testing.T) {
	transport := &sentry.MockTransport{}
	var logged bytes.Buffer
	logger, err := start(sentry.ClientOptions{
		Dsn: "https://key@sentry.example.test/1", Transport: transport,
	}, "worker", slog.New(slog.NewJSONHandler(&logged, nil)))
	if err != nil {
		t.Fatal(err)
	}

	cause := errors.New("GET /stream/SECRET/video.m4s failed")
	logger.With("job", "package").Error("packaging failed", "error", fmt.Errorf("open: %w", cause), "path", "/stream/SECRET/a?token=SECRET&n=1")
	logger.Warn("only a warning")

	func() {
		defer func() {
			if recover() == nil {
				t.Error("the panic was swallowed")
			}
		}()
		Guarded(func() { panic("boom") })()
	}()

	events := transport.Events()
	if len(events) != 2 || events[1].Message != "boom" {
		t.Fatalf("reported %d events, want the error and the panic", len(events))
	}
	event := events[0]
	if event.Message != "packaging failed" || event.Tags["role"] != "worker" || event.Contexts["log"]["job"] != "package" {
		t.Errorf("event = %q, tags %v, log %v", event.Message, event.Tags, event.Contexts["log"])
	}
	if len(event.Exception) == 0 {
		t.Fatal("the error is missing from the report")
	}
	report := fmt.Sprint(event.Exception, event.Contexts["log"])
	if strings.Contains(report, "SECRET") || !strings.Contains(report, "/stream/[redacted]/video.m4s") {
		t.Errorf("report shows a stream token or lost its URL: %s", report)
	}
	if !strings.Contains(logged.String(), "only a warning") || !strings.Contains(logged.String(), "packaging failed") {
		t.Errorf("the log lost lines: %s", logged.String())
	}
}

func TestStartWithoutDSNKeepsTheLogger(t *testing.T) {
	t.Parallel()

	logger := slog.New(slog.DiscardHandler)
	got, err := Start(config.Sentry{}, "server", "test", logger)
	if err != nil || got != logger {
		t.Fatalf("Start = %v, %v; want the same logger", got, err)
	}
}
