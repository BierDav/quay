-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE profiles ADD COLUMN IF NOT EXISTS autoplay_next boolean NOT NULL DEFAULT true;

-- +goose Down
ALTER TABLE profiles DROP COLUMN IF EXISTS autoplay_next;
