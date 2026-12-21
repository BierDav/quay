-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TABLE IF NOT EXISTS image_placeholders (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    path text NOT NULL UNIQUE,
    in_library boolean NOT NULL DEFAULT false,
    blurhash text,
    retry_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS image_placeholders_pending_idx ON image_placeholders (retry_at, id)
    WHERE blurhash IS NULL;

-- A search or recommendation belongs only to the profile that received it.
-- Keep the hash computation shared by path, even when several profiles see it.
CREATE TABLE IF NOT EXISTS profile_image_placeholders (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    profile_id uuid NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    retry_at timestamptz NOT NULL DEFAULT now(),
    path text NOT NULL,
    blurhash text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (profile_id, path)
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS profile_image_placeholders_path_idx ON profile_image_placeholders (path);

-- Only public TMDB artwork belongs in the shared library. Transparent logos
-- have no opaque background to approximate and profile photos are private.
CREATE OR REPLACE VIEW library_image_paths AS
    SELECT jsonb_extract_path_text(t.poster, jsonb_object_keys(t.poster)) AS path FROM titles t
    UNION SELECT backdrop FROM titles
    UNION SELECT poster FROM seasons
    UNION SELECT still FROM episodes
    UNION SELECT profile_image FROM people;

-- PowerSync replicates through the powersync publication. Add the table when
-- that publication lists its tables and Quay's role may change it; otherwise
-- whoever provisions the publication adds both placeholder tables.
-- +goose StatementBegin
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_publication
        WHERE pubname = 'powersync' AND NOT puballtables AND pg_has_role(pubowner, 'USAGE')
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'powersync' AND schemaname = 'public' AND tablename = 'image_placeholders'
    ) THEN
        ALTER PUBLICATION powersync ADD TABLE image_placeholders;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_publication
        WHERE pubname = 'powersync' AND NOT puballtables AND pg_has_role(pubowner, 'USAGE')
    ) AND NOT EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'powersync' AND schemaname = 'public' AND tablename = 'profile_image_placeholders'
    ) THEN
        ALTER PUBLICATION powersync ADD TABLE profile_image_placeholders;
    END IF;
END;
$$;
-- +goose StatementEnd

-- +goose Down
DROP VIEW IF EXISTS library_image_paths;
DROP TABLE IF EXISTS profile_image_placeholders;
DROP TABLE IF EXISTS image_placeholders;
