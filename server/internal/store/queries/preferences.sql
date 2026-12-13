-- name: UpsertTitlePreference :one
INSERT INTO title_preferences (
    id, profile_id, title_id, watchlisted, watched, rating, updated_at
)
VALUES (
    $1, $2, $3, $4, $5, $6, now()
)
ON CONFLICT (profile_id, title_id) DO UPDATE
SET watchlisted = EXCLUDED.watchlisted,
    watched = EXCLUDED.watched,
    rating = EXCLUDED.rating,
    updated_at = now()
RETURNING *;

-- name: GetTitlePreference :one
SELECT id, profile_id, title_id, watchlisted, watched, rating, created_at, updated_at
FROM title_preferences
WHERE profile_id = $1 AND title_id = $2;

-- name: ListTitlePreferencesByProfile :many
SELECT id, profile_id, title_id, watchlisted, watched, rating, created_at, updated_at
FROM title_preferences
WHERE profile_id = $1
ORDER BY updated_at DESC, id DESC;
