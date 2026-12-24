-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- The small rendition of a fragmented upload that a worker makes from the
-- stored segments of the full picture, while more of them arrive. An upload
-- has no row until its first batches are published, nor one that a server
-- from before this migration began, until its next batch.
CREATE TABLE IF NOT EXISTS video_fragment_fallbacks (
    video_id uuid PRIMARY KEY REFERENCES video_fragment_uploads (video_id) ON DELETE CASCADE,
    -- What is stored of it: its playlist and size, as JSON.
    progress bytea NOT NULL,
    -- How many segments of the full picture it covers, and how many there are.
    segments integer NOT NULL,
    available integer NOT NULL,
    attempts integer NOT NULL DEFAULT 0,
    lease_id uuid,
    lease_until timestamptz
);

-- +goose Down
DROP TABLE IF EXISTS video_fragment_fallbacks;
