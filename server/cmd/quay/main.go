// Command quay runs the Quay media server in one of four modes:
//   - server:  stateless HTTP API, OIDC sign-in, and S3 stream proxy
//   - worker:  background HLS packaging and periodic sync jobs
//   - migrate: apply embedded PostgreSQL migrations under an advisory lock
//   - watch-sync: synchronize watched episodes with an opted-in SerienStream account
//   - trim-bars: cut black bars burned into already packaged videos out of them
//   - backfill-fallback: add a low-bandwidth rendition to an existing package
//   - fill-hdr: record which already packaged videos are HDR
//   - openapi: emit the deterministic OpenAPI 3.1 contract from registered handlers
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime/debug"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/artwork"
	"github.com/BierDav/quay/server/internal/auth"
	"github.com/BierDav/quay/server/internal/catalog"
	"github.com/BierDav/quay/server/internal/config"
	"github.com/BierDav/quay/server/internal/connect"
	"github.com/BierDav/quay/server/internal/drive"
	"github.com/BierDav/quay/server/internal/home"
	"github.com/BierDav/quay/server/internal/media"
	"github.com/BierDav/quay/server/internal/ratings"
	"github.com/BierDav/quay/server/internal/s3"
	"github.com/BierDav/quay/server/internal/skipdb"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/telemetry"
	"github.com/BierDav/quay/server/internal/tmdb"
	"github.com/BierDav/quay/server/internal/tvdb"
	"github.com/BierDav/quay/server/internal/watchsync"
	"github.com/BierDav/quay/server/internal/web"
)

var version = "0.1.0-dev"

func main() {
	os.Exit(run())
}

func run() int {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	slog.SetDefault(logger)
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: quay <server|worker|migrate|watch-sync|trim-bars|backfill-fallback|fill-hdr|openapi> [flags]")
		return 2
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	defer telemetry.Flush()
	var err error
	switch os.Args[1] {
	case "server":
		err = runServer(ctx, logger)
	case "worker":
		err = runWorker(ctx, logger)
	case "migrate":
		err = runMigrate(ctx, logger)
	case "watch-sync":
		err = runWatchSync(ctx, logger, os.Args[2:])
	case "trim-bars":
		err = runTrimBars(ctx, logger, os.Args[2:])
	case "backfill-fallback":
		err = runBackfillFallback(ctx, logger, os.Args[2:])
	case "fill-hdr":
		err = runFillHDR(ctx, logger, os.Args[2:])
	case "openapi":
		err = runOpenAPI(os.Args[2:])
	default:
		err = fmt.Errorf("unknown subcommand %q (expected server, worker, migrate, watch-sync, trim-bars, backfill-fallback, fill-hdr, or openapi)", os.Args[1])
	}

	if err != nil {
		// The default logger reports to Sentry once that has started.
		slog.Error("quay exited with error", "error", err)
		return 1
	}
	return 0
}

