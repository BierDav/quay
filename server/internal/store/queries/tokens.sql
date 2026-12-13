-- name: GetAuthPrincipalByTokenHash :one
SELECT
    t.id AS token_id,
    t.last_used_at,
    p.id AS profile_id,
    p.username,
    p.display_name
FROM tokens t
JOIN profiles p ON p.id = t.profile_id
WHERE t.hash = $1
  AND (t.expires_at IS NULL OR t.expires_at > now());

-- name: TouchTokenLastUsed :exec
UPDATE tokens
SET last_used_at = now()
WHERE id = $1
  AND (last_used_at IS NULL OR last_used_at < now() - INTERVAL '15 minutes');

-- name: CreateToken :one
INSERT INTO tokens (profile_id, kind, name, hash, expires_at)
VALUES ($1, $2, $3, $4, $5)
RETURNING id, profile_id, kind, name, created_at, last_used_at, expires_at;
