package artwork

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/url"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

// RunAvatars runs beside sign-in, where the trusted OIDC issuer is configured.
// A picture claim may point anywhere. Only fetch from the configured HTTPS
// origin, never follow redirects and keep the URL out of logs.
func RunAvatars(ctx context.Context, db *store.Store, issuer string, logger *slog.Logger) {
	u, err := url.Parse(issuer)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil {
		return
	}
	origin := "https://" + u.Host + "/"
	client := avatarClient()
	for ctx.Err() == nil {
		if err := refreshAvatars(ctx, db, origin); err != nil {
			logger.Warn("refresh avatar previews", "error", err)
		} else {
			for range 30 {
				found, err := processAvatar(ctx, db.Queries(), client, origin)
				if err != nil && ctx.Err() == nil {
					logger.Warn("generate avatar preview", "error", err)
				}
				if !found {
					break
				}
				select {
				case <-ctx.Done():
					return
				case <-time.After(time.Second):
				}
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
	}
}

func avatarClient() *http.Client {
	return &http.Client{
		Timeout:       10 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

func refreshAvatars(ctx context.Context, db *store.Store, origin string) error {
	return db.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		if err := q.RemoveOldAvatars(ctx); err != nil {
			return err
		}
		return q.QueueAvatars(ctx, origin)
	})
}

func processAvatar(ctx context.Context, q *sqlcgen.Queries, client *http.Client, origin string) (bool, error) {
	item, err := q.ClaimAvatar(ctx, origin)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	hash, err := fetch(ctx, client, item.Path)
	if err != nil {
		return true, errors.New("could not load identity provider photo")
	}
	return true, q.SaveAvatar(ctx, sqlcgen.SaveAvatarParams{ID: item.ID, Hash: hash})
}
