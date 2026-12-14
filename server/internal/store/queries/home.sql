-- name: ListProfileTitleSignals :many
-- Every library title with what one profile did with it: the inputs for personalized home rows.
-- last_watched_at is the Unix epoch for titles the profile never played.
SELECT
    t.id,
    t.kind,
    t.tmdb_id,
    t.name,
    t.original_title,
    t.genres,
    t.added_at,
    COALESCE(tp.watchlisted, FALSE)::boolean AS watchlisted,
    COALESCE(tp.watched, FALSE)::boolean AS marked_watched,
    tp.rating,
    COALESCE(pr.last_watched_at, 'epoch'::timestamptz)::timestamptz AS last_watched_at,
    COALESCE(pr.finished, FALSE)::boolean AS finished
FROM titles t
LEFT JOIN title_preferences tp ON tp.title_id = t.id AND tp.profile_id = $1
LEFT JOIN LATERAL (
    SELECT
        MAX(p.updated_at) AS last_watched_at,
        BOOL_AND(p.watched) AND t.kind = 'movie' AS finished
    FROM progress p
    WHERE p.profile_id = $1 AND p.title_id = t.id
) pr ON TRUE
ORDER BY pr.last_watched_at DESC NULLS LAST, t.added_at DESC
LIMIT 500;

-- name: ListHeroCandidates :many
-- Library titles that can play right now, each with the video a home preview should show: the film itself, or
-- the first available episode of a show.
SELECT
    t.id,
    t.kind,
    t.tmdb_id,
    t.name,
    t.original_title,
    t.overview,
    t.tagline,
    t.genres,
    t.year,
    t.poster,
    t.backdrop,
    t.logo,
    t.added_at,
    pv.video_id,
    pv.duration_seconds
FROM titles t
JOIN LATERAL (
    SELECT v.id AS video_id, v.duration_seconds
    FROM videos v
    LEFT JOIN episodes e ON e.id = v.episode_id
    LEFT JOIN seasons s ON s.id = e.season_id
    WHERE v.title_id = t.id AND v.state = 'ready'
    ORDER BY s.number NULLS FIRST, e.number NULLS FIRST
    LIMIT 1
) pv ON TRUE
WHERE t.backdrop IS NOT NULL
ORDER BY t.added_at DESC
LIMIT 40;
