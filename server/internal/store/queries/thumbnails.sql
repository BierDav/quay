-- name: FindThumbnailJob :one
-- The ready video to make thumbnails for next: one whose package is in S3
-- before an evicted one, which has to be read from the archive, and the one
-- played or added last first.
SELECT sqlc.embed(v) FROM videos v
LEFT JOIN video_thumbnails t ON t.video_id = v.id AND t.package_prefix = v.s3_prefix
LEFT JOIN video_archives a ON a.video_id = v.id
WHERE v.state = 'ready' AND v.s3_prefix <> '' AND t.published_at IS NULL
  AND (t.retry_at IS NULL OR t.retry_at <= now())
ORDER BY (a.evicted_at IS NOT NULL), COALESCE(a.last_played_at, v.created_at) DESC, v.id
LIMIT 1;

-- name: PublishThumbnails :exec
INSERT INTO video_thumbnails (video_id, package_prefix, published_at)
VALUES ($1, $2, now())
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, published_at = now(), retry_at = NULL;

-- name: DeferThumbnails :exec
-- Puts a video whose thumbnails could not be made aside for a day, unless it
-- was deleted meanwhile.
INSERT INTO video_thumbnails (video_id, package_prefix, retry_at)
SELECT id, sqlc.arg(package_prefix), now() + interval '1 day' FROM videos WHERE id = sqlc.arg(video_id)
ON CONFLICT (video_id) DO UPDATE
SET package_prefix = EXCLUDED.package_prefix, published_at = NULL, retry_at = EXCLUDED.retry_at;
