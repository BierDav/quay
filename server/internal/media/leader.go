package media

import (
	"context"
	"log/slog"
	"sync"
	"time"
)

const (
	// leaderLockKey is the PostgreSQL session advisory lock whose holder runs
	// the archive tiers.
	leaderLockKey int64 = 0x51554159_4c454144 // "QUAYLEAD"
	// leaderRetry is how often a worker that does not lead tries to take the
	// lock, and how often the leader checks that its connection still holds it.
	leaderRetry = 10 * time.Second
	// leaderPingTimeout bounds the leader's check of its connection, well
	// within the minute after which PostgreSQL drops a silent session.
	leaderPingTimeout = 5 * time.Second
)

// lead runs the archive tiers (archiving, restoring and evicting) while this
// worker holds the leader lock, so that of several worker replicas exactly
// one runs them: two would upload a package to Drive twice, restore it twice,
// or evict what the other is restoring. The lock lives on a connection of its
// own and frees when that connection ends, so when the leader dies another
// worker takes over within every.
func (s *Service) lead(ctx context.Context, every time.Duration, logger *slog.Logger) {
	if s.Archive == nil {
		return
	}
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for ctx.Err() == nil {
		if err := s.leadOnce(ctx, every, logger); err != nil && ctx.Err() == nil {
			logger.Warn("could not take the worker leader lock", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// leadOnce takes the leader lock if it is free and, if it got it, runs the
// archive tiers until ctx ends or the lock's connection fails.
func (s *Service) leadOnce(ctx context.Context, every time.Duration, logger *slog.Logger) error {
	conn, err := s.DB.Pool().Acquire(ctx)
	if err != nil {
		return err
	}
	var held bool
	if err = conn.QueryRow(ctx, "SELECT pg_try_advisory_lock($1)", leaderLockKey).Scan(&held); err != nil || !held {
		conn.Release()
		return err
	}
	// Closing the connection, rather than returning it to the pool, frees the lock.
	defer func() {
		closeCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		_ = conn.Hijack().Close(closeCtx)
	}()
	// PostgreSQL drops the session (and with it the lock) of a leader whose
	// node died after about a minute, not after the system's two hours.
	if _, err = conn.Exec(ctx, `SELECT set_config('tcp_keepalives_idle', '30', false),
		set_config('tcp_keepalives_interval', '10', false), set_config('tcp_keepalives_count', '3', false)`); err != nil {
		return err
	}
	logger.Info("leading the archive tiers")

	tierCtx, stop := context.WithCancel(ctx)
	var tiers sync.WaitGroup
	tiers.Go(func() { s.runArchive(tierCtx, logger) })
	tiers.Go(func() { s.runRestore(tierCtx, logger) })
	tiers.Go(func() { s.runEvict(tierCtx, logger) })
	defer tiers.Wait()
	defer stop()

	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		}
		// A ping that hangs fails here, long before PostgreSQL gives up on the
		// session and another worker can take the lock.
		pingCtx, cancel := context.WithTimeout(ctx, leaderPingTimeout)
		pingErr := conn.Ping(pingCtx)
		cancel()
		if pingErr != nil {
			if ctx.Err() != nil {
				return nil
			}
			logger.Warn("lost the worker leader lock; stopping the archive tiers", "error", pingErr)
			return nil
		}
	}
}
