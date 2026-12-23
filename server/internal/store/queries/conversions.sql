-- name: ClaimConversion :one
-- Oldest upload first, of those whose new package fits into room bytes.
-- Three failed attempts leave the video as it was packaged.
-- old_lease_id is that of an attempt that ended without giving the job back.
WITH job AS (
    SELECT c.video_id, c.lease_id AS old_lease_id FROM video_conversions c JOIN videos v ON v.id = c.video_id
    WHERE v.state = 'ready' AND v.s3_prefix IS NOT NULL AND c.attempts < 3
      AND (c.lease_until IS NULL OR c.lease_until <= now()) AND v.package_bytes <= sqlc.arg(room)::bigint
    ORDER BY v.created_at, v.id
    LIMIT 1 FOR UPDATE OF c SKIP LOCKED
)
UPDATE video_conversions c
SET attempts = c.attempts + 1, lease_id = sqlc.arg(lease_id)::uuid, lease_until = now() + interval '3 minutes'
FROM job WHERE c.video_id = job.video_id
RETURNING c.video_id, job.old_lease_id;

-- name: ExtendConversionLease :execrows
UPDATE video_conversions SET lease_until = now() + make_interval(secs => sqlc.arg(lease_seconds)::double precision)
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid AND lease_until > now();

-- name: ReleaseConversion :exec
-- Gives an interrupted conversion back without counting the attempt.
UPDATE video_conversions SET attempts = attempts - 1, lease_id = NULL, lease_until = NULL
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid;

-- name: FailConversion :exec
-- The lease that stays keeps the next attempt away for a while.
UPDATE video_conversions SET lease_id = NULL, lease_until = now() + interval '10 minutes', error = sqlc.arg(reason)::text
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid;

-- name: FinishConversion :execrows
DELETE FROM video_conversions WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid;

-- name: IsVideoWatched :one
-- Players save their position every few seconds.
SELECT EXISTS (
    SELECT 1 FROM progress WHERE title_id = sqlc.arg(title_id) AND episode_id IS NOT DISTINCT FROM sqlc.narg(episode_id)::uuid
      AND updated_at > now() - interval '3 minutes'
);
