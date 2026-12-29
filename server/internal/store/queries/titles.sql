-- name: ListTitles :many
SELECT
    t.id,
    t.kind,
    t.tmdb_id,
    t.imdb_id,
    t.original_title,
    t.original_language,
    t.name,
    t.overview,
    t.tagline,
    t.genres,
    t.year,
    t.runtime_minutes,
    t.poster,
    t.backdrop,
    t.logo,
    t.status,
    t.fetched_at,
    t.added_at,
    t.updated_at,
    (
        SELECT COUNT(*)::int
        FROM videos v
        WHERE v.title_id = t.id AND v.state = 'ready'
    ) AS available_count,
    (CASE
        WHEN t.kind = 'movie' THEN 1
        ELSE (SELECT COUNT(*)::int FROM episodes e WHERE e.title_id = t.id)
    END)::int AS slot_count
FROM titles t
WHERE (sqlc.narg(kind)::text IS NULL OR t.kind = sqlc.narg(kind)::text)
  AND (
      sqlc.narg(available_only)::boolean IS NULL
      OR sqlc.narg(available_only)::boolean = FALSE
      OR EXISTS (
          SELECT 1 FROM videos v WHERE v.title_id = t.id AND v.state = 'ready'
      )
  )
  AND (
      sqlc.narg(cursor_ts)::timestamptz IS NULL
      OR (t.added_at, t.id) < (sqlc.narg(cursor_ts)::timestamptz, sqlc.narg(cursor_id)::uuid)
  )
ORDER BY t.added_at DESC, t.id DESC
LIMIT sqlc.arg(page_limit);

-- name: GetTitleByID :one
SELECT
    t.id,
    t.kind,
    t.tmdb_id,
    t.imdb_id,
    t.original_title,
    t.original_language,
    t.name,
    t.overview,
    t.tagline,
    t.genres,
    t.year,
    t.runtime_minutes,
    t.poster,
    t.backdrop,
    t.logo,
    t.status,
    t.fetched_at,
    t.added_at,
    t.updated_at,
    (
        SELECT COUNT(*)::int
        FROM videos v
        WHERE v.title_id = t.id AND v.state = 'ready'
    ) AS available_count,
    (CASE
        WHEN t.kind = 'movie' THEN 1
        ELSE (SELECT COUNT(*)::int FROM episodes e WHERE e.title_id = t.id)
    END)::int AS slot_count
FROM titles t
WHERE t.id = $1;

-- name: UpsertTitle :one
INSERT INTO titles (
    kind, tmdb_id, imdb_id, original_title, original_language,
    name, overview, tagline, genres, year, runtime_minutes,
    poster, backdrop, logo, status, fetched_at
)
VALUES (
    $1, $2, $3, $4, $5,
    $6, $7, $8, $9, $10, $11,
    $12, $13, $14, $15, now()
)
ON CONFLICT (kind, tmdb_id) DO UPDATE
SET imdb_id = coalesce(EXCLUDED.imdb_id, titles.imdb_id),
    original_title = EXCLUDED.original_title,
    original_language = EXCLUDED.original_language,
    name = EXCLUDED.name,
    overview = EXCLUDED.overview,
    tagline = EXCLUDED.tagline,
    genres = EXCLUDED.genres,
    year = EXCLUDED.year,
    runtime_minutes = EXCLUDED.runtime_minutes,
    poster = EXCLUDED.poster,
    backdrop = EXCLUDED.backdrop,
    -- Merge so a failed or partial logo lookup keeps the paths saved earlier.
    logo = titles.logo || EXCLUDED.logo,
    status = EXCLUDED.status,
    fetched_at = now(),
    updated_at = now()
RETURNING *;

-- name: ListTitlesMissingLogo :many
SELECT id, kind, tmdb_id
FROM titles
WHERE logo = '{}'::jsonb
ORDER BY added_at;

-- name: ListTitlesToRefresh :many
SELECT id, kind, tmdb_id
FROM titles
WHERE fetched_at < now() - CASE
    WHEN kind = 'show' AND coalesce(status, '') NOT IN ('Ended', 'Canceled') THEN interval '1 day'
    ELSE interval '30 days'
END
ORDER BY fetched_at;

-- name: SetTitleLogo :exec
UPDATE titles
SET logo = $2, updated_at = now()
WHERE id = $1;

-- name: GetTitleKind :one
SELECT kind
FROM titles
WHERE id = $1;

-- name: DeleteTitleIfEmpty :execrows
DELETE FROM titles t
WHERE t.id = $1
  AND NOT EXISTS (SELECT 1 FROM videos v WHERE v.title_id = t.id);

-- name: GetEpisodeTitleID :one
SELECT title_id FROM episodes WHERE id = $1;

-- name: FindShowEpisodeByIMDb :one
SELECT t.id AS title_id, e.id AS episode_id
FROM titles t
JOIN seasons s ON s.title_id = t.id
JOIN episodes e ON e.season_id = s.id
WHERE t.kind = 'show' AND t.imdb_id = $1
  AND s.number = sqlc.arg(season_number) AND e.number = sqlc.arg(episode_number);

-- name: UpsertSeason :one
INSERT INTO seasons (title_id, number, name, overview, poster, air_date)
VALUES ($1, $2, $3, $4, $5, $6)
ON CONFLICT (title_id, number) DO UPDATE
SET name = EXCLUDED.name, overview = EXCLUDED.overview, poster = EXCLUDED.poster,
    air_date = EXCLUDED.air_date, updated_at = now()
RETURNING id;

-- name: UpsertEpisode :one
-- An unchanged episode is not written again: every write goes to every app.
WITH written AS (
    INSERT INTO episodes (season_id, title_id, number, name, overview, still, air_date, runtime_minutes)
    VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
    ON CONFLICT (season_id, number) DO UPDATE
    SET name = EXCLUDED.name, overview = EXCLUDED.overview, still = EXCLUDED.still,
        air_date = EXCLUDED.air_date, runtime_minutes = EXCLUDED.runtime_minutes, updated_at = now()
    WHERE (episodes.name, episodes.overview, episodes.still, episodes.air_date, episodes.runtime_minutes)
        IS DISTINCT FROM (EXCLUDED.name, EXCLUDED.overview, EXCLUDED.still, EXCLUDED.air_date, EXCLUDED.runtime_minutes)
    RETURNING id
)
SELECT id FROM written
UNION ALL
SELECT id FROM episodes WHERE season_id = $1 AND number = $3
LIMIT 1;

-- name: ListEpisodesByTMDB :many
SELECT s.number AS season_number, e.number AS episode_number, e.name, e.overview,
    coalesce(e.air_date::text, '')::text AS air_date, e.runtime_minutes
FROM titles t
JOIN episodes e ON e.title_id = t.id
JOIN seasons s ON s.id = e.season_id
WHERE t.kind = 'show' AND t.tmdb_id = $1;

-- name: ListReadyEpisodesByIMDb :many
-- Archived videos remain playable even after eviction from the S3 cache.
SELECT DISTINCT s.number AS season_number, e.number AS episode_number
FROM titles t
JOIN seasons s ON s.title_id = t.id
JOIN episodes e ON e.season_id = s.id
JOIN videos v ON v.episode_id = e.id AND v.state = 'ready'
WHERE t.kind = 'show' AND t.imdb_id = $1
ORDER BY s.number, e.number;
