-- name: HotMediaBytes :one
-- packages counts cached and restoring packages, which are archived. total
-- adds those not archived yet and room for the packages of unfinished uploads
-- and conversions. Fragmented uploads stage at most 128 MiB of the source.
SELECT COALESCE(sum(CASE WHEN v.state = 'ready' AND a.video_id IS NOT NULL AND (a.evicted_at IS NULL OR a.restore_started_at IS NOT NULL)
                         THEN v.package_bytes + COALESCE(f.size_bytes, 0) ELSE 0 END), 0)::bigint AS packages,
       COALESCE(sum(CASE WHEN v.state = 'ready' AND (a.evicted_at IS NULL OR a.restore_started_at IS NOT NULL)
                         THEN v.package_bytes + COALESCE(f.size_bytes, 0)
                         WHEN v.state IN ('uploading','queued','packaging') THEN
                              v.size_bytes + CASE WHEN fu.video_id IS NULL THEN v.size_bytes
                                                  ELSE LEAST(v.size_bytes, 134217728) END
                         ELSE 0 END
                    + COALESCE(c.reserved_bytes, 0)), 0)::bigint AS total
FROM videos v LEFT JOIN video_archives a ON a.video_id = v.id
LEFT JOIN video_fragment_uploads fu ON fu.video_id = v.id
LEFT JOIN video_conversions c ON c.video_id = v.id
LEFT JOIN video_fallbacks f ON f.video_id = v.id AND f.package_prefix = v.s3_prefix;

-- name: FindUnarchivedVideo :one
SELECT v.* FROM videos v
WHERE v.state = 'ready' AND v.s3_prefix IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM video_archives a WHERE a.video_id = v.id)
  AND NOT (v.id = ANY(COALESCE(sqlc.arg(skip)::uuid[], '{}')))
ORDER BY v.updated_at
LIMIT 1;

-- name: InsertVideoArchive :execrows
INSERT INTO video_archives (video_id, archive_file_id, size_bytes)
VALUES ($1, $2, $3)
ON CONFLICT (video_id) DO NOTHING;

-- name: InsertArchiveEntries :exec
INSERT INTO video_archive_entries (video_id, name, byte_offset, size_bytes)
SELECT sqlc.arg(video_id)::uuid, unnest(sqlc.arg(names)::text[]),
       unnest(sqlc.arg(offsets)::bigint[]), unnest(sqlc.arg(sizes)::bigint[]);

-- name: FindEvictionCandidate :one
-- The archived package played longest ago, other than the one being restored
-- and those played (or archived) since played_before. One larger than the
-- cache goes first: it would not fit even after all others had gone.
SELECT v.id, v.s3_prefix, (v.package_bytes + COALESCE(f.size_bytes, 0))::bigint AS package_bytes, a.archive_file_id FROM video_archives a
JOIN videos v ON v.id = a.video_id
LEFT JOIN video_fallbacks f ON f.video_id = v.id AND f.package_prefix = v.s3_prefix
WHERE v.state = 'ready' AND a.evicted_at IS NULL AND v.id <> sqlc.arg(keep)::uuid
  AND COALESCE(a.last_played_at, a.archived_at) < sqlc.arg(played_before)::timestamptz
ORDER BY (v.package_bytes + COALESCE(f.size_bytes, 0) > sqlc.arg(cache_limit)::bigint) DESC,
         COALESCE(a.last_played_at, a.archived_at), v.id
LIMIT 1;

-- name: MarkVideoEvicted :execrows
-- Evicts the package FindEvictionCandidate chose, unless it was evicted or
-- replaced since.
UPDATE video_archives a SET evicted_at = now()
WHERE a.video_id = sqlc.arg(video_id) AND a.archive_file_id = sqlc.arg(archive_file_id) AND a.evicted_at IS NULL
  AND EXISTS (SELECT 1 FROM videos v WHERE v.id = a.video_id AND v.state = 'ready'
                AND v.s3_prefix IS NOT DISTINCT FROM sqlc.narg(s3_prefix)::text);

-- name: ResetFallbackWarm :exec
UPDATE video_fallbacks SET warmed_at = NULL, warm_retry_at = NULL WHERE video_id = $1;

-- name: FindRestoreRequest :one
SELECT a.video_id, a.archive_file_id, a.restore_requested_at, a.restore_started_at, v.s3_prefix,
       (v.package_bytes + COALESCE(f.size_bytes, 0))::bigint AS package_bytes
FROM video_archives a JOIN videos v ON v.id = a.video_id
LEFT JOIN video_fallbacks f ON f.video_id = v.id AND f.package_prefix = v.s3_prefix
WHERE a.evicted_at IS NOT NULL AND a.restore_requested_at IS NOT NULL AND v.state = 'ready'
  -- Restore into a prefix only once its eviction's cleanup has removed it.
  AND NOT EXISTS (SELECT 1 FROM media_cleanup c WHERE c.object_key = v.s3_prefix)
ORDER BY a.restore_requested_at DESC
LIMIT 1;

-- name: ListArchiveEntries :many
SELECT e.name, e.byte_offset, e.size_bytes, a.archive_file_id
FROM video_archive_entries e JOIN video_archives a USING (video_id)
WHERE e.video_id = sqlc.arg(video_id) AND a.archive_file_id = sqlc.arg(archive_file_id)
UNION ALL
SELECT e.name, e.byte_offset, e.size_bytes, f.archive_file_id
FROM video_fallback_entries e JOIN video_fallbacks f USING (video_id)
JOIN video_archives a USING (video_id)
WHERE e.video_id = sqlc.arg(video_id) AND a.archive_file_id = sqlc.arg(archive_file_id)
  AND f.package_prefix = sqlc.arg(package_prefix)
