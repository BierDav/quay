-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE videos ADD COLUMN IF NOT EXISTS client_key text;
ALTER TABLE videos ADD COLUMN IF NOT EXISTS packaging_id uuid;
ALTER TABLE videos ADD COLUMN IF NOT EXISTS s3_prefix text;
ALTER TABLE videos ADD COLUMN IF NOT EXISTS package_bytes bigint NOT NULL DEFAULT 0;

-- +goose Down
ALTER TABLE videos DROP COLUMN IF EXISTS package_bytes;
ALTER TABLE videos DROP COLUMN IF EXISTS s3_prefix;
ALTER TABLE videos DROP COLUMN IF EXISTS packaging_id;
ALTER TABLE videos DROP COLUMN IF EXISTS client_key;
