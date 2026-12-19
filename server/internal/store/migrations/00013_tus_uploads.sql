-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Index durable byte ranges for variable-size tus requests. Existing aligned
-- chunks remain readable by their original keys.
CREATE TABLE IF NOT EXISTS video_upload_metadata (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    metadata text NOT NULL
);

CREATE TABLE IF NOT EXISTS video_upload_chunks (
    video_id uuid NOT NULL REFERENCES videos (id) ON DELETE CASCADE,
    start_bytes bigint NOT NULL CHECK (start_bytes >= 0),
    length_bytes bigint NOT NULL CHECK (length_bytes > 0),
    PRIMARY KEY (video_id, start_bytes)
);

-- +goose Down
DROP TABLE video_upload_chunks;
DROP TABLE video_upload_metadata;
