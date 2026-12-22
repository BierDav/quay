// Package telemetry reports the server's and workers' errors to Sentry.
package telemetry

import (
	"fmt"
	"log/slog"
	"regexp"
	"time"

	"github.com/getsentry/sentry-go"

	"github.com/BierDav/quay/server/internal/config"
)

const flushTimeout = 5 * time.Second

// streamToken is the credential in a stream's URL; whoever has it can watch the video.
var streamToken = regexp.MustCompile(`(/stream/)[^/\s"']+`)

// Start sends everything logger logs as an error to Sentry too, tagged with
// role (server or worker). It returns the logger to use from then on and a
// function that sends what is still waiting. Without a DSN it changes nothing.
func Start(cfg config.Sentry, role, version string, logger *slog.Logger) (*slog.Logger, func(), error) {
	if cfg.DSN == "" {
		return logger, func() {}, nil
	}
	return start(sentry.ClientOptions{
		Dsn:         cfg.DSN,
		Environment: cfg.Environment,
		Release:     "quay@" + version,
	}, role, logger)
}

func start(options sentry.ClientOptions, role string, logger *slog.Logger) (*slog.Logger, func(), error) {
	options.BeforeSend = func(event *sentry.Event, _ *sentry.EventHint) *sentry.Event {
		event.Message = redacted(event.Message)
		for i := range event.Exception {
			event.Exception[i].Value = redacted(event.Exception[i].Value)
		}
		return event
	}
	if err := sentry.Init(options); err != nil {
		return nil, nil, fmt.Errorf("start Sentry: %w", err)
	}
	sentry.ConfigureScope(func(scope *sentry.Scope) { scope.SetTag("role", role) })
	return slog.New(slog.NewMultiHandler(logger.Handler(), handler{})), func() { sentry.Flush(flushTimeout) }, nil
}

func redacted(text string) string { return streamToken.ReplaceAllString(text, "${1}[redacted]") }
