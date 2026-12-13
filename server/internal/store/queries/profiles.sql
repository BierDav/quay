-- name: GetProfileByID :one
SELECT id, oidc_subject, username, display_name, created_at, updated_at
FROM profiles
WHERE id = $1;

-- name: GetProfileBySubject :one
SELECT id, oidc_subject, username, display_name, created_at, updated_at
FROM profiles
WHERE oidc_subject = $1;

-- name: UpsertProfile :one
INSERT INTO profiles (oidc_subject, username, display_name)
VALUES ($1, $2, $3)
ON CONFLICT (oidc_subject) DO UPDATE
SET username = EXCLUDED.username,
    display_name = EXCLUDED.display_name,
    updated_at = now()
RETURNING id, oidc_subject, username, display_name, created_at, updated_at;
