-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- The master playlist a ready video plays with, corrected from the files of
-- its package: master_playlist once that is done, else retry_at after a
-- failure. Until then the video plays with the one of its package. It belongs
-- to one package (package_prefix), as a package made again has other files.
CREATE TABLE IF NOT EXISTS video_masters (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    package_prefix text NOT NULL,
    master_playlist bytea,
    retry_at timestamptz
);

-- +goose Down
DROP TABLE IF EXISTS video_masters;
