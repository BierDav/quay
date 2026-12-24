-- name: GetMaster :one
SELECT master_playlist FROM video_masters
WHERE video_id = $1 AND package_prefix = $2 AND master_playlist IS NOT NULL;

-- name: FindMasterJob :one
-- The ready video whose master playlist to check next, the one played or added
-- last first.
SELECT sqlc.embed(v) FROM videos v
LEFT JOIN video_masters m ON m.video_id = v.id AND m.package_prefix = v.s3_prefix
LEFT JOIN video_archives a ON a.video_id = v.id
WHERE v.state = 'ready' AND v.s3_prefix <> '' AND m.master_playlist IS NULL
  AND (m.retry_at IS NULL OR m.retry_at <= now())
ORDER BY m.retry_at NULLS FIRST, COALESCE(a.last_played_at, v.created_at) DESC, v.id
LIMIT 1;

-- name: PublishMaster :exec
-- Leaves out a package that was replaced meanwhile. Only a rendition added to
-- the package (replace) may change a playlist that is published already.
INSERT INTO video_masters (video_id, package_prefix, master_playlist)
SELECT id, sqlc.arg(package_prefix), sqlc.arg(master_playlist)::bytea FROM videos
WHERE id = sqlc.arg(video_id) AND s3_prefix = sqlc.arg(package_prefix)
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, master_playlist = EXCLUDED.master_playlist, retry_at = NULL
WHERE sqlc.arg(replace)::boolean OR video_masters.master_playlist IS NULL
   OR video_masters.package_prefix <> EXCLUDED.package_prefix;

-- name: DeferMaster :exec
-- Puts a video whose files could not be read aside for an hour.
INSERT INTO video_masters (video_id, package_prefix, retry_at)
SELECT id, sqlc.arg(package_prefix), now() + interval '1 hour' FROM videos
WHERE id = sqlc.arg(video_id) AND s3_prefix = sqlc.arg(package_prefix)
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, master_playlist = NULL, retry_at = EXCLUDED.retry_at
WHERE video_masters.master_playlist IS NULL OR video_masters.package_prefix <> EXCLUDED.package_prefix;
