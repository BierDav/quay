-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- What the converted package takes in S3 until it replaces the old one, from
-- just before it is stored there.
ALTER TABLE video_conversions ADD COLUMN IF NOT EXISTS reserved_bytes bigint NOT NULL DEFAULT 0;

-- +goose Down
ALTER TABLE video_conversions DROP COLUMN IF EXISTS reserved_bytes;
