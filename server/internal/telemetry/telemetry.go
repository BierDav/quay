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

// secretParameter is a sign-in code or token in a query.
var secretParameter = regexp.MustCompile(`([?&](?:code|code_verifier|code_challenge|state|token|access_token|signature|sig)=)[^&#\s"'\]]+`)

// Start sends everything logger logs as an error to Sentry too, tagged with
// role (server or worker). It returns the logger to use from then on. Without
// a DSN it changes nothing. [Flush] before the process ends.
func Start(cfg config.Sentry, role, version string, logger *slog.Logger) (*slog.Logger, error) {
	if cfg.DSN == "" {
		return logger, nil
	}
	return start(sentry.ClientOptions{
		Dsn:         cfg.DSN,
		Environment: cfg.Environment,
		Release:     "quay@" + version,
	}, role, logger)
}

func start(options sentry.ClientOptions, role string, logger *slog.Logger) (*slog.Logger, error) {
	options.BeforeSend = func(event *sentry.Event, _ *sentry.EventHint) *sentry.Event {
		event.Message = redacted(event.Message)
		for i := range event.Exception {
			event.Exception[i].Value = redacted(event.Exception[i].Value)
		}
		return event
	}
	if err := sentry.Init(options); err != nil {
		return nil, fmt.Errorf("start Sentry: %w", err)
	}
	sentry.ConfigureScope(func(scope *sentry.Scope) { scope.SetTag("role", role) })
	return slog.New(slog.NewMultiHandler(logger.Handler(), handler{})), nil
}

// Flush sends what is still waiting.
func Flush() { sentry.Flush(flushTimeout) }

// Guarded is f, reporting a panic in it before that ends the process as always.
func Guarded(f func()) func() {
	return func() {
		defer func() {
			if cause := recover(); cause != nil {
				sentry.CurrentHub().Recover(cause)
				Flush()
				panic(cause)
			}
		}()
		f()
	}
}

func redacted(text string) string {
	return secretParameter.ReplaceAllString(streamToken.ReplaceAllString(text, "${1}[redacted]"), "${1}[redacted]")
}
