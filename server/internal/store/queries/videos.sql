-- name: LockMediaSlot :exec
SELECT pg_advisory_xact_lock(hashtextextended(sqlc.arg(slot_id)::uuid::text, 66601));

-- name: LockMediaBudget :exec
SELECT pg_advisory_xact_lock(66602);

-- name: LockUpload :exec
SELECT pg_advisory_xact_lock(hashtextextended(sqlc.arg(video_id)::uuid::text, 66603));

-- name: TryLockUpload :one
SELECT pg_try_advisory_xact_lock(hashtextextended(sqlc.arg(video_id)::uuid::text, 66603));

-- name: ReservedMediaBytes :one
-- Archived packages do not count: the worker evicts them from S3 for room.
-- A conversion needs room for a second package until it replaces the first.
SELECT COALESCE(sum(CASE WHEN v.state = 'ready' AND a.video_id IS NULL THEN v.package_bytes
                         WHEN v.state IN ('uploading','queued','packaging') THEN
                              v.size_bytes + CASE WHEN fu.video_id IS NULL THEN v.size_bytes
                                                  ELSE LEAST(v.size_bytes, 134217728) END
                         ELSE 0 END
                    + COALESCE(c.reserved_bytes, 0)), 0)::bigint
FROM videos v LEFT JOIN video_archives a ON a.video_id = v.id
LEFT JOIN video_fragment_uploads fu ON fu.video_id = v.id
LEFT JOIN video_conversions c ON c.video_id = v.id;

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
UPDATE videos SET received_bytes = $2, updated_at = statement_timestamp()
WHERE id = $1 AND state = 'uploading' RETURNING *;

-- name: QueueCompletedUpload :one
-- A worker packaging the upload as it arrives carries on with it; otherwise it waits in the queue.
UPDATE videos SET state = CASE WHEN packaging_id IS NOT NULL AND lease_until > statement_timestamp() THEN 'packaging' ELSE 'queued' END,
    s3_upload_id = NULL, received_bytes = size_bytes, updated_at = statement_timestamp()
WHERE id = $1 AND state = 'uploading' RETURNING *;

-- name: ReleaseLivePackaging :execrows
-- Gives up packaging an upload as it arrives, without counting the attempt: live_packaging false packages it once
-- the upload is complete (requeued at once when it already is), NULL lets another worker try again.
UPDATE videos SET state = CASE WHEN state = 'packaging' THEN 'queued' ELSE state END,
    attempts = attempts - 1, packaging_id = NULL, lease_until = NULL,
    live_packaging = sqlc.narg(live_packaging)::boolean, updated_at = now()
WHERE id = sqlc.arg(id) AND packaging_id = sqlc.arg(packaging_id)::uuid AND state IN ('uploading', 'packaging');

-- name: RecordLivePackage :execrows
-- Records the first playable publication. Later extent changes travel as notifications.
-- The trigger clears readiness when a new attempt takes over.
UPDATE video_processing p
SET duration_seconds = sqlc.narg(duration_seconds)::double precision,
    playable_seconds = sqlc.arg(playable_seconds)::double precision, updated_at = now()
WHERE p.id = sqlc.arg(id) AND EXISTS (
    SELECT 1 FROM videos v
    WHERE v.id = p.id AND v.packaging_id = sqlc.arg(packaging_id)::uuid AND v.state IN ('uploading', 'packaging'));

