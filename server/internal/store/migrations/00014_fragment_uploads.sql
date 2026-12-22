-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- The input initialization segment and the committed output manifest are
-- sufficient to retry a batch. Media fragments are never staged in S3.
CREATE TABLE IF NOT EXISTS video_fragment_uploads (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    initialization bytea,
    checkpoint bytea NOT NULL DEFAULT ''::bytea
);

-- +goose Down
DROP TABLE video_fragment_uploads;
