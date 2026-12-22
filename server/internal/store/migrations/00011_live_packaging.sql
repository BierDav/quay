-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Packaging can start from the chunks of an upload that arrived, while the
-- rest is still on its way. NULL until a worker tried; true once one packages
-- the upload as it arrives; false when the source cannot be read front to
-- back (an MP4 with its index at the end), so it waits for the whole upload.
ALTER TABLE videos ADD COLUMN IF NOT EXISTS live_packaging boolean;

-- While a package is published as it is made, clients can play what exists:
-- duration_seconds is the whole video's (from the probe), playable_seconds how
-- much of it is published. Both are null otherwise.
ALTER TABLE video_processing ADD COLUMN IF NOT EXISTS duration_seconds double precision;
ALTER TABLE video_processing ADD COLUMN IF NOT EXISTS playable_seconds double precision;

-- The same as before, except that what is published of a packaging attempt
-- stays while that attempt holds the video, through new chunks and the end of
-- the upload; a new attempt (or none) starts without.
-- +goose StatementBegin
CREATE OR REPLACE FUNCTION track_video_processing() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    same_attempt boolean := TG_OP = 'UPDATE' AND NEW.packaging_id IS NOT NULL
        AND NEW.packaging_id IS NOT DISTINCT FROM OLD.packaging_id;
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
    SET state = excluded.state, stage = NULL, progress = excluded.progress, updated_at = now(),
        duration_seconds = CASE WHEN same_attempt THEN p.duration_seconds END,
        playable_seconds = CASE WHEN same_attempt THEN p.playable_seconds END;
    RETURN NULL;
END;
$$;
-- +goose StatementEnd

-- +goose Down
-- +goose StatementBegin
CREATE OR REPLACE FUNCTION track_video_processing() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state = 'ready' THEN
        DELETE FROM video_processing
        WHERE id = NEW.id
           OR (state = 'failed' AND title_id = NEW.title_id AND episode_id IS NOT DISTINCT FROM NEW.episode_id);
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.state = OLD.state AND NEW.received_bytes = OLD.received_bytes
       AND NEW.packaging_id IS NOT DISTINCT FROM OLD.packaging_id THEN
        RETURN NULL;
    END IF;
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
ALTER TABLE video_processing DROP COLUMN IF EXISTS playable_seconds;
ALTER TABLE video_processing DROP COLUMN IF EXISTS duration_seconds;
ALTER TABLE videos DROP COLUMN IF EXISTS live_packaging;