-- name: ClaimVideo :one
-- Oldest first, except that a film, or an episode of a season, with nothing
-- ready yet goes ahead: the first episode of a new season is playable while
-- the batch before it is still being packaged.
WITH job AS (
    SELECT q.id, q.packaging_id AS old_packaging_id FROM videos q
    LEFT JOIN episodes qe ON qe.id = q.episode_id
    WHERE q.state = 'queued' OR (q.state = 'packaging' AND q.lease_until <= now())
       OR (q.state = 'uploading' AND q.received_bytes > 0 AND q.s3_upload_id IS NULL
           AND q.live_packaging IS NOT FALSE AND (q.packaging_id IS NULL OR q.lease_until <= now())
           AND NOT EXISTS (SELECT 1 FROM video_fragment_uploads f WHERE f.video_id = q.id))
    ORDER BY EXISTS (
        SELECT 1 FROM videos r LEFT JOIN episodes re ON re.id = r.episode_id
        WHERE r.title_id = q.title_id AND r.state = 'ready'
          AND (q.episode_id IS NULL OR re.season_id = qe.season_id)
    ), q.created_at
    LIMIT 1 FOR UPDATE OF q SKIP LOCKED
)
UPDATE videos v
SET state = CASE WHEN v.state = 'uploading' THEN v.state ELSE 'packaging' END,
    live_packaging = CASE WHEN v.state = 'uploading' THEN true ELSE v.live_packaging END,
    attempts = v.attempts + 1, packaging_id = sqlc.arg(packaging_id)::uuid,
    lease_until = now() + interval '3 minutes', updated_at = now()
FROM job WHERE v.id = job.id
RETURNING v.*, job.old_packaging_id;

-- name: MarkPackagingFailure :execrows
UPDATE videos SET state = CASE WHEN sqlc.arg(final)::boolean THEN 'failed' ELSE 'queued' END,
    packaging_id = NULL, lease_until = NULL, error = sqlc.arg(reason)::text, updated_at = now()
WHERE id = $1 AND packaging_id = $2 AND state = 'packaging';

-- name: RequeueInterruptedPackage :exec
UPDATE videos SET state = 'queued', attempts = attempts - 1, packaging_id = NULL, lease_until = NULL, updated_at = now()
WHERE id = $1 AND packaging_id = $2 AND state = 'packaging';

-- name: FinishPackagedVideo :execrows
UPDATE videos SET state = 'ready', s3_prefix = $3, package_bytes = $4, duration_seconds = $5,
    video = $6, audio = $7, subtitles = $8, crop = $9, crop_checked_at = $10,
    error = NULL, lease_until = NULL, packaging_id = NULL, updated_at = now()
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
WHERE state = 'uploading' AND (lease_until IS NULL OR lease_until <= now())
  AND (updated_at < now() - interval '24 hours' OR (
    -- Ferry can recreate an empty reservation or resend the initialization.
    -- Keep the normal resume window once any media has been committed.
    updated_at < now() - interval '1 hour'
    AND client_key ~ '^ferry-[0-9a-f]{64}(-retry)?$'
    AND packaging_id IS NULL AND s3_prefix IS NULL AND s3_upload_id IS NULL
    AND NOT EXISTS (SELECT 1 FROM video_processing p WHERE p.id = videos.id AND p.playable_seconds > 0)
    AND NOT EXISTS (SELECT 1 FROM video_fragment_uploads f WHERE f.video_id = videos.id AND octet_length(f.checkpoint) > 0)
    AND received_bytes = COALESCE((SELECT octet_length(f.initialization) FROM video_fragment_uploads f WHERE f.video_id = videos.id), 0)
  ))
ORDER BY updated_at LIMIT 1 FOR UPDATE SKIP LOCKED;

-- name: ListReadyTitleVideos :many
SELECT v.id, v.episode_id, s.number AS season_number, e.number AS episode_number, v.duration_seconds, v.video
FROM videos v
LEFT JOIN episodes e ON e.id = v.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE v.title_id = $1 AND v.state = 'ready'
ORDER BY s.number NULLS FIRST, e.number NULLS FIRST, v.id;

-- name: ExtendPackagingLease :execrows
UPDATE videos SET lease_until = now() + make_interval(secs => sqlc.arg(lease_seconds)::double precision)
WHERE id = sqlc.arg(id) AND packaging_id = sqlc.arg(packaging_id)::uuid AND state IN ('uploading', 'packaging')
  AND lease_until > now();

