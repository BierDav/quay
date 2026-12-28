-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE profiles ADD COLUMN IF NOT EXISTS share_usage boolean NOT NULL DEFAULT true;

-- +goose Down
ALTER TABLE profiles DROP COLUMN IF EXISTS share_usage;
