-- name: ListSkipSlots :many
SELECT v.id, t.imdb_id, coalesce(s.number, 0)::integer AS season, coalesce(e.number, 0)::integer AS episode,
       v.duration_seconds, (v.episode_id IS NOT NULL)::boolean AS is_episode, ARRAY(
           SELECT m.kind FROM markers m WHERE m.video_id = v.id AND m.source = 'skipdb'
       )::text[] AS community_kinds
FROM videos v
JOIN titles t ON t.id = v.title_id
LEFT JOIN episodes e ON e.id = v.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE v.state = 'ready' AND v.duration_seconds > 0 AND t.imdb_id IS NOT NULL
ORDER BY v.id;

-- name: GetManualSkip :one
-- A marker set by hand, with what names its video at SkipDB.
SELECT t.imdb_id, coalesce(s.number, 0)::integer AS season, coalesce(e.number, 0)::integer AS episode,
       v.duration_seconds, (v.episode_id IS NOT NULL)::boolean AS is_episode, m.start_seconds, m.end_seconds
FROM markers m
JOIN videos v ON v.id = m.video_id
JOIN titles t ON t.id = v.title_id
LEFT JOIN episodes e ON e.id = v.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE m.video_id = $1 AND m.kind = $2 AND m.source = 'manual' AND v.state = 'ready';

-- name: UpsertCommunityMarker :exec
INSERT INTO markers (video_id, kind, start_seconds, end_seconds, source)
VALUES ($1, $2, $3, $4, 'skipdb')
ON CONFLICT (video_id, kind) DO UPDATE
SET start_seconds = EXCLUDED.start_seconds, end_seconds = EXCLUDED.end_seconds, updated_at = now()
WHERE markers.source = 'skipdb'
  AND (markers.start_seconds, markers.end_seconds) IS DISTINCT FROM (EXCLUDED.start_seconds, EXCLUDED.end_seconds);

-- name: UpsertManualMarker :exec
INSERT INTO markers (video_id, kind, start_seconds, end_seconds, source)
VALUES ($1, $2, $3, $4, 'manual')
ON CONFLICT (video_id, kind) DO UPDATE
SET start_seconds = EXCLUDED.start_seconds, end_seconds = EXCLUDED.end_seconds, source = 'manual', updated_at = now();

-- name: RemoveMarkerBySource :exec
DELETE FROM markers WHERE video_id = $1 AND kind = $2 AND source = $3;
