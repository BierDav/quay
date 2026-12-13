-- name: DeleteExpiredOIDCStates :exec
DELETE FROM oidc_states WHERE expires_at <= now();

-- name: CreateOIDCState :exec
INSERT INTO oidc_states (state, nonce, code_challenge, redirect_uri, expires_at, auth_code_hash, profile_id)
VALUES ($1, $2, $3, $4, $5, $6, $7);

-- name: ConsumeOIDCState :one
DELETE FROM oidc_states
WHERE state = $1 AND auth_code_hash IS NULL AND expires_at > now()
RETURNING nonce, code_challenge, redirect_uri;

-- name: ConsumeLoginCode :one
DELETE FROM oidc_states
WHERE auth_code_hash = $1 AND code_challenge = $2 AND expires_at > now()
RETURNING profile_id;
