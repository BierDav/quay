// Package store owns the PostgreSQL connection pool, embedded goose migrations,
// sqlc queries, transactions, and advisory-lock helpers.
package store

import (
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

//go:embed migrations/*.sql
var migrationsFS embed.FS

// migrationAdvisoryLockKey is a fixed PostgreSQL advisory lock ID serializing
// concurrent schema migrations across replicas.
const migrationAdvisoryLockKey int64 = 0x51554159_4d494752 // "QUAYMIGR"

// Store wraps a pgx connection pool and provides typed sqlc queries and
// transactional boundaries.
type Store struct {
	pool    *pgxpool.Pool
	queries *sqlcgen.Queries
}

// Open connects to PostgreSQL using databaseURL and verifies connectivity.
func Open(ctx context.Context, databaseURL string) (*Store, error) {
	cfg, err := pgxpool.ParseConfig(databaseURL)
	if err != nil {
		return nil, fmt.Errorf("parse database url: %w", err)
	}
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("create pool: %w", err)
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("ping postgres: %w", err)
	}
	return New(pool), nil
}

// New constructs a Store from an existing pgxpool.Pool.
func New(pool *pgxpool.Pool) *Store {
	return &Store{
		pool:    pool,
		queries: sqlcgen.New(pool),
	}
}

// Close releases all pool connections.
func (s *Store) Close() {
	if s.pool != nil {
		s.pool.Close()
	}
}

// Pool exposes the underlying pgxpool.Pool for low-level operations such as LISTEN.
func (s *Store) Pool() *pgxpool.Pool {
	return s.pool
}

// Queries returns a non-transactional sqlc query handle backed by the pool.
func (s *Store) Queries() *sqlcgen.Queries {
	return s.queries
}

// Ping verifies database connectivity.
func (s *Store) Ping(ctx context.Context) error {
	return s.pool.Ping(ctx)
}

// InTx executes fn inside a single PostgreSQL transaction, committing on nil error
// and rolling back otherwise.
func (s *Store) InTx(ctx context.Context, fn func(ctx context.Context, q *sqlcgen.Queries) error) error {
	tx, err := s.pool.BeginTx(ctx, pgx.TxOptions{})
	if err != nil {
		return fmt.Errorf("begin tx: %w", err)
	}
	defer func() {
		// Rollback is a no-op after Commit.
		_ = tx.Rollback(ctx)
	}()

	if err := fn(ctx, s.queries.WithTx(tx)); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return fmt.Errorf("commit tx: %w", err)
	}
	return nil
}

// Migrate applies all embedded SQL migrations under a PostgreSQL advisory lock
// so concurrent replicas serialize safely. The pool must allow at least two
// connections (one holds the session advisory lock while goose executes DDL).
func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	if maxConns := pool.Config().MaxConns; maxConns > 0 && maxConns < 2 {
		return fmt.Errorf("migration requires pool MaxConns >= 2, got %d", maxConns)
	}

	lockConn, err := pool.Acquire(ctx)
	if err != nil {
		return fmt.Errorf("acquire migration lock connection: %w", err)
	}

	locked := false
	defer func() {
		if !locked {
			lockConn.Release()
			return
		}
		unlockCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		if _, unlockErr := lockConn.Exec(unlockCtx, "SELECT pg_advisory_unlock($1)", migrationAdvisoryLockKey); unlockErr != nil {
			// Destroy the connection rather than returning a session-locked conn to the pool.
			rawConn := lockConn.Hijack()
			_ = rawConn.Close(unlockCtx)
			return
		}
		lockConn.Release()
	}()

	if _, lockErr := lockConn.Exec(ctx, "SELECT pg_advisory_lock($1)", migrationAdvisoryLockKey); lockErr != nil {
		return fmt.Errorf("acquire migration advisory lock: %w", lockErr)
	}
	locked = true

	subFS, err := fs.Sub(migrationsFS, "migrations")
	if err != nil {
		return fmt.Errorf("open embedded migrations: %w", err)
	}

	sqlDB := stdlib.OpenDBFromPool(pool)
	defer func() {
		_ = sqlDB.Close()
	}()

	provider, err := goose.NewProvider(goose.DialectPostgres, sqlDB, subFS)
	if err != nil {
		return fmt.Errorf("init goose provider: %w", err)
	}

	if _, err := provider.Up(ctx); err != nil {
		return fmt.Errorf("apply migrations: %w", err)
	}
	return nil
}

// IsNotFound reports whether err represents an absent PostgreSQL row.
func IsNotFound(err error) bool {
	return errors.Is(err, pgx.ErrNoRows)
}
