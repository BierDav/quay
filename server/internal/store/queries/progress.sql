-- name: LockProgressSlot :exec
SELECT pg_advisory_xact_lock(hashtextextended(sqlc.arg(slot_id)::uuid::text, 71051::bigint));

-- name: UpsertProgress :one
INSERT INTO progress (
    id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at, watched, updated_at
)
VALUES (
    sqlc.arg(id)::uuid,
    sqlc.arg(profile_id)::uuid,
    sqlc.arg(title_id)::uuid,
    sqlc.narg(episode_id)::uuid,
    sqlc.arg(position_seconds)::double precision,
    sqlc.narg(duration_seconds)::double precision,
    CASE
        WHEN sqlc.narg(duration_seconds)::double precision IS NOT NULL THEN now()
        ELSE NULL
    END,
    CASE
        WHEN sqlc.narg(watched)::boolean IS NOT NULL THEN sqlc.narg(watched)::boolean
        WHEN sqlc.narg(duration_seconds)::double precision IS NOT NULL
             AND sqlc.narg(duration_seconds)::double precision > 0
             AND sqlc.arg(position_seconds)::double precision >= sqlc.narg(duration_seconds)::double precision * 0.9
            THEN true
        ELSE false
    END,
    now()
)
ON CONFLICT (id) DO UPDATE
SET position_seconds = EXCLUDED.position_seconds,
    duration_seconds = COALESCE(sqlc.narg(duration_seconds)::double precision, progress.duration_seconds),
    duration_updated_at = CASE
        WHEN sqlc.narg(duration_seconds)::double precision IS NOT NULL
            THEN GREATEST(
                progress.updated_at + interval '1 microsecond',
                COALESCE(progress.duration_updated_at + interval '1 microsecond', '-infinity'::timestamptz),
                now()
            )
        ELSE progress.duration_updated_at
    END,
    watched = CASE
        WHEN sqlc.narg(watched)::boolean IS NOT NULL THEN sqlc.narg(watched)::boolean
        WHEN progress.watched THEN true
        WHEN COALESCE(sqlc.narg(duration_seconds)::double precision, progress.duration_seconds) IS NOT NULL
             AND COALESCE(sqlc.narg(duration_seconds)::double precision, progress.duration_seconds) > 0
             AND EXCLUDED.position_seconds >= COALESCE(sqlc.narg(duration_seconds)::double precision, progress.duration_seconds) * 0.9
            THEN true
        ELSE false
    END,
    updated_at = GREATEST(
        progress.updated_at + interval '1 microsecond',
        COALESCE(progress.duration_updated_at + interval '1 microsecond', '-infinity'::timestamptz),
        now()
    )
WHERE progress.profile_id = EXCLUDED.profile_id
RETURNING id, profile_id, title_id, episode_id, position_seconds, duration_seconds, watched, created_at, updated_at;

