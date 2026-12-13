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
SET imdb_id = EXCLUDED.imdb_id,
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
    logo = EXCLUDED.logo,
    status = EXCLUDED.status,
    fetched_at = now(),
    updated_at = now()
RETURNING *;

-- name: GetTitleKind :one
SELECT kind
FROM titles
WHERE id = $1;

-- name: DeleteTitleIfEmpty :execrows
DELETE FROM titles t
WHERE t.id = $1
  AND NOT EXISTS (SELECT 1 FROM videos v WHERE v.title_id = t.id);
