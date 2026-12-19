package media

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
)

// ProcessingFeed shares one current snapshot of unfinished media across live clients.
type ProcessingFeed struct {
	mu       sync.Mutex
	snapshot json.RawMessage
	changed  chan struct{}
	updates  map[uuid.UUID]packagingUpdate
}

type processingStatus struct {
	ID              uuid.UUID        `json:"id"`
	TitleID         uuid.UUID        `json:"titleId"`
	EpisodeID       *uuid.UUID       `json:"episodeId,omitempty"`
	State           model.VideoState `json:"state"`
	Stage           *string          `json:"stage,omitempty"`
	Progress        *float64         `json:"progress,omitempty"`
	DurationSeconds *float64         `json:"durationSeconds,omitempty"`
	PlayableSeconds *float64         `json:"playableSeconds,omitempty"`
	CreatedAt       time.Time        `json:"createdAt"`
}

// NewProcessingFeed creates the in-memory feed for packaging updates.
func NewProcessingFeed() *ProcessingFeed {
	return &ProcessingFeed{snapshot: json.RawMessage("[]"), changed: make(chan struct{}), updates: make(map[uuid.UUID]packagingUpdate)}
}

// Current returns an immutable snapshot and a signal that closes when it changes.
func (f *ProcessingFeed) Current() (json.RawMessage, <-chan struct{}) {
	if f == nil {
		return json.RawMessage("[]"), nil
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.snapshot, f.changed
}

// Run refreshes the snapshot once per API process, regardless of the number of connected devices.
func (f *ProcessingFeed) Run(ctx context.Context, db *store.Store, logger *slog.Logger) {
	done := make(chan struct{})
	go func() {
		defer close(done)
		f.listen(ctx, db, logger)
	}()
	defer func() { <-done }()
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := f.refresh(ctx, db); err != nil && ctx.Err() == nil {
			logger.Warn("could not refresh live processing state", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (f *ProcessingFeed) listen(ctx context.Context, db *store.Store, logger *slog.Logger) {
	for ctx.Err() == nil {
		if err := f.receive(ctx, db); err != nil && ctx.Err() == nil {
			logger.Warn("processing notifications disconnected", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Second):
		}
	}
}

func (f *ProcessingFeed) receive(ctx context.Context, db *store.Store) error {
	conn, err := pgx.ConnectConfig(ctx, db.Pool().Config().ConnConfig)
	if err != nil {
		return err
	}
	defer func() {
		closeCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Second)
		defer cancel()
		_ = conn.Close(closeCtx)
	}()
	if _, err := conn.Exec(ctx, "LISTEN quay_packaging_progress"); err != nil {
		return err
	}
	for {
		notification, err := conn.WaitForNotification(ctx)
		if err != nil {
			return err
		}
		var update packagingUpdate
		if err := json.Unmarshal([]byte(notification.Payload), &update); err != nil {
			continue
		}
		f.mu.Lock()
		previous := f.updates[update.Attempt]
		if update.Stage == "" {
			update.Stage, update.Progress = previous.Stage, previous.Progress
		}
		if update.PlayableSeconds == nil {
			update.PlayableSeconds = previous.PlayableSeconds
		}
		f.updates[update.Attempt] = update
		f.mu.Unlock()
	}
}

func (f *ProcessingFeed) refresh(ctx context.Context, db *store.Store) error {
	rows, err := db.Queries().ListVideoProcessing(ctx)
	if err != nil {
		return err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	active := make(map[uuid.UUID]bool, len(rows))
	snapshot := make([]processingStatus, 0, len(rows))
	for _, row := range rows {
		status := processingStatus{
			ID: row.ID, TitleID: row.TitleID, EpisodeID: row.EpisodeID,
			State: row.State, Progress: row.Progress,
			DurationSeconds: row.DurationSeconds, PlayableSeconds: row.PlayableSeconds, CreatedAt: row.CreatedAt,
		}
		if row.PackagingID != nil {
			active[*row.PackagingID] = true
			if update, ok := f.updates[*row.PackagingID]; ok && update.ID == row.ID {
				if update.Stage != "" {
					status.Stage = &update.Stage
					if row.State != model.VideoStateUploading {
						status.Progress = update.Progress
					}
				}
				if update.PlayableSeconds != nil {
					status.PlayableSeconds = update.PlayableSeconds
				}
			}
		}
		snapshot = append(snapshot, status)
	}
	for attempt := range f.updates {
		if !active[attempt] {
			delete(f.updates, attempt)
		}
	}
	data, err := json.Marshal(snapshot)
	if err != nil {
		return err
	}
	if !bytes.Equal(f.snapshot, data) {
		f.snapshot = data
		close(f.changed)
		f.changed = make(chan struct{})
	}
	return nil
}