func runServer(ctx context.Context, logger *slog.Logger) error {
	cfg, err := config.LoadServer(nil)
	if err != nil {
		return err
	}
	logger, err = telemetry.Start(cfg.Sentry, "server", version, logger)
	if err != nil {
		return err
	}
	slog.SetDefault(logger)
	s, err := store.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer s.Close()

	var signIn api.SignInService
	if cfg.OIDCIssuer != "" {
		signIn, err = auth.NewSignIn(ctx, cfg, s)
		if err != nil {
			return err
		}
		avatarCtx, stopAvatars := context.WithCancel(ctx)
		var avatars sync.WaitGroup
		avatars.Go(func() { artwork.RunAvatars(avatarCtx, s, cfg.OIDCIssuer, logger) })
		defer func() { stopAvatars(); avatars.Wait() }()
	}

	var stoSync *watchsync.Service
	var episodes *catalog.Episodes
	var homeFeed *home.Service
	if cfg.TMDBToken != "" {
		tmdbClient := tmdb.New(cfg.TMDBToken)
		episodes = &catalog.Episodes{DB: s, TMDB: tmdbClient}
		if cfg.TVDBKey != "" {
			episodes.TVDB = tvdb.New(cfg.TVDBKey)
		}
		homeFeed = &home.Service{
			Queries: s.Queries(),
			TMDB:    tmdbClient,
			Ratings: ratings.New(ratings.DefaultEndpoint, ratings.DefaultSite, "Quay/"+version+" (self-hosted media server)"),
		}
	}
	var videos *media.Service
	if cfg.S3Endpoint != "" {
		bucket, openErr := s3.Open(cfg.S3Endpoint, cfg.S3Bucket, cfg.S3AccessKey, cfg.S3SecretKey)
		if openErr != nil {
			return openErr
		}
		videos = &media.Service{
			DB: s, Storage: bucket, Limit: cfg.StorageLimit, FragmentScratch: cfg.FragmentScratch,
			StreamKey: []byte(cfg.StreamKey), PublicURL: cfg.PublicURL,
		}
		if cfg.Drive.Enabled() {
			videos.Archive = drive.New(ctx, cfg.Drive.ClientID, cfg.Drive.ClientSecret, cfg.Drive.RefreshToken, cfg.Drive.FolderID)
		}
	}

	if key := os.Getenv("QUAY_STO_CREDENTIAL_KEY"); key != "" {
		stoSync, err = watchsync.New(s, key, logger)
		if err != nil {
			return err
		}
	}
	var webApp http.Handler
	if web.Available(cfg.WebDir) {
		webApp = web.Handler(cfg.WebDir)
	} else if cfg.WebDir != "" {
		logger.Warn("browser app not found; serving the API only", "dir", cfg.WebDir)
	}
	connectHub := connect.NewHub()
	var processing *media.ProcessingFeed
	if videos != nil {
		processing = media.NewProcessingFeed()
		feedCtx, stopFeed := context.WithCancel(ctx)
		done := make(chan struct{})
		go func() {
			defer close(done)
			processing.Run(feedCtx, s, logger)
		}()
		defer func() { stopFeed(); <-done }()
	}
	//nolint:contextcheck // Router binds per-request auth middleware using huma.Context, not startup ctx.
	handler, _ := api.New(api.Dependencies{
		Store:   s,
		Auth:    auth.NewTokenAuthenticator(s),
		SignIn:  signIn,
		Pairing: auth.NewPairing(s, cfg.PublicURL),
		// The ingress in front of the server names the client in X-Forwarded-For.
		TrustedProxies:  cfg.TrustedProxies,
		WatchSync:       stoSync,
		Media:           videos,
		Episodes:        episodes,
		Home:            homeFeed,
		Connect:         connectHub,
		Processing:      processing,
		Version:         version,
		Web:             webApp,
		ClientTelemetry: clientTelemetry(cfg),
		SkipDB:          skipdb.NewContributor(cfg.SkipDBKey),
	})

	if episodes != nil {
		go func() {
			if n, backfillErr := episodes.BackfillLogos(ctx); backfillErr != nil {
				logger.Warn("title logo backfill failed", "updated", n, "err", backfillErr)
			} else if n > 0 {
				logger.Info("title logos backfilled", "updated", n)
			}
			episodes.RunRefresh(ctx, logger)
		}()
	}

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           recoverMiddleware(logger, handler),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	// Connect's event streams last as long as the apps run; end them so shutdown need not wait them out.
	srv.RegisterOnShutdown(connectHub.Close)

	errCh := make(chan error, 1)
	go func() {
		logger.Info("quay server listening", "addr", cfg.ListenAddr, "version", version)
		if serveErr := srv.ListenAndServe(); serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
			errCh <- serveErr
		}
		close(errCh)
	}()

	select {
	case <-ctx.Done():
		return shutdown(context.WithoutCancel(ctx), srv, 15*time.Second, logger)
	case serveErr := <-errCh:
		return serveErr
	}
}

// shutdown lets open requests finish for up to grace, then ends them. A rollout
// can meet a long upload or download any time: its client goes on with the new
// server, so that is no failure.
func shutdown(ctx context.Context, srv *http.Server, grace time.Duration, logger *slog.Logger) error {
	ctx, cancel := context.WithTimeout(ctx, grace)
	defer cancel()
	err := srv.Shutdown(ctx)
	if errors.Is(err, context.DeadlineExceeded) {
		logger.Warn("ended requests that were still open at shutdown")
		return srv.Close()
	}
	return err
}

// clientTelemetry is where the apps report, or nil when no app has a Sentry project.
func clientTelemetry(cfg config.Server) *api.ClientTelemetry {
	if cfg.ClientSentry == (config.ClientSentry{}) {
		return nil
	}
	return &api.ClientTelemetry{
		Environment: cfg.Sentry.Environment,
		AndroidDSN:  cfg.ClientSentry.AndroidDSN,
		MacosDSN:    cfg.ClientSentry.MacosDSN,
		WebDSN:      cfg.ClientSentry.WebDSN,
		TizenDSN:    cfg.ClientSentry.TizenDSN,

		TizenNoReplays: cfg.ClientSentry.TizenNoReplays,
		Usage:          cfg.ClientSentry.Usage,
	}
}

