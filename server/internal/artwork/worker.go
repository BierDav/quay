// Package artwork computes small, offline previews of public library images.
package artwork

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"image"
	_ "image/jpeg" // Register TMDB JPEG thumbnails with image.Decode.
	_ "image/png"  // Register TMDB PNG thumbnails with image.Decode.
	"io"
	"log/slog"
	"net/http"
	"time"

	"github.com/buckket/go-blurhash"
	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// Run discovers existing artwork on startup and newly imported paths on each
// pass. Claims commit before any network I/O, so replicas can share the queue.
func Run(ctx context.Context, db *store.Store, logger *slog.Logger) {
	client := &http.Client{Timeout: 10 * time.Second}
	const baseURL = "https://image.tmdb.org/t/p/w185"
	for ctx.Err() == nil {
		if err := refresh(ctx, db); err != nil {
			logger.Warn("refresh artwork queue", "error", err)
		}
		// Cap each pass so a large initial backfill cannot delay discovery.
		for range 120 {
			found, err := process(ctx, db.Queries(), client, baseURL)
			if err != nil && ctx.Err() == nil {
				logger.Warn("generate artwork preview", "error", err)
			}
			if !found {
				break
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(500 * time.Millisecond):
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
	}
}

func refresh(ctx context.Context, db *store.Store) error {
	return db.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		for _, step := range []func(context.Context) error{
			q.ExpireCatalogImages, q.QueueLibraryImages, q.QueueCatalogImages,
			q.UnpublishRemovedImages, q.PublishCatalogImages,
		} {
			if err := step(ctx); err != nil {
				return err
			}
		}
		return q.RemoveUnusedImages(ctx)
	})
}

func process(ctx context.Context, q *sqlcgen.Queries, client *http.Client, baseURL string) (bool, error) {
	item, err := q.ClaimLibraryImage(ctx)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	hash, err := fetch(ctx, client, baseURL+item.Path)
	if err != nil {
		return true, fmt.Errorf("%s: %w", item.Path, err)
	}
	return true, q.SaveImagePlaceholder(ctx, sqlcgen.SaveImagePlaceholderParams{ID: item.ID, Hash: hash})
}

func fetch(ctx context.Context, client *http.Client, url string) (string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return "", err
	}
	res, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode != http.StatusOK {
		return "", fmt.Errorf("artwork response: %s", res.Status)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, 2<<20))
	if err != nil {
		return "", err
	}
	return encode(data)
}

func encode(data []byte) (string, error) {
	cfg, _, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return "", err
	}
	if cfg.Width > 1024 || cfg.Height > 1024 {
		return "", errors.New("oversized artwork thumbnail")
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return "", err
	}
	if cfg.Height > cfg.Width {
		return blurhash.Encode(3, 4, img)
	}
	return blurhash.Encode(4, 3, img)
}
