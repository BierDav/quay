-- name: GetFallbackMaster :one
SELECT master_playlist, published_at FROM video_fallbacks
WHERE video_id = $1 AND package_prefix = $2;

-- name: GetFallbackEntry :one
SELECT f.archive_file_id, f.published_at, e.byte_offset, e.size_bytes
FROM video_fallbacks f JOIN video_fallback_entries e USING (video_id)
WHERE f.video_id = $1 AND f.package_prefix = $2 AND e.name = $3;

-- name: InsertFallback :execrows
INSERT INTO video_fallbacks (video_id, package_prefix, archive_file_id, size_bytes, master_playlist)
SELECT id, s3_prefix, sqlc.arg(archive_file_id), sqlc.arg(size_bytes), sqlc.arg(master_playlist)
FROM videos
WHERE id = sqlc.arg(video_id) AND state = 'ready' AND s3_prefix = sqlc.arg(package_prefix)
ON CONFLICT (video_id) DO NOTHING;

-- name: InsertFallbackEntries :exec
-- The rendition changes what the video takes: FillVideoStorage adds it up anew.
WITH recount AS (UPDATE videos SET storage = NULL WHERE id = sqlc.arg(video_id)::uuid)
INSERT INTO video_fallback_entries (video_id, name, byte_offset, size_bytes)
SELECT sqlc.arg(video_id)::uuid, unnest(sqlc.arg(names)::text[]),
       unnest(sqlc.arg(offsets)::bigint[]), unnest(sqlc.arg(sizes)::bigint[]);

-- name: RemoveFallback :exec
WITH removed AS (
    DELETE FROM video_fallbacks WHERE video_id = $1 RETURNING archive_file_id
)
INSERT INTO archive_cleanup (archive_file_id)
SELECT archive_file_id FROM removed
ON CONFLICT (archive_file_id) DO NOTHING;

-- name: FindFallbackWarmRequest :one
-- The original must already be archived. Otherwise its archive worker could
-- include the separately archived rendition in the original pack as well.
SELECT f.video_id, f.package_prefix, f.archive_file_id
FROM video_fallbacks f JOIN videos v ON v.id = f.video_id
JOIN video_archives a ON a.video_id = f.video_id
WHERE v.state = 'ready' AND v.s3_prefix = f.package_prefix
  AND a.evicted_at IS NULL AND f.warmed_at IS NULL
  AND (f.warm_retry_at IS NULL OR f.warm_retry_at <= now())
ORDER BY a.last_played_at DESC NULLS LAST, f.published_at, f.video_id
LIMIT 1;

-- name: DeferFallbackWarm :execrows
UPDATE video_fallbacks SET warm_retry_at = now() + interval '1 minute'
WHERE video_id = $1 AND archive_file_id = $2 AND warmed_at IS NULL;

-- name: MarkFallbackWarmed :execrows
UPDATE video_fallbacks SET warmed_at = now(), warm_retry_at = NULL
WHERE video_id = $1 AND archive_file_id = $2;

-- name: ListFallbackWarmEntries :many
SELECT e.name, e.byte_offset, e.size_bytes, f.archive_file_id
FROM video_fallback_entries e JOIN video_fallbacks f USING (video_id)
JOIN video_archives a USING (video_id)
WHERE f.video_id = $1 AND f.archive_file_id = $2
  AND f.warmed_at IS NULL AND a.evicted_at IS NULL
ORDER BY e.name;

-- name: UpdateFallbackMaster :execrows
UPDATE video_fallbacks SET master_playlist = sqlc.arg(updated_master)
WHERE video_id = sqlc.arg(video_id) AND package_prefix = sqlc.arg(package_prefix)
  AND master_playlist = sqlc.arg(previous_master);
