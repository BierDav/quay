-- name: GetAuthPrincipalByTokenHash :one
SELECT
    t.id AS token_id,
    t.last_used_at,
    t.kind,
    p.id AS profile_id,
    p.username,
    p.display_name,
    p.avatar_url,
    preview.blurhash AS avatar_blur_hash
FROM tokens t
JOIN profiles p ON p.id = t.profile_id
LEFT JOIN profile_image_placeholders preview ON preview.profile_id = p.id AND preview.path = p.avatar_url
WHERE t.hash = $1
  AND (t.expires_at IS NULL OR t.expires_at > now());

-- name: TouchTokenLastUsed :exec
UPDATE tokens
SET last_used_at = now(),
    expires_at = CASE WHEN kind = 'session' AND expires_at IS NOT NULL
                      THEN GREATEST(expires_at, now() + INTERVAL '60 days')
                      ELSE expires_at END
WHERE id = $1
  AND (expires_at IS NULL OR expires_at > now())
  AND (last_used_at IS NULL OR last_used_at < now() - INTERVAL '15 minutes');

-- name: CreateToken :one
INSERT INTO tokens (profile_id, kind, name, hash, expires_at)
VALUES ($1, $2, $3, $4, $5)
RETURNING id, profile_id, kind, name, created_at, last_used_at, expires_at;

-- name: RevokeSession :exec
DELETE FROM tokens WHERE id = $1 AND kind = 'session';

-- name: TokenStillValid :one
SELECT EXISTS (
    SELECT 1 FROM tokens WHERE id = $1 AND profile_id = $2
    AND (expires_at IS NULL OR expires_at > now())
);

-- name: ListProfileAPITokens :many
SELECT id, name, created_at, last_used_at, expires_at
FROM tokens
WHERE profile_id = $1 AND kind = 'api'
ORDER BY created_at DESC, id;

-- name: RevokeProfileAPIToken :execrows
DELETE FROM tokens WHERE id = $1 AND profile_id = $2 AND kind = 'api';
