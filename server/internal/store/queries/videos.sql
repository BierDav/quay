-- name: LockMediaSlot :exec
SELECT pg_advisory_xact_lock(hashtextextended(sqlc.arg(slot_id)::uuid::text, 66601));

-- name: LockMediaBudget :exec
SELECT pg_advisory_xact_lock(66602);

-- name: ReservedMediaBytes :one
-- Archived packages do not count: the worker evicts them from S3 for room.
SELECT COALESCE(sum(CASE WHEN v.state = 'ready' AND a.video_id IS NULL THEN v.package_bytes
                         WHEN v.state IN ('uploading','queued','packaging') THEN v.size_bytes * 2
                         ELSE 0 END), 0)::bigint
FROM videos v LEFT JOIN video_archives a ON a.video_id = v.id;

-- name: InsertUpload :one
INSERT INTO videos (id, title_id, episode_id, state, s3_upload_id, file_name, size_bytes, uploaded_by, client_key)
VALUES ($1, $2, $3, 'uploading', $4, $5, $6, $7, $8)
RETURNING *;

-- name: GetUploadByClientKey :one
SELECT * FROM videos WHERE uploaded_by = $1 AND client_key = $2 ORDER BY created_at DESC LIMIT 1;

-- name: GetVideo :one
SELECT * FROM videos WHERE id = $1;

-- name: LockVideo :one
SELECT * FROM videos WHERE id = $1 FOR UPDATE;

-- name: RaiseUploadOffset :one
UPDATE videos SET received_bytes = $2, updated_at = now()
WHERE id = $1 AND state = 'uploading' RETURNING *;

-- name: QueueCompletedUpload :one
UPDATE videos SET state = 'queued', s3_upload_id = NULL, received_bytes = size_bytes, updated_at = now()
WHERE id = $1 AND state = 'uploading' RETURNING *;

-- name: ClaimVideo :one
WITH job AS (
    SELECT id, packaging_id AS old_packaging_id FROM videos
    WHERE state = 'queued' OR (state = 'packaging' AND lease_until <= now())
    ORDER BY created_at
    LIMIT 1 FOR UPDATE SKIP LOCKED
)
UPDATE videos v
SET state = 'packaging', attempts = v.attempts + 1, packaging_id = sqlc.arg(packaging_id)::uuid,
    lease_until = now() + interval '95 minutes', updated_at = now()
FROM job WHERE v.id = job.id
RETURNING v.*, job.old_packaging_id;

-- name: MarkPackagingFailure :execrows
UPDATE videos SET state = CASE WHEN attempts >= 3 THEN 'failed' ELSE 'queued' END,
    packaging_id = NULL, lease_until = NULL, error = sqlc.arg(reason)::text, updated_at = now()
WHERE id = $1 AND packaging_id = $2 AND state = 'packaging';

-- name: RequeueInterruptedPackage :exec
UPDATE videos SET state = 'queued', attempts = attempts - 1, packaging_id = NULL, lease_until = NULL, updated_at = now()
WHERE id = $1 AND packaging_id = $2 AND state = 'packaging';

-- name: FinishPackagedVideo :execrows
UPDATE videos SET state = 'ready', s3_prefix = $3, package_bytes = $4, duration_seconds = $5,
    video = $6, audio = $7, subtitles = $8, error = NULL, lease_until = NULL, packaging_id = NULL, updated_at = now()
WHERE id = $1 AND packaging_id = $2 AND state = 'packaging';

-- name: FindReadyVideoForSlot :one
SELECT * FROM videos WHERE title_id = $1 AND episode_id IS NOT DISTINCT FROM sqlc.narg(episode_id)::uuid
    AND state = 'ready';

-- name: HasOtherActiveUpload :one
SELECT EXISTS (
    SELECT 1 FROM videos WHERE title_id = $1 AND episode_id IS NOT DISTINCT FROM sqlc.narg(episode_id)::uuid
      AND state IN ('uploading','queued','packaging')
);

-- name: DeleteVideo :exec
DELETE FROM videos WHERE id = $1;

-- name: ScheduleMediaCleanup :exec
INSERT INTO media_cleanup (object_key, upload_id, prefix) VALUES ($1, $2, $3)
ON CONFLICT (object_key) DO NOTHING;

-- name: ListMediaCleanup :many
SELECT * FROM media_cleanup ORDER BY created_at, object_key LIMIT 20;

-- name: RemoveMediaCleanup :exec
DELETE FROM media_cleanup WHERE object_key = $1;

-- name: FindAbandonedUpload :one
SELECT * FROM videos
WHERE state = 'uploading' AND updated_at < now() - interval '24 hours'
ORDER BY updated_at LIMIT 1 FOR UPDATE SKIP LOCKED;

-- name: ListReadyTitleVideos :many
SELECT v.id, v.episode_id, s.number AS season_number, e.number AS episode_number, v.duration_seconds, v.video
FROM videos v
LEFT JOIN episodes e ON e.id = v.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE v.title_id = $1 AND v.state = 'ready'
ORDER BY s.number NULLS FIRST, e.number NULLS FIRST, v.id;