func recoverMiddleware(logger *slog.Logger, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if rec := recover(); rec != nil {
				if strings.HasPrefix(r.URL.Path, "/stream/") {
					logger.Error("stream handler panic", "method", r.Method, "stack", string(debug.Stack()))
				} else {
					logger.Error("http handler panic", "panic", rec, "method", r.Method, "path", r.URL.Path, "stack", string(debug.Stack()))
				}
				w.Header().Set("Content-Type", "application/problem+json")
				w.WriteHeader(http.StatusInternalServerError)
				_ = json.NewEncoder(w).Encode(map[string]any{
					"title":  http.StatusText(http.StatusInternalServerError),
					"status": http.StatusInternalServerError,
					"detail": "internal server error",
				})
			}
		}()
		next.ServeHTTP(w, r)
	})
}

func runWorker(ctx context.Context, logger *slog.Logger) error {
	cfg, err := config.LoadWorker(nil)
	if err != nil {
		return err
	}
	logger, err = telemetry.Start(cfg.Sentry, "worker", version, logger)
	if err != nil {
		return err
	}
	slog.SetDefault(logger)
	s, err := store.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer s.Close()

	bucket, err := s3.Open(cfg.S3Endpoint, cfg.S3Bucket, cfg.S3AccessKey, cfg.S3SecretKey)
	if err != nil {
		return err
	}
	packageOnly := cfg.Role == config.WorkerRolePackage
	videos := &media.Service{DB: s, Storage: bucket, Limit: cfg.StorageLimit, CacheLimit: cfg.CacheLimit, PackageOnly: packageOnly}
	if cfg.Drive.Enabled() {
		videos.Archive = drive.New(ctx, cfg.Drive.ClientID, cfg.Drive.ClientSecret, cfg.Drive.RefreshToken, cfg.Drive.FolderID)
	}
	logger.Info("quay worker ready", "role", cfg.Role, "scratch_dir", cfg.ScratchDir, "archive", cfg.Drive.Enabled(),
		"storage_limit", cfg.StorageLimit, "cache_limit", cfg.CacheLimit, "version", version)
	if cfg.Role == config.WorkerRoleConvert {
		videos.VAAPIDevice = cfg.VAAPIDevice
		videos.RunConverter(ctx, cfg.ScratchDir, logger)
		return nil
	}
	var background sync.WaitGroup
	if !packageOnly {
		background.Go(telemetry.Guarded(func() { skipdb.Run(ctx, s, logger) }))
		background.Go(telemetry.Guarded(func() { artwork.Run(ctx, s, logger) }))
	}
	videos.RunWorker(ctx, cfg.ScratchDir, logger)
	background.Wait()
	return nil
}

// runTrimBars looks for black bars in ready videos packaged before the worker
// looked for them, and packages those with bars again without them. It takes
// the worker's configuration and can run beside it.
func runTrimBars(ctx context.Context, logger *slog.Logger, args []string) error {
	fs := flag.NewFlagSet("trim-bars", flag.ContinueOnError)
	videoID := fs.String("video", "", "look at this video only (its ID)")
	recheck := fs.Bool("recheck", false, "look at videos that were checked before as well")
	limit := fs.Int("limit", 0, "stop after this many videos (0: all)")
	dryRun := fs.Bool("dry-run", false, "only report the bars found; change nothing")
	if err := fs.Parse(args); err != nil {
		return err
	}
	opts := media.TrimOptions{Recheck: *recheck, Limit: *limit, DryRun: *dryRun}
	if *videoID != "" {
		id, err := uuid.Parse(*videoID)
		if err != nil {
			return fmt.Errorf("invalid -video: %w", err)
		}
		opts.VideoID = &id
	}
	videos, scratch, err := openMediaMaintenance(ctx)
	if err != nil {
		return err
	}
	defer videos.DB.Close()
	report, err := videos.TrimBars(ctx, scratch, opts, logger)
	logger.Info("trim-bars finished", "checked", report.Checked, "trimmed", report.Trimmed, "failed", report.Failed, "dry_run", *dryRun)
	return err
}

