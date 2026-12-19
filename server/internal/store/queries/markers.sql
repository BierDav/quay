-- name: ListIntroSlots :many
SELECT v.id, t.imdb_id, coalesce(s.number, 0)::integer AS season, coalesce(e.number, 0)::integer AS episode,
       v.duration_seconds, (v.episode_id IS NOT NULL)::boolean AS is_episode, EXISTS (
           SELECT 1 FROM markers m WHERE m.video_id = v.id AND m.kind = 'intro' AND m.source = 'skipdb'
       ) AS has_community_intro, EXISTS (
           SELECT 1 FROM markers m WHERE m.video_id = v.id AND m.kind = 'outro' AND m.source = 'skipdb'
       ) AS has_community_outro
FROM videos v
JOIN titles t ON t.id = v.title_id
LEFT JOIN episodes e ON e.id = v.episode_id
LEFT JOIN seasons s ON s.id = e.season_id
WHERE v.state = 'ready' AND v.duration_seconds > 0 AND t.imdb_id IS NOT NULL
ORDER BY v.id;

-- name: UpsertCommunityIntro :exec
INSERT INTO markers (video_id, kind, start_seconds, end_seconds, source)
VALUES ($1, 'intro', $2, $3, 'skipdb')
ON CONFLICT (video_id, kind) DO UPDATE
SET start_seconds = EXCLUDED.start_seconds, end_seconds = EXCLUDED.end_seconds, updated_at = now()
WHERE markers.source = 'skipdb'
  AND (markers.start_seconds, markers.end_seconds) IS DISTINCT FROM (EXCLUDED.start_seconds, EXCLUDED.end_seconds);

-- name: UpsertCommunityOutro :exec
INSERT INTO markers (video_id, kind, start_seconds, end_seconds, source)
VALUES ($1, 'outro', $2, $3, 'skipdb')
ON CONFLICT (video_id, kind) DO UPDATE
SET start_seconds = EXCLUDED.start_seconds, end_seconds = EXCLUDED.end_seconds, updated_at = now()
WHERE markers.source = 'skipdb'
  AND (markers.start_seconds, markers.end_seconds) IS DISTINCT FROM (EXCLUDED.start_seconds, EXCLUDED.end_seconds);

-- name: UpsertManualIntro :exec
INSERT INTO markers (video_id, kind, start_seconds, end_seconds, source)
VALUES ($1, 'intro', $2, $3, 'manual')
ON CONFLICT (video_id, kind) DO UPDATE
SET start_seconds = EXCLUDED.start_seconds, end_seconds = EXCLUDED.end_seconds, source = 'manual', updated_at = now();

-- name: RemoveIntroBySource :exec
DELETE FROM markers WHERE video_id = $1 AND kind = 'intro' AND source = $2;

-- name: RemoveCommunityOutro :exec
DELETE FROM markers WHERE video_id = $1 AND kind = 'outro' AND source = 'skipdb';
