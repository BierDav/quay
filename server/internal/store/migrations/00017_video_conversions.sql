-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Uploads that became ready and still wait for `quay worker` with
-- QUAY_WORKER_ROLE=convert to store them as HEVC with a 720p HEVC rendition.
-- The row goes once the video is converted. Videos that were ready before
-- this migration have none and stay as they are.
CREATE TABLE IF NOT EXISTS video_conversions (
    video_id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    attempts integer NOT NULL DEFAULT 0,
    lease_id uuid,
    lease_until timestamptz,
    error text,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- Packaged and fragmented uploads finish through different statements; both
-- change the state to ready. Swapping a package leaves the state alone, so a
-- converted video is not queued again.
-- +goose StatementBegin
CREATE OR REPLACE FUNCTION queue_video_conversion() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO video_conversions (video_id) VALUES (NEW.id) ON CONFLICT (video_id) DO NOTHING;
    RETURN NULL;
END;
$$;
-- +goose StatementEnd

DROP TRIGGER IF EXISTS queue_video_conversion ON videos;
CREATE TRIGGER queue_video_conversion AFTER UPDATE OF state ON videos
FOR EACH ROW WHEN (NEW.state = 'ready' AND OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION queue_video_conversion();

-- +goose Down
DROP TRIGGER IF EXISTS queue_video_conversion ON videos;
DROP FUNCTION IF EXISTS queue_video_conversion();
DROP TABLE IF EXISTS video_conversions;