-- name: ListCropCandidates :many
-- Ready packages to look for burned-in bars in: those never checked, or all with recheck.
SELECT * FROM videos
WHERE state = 'ready' AND s3_prefix IS NOT NULL
  AND (crop_checked_at IS NULL OR sqlc.arg(recheck)::boolean)
  AND (sqlc.narg(only_id)::uuid IS NULL OR id = sqlc.narg(only_id)::uuid)
ORDER BY created_at, id
LIMIT sqlc.arg(max_rows);

-- name: MarkCropChecked :execrows
-- Records a package without bars, unless it was replaced in the meantime.
UPDATE videos SET crop_checked_at = now()
WHERE id = $1 AND state = 'ready' AND s3_prefix = $2;

-- name: ReplaceVideoPackage :execrows
-- Swaps in a package made again from the current one: with its bars cut out, or as HEVC.
UPDATE videos SET s3_prefix = sqlc.arg(new_prefix), package_bytes = $2, duration_seconds = $3,
    video = $4, audio = $5, subtitles = $6, crop = $7, crop_checked_at = $8, storage = NULL, updated_at = now()
WHERE id = $1 AND state = 'ready' AND s3_prefix = sqlc.arg(old_prefix);

-- name: ListVideosWithUnknownRange :many
-- Ready HEVC videos not known to be HDR, which includes those packaged before that was recorded.
SELECT * FROM videos
WHERE state = 'ready' AND s3_prefix IS NOT NULL AND video->>'codec' = 'hevc' AND NOT COALESCE((video->>'hdr')::boolean, false)
ORDER BY created_at, id;

-- name: SetVideoInfo :execrows
-- Corrects what is known of a package, unless it was replaced in the meantime.
UPDATE videos SET video = $2, updated_at = now()
WHERE id = $1 AND state = 'ready' AND s3_prefix = $3;

-- name: NotifyPackagingProgress :exec
SELECT pg_notify('quay_packaging_progress', sqlc.arg(payload)::text);

-- name: GetPlayableVideo :one
-- A video with how much of its package plays while it is made, in one snapshot: the switch to ready sets the prefix
-- and deletes the progress in one transaction, so reading them apart could see neither.
SELECT sqlc.embed(v), p.duration_seconds AS live_duration_seconds, p.playable_seconds,
    (f.video_id IS NOT NULL)::boolean AS fragmented
FROM videos v LEFT JOIN video_processing p ON p.id = v.id
LEFT JOIN video_fragment_uploads f ON f.video_id = v.id
WHERE v.id = $1;

-- name: GetVideoProcessing :one
SELECT * FROM video_processing WHERE id = $1;

-- name: ListVideoProcessing :many
SELECT p.id, p.title_id, p.episode_id, p.state, p.progress, p.duration_seconds, p.playable_seconds,
    p.created_at, v.packaging_id
FROM video_processing p JOIN videos v ON v.id = p.id
ORDER BY p.id;

-- name: SaveUploadMetadata :exec
INSERT INTO video_upload_metadata (video_id, metadata) VALUES ($1, $2)
ON CONFLICT (video_id) DO NOTHING;

-- name: GetUploadMetadata :one
SELECT metadata FROM video_upload_metadata WHERE video_id = $1;

-- name: SaveUploadChunk :exec
INSERT INTO video_upload_chunks (video_id, start_bytes, length_bytes) VALUES ($1, $2, $3);

-- name: FindUploadChunk :one
SELECT start_bytes, length_bytes FROM video_upload_chunks
WHERE video_id = $1 AND start_bytes <= sqlc.arg(position)::bigint
ORDER BY start_bytes DESC LIMIT 1;

-- name: CreateFragmentUpload :exec
INSERT INTO video_fragment_uploads (video_id) VALUES ($1);

-- name: GetFragmentUpload :one
SELECT * FROM video_fragment_uploads WHERE video_id = $1;