-- name: UpsertProgressWithID :exec
INSERT INTO progress (
    id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at, watched, created_at, updated_at
)
VALUES (
    sqlc.arg(id)::uuid,
    sqlc.arg(profile_id)::uuid,
    sqlc.arg(title_id)::uuid,
    sqlc.narg(episode_id)::uuid,
    sqlc.arg(position_seconds)::double precision,
    sqlc.narg(duration_seconds)::double precision,
    CASE
        WHEN sqlc.narg(duration_seconds)::double precision IS NOT NULL
            THEN COALESCE(sqlc.narg(duration_updated_at)::timestamptz, sqlc.arg(updated_at)::timestamptz)
        ELSE NULL
    END,
    sqlc.arg(watched)::boolean,
    sqlc.arg(created_at)::timestamptz,
    sqlc.arg(updated_at)::timestamptz
)
ON CONFLICT (id) DO UPDATE
SET position_seconds = CASE
        WHEN EXCLUDED.updated_at > progress.updated_at
             OR (
                 EXCLUDED.updated_at = progress.updated_at
                 AND (
                     EXCLUDED.watched > progress.watched
                     OR (EXCLUDED.watched = progress.watched AND EXCLUDED.position_seconds > progress.position_seconds)
                 )
             )
            THEN EXCLUDED.position_seconds
        ELSE progress.position_seconds
    END,
    duration_seconds = CASE
        WHEN EXCLUDED.duration_seconds IS NOT NULL
             AND (
                 progress.duration_seconds IS NULL
                 OR EXCLUDED.duration_updated_at > COALESCE(progress.duration_updated_at, progress.updated_at)
                 OR (
                     EXCLUDED.duration_updated_at = COALESCE(progress.duration_updated_at, progress.updated_at)
                     AND EXCLUDED.duration_seconds > progress.duration_seconds
                 )
             )
            THEN EXCLUDED.duration_seconds
        ELSE progress.duration_seconds
    END,
    duration_updated_at = CASE
        WHEN EXCLUDED.duration_seconds IS NOT NULL
             AND (
                 progress.duration_seconds IS NULL
                 OR EXCLUDED.duration_updated_at > COALESCE(progress.duration_updated_at, progress.updated_at)
                 OR (
                     EXCLUDED.duration_updated_at = COALESCE(progress.duration_updated_at, progress.updated_at)
                     AND EXCLUDED.duration_seconds > progress.duration_seconds
                 )
             )
            THEN EXCLUDED.duration_updated_at
        ELSE progress.duration_updated_at
    END,
    watched = CASE
        WHEN EXCLUDED.updated_at > progress.updated_at
             OR (
                 EXCLUDED.updated_at = progress.updated_at
                 AND (
                     EXCLUDED.watched > progress.watched
                     OR (EXCLUDED.watched = progress.watched AND EXCLUDED.position_seconds > progress.position_seconds)
                 )
             )
            THEN EXCLUDED.watched
        ELSE progress.watched
    END,
    created_at = LEAST(progress.created_at, EXCLUDED.created_at),
    updated_at = GREATEST(progress.updated_at, EXCLUDED.updated_at)
WHERE progress.profile_id = EXCLUDED.profile_id
  AND (
      EXCLUDED.updated_at > progress.updated_at
      OR (
          EXCLUDED.updated_at = progress.updated_at
          AND (
              EXCLUDED.watched > progress.watched
              OR (EXCLUDED.watched = progress.watched AND EXCLUDED.position_seconds > progress.position_seconds)
          )
      )
      OR (
          EXCLUDED.duration_seconds IS NOT NULL
          AND (
              progress.duration_seconds IS NULL
              OR EXCLUDED.duration_updated_at > COALESCE(progress.duration_updated_at, progress.updated_at)
              OR (
                  EXCLUDED.duration_updated_at = COALESCE(progress.duration_updated_at, progress.updated_at)
                  AND EXCLUDED.duration_seconds > progress.duration_seconds
              )
          )
      )
      OR EXCLUDED.created_at < progress.created_at
  );

-- name: GetProgressByID :one
SELECT id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at, watched, created_at, updated_at
FROM progress
WHERE id = $1 AND profile_id = $2;

-- name: ListProgressByProfile :many
SELECT
    p.id,
    p.profile_id,
    p.title_id,
    p.episode_id,
    t.tmdb_id,
    s.number AS season_number,
    e.number AS episode_number,
    p.position_seconds,
    p.duration_seconds,
    p.watched,
    p.updated_at
FROM progress p
JOIN titles t ON t.id = p.title_id
LEFT JOIN episodes e ON e.id = p.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE p.profile_id = $1
  AND (sqlc.narg(since)::timestamptz IS NULL OR p.updated_at > sqlc.narg(since)::timestamptz)
  AND (sqlc.narg(watched)::boolean IS NULL OR p.watched = sqlc.narg(watched)::boolean)
  AND (
      sqlc.narg(cursor_ts)::timestamptz IS NULL
      OR (p.updated_at, p.id) < (sqlc.narg(cursor_ts)::timestamptz, sqlc.narg(cursor_id)::uuid)
  )
ORDER BY p.updated_at DESC, p.id DESC
LIMIT sqlc.arg(page_limit);

-- name: RecordSyncOpApplied :execrows
INSERT INTO sync_applied_ops (profile_id, op_id)
VALUES ($1, $2)
ON CONFLICT (profile_id, op_id) DO NOTHING;
