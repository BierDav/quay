-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- What clients show of a video that is not ready yet: from the moment its
-- upload starts until it is ready (when its row goes) or packaging failed.
-- Kept apart from videos so clients, which take every synced video as
-- playable, only ever see ready ones there. A trigger on videos keeps state
-- and upload progress here; the packaging worker writes stage and progress.
CREATE TABLE IF NOT EXISTS video_processing (
    id uuid PRIMARY KEY REFERENCES videos (id) ON DELETE CASCADE,
    title_id uuid NOT NULL,
    episode_id uuid,
    state text NOT NULL CHECK (state IN ('uploading', 'queued', 'packaging', 'failed')),
    stage text CHECK (stage IN ('probing', 'packaging', 'encoding', 'analyzing', 'publishing')),
    progress double precision CHECK (progress >= 0 AND progress <= 1),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS video_processing_title_id_idx ON video_processing (title_id);
COMMENT ON COLUMN video_processing.state IS 'quay:type=VideoState';

-- +goose StatementBegin
CREATE OR REPLACE FUNCTION track_video_processing() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state = 'ready' THEN
        -- A ready video plays; earlier failed attempts at its slot are over too.
        DELETE FROM video_processing
        WHERE id = NEW.id
           OR (state = 'failed' AND title_id = NEW.title_id AND episode_id IS NOT DISTINCT FROM NEW.episode_id);
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.state = OLD.state AND NEW.received_bytes = OLD.received_bytes
       AND NEW.packaging_id IS NOT DISTINCT FROM OLD.packaging_id THEN
        RETURN NULL;
    END IF;
    -- A new state or packaging attempt starts without a stage; uploads count their durable offset.
    INSERT INTO video_processing AS p (id, title_id, episode_id, state, progress, created_at)
    VALUES (
        NEW.id, NEW.title_id, NEW.episode_id, NEW.state,
        CASE WHEN NEW.state = 'uploading' THEN least(1, NEW.received_bytes::double precision / NEW.size_bytes) END,
        NEW.created_at
    )
    ON CONFLICT (id) DO UPDATE
    SET state = excluded.state, stage = NULL, progress = excluded.progress, updated_at = now();
    RETURN NULL;
END;
$$;
-- +goose StatementEnd

CREATE OR REPLACE TRIGGER videos_track_processing
AFTER INSERT OR UPDATE OF state, received_bytes, packaging_id ON videos
FOR EACH ROW EXECUTE FUNCTION track_video_processing();

-- Videos on their way already, and failures no later upload has replaced with a ready video.
INSERT INTO video_processing (id, title_id, episode_id, state, progress, created_at)
SELECT v.id, v.title_id, v.episode_id, v.state,
    CASE WHEN v.state = 'uploading' THEN least(1, v.received_bytes::double precision / v.size_bytes) END,
    v.created_at
FROM videos v
WHERE v.state IN ('uploading', 'queued', 'packaging')
   OR (v.state = 'failed' AND NOT EXISTS (
       SELECT 1 FROM videos r
       WHERE r.state = 'ready' AND r.title_id = v.title_id AND r.episode_id IS NOT DISTINCT FROM v.episode_id
         AND r.created_at > v.created_at))
ON CONFLICT (id) DO NOTHING;

-- PowerSync replicates through the powersync publication. Add the table when
-- that publication lists its tables and Quay's role may change it; otherwise
-- whoever provisions the publication adds video_processing.
-- +goose StatementBegin
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_publication
        WHERE pubname = 'powersync' AND NOT puballtables AND pg_has_role(pubowner, 'USAGE')
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'powersync' AND schemaname = 'public' AND tablename = 'video_processing'
    ) THEN
        ALTER PUBLICATION powersync ADD TABLE video_processing;
    END IF;
END;
$$;
-- +goose StatementEnd

-- +goose Down
DROP TRIGGER IF EXISTS videos_track_processing ON videos;
DROP FUNCTION IF EXISTS track_video_processing();
DROP TABLE IF EXISTS video_processing;
