-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- How many bytes each part of a package takes (picture, small rendition,
-- stereo and surround sound, subtitles), for the title page. The archiving
-- worker adds it up from the archived files; NULL until then.
ALTER TABLE videos ADD COLUMN IF NOT EXISTS storage jsonb;
COMMENT ON COLUMN videos.storage IS 'quay:type=VideoStorage';

-- +goose Down
ALTER TABLE videos DROP COLUMN IF EXISTS storage;
