-- name: DeleteExpiredPairings :exec
DELETE FROM pairings WHERE expires_at <= now();

-- name: DeleteStalePairingMisses :exec
DELETE FROM pairing_misses WHERE window_started_at <= now() - INTERVAL '10 minutes';

-- name: CountOpenPairings :one
SELECT count(*) FROM pairings WHERE expires_at > now();

-- name: CreatePairing :one
INSERT INTO pairings (device_code_hash, user_code, device_name, expires_at)
VALUES ($1, $2, $3, $4)
ON CONFLICT (user_code) DO NOTHING
RETURNING id, expires_at;

-- name: GetOpenPairing :one
SELECT user_code, device_name, expires_at
FROM pairings
WHERE user_code = $1 AND expires_at > now() AND confirmed_at IS NULL AND denied_at IS NULL;

-- name: ApprovePairing :execrows
UPDATE pairings
SET profile_id = $2, confirmed_at = now(), expires_at = GREATEST(expires_at, now() + INTERVAL '1 minute')
WHERE user_code = $1 AND expires_at > now() AND confirmed_at IS NULL AND denied_at IS NULL;

-- name: DenyPairing :execrows
UPDATE pairings
SET denied_at = now()
WHERE user_code = $1 AND expires_at > now() AND confirmed_at IS NULL AND denied_at IS NULL;

-- name: ConsumeApprovedPairing :one
DELETE FROM pairings
WHERE device_code_hash = $1 AND confirmed_at IS NOT NULL AND profile_id IS NOT NULL AND expires_at > now()
RETURNING profile_id, device_name;

-- name: ConsumeDeniedPairing :execrows
DELETE FROM pairings
WHERE device_code_hash = $1 AND denied_at IS NOT NULL;

-- name: PairingPending :one
SELECT EXISTS (
    SELECT 1 FROM pairings
    WHERE device_code_hash = $1 AND expires_at > now() AND confirmed_at IS NULL AND denied_at IS NULL
);

-- name: PairingMisses :one
SELECT COALESCE((
    SELECT misses FROM pairing_misses
    WHERE profile_id = $1 AND window_started_at > now() - INTERVAL '10 minutes'
), 0)::integer AS misses;

-- name: RecordPairingMiss :exec
INSERT INTO pairing_misses (profile_id, window_started_at, misses)
VALUES ($1, now(), 1)
ON CONFLICT (profile_id) DO UPDATE SET
    misses = CASE WHEN pairing_misses.window_started_at <= now() - INTERVAL '10 minutes'
                  THEN 1 ELSE pairing_misses.misses + 1 END,
    window_started_at = CASE WHEN pairing_misses.window_started_at <= now() - INTERVAL '10 minutes'
                             THEN now() ELSE pairing_misses.window_started_at END;
