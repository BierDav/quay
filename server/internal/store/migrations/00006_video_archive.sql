-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- A ready package copied to the archive (Google Drive) as one pack file. The
-- S3 copy is then a cache: evicted_at is set while only the archive has it.
CREATE TABLE IF NOT EXISTS video_archives (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    archive_file_id text NOT NULL,
    size_bytes bigint NOT NULL,
    archived_at timestamptz NOT NULL DEFAULT now(),
    evicted_at timestamptz,
    last_played_at timestamptz,
    restore_requested_at timestamptz,
    restore_started_at timestamptz
);

-- Where each package file lies in the pack.
CREATE TABLE IF NOT EXISTS video_archive_entries (
    video_id uuid NOT NULL REFERENCES video_archives (video_id) ON DELETE CASCADE,
    name text NOT NULL,
    byte_offset bigint NOT NULL,
    size_bytes bigint NOT NULL,
    PRIMARY KEY (video_id, name)
);

-- Pack files to delete from the archive.
CREATE TABLE IF NOT EXISTS archive_cleanup (
    archive_file_id text PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- +goose Down
DROP TABLE IF EXISTS archive_cleanup;
DROP TABLE IF EXISTS video_archive_entries;
DROP TABLE IF EXISTS video_archives;
