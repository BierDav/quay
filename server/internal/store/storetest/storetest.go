// Package storetest starts ephemeral PostgreSQL 18 clusters on local Unix domain
// sockets for integration tests and schema generation without external services.
package storetest

import (
	"bytes"
	"context"
	"fmt"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/store"
)

// Cluster represents an ephemeral local PostgreSQL instance.
type Cluster struct {
	DatabaseURL string
	dataDir     string
	sockDir     string
	baseDir     string
	pgCtlBin    string
}

var (
	sharedMu      sync.Mutex
	sharedCluster *Cluster
	sharedDBSeq   atomic.Uint64
)

func resolveBinary(name string) (string, error) {
	p, err := exec.LookPath(name)
	if err != nil {
		return "", fmt.Errorf("%s not found on PATH (PostgreSQL 18 required): %w", name, err)
	}
	if resolved, err := filepath.EvalSymlinks(p); err == nil {
		return resolved, nil
	}
	return p, nil
}

// Start boots a fresh PostgreSQL instance in a temporary directory and creates
// a database named "quay". Call Close to stop and remove all files.
func Start(ctx context.Context) (*Cluster, error) {
	initdbBin, err := resolveBinary("initdb")
	if err != nil {
		return nil, err
	}
	pgCtlBin, err := resolveBinary("pg_ctl")
	if err != nil {
		return nil, err
	}
	createdbBin, err := resolveBinary("createdb")
	if err != nil {
		return nil, err
	}

	// Use /tmp so the Unix domain socket stays well below macOS's 104-byte sun_path limit.
	baseDir, err := os.MkdirTemp("/tmp", "quaypg-*")
	if err != nil {
		return nil, fmt.Errorf("create temp dir: %w", err)
	}

	dataDir := filepath.Join(baseDir, "data")
	sockDir := filepath.Join(baseDir, "sock")
	if err := os.MkdirAll(sockDir, 0o700); err != nil {
		_ = os.RemoveAll(baseDir)
		return nil, fmt.Errorf("create socket dir: %w", err)
	}

	cleanupOnErr := func(cause error) (*Cluster, error) {
		_ = os.RemoveAll(baseDir)
		return nil, cause
	}

	//nolint:gosec // Ephemeral local PostgreSQL binary resolved via LookPath.
	initCmd := exec.CommandContext(
		ctx,
		initdbBin,
		"-D", dataDir,
		"-U", "quay",
		"--auth=trust",
		"--encoding=UTF8",
		"--locale=C",
		"--no-sync",
	)
	if out, err := initCmd.CombinedOutput(); err != nil {
		return cleanupOnErr(fmt.Errorf("initdb failed: %w\n%s", err, string(out)))
	}

	logFile := filepath.Join(baseDir, "postgres.log")
	pgOpts := fmt.Sprintf("-k %s -h '' -F -c fsync=off -c synchronous_commit=off -c full_page_writes=off", sockDir)
	//nolint:gosec // Ephemeral local PostgreSQL binary resolved via LookPath.
	startCmd := exec.CommandContext(
		ctx,
		pgCtlBin,
		"-D", dataDir,
		"-l", logFile,
		"-o", pgOpts,
		"-w",
		"start",
	)
	if out, err := startCmd.CombinedOutput(); err != nil {
		//nolint:gosec // Reads ephemeral temp log file created above.
		logBytes, _ := os.ReadFile(logFile)
		return cleanupOnErr(fmt.Errorf("pg_ctl start failed: %w\n%s\n%s", err, string(out), string(logBytes)))
	}

	c := &Cluster{
		dataDir:  dataDir,
		sockDir:  sockDir,
		baseDir:  baseDir,
		pgCtlBin: pgCtlBin,
	}

	//nolint:gosec // Ephemeral local PostgreSQL binary resolved via LookPath.
	createDB := exec.CommandContext(ctx, createdbBin, "-h", sockDir, "-U", "quay", "quay")
	if out, err := createDB.CombinedOutput(); err != nil {
		_ = c.Close(ctx)
		return nil, fmt.Errorf("createdb failed: %w\n%s", err, string(out))
	}

	c.DatabaseURL = c.databaseURL("quay")
	return c, nil
}

func (c *Cluster) databaseURL(dbName string) string {
	q := url.Values{}
	q.Set("host", c.sockDir)
	q.Set("sslmode", "disable")
	return (&url.URL{
		Scheme:   "postgres",
		User:     url.User("quay"),
		Path:     "/" + dbName,
		RawQuery: q.Encode(),
	}).String()
}

