-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- The seek bar's thumbnails of a ready video, made from its package after it
-- is ready: published_at once they are stored, else retry_at after a failure.
-- They belong to one package (package_prefix), since a package made again can
-- show another picture.
CREATE TABLE IF NOT EXISTS video_thumbnails (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    package_prefix text NOT NULL,
    published_at timestamptz,
    retry_at timestamptz
);

-- +goose Down
DROP TABLE IF EXISTS video_thumbnails;
