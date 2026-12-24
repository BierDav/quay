-- name: GetMaster :one
SELECT master_playlist FROM video_masters
WHERE video_id = $1 AND package_prefix = $2 AND master_playlist IS NOT NULL;

-- name: FindMasterJob :one
-- The ready video whose master playlist to check next, the one played or added
-- last first. One without an average bandwidth was checked by a server that
-- did not state it, as one may still do during a rollout.
SELECT sqlc.embed(v), m.master_playlist FROM videos v
LEFT JOIN video_masters m ON m.video_id = v.id AND m.package_prefix = v.s3_prefix
LEFT JOIN video_archives a ON a.video_id = v.id
WHERE v.state = 'ready' AND v.s3_prefix <> ''
  AND (m.master_playlist IS NULL OR position('AVERAGE-BANDWIDTH='::bytea IN m.master_playlist) = 0)
  AND (m.retry_at IS NULL OR m.retry_at <= now())
ORDER BY m.retry_at NULLS FIRST, COALESCE(a.last_played_at, v.created_at) DESC, v.id
LIMIT 1;

-- name: PublishMaster :exec
-- Leaves out a package that was replaced meanwhile. Only a rendition added to
-- the package (replace) may change another playlist than the previous one the
-- check found. One that still states no average is never checked again.
INSERT INTO video_masters (video_id, package_prefix, master_playlist, retry_at)
SELECT id, sqlc.arg(package_prefix), sqlc.arg(master_playlist)::bytea,
       CASE WHEN position('AVERAGE-BANDWIDTH='::bytea IN sqlc.arg(master_playlist)::bytea) = 0 THEN 'infinity'::timestamptz END
FROM videos
WHERE id = sqlc.arg(video_id) AND s3_prefix = sqlc.arg(package_prefix)
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, master_playlist = EXCLUDED.master_playlist, retry_at = EXCLUDED.retry_at
WHERE sqlc.arg(replace)::boolean OR video_masters.master_playlist IS NOT DISTINCT FROM sqlc.narg(previous)::bytea
   OR video_masters.package_prefix <> EXCLUDED.package_prefix;

-- name: DeferMaster :exec
-- Puts a video whose files could not be read aside for an hour. It keeps the
-- playlist it plays with.
INSERT INTO video_masters (video_id, package_prefix, retry_at)
SELECT id, sqlc.arg(package_prefix), now() + interval '1 hour' FROM videos
WHERE id = sqlc.arg(video_id) AND s3_prefix = sqlc.arg(package_prefix)
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, retry_at = EXCLUDED.retry_at,
    master_playlist = CASE WHEN video_masters.package_prefix = EXCLUDED.package_prefix THEN video_masters.master_playlist END;