-- name: SaveFragmentInitialization :exec
UPDATE video_fragment_uploads SET initialization = $2 WHERE video_id = $1;

-- name: SaveFragmentCheckpoint :exec
UPDATE video_fragment_uploads SET checkpoint = $2 WHERE video_id = $1;

-- name: DeleteFragmentUpload :exec
DELETE FROM video_fragment_uploads WHERE video_id = $1;

-- name: RecordFragmentReadiness :exec
UPDATE video_processing
SET playable_seconds = $2, duration_seconds = $3, updated_at = now()
WHERE id = $1;

-- name: CompleteFragmentUpload :one
-- Every byte is in, and a worker still makes the rest of the small rendition. Without a lease, ClaimVideo leaves the
-- video alone.
UPDATE videos SET state = 'packaging', received_bytes = size_bytes, updated_at = statement_timestamp()
WHERE id = $1 AND state = 'uploading' RETURNING *;

-- name: CreateFragmentFallback :exec
INSERT INTO video_fragment_fallbacks (video_id, progress, segments, available)
VALUES (sqlc.arg(video_id), sqlc.arg(progress), sqlc.arg(segments), sqlc.arg(segments));

-- name: RaiseFragmentFallback :exec
-- New segments also give a rendition that failed another chance.
UPDATE video_fragment_fallbacks SET available = $2, attempts = 0 WHERE video_id = $1;

-- name: GetFragmentFallback :one
SELECT progress FROM video_fragment_fallbacks WHERE video_id = $1;

-- name: ClaimFragmentFallback :one
-- Oldest upload first. After three failures, a complete upload is claimed once more to finish without the rendition.
WITH job AS (
    SELECT f.video_id FROM video_fragment_fallbacks f JOIN videos v ON v.id = f.video_id
    WHERE f.segments < f.available AND (f.lease_until IS NULL OR f.lease_until <= now())
      AND (f.attempts < 3 OR v.state = 'packaging')
    ORDER BY v.created_at, v.id
    LIMIT 1 FOR UPDATE OF f SKIP LOCKED
)
UPDATE video_fragment_fallbacks f
SET attempts = f.attempts + 1, lease_id = sqlc.arg(lease_id)::uuid, lease_until = now() + interval '3 minutes'
FROM job WHERE f.video_id = job.video_id
RETURNING f.*;

-- name: ExtendFragmentFallbackLease :execrows
UPDATE video_fragment_fallbacks SET lease_until = now() + make_interval(secs => sqlc.arg(lease_seconds)::double precision)
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid AND lease_until > now();

-- name: SaveFragmentFallback :execrows
UPDATE video_fragment_fallbacks
SET progress = sqlc.arg(progress), segments = sqlc.arg(segments), attempts = 0, lease_id = NULL, lease_until = NULL
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid;

-- name: ReleaseFragmentFallback :exec
-- An interrupted attempt does not count. The lease that stays after a failure keeps the next attempt away for a while.
UPDATE video_fragment_fallbacks
SET attempts = attempts - CASE WHEN sqlc.arg(interrupted)::boolean THEN 1 ELSE 0 END, lease_id = NULL,
    lease_until = CASE WHEN sqlc.arg(interrupted)::boolean THEN NULL ELSE now() + interval '1 minute' END
WHERE video_id = sqlc.arg(video_id) AND lease_id = sqlc.arg(lease_id)::uuid;

-- name: FinishFragmentUpload :execrows
UPDATE videos
SET state = 'ready', received_bytes = size_bytes, s3_prefix = sqlc.arg(prefix),
    package_bytes = sqlc.arg(package_bytes), duration_seconds = sqlc.arg(duration_seconds),
    video = sqlc.arg(video), audio = sqlc.arg(audio), subtitles = sqlc.arg(subtitles),
    crop = sqlc.arg(crop), crop_checked_at = sqlc.arg(crop_checked_at), updated_at = now()
WHERE id = sqlc.arg(id) AND state IN ('uploading', 'packaging');
