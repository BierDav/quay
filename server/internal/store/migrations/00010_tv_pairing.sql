-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Signing in a TV from another device. The TV starts a pairing and shows its
-- user_code; a signed-in phone or browser approves (profile_id, confirmed_at)
-- or denies (denied_at) it; the TV polls with its secret poll token, whose
-- SHA-256 is device_code_hash, and collects a session once. device_name is
-- what the TV calls itself, shown when approving; client_ip the address that
-- started it, which may have only a few open. Rows expire after minutes.
ALTER TABLE pairings ADD COLUMN IF NOT EXISTS device_name text;
ALTER TABLE pairings ADD COLUMN IF NOT EXISTS denied_at timestamptz;
ALTER TABLE pairings ADD COLUMN IF NOT EXISTS client_ip text;

-- Codes that a profile looked up but that did not exist, counted per window,
-- so a signed-in account cannot try codes until it hits someone's TV.
CREATE TABLE IF NOT EXISTS pairing_misses (
    profile_id uuid PRIMARY KEY REFERENCES profiles (id) ON DELETE CASCADE,
    window_started_at timestamptz NOT NULL DEFAULT now(),
    misses integer NOT NULL DEFAULT 0
);

-- +goose Down
DROP TABLE IF EXISTS pairing_misses;
ALTER TABLE pairings DROP COLUMN IF EXISTS client_ip;
ALTER TABLE pairings DROP COLUMN IF EXISTS denied_at;
ALTER TABLE pairings DROP COLUMN IF EXISTS device_name;
