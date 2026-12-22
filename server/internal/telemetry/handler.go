package telemetry

import (
	"context"
	"log/slog"
	"slices"

	"github.com/getsentry/sentry-go"
)

// maxErrorDepth is how many wrapped errors a report lists.
const maxErrorDepth = 10

// handler sends every record logged as an error to Sentry, with its attributes
// as context. An "error" or "err" attribute becomes the report's exception.
type handler struct {
	attrs []slog.Attr
	group string
}

func (h handler) Enabled(_ context.Context, level slog.Level) bool { return level >= slog.LevelError }

func (h handler) Handle(ctx context.Context, record slog.Record) error {
	event := sentry.NewEvent()
	event.Level = sentry.LevelError
	event.Message = record.Message
	event.Timestamp = record.Time
	details := sentry.Context{"message": record.Message}
	add := func(attr slog.Attr) {
		if err, ok := attr.Value.Any().(error); ok && (attr.Key == "error" || attr.Key == "err") {
			event.SetException(err, maxErrorDepth)
			return
		}
		details[attr.Key] = redacted(attr.Value.Resolve().String())
	}
	for _, attr := range h.attrs {
		add(attr)
	}
	record.Attrs(func(attr slog.Attr) bool {
		attr.Key = h.group + attr.Key
		add(attr)
		return true
	})
	event.Contexts["log"] = details
	hub := sentry.GetHubFromContext(ctx)
	if hub == nil {
		hub = sentry.CurrentHub()
	}
	hub.CaptureEvent(event)
	return nil
}

func (h handler) WithAttrs(attrs []slog.Attr) slog.Handler {
	h.attrs = slices.Clone(h.attrs)
	for _, attr := range attrs {
		attr.Key = h.group + attr.Key
		h.attrs = append(h.attrs, attr)
	}
	return h
}

func (h handler) WithGroup(name string) slog.Handler {
	if name != "" {
		h.group += name + "."
	}
	return h
}