func runBackfillFallback(ctx context.Context, logger *slog.Logger, args []string) error {
	fs := flag.NewFlagSet("backfill-fallback", flag.ContinueOnError)
	videoID := fs.String("video", "", "ID of the ready video to upgrade")
	if err := fs.Parse(args); err != nil {
		return err
	}
	id, err := uuid.Parse(*videoID)
	if err != nil || id == uuid.Nil || fs.NArg() != 0 {
		return errors.New("usage: quay backfill-fallback -video <video-id>")
	}
	videos, scratch, err := openMediaMaintenance(ctx)
	if err != nil {
		return err
	}
	defer videos.DB.Close()
	published, err := videos.BackfillFallback(ctx, scratch, id)
	if err != nil {
		return err
	}
	logger.Info("fallback backfill finished", "video_id", id, "published", published)
	return nil
}

// runFillHDR records which videos packaged before HDR was recorded are HDR. It
// takes the worker's configuration and can run beside it.
func runFillHDR(ctx context.Context, logger *slog.Logger, args []string) error {
	fs := flag.NewFlagSet("fill-hdr", flag.ContinueOnError)
	dryRun := fs.Bool("dry-run", false, "only report the HDR videos found; change nothing")
	if err := fs.Parse(args); err != nil {
		return err
	}
	videos, _, err := openMediaMaintenance(ctx)
	if err != nil {
		return err
	}
	defer videos.DB.Close()
	report, err := videos.FillHDR(ctx, *dryRun, logger)
	logger.Info("fill-hdr finished", "checked", report.Checked, "hdr", report.HDR, "failed", report.Failed, "dry_run", *dryRun)
	return err
}

func openMediaMaintenance(ctx context.Context) (*media.Service, string, error) {
	cfg, err := config.LoadWorker(nil)
	if err != nil {
		return nil, "", err
	}
	bucket, err := s3.Open(cfg.S3Endpoint, cfg.S3Bucket, cfg.S3AccessKey, cfg.S3SecretKey)
	if err != nil {
		return nil, "", err
	}
	db, err := store.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return nil, "", err
	}
	videos := &media.Service{DB: db, Storage: bucket, Limit: cfg.StorageLimit}
	if cfg.Drive.Enabled() {
		videos.Archive = drive.New(ctx, cfg.Drive.ClientID, cfg.Drive.ClientSecret, cfg.Drive.RefreshToken, cfg.Drive.FolderID)
	}
	return videos, cfg.ScratchDir, nil
}

func runWatchSync(ctx context.Context, logger *slog.Logger, args []string) error {
	fs := flag.NewFlagSet("watch-sync", flag.ContinueOnError)
	once := fs.Bool("once", false, "run one synchronization pass")
	if err := fs.Parse(args); err != nil {
		return err
	}
	cfg, err := config.LoadMigrate(nil)
	if err != nil {
		return err
	}
	s, err := store.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer s.Close()
	sync, err := watchsync.New(s, os.Getenv("QUAY_STO_CREDENTIAL_KEY"), logger)
	if err != nil {
		return err
	}
	if *once {
		return sync.Sync(ctx)
	}
	sync.Run(ctx)
	return nil
}

func runMigrate(ctx context.Context, logger *slog.Logger) error {
	cfg, err := config.LoadMigrate(nil)
	if err != nil {
		return err
	}
	s, err := store.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer s.Close()

	if err := store.Migrate(ctx, s.Pool()); err != nil {
		return err
	}
	logger.Info("migrations applied")
	return nil
}

func runOpenAPI(args []string) error {
	fs := flag.NewFlagSet("openapi", flag.ContinueOnError)
	outPath := fs.String("o", "", "output file path (writes to stdout if empty)")
	downgrade := fs.Bool("openapi30", false, "downgrade output to OpenAPI 3.0.3 for older client generators")
	if err := fs.Parse(args); err != nil {
		return err
	}

	_, humaAPI := api.New(api.Dependencies{Version: "0.1.0"})
	var (
		data []byte
		err  error
	)
	if *downgrade {
		data, err = humaAPI.OpenAPI().DowngradeYAML()
	} else {
		data, err = humaAPI.OpenAPI().YAML()
	}
	if err != nil {
		return fmt.Errorf("marshal openapi yaml: %w", err)
	}

	header := []byte("# Generated by `quay openapi` from server/internal/api. DO NOT EDIT MANUALLY.\n")
	payload := slices.Concat(header, data)

	if *outPath == "" {
		_, err = os.Stdout.Write(payload)
		return err
	}
	if err := os.MkdirAll(filepath.Dir(*outPath), 0o750); err != nil {
		return fmt.Errorf("create output directory: %w", err)
	}
	//nolint:gosec // Committed OpenAPI contract is a readable source file.
	return os.WriteFile(*outPath, payload, 0o644)
}
