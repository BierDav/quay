-- name: GetProfileByID :one
SELECT id, oidc_subject, username, display_name, created_at, updated_at, avatar_url, autoplay_next, skip_tools, share_usage
FROM profiles
WHERE id = $1;

-- name: GetProfileBySubject :one
SELECT id, oidc_subject, username, display_name, created_at, updated_at, avatar_url, autoplay_next, skip_tools, share_usage
FROM profiles
WHERE oidc_subject = $1;

-- name: UpsertProfile :one
INSERT INTO profiles (oidc_subject, username, display_name, avatar_url)
VALUES ($1, $2, $3, $4)
ON CONFLICT (oidc_subject) DO UPDATE
SET username = EXCLUDED.username,
    display_name = EXCLUDED.display_name,
    avatar_url = EXCLUDED.avatar_url,
    updated_at = now()
RETURNING id, oidc_subject, username, display_name, created_at, updated_at, avatar_url, autoplay_next, skip_tools, share_usage;

-- name: SetProfileSettings :exec
UPDATE profiles
SET autoplay_next = coalesce(sqlc.narg(autoplay_next), autoplay_next),
    skip_tools = coalesce(sqlc.narg(skip_tools), skip_tools),
    share_usage = coalesce(sqlc.narg(share_usage), share_usage),
    updated_at = now()
WHERE id = sqlc.arg(id);