// Close stops PostgreSQL immediately and removes its temporary files.
func (c *Cluster) Close(ctx context.Context) error {
	if c == nil || c.baseDir == "" {
		return nil
	}
	var out bytes.Buffer
	pgCtl := c.pgCtlBin
	if pgCtl == "" {
		pgCtl = "pg_ctl"
	}
	//nolint:gosec // Ephemeral local PostgreSQL binary resolved via LookPath.
	stopCmd := exec.CommandContext(context.WithoutCancel(ctx), pgCtl, "-D", c.dataDir, "-m", "immediate", "-w", "stop")
	stopCmd.Stdout = &out
	stopCmd.Stderr = &out
	stopErr := stopCmd.Run()
	rmErr := os.RemoveAll(c.baseDir)
	if stopErr != nil {
		return fmt.Errorf("pg_ctl stop: %w (%s)", stopErr, out.String())
	}
	return rmErr
}

// RunWithSharedCluster boots one ephemeral Postgres 18 cluster for the test
// binary, migrates its template database once, runs m, and shuts the cluster
// down cleanly before returning the exit code.
func RunWithSharedCluster(m *testing.M) int {
	ctx := context.Background()
	cluster, err := Start(ctx)
	if err != nil {
		fmt.Fprintf(os.Stderr, "storetest: start shared postgres: %v\n", err)
		return 1
	}

	s, err := store.Open(ctx, cluster.DatabaseURL)
	if err != nil {
		_ = cluster.Close(ctx)
		fmt.Fprintf(os.Stderr, "storetest: open template db: %v\n", err)
		return 1
	}
	if err := store.Migrate(ctx, s.Pool()); err != nil {
		s.Close()
		_ = cluster.Close(ctx)
		fmt.Fprintf(os.Stderr, "storetest: migrate template db: %v\n", err)
		return 1
	}
	s.Close()

	sharedMu.Lock()
	sharedCluster = cluster
	sharedMu.Unlock()

	code := m.Run()

	sharedMu.Lock()
	sharedCluster = nil
	sharedMu.Unlock()

	if closeErr := cluster.Close(ctx); closeErr != nil {
		fmt.Fprintf(os.Stderr, "storetest: close shared postgres: %v\n", closeErr)
	}
	return code
}

// OpenTestStore opens a fresh, isolated migrated PostgreSQL 18 database for t.
// When RunWithSharedCluster is active in TestMain, it clones the migrated
// template database in milliseconds; otherwise it starts a dedicated cluster.
func OpenTestStore(t *testing.T) *store.Store {
	t.Helper()

	sharedMu.Lock()
	cluster := sharedCluster
	sharedMu.Unlock()

	ctx := t.Context()
	if cluster != nil {
		dbName := fmt.Sprintf("quay_test_%d", sharedDBSeq.Add(1))
		// Serialize CREATE DATABASE ... TEMPLATE quay because Postgres disallows
		// concurrent connections/copies against the template database.
		sharedMu.Lock()
		adminConn, err := pgx.Connect(ctx, cluster.databaseURL("postgres"))
		if err != nil {
			sharedMu.Unlock()
			t.Fatalf("connect admin db: %v", err)
		}
		_, createErr := adminConn.Exec(ctx, fmt.Sprintf("CREATE DATABASE %s TEMPLATE quay", pgx.Identifier{dbName}.Sanitize()))
		_ = adminConn.Close(ctx)
		sharedMu.Unlock()
		if createErr != nil {
			t.Fatalf("clone template database %s: %v", dbName, createErr)
		}

		s, err := store.Open(ctx, cluster.databaseURL(dbName))
		if err != nil {
			t.Fatalf("open cloned test store: %v", err)
		}
		t.Cleanup(s.Close)
		return s
	}

	ephemeral, err := Start(ctx)
	if err != nil {
		t.Fatalf("start ephemeral postgres: %v", err)
	}
	t.Cleanup(func() {
		if closeErr := ephemeral.Close(ctx); closeErr != nil {
			t.Errorf("close ephemeral postgres: %v", closeErr)
		}
	})

	s, err := store.Open(ctx, ephemeral.DatabaseURL)
	if err != nil {
		t.Fatalf("open test store: %v", err)
	}
	t.Cleanup(s.Close)

	if err := store.Migrate(ctx, s.Pool()); err != nil {
		t.Fatalf("migrate test store: %v", err)
	}
	return s
}
