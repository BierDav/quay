-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE profiles ADD COLUMN IF NOT EXISTS skip_tools boolean NOT NULL DEFAULT false;

-- +goose Down
ALTER TABLE profiles DROP COLUMN IF EXISTS skip_tools;
