-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- A rendition added after packaging has its own archive object. Keep the
-- revised master and its index in the same transaction so playback only
-- sees the rendition once its complete archive exists.
CREATE TABLE IF NOT EXISTS video_fallbacks (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    package_prefix text NOT NULL,
    archive_file_id text NOT NULL,
    size_bytes bigint NOT NULL CHECK (size_bytes > 0),
    master_playlist bytea NOT NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    warmed_at timestamptz,
    warm_retry_at timestamptz
);

CREATE TABLE IF NOT EXISTS video_fallback_entries (
    video_id uuid NOT NULL REFERENCES video_fallbacks (video_id) ON DELETE CASCADE,
    name text NOT NULL,
    byte_offset bigint NOT NULL CHECK (byte_offset >= 0),
    size_bytes bigint NOT NULL CHECK (size_bytes > 0),
    PRIMARY KEY (video_id, name)
);

-- +goose Down
DROP TABLE IF EXISTS video_fallback_entries;
DROP TABLE IF EXISTS video_fallbacks;
