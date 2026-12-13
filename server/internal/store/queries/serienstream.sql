-- name: LockStoProfile :exec
SELECT pg_advisory_xact_lock(hashtextextended(sqlc.arg(profile_id)::uuid::text, 67543));

-- name: LinkStoAccount :exec
INSERT INTO sto_accounts (id, profile_id, credentials) VALUES ($1, $2, $3);

-- name: UnlinkStoAccount :exec
DELETE FROM sto_accounts WHERE profile_id = $1;

-- name: GetStoLink :one
SELECT finished_at, succeeded FROM sto_accounts WHERE profile_id = $1;

-- name: ListStoAccountsDue :many
SELECT id FROM sto_accounts
WHERE last_attempt_at IS NULL OR last_attempt_at <= now() - interval '10 minutes'
ORDER BY last_attempt_at NULLS FIRST, id LIMIT 20;

-- name: ClaimStoAccount :one
UPDATE sto_accounts SET last_attempt_at = now()
WHERE id = $1 AND (last_attempt_at IS NULL OR last_attempt_at <= now() - interval '10 minutes')
RETURNING id, profile_id, credentials;

-- name: FinishStoAccount :exec
UPDATE sto_accounts SET finished_at = now(), succeeded = $2 WHERE id = $1;

-- name: LockActiveStoAccount :one
SELECT id FROM sto_accounts WHERE id = $1 FOR SHARE;

-- name: GetStoScan :one
SELECT next_page, completed_at FROM sto_scan WHERE account_id = $1;

-- name: SaveStoScan :exec
INSERT INTO sto_scan (account_id, next_page, completed_at)
VALUES ($1, $2, $3)
ON CONFLICT (account_id) DO UPDATE
SET next_page = EXCLUDED.next_page, completed_at = EXCLUDED.completed_at;

-- name: RecordStoWatched :exec
INSERT INTO sto_history (account_id, slug, season, episode, applied)
VALUES ($1, $2, $3, $4, $5)
ON CONFLICT (account_id, slug, season, episode) DO UPDATE
SET watched = true, applied = EXCLUDED.applied
WHERE NOT sto_history.watched;

-- name: RecordStoMissingEpisode :exec
INSERT INTO sto_history (account_id, slug, season, episode, watched)
VALUES ($1, $2, $3, $4, false)
ON CONFLICT (account_id, slug, season, episode) DO UPDATE
SET checked_at = now() WHERE NOT sto_history.watched;

-- name: RememberStoSeries :exec
INSERT INTO sto_series (slug, imdb_id)
VALUES ($1, $2)
ON CONFLICT (slug) DO UPDATE SET imdb_id = EXCLUDED.imdb_id, checked_at = now();

-- name: ListStoSlugsToIdentify :many
SELECT DISTINCT h.slug
FROM sto_history h
LEFT JOIN sto_series s ON s.slug = h.slug
WHERE h.account_id = $1 AND h.watched AND NOT h.applied
  AND (s.slug IS NULL OR (s.imdb_id IS NULL AND s.checked_at < now() - interval '7 days'))
  AND EXISTS (SELECT 1 FROM titles WHERE kind = 'show' AND imdb_id IS NOT NULL)
ORDER BY h.slug LIMIT 25;

-- name: ListStoWatchedToApply :many
WITH unique_shows AS (
    SELECT imdb_id FROM titles
    WHERE kind = 'show' AND imdb_id IS NOT NULL
    GROUP BY imdb_id HAVING count(*) = 1
)
SELECT h.slug, h.season, h.episode, t.id AS title_id, e.id AS episode_id
FROM sto_history h
JOIN sto_series st ON st.slug = h.slug
JOIN unique_shows u ON u.imdb_id = st.imdb_id
JOIN titles t ON t.imdb_id = u.imdb_id AND t.kind = 'show'
JOIN seasons s ON s.title_id = t.id AND s.number = h.season
JOIN episodes e ON e.season_id = s.id AND e.number = h.episode
WHERE h.account_id = $1 AND h.watched AND NOT h.applied
ORDER BY h.slug, h.season, h.episode LIMIT 1000;

-- name: ApplyStoWatched :exec
INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, watched)
VALUES ($1, $2, $3, $4, 0, true)
ON CONFLICT (id) DO UPDATE
SET watched = true, updated_at = GREATEST(progress.updated_at + interval '1 microsecond',
                                          COALESCE(progress.duration_updated_at, '-infinity'::timestamptz),
                                          now())
WHERE progress.profile_id = EXCLUDED.profile_id AND NOT progress.watched;

-- name: ConfirmStoWatchedApplied :exec
UPDATE sto_history SET applied = true
WHERE account_id = $1 AND slug = $2 AND season = $3 AND episode = $4;

-- name: ListStoTitlesToFind :many
SELECT t.id, t.imdb_id, t.original_title, t.name
FROM titles t
LEFT JOIN sto_title_lookup l ON l.title_id = t.id
WHERE t.kind = 'show' AND t.imdb_id IS NOT NULL
  AND (l.title_id IS NULL OR l.checked_at < now() - interval '7 days')
  AND NOT EXISTS (SELECT 1 FROM sto_series s WHERE s.imdb_id = t.imdb_id)
  AND EXISTS (SELECT 1 FROM progress p WHERE p.title_id = t.id AND p.profile_id = $1 AND p.watched)
ORDER BY l.checked_at NULLS FIRST, t.id LIMIT 8;

-- name: RecordStoTitleLookup :exec
INSERT INTO sto_title_lookup (title_id) VALUES ($1)
ON CONFLICT (title_id) DO UPDATE SET checked_at = now();

-- name: ListStoWatchedToSend :many
WITH known_series AS (
    SELECT imdb_id, min(slug)::text AS slug FROM sto_series
    WHERE imdb_id IS NOT NULL GROUP BY imdb_id HAVING count(*) = 1
)
SELECT st.slug, s.number AS season, e.number AS episode
FROM progress p
JOIN sto_accounts a ON a.profile_id = p.profile_id
JOIN titles t ON t.id = p.title_id AND t.kind = 'show'
JOIN known_series st ON st.imdb_id = t.imdb_id
JOIN episodes e ON e.id = p.episode_id
JOIN seasons s ON s.id = e.season_id
WHERE a.id = $1 AND p.watched
  AND NOT EXISTS (
      SELECT 1 FROM sto_history h
      WHERE h.account_id = a.id AND h.slug = st.slug
        AND h.season = s.number AND h.episode = e.number
        AND (h.watched OR h.checked_at >= now() - interval '7 days')
  )
ORDER BY p.updated_at, p.id LIMIT 25;