ORDER BY name;

-- name: MarkRestoreStarted :exec
UPDATE video_archives SET restore_started_at = now() WHERE video_id = $1;

-- name: MarkVideoRestored :execrows
UPDATE video_archives SET evicted_at = NULL, restore_requested_at = NULL, restore_started_at = NULL
WHERE video_id = $1;

-- name: ClearRestoreRequest :exec
UPDATE video_archives SET restore_requested_at = NULL, restore_started_at = NULL
WHERE video_id = $1 AND restore_requested_at = sqlc.arg(requested_at)::timestamptz;

-- name: MarkVideoPlayed :exec
-- Playing keeps a cached package; an evicted one is restored.
UPDATE video_archives
SET last_played_at = now(),
    restore_requested_at = CASE WHEN evicted_at IS NULL THEN restore_requested_at ELSE now() END
WHERE video_id = $1;

-- name: PrefetchVideo :exec
-- Restores the next episode too, after the one being played.
UPDATE video_archives
SET last_played_at = now(), restore_requested_at = now() - interval '1 second'
WHERE video_id = $1 AND evicted_at IS NOT NULL AND restore_requested_at IS NULL;

-- name: GetStreamArchive :one
SELECT archive_file_id, evicted_at, archived_at, restore_started_at FROM video_archives WHERE video_id = $1;

-- name: GetArchiveEntry :one
SELECT byte_offset, size_bytes FROM video_archive_entries WHERE video_id = $1 AND name = $2;

-- name: ScheduleArchiveCleanup :exec
INSERT INTO archive_cleanup (archive_file_id)
SELECT archive_file_id FROM video_archives WHERE video_id = $1
ON CONFLICT (archive_file_id) DO NOTHING;

-- name: DeleteVideoArchive :exec
-- Forgets a video's archived pack (cleanup is scheduled first), so its current package is archived anew.
DELETE FROM video_archives WHERE video_id = $1;

-- name: ScheduleArchiveFileCleanup :exec
INSERT INTO archive_cleanup (archive_file_id) VALUES ($1)
ON CONFLICT (archive_file_id) DO NOTHING;

-- name: ListArchiveCleanup :many
SELECT * FROM archive_cleanup ORDER BY created_at, archive_file_id LIMIT 20;

-- name: RemoveArchiveCleanup :exec
DELETE FROM archive_cleanup WHERE archive_file_id = $1;

-- name: EvictableMediaBytes :one
-- What FindEvictionCandidate could free with the same arguments.
SELECT COALESCE(sum(v.package_bytes + COALESCE(f.size_bytes, 0)), 0)::bigint FROM video_archives a
JOIN videos v ON v.id = a.video_id
LEFT JOIN video_fallbacks f ON f.video_id = v.id AND f.package_prefix = v.s3_prefix
WHERE v.state = 'ready' AND a.evicted_at IS NULL AND v.id <> sqlc.arg(keep)::uuid
  AND COALESCE(a.last_played_at, a.archived_at) < sqlc.arg(played_before)::timestamptz;

-- name: FillVideoStorage :execrows
-- Adds up the parts of a few archived packages that were not yet. The names
-- are those packaging gives its files; fragmented uploads put a prefix before.
UPDATE videos v SET storage = parts.storage
FROM (
    SELECT c.id, c.s3_prefix, jsonb_build_object(
        'video', COALESCE(sum(f.size_bytes) FILTER (WHERE f.kind = 'video'), 0),
        'small', COALESCE(sum(f.size_bytes) FILTER (WHERE f.kind = 'small'), 0),
        'stereo', COALESCE(sum(f.size_bytes) FILTER (WHERE f.kind = 'stereo'), 0),
        'surround', COALESCE(sum(f.size_bytes) FILTER (WHERE f.kind = 'surround'), 0),
        'subtitles', COALESCE(sum(f.size_bytes) FILTER (WHERE f.kind = 'subtitles'), 0)
    ) AS storage
    FROM (
        SELECT w.id, w.s3_prefix FROM videos w JOIN video_archives a ON a.video_id = w.id
        WHERE w.state = 'ready' AND w.storage IS NULL ORDER BY w.updated_at DESC, w.id LIMIT 20
    ) c
    CROSS JOIN LATERAL (
        SELECT e.size_bytes, CASE
            WHEN e.name ~ '(^|-)subtitles-[0-9]' THEN 'subtitles'
            WHEN e.name ~ '(^|-)fallback[-.]' THEN 'small'
            WHEN e.name ~ '(^|-)e?ac3-[0-9]' THEN 'surround'
            WHEN e.name ~ '(^|-)audio-[0-9]' THEN 'stereo'
            ELSE 'video' END AS kind
        FROM (
            SELECT ae.name, ae.size_bytes FROM video_archive_entries ae WHERE ae.video_id = c.id
            UNION ALL
            SELECT fe.name, fe.size_bytes FROM video_fallback_entries fe WHERE fe.video_id = c.id
        ) e
    ) f
    GROUP BY c.id, c.s3_prefix
) parts
-- A package swapped in meanwhile has another prefix.
WHERE v.id = parts.id AND v.s3_prefix = parts.s3_prefix AND v.storage IS NULL;
